# ocpi-lite · Milestone 6: Docker, Helm & kind

---

## Docker, Helm & kind

The same service, shipped three ways: docker compose for the demo, a Helm chart on a local Kubernetes cluster, and Argo CD as the GitOps stretch goal.

> Speaker notes: This covers production's deployment stack end to end: container image, Helm chart, Kubernetes, and optionally Argo CD.

---

## Four steps from source to cluster

- **1 · Image**: A multi-stage Dockerfile builds a fat jar with the JDK, then ships it on a JRE as non-root UID 10001.
- **2 · Compose**: make demo runs Postgres, the app, Prometheus, Grafana and the simulator on a laptop.
- **3 · kind + Helm**: make kind-demo creates a cluster, side-loads the images and installs the chart.
- **4 · Prove it**: The chart’s simulator Job replays chaos against 2 replicas and must PASS.

> Speaker notes: kind load docker-image copies the image into the cluster node directly, so no registry is needed. That’s why pullPolicy is IfNotPresent and the tag is local.

---

## Build with a JDK, run on a JRE

- Build scripts are copied before sources, so the dependency layer stays cached until build.gradle.kts changes.
- ✅ The runtime image has no Gradle, no sources and no compiler, and runs as non-root.
- ✅ MaxRAMPercentage sizes the heap from the pod’s memory limit.
- ⚠️ A 400 MB image. jlink or a native image would shrink it, at the cost of build complexity.

`Dockerfile`

```dockerfile
FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
COPY gradlew settings.gradle.kts build.gradle.kts ./
COPY gradle gradle
COPY app/build.gradle.kts app/
RUN ./gradlew --no-daemon -q :app:dependencies   # cached
COPY app/src app/src
RUN ./gradlew --no-daemon -q :app:shadowJar -x test

FROM eclipse-temurin:21-jre AS app
RUN useradd --system --uid 10001 ocpi
COPY --from=build /src/app/build/libs/app-*-all.jar /app/app.jar
USER 10001
EXPOSE 8080
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75",
  "-XX:+ExitOnOutOfMemoryError", "-jar", "/app/app.jar"]
```

> Speaker notes: ExitOnOutOfMemoryError: a JVM limping along after an OOM is worse than a restart. Let Kubernetes restart it cleanly. The same Dockerfile has a second target for the simulator image.

---

## Probes, hardening and safe rollouts

- A startupProbe gives the JVM and Flyway up to 2 minutes; after that, readiness and liveness take over.
- ✅ maxUnavailable: 0 plus a PDB with minAvailable: 1 means rollouts and node drains never take the API down.
- ✅ Config checksums restart pods when a ConfigMap or Secret changes.
- ⚠️ Liveness and readiness share /health. A split (DB down = not ready, but alive) is better.

`deploy/helm/ocpi-lite/templates/deployment.yaml`

```yaml
strategy: { rollingUpdate: { maxUnavailable: 0, maxSurge: 1 } }
template:
  metadata:
    annotations: # restart pods when the ConfigMap changes
      checksum/config: { { include "…" . | sha256sum } }
  spec:
    securityContext: { runAsNonRoot: true, runAsUser: 10001 }
    containers:
      - name: app
        startupProbe:
          httpGet: { path: /health, port: http }
          periodSeconds: 3
          failureThreshold: 40
        securityContext:
          readOnlyRootFilesystem: true
          allowPrivilegeEscalation: false
```

> Speaker notes: Two replicas starting at once both run Flyway. That’s safe because Flyway takes a Postgres advisory lock, so one migrates and the other waits and then sees the schema is current.

---

## The simulator runs inside the cluster

- The handshake requires the backend to call the partner back, so the Job’s pod needs a stable DNS name: a Service selecting it.
- ✅ The same proof as the Testcontainers test, now across 2 replicas behind a Service.
- ⚠️ Enabled with a flag (simulator.enabled=true); a real chart would put this in a test hook.

`deploy/helm/ocpi-lite/templates/simulator-job.yaml`

```yaml
kind: Job
spec:
  template:
    spec:
      restartPolicy: Never
      containers:
        - name: simulator
          env:
            - name: PLATFORM_URL
              value: "http://ocpi-lite:8080"
            - {
                name: PARTNER_PUBLIC_URL,
                value: "http://ocpi-lite-simulator:9090",
              }
---
kind: Service # gives the Job's pod a DNS name
metadata: { name: ocpi-lite-simulator }
spec:
  selector: { app.kubernetes.io/component: simulator }
```

> Speaker notes: This is the Kubernetes version of the docker compose --use-aliases fix from the same milestone: whoever registers with an OCPI platform must be reachable at the URL they advertise.

---

## Four deployment bugs, found by actually deploying

Each one would have been a confusing production incident. Running the full path locally found them all in an afternoon.

- **CRASH LOOP · App before DB**: Pods restarted 4× until Postgres accepted connections. Fix: a wait-for-postgres initContainer.
- **NO ATTEMPT · UID 10001 has no username**: pg_isready couldn’t pick a default DB user for an unnamed UID and never connected. Fix: pass -U.
- **DNS · compose run has no alias**: The backend couldn’t call the simulator back. Fix: --use-aliases (in kind: a Service).

> Speaker notes: A fourth one: macOS ships GNU Make 3.81, which ignores an exported PATH when it looks up commands. The Makefile now uses explicit $(KIND)/$(HELM)/$(KUBECTL) variables that prefer the project-local .tools binaries.

---

## 2 replicas, 2,949 deliveries, exact bill

**EUR 1690.29 · DKK 3773.05**

- 300 sessions, 300 CDRs · 630 duplicates · 252 lost responses retried · 0 failures
- Duplicates of the same CDR landed on DIFFERENT pods: the Postgres constraint still let exactly one through
- Rollout with maxUnavailable 0 · PDB minAvailable 1 · 0 restarts after the init-container fix

> Speaker notes: This is stronger evidence than the single-instance test. Idempotency based on in-memory state, like a local cache of seen ids, would have failed here; database constraints don’t care which pod you hit.

---

## Argo CD: git is the deployment

- Instead of running helm upgrade by hand, Argo CD watches the chart in git and syncs the cluster to it.
- ✅ selfHeal reverts manual drift; prune removes what git no longer declares.
- ✅ Every deployment is a reviewed commit, with history and rollback via git revert.
- ⚠️ Needs Argo CD installed and a reachable repo. Not run in this local demo.

`deploy/argocd/application.yaml`

```yaml
apiVersion: argoproj.io/v1alpha1
kind: Application
metadata: { name: ocpi-lite, namespace: argocd }
spec:
  source:
    repoURL: https://github.com/<you>/ocpi-lite.git
    targetRevision: main
    path: deploy/helm/ocpi-lite
  destination:
    server: https://kubernetes.default.svc
    namespace: ocpi
  syncPolicy:
    automated: { prune: true, selfHeal: true }
    syncOptions: [CreateNamespace=true]
```

> Speaker notes: Be honest in the interview: this manifest is provided, but the local demo installs with Helm directly. Installing Argo CD into kind is about two commands if you want to show it live.

---

## Choices made in this milestone

| Decision                     | Why                                       | Cost                                   |
| ---------------------------- | ----------------------------------------- | -------------------------------------- |
| Bundled Postgres StatefulSet | One command, no cloud account             | Not production-grade: use a managed DB |
| kind load, not a registry    | Fast local loop, no push                  | Doesn’t exercise image pulls or auth   |
| NodePort 30080 → :8081       | Reachable from the laptop without ingress | Real clusters use an Ingress + TLS     |
| Shadow (fat) jar             | One file, simple ENTRYPOINT               | Bigger image layers than a layered jar |
| .tools/ local binaries       | No global installs; pinned versions       | Downloaded per checkout                |

> Speaker notes: For production: an external database secret (already supported via externalDatabase.existingSecret), an Ingress with cert-manager, HPA on CPU or request rate, and image signing.

---

## Questions you should expect

**Q: Two pods run Flyway at once. Is that safe?**  
Yes. Flyway takes a Postgres advisory lock, so one migrates and the other waits. Migrations must still be backward compatible for rolling updates.

**Q: How do you deploy with zero downtime?**  
maxUnavailable 0 with surge, readiness gating, a PDB, and expand/contract migrations so old and new pods share a schema.

**Q: What would you change at production's scale?**  
Managed Postgres, Argo CD per environment, HPA, separate readiness from liveness, and queue-based CDR ingestion if write load needs smoothing.

> Speaker notes: Expand/contract: add the new column (expand), deploy code that writes both, backfill, switch reads, then drop the old column (contract), each step in its own release.
