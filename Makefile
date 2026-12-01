# ocpi-lite — common tasks. Requires: JDK 21 (or set JAVA_HOME), Docker.
#   make test   -> all tests (unit + Testcontainers integration)
#   make demo   -> one command: stack up + chaotic partner replay + verdict + dashboard URL
SHELL := /bin/bash
JAVA_HOME ?= $(shell /usr/libexec/java_home -v 21 2>/dev/null)
export JAVA_HOME
# Project-local kind/helm/kubectl (from `make tools`) win over anything on PATH.
tool = $(if $(wildcard $(CURDIR)/.tools/$(1)),$(CURDIR)/.tools/$(1),$(1))
KIND := $(call tool,kind)
HELM := $(call tool,helm)
KUBECTL := $(call tool,kubectl)
COMPOSE := docker compose
SIM := $(COMPOSE) --profile demo run --rm --use-aliases simulator

.PHONY: tools build test up down demo traffic logs screenshot kind-up kind-load deploy kind-demo kind-down

build:            ## Compile and package the app and simulator
	./gradlew :app:shadowJar :simulator:installDist

test:             ## Unit + integration tests (needs Docker for Testcontainers)
	./gradlew test

up:               ## Postgres + app + Prometheus + Grafana
	$(COMPOSE) up -d --build --wait app prometheus grafana

down:             ## Stop everything and delete volumes
	$(COMPOSE) --profile demo down -v

demo: up          ## The one-command demo
	$(SIM)
	@echo ""
	@echo "Grafana dashboard: http://localhost:3000/d/ocpi-lite  (anonymous viewer, admin/admin to edit)"
	@echo "Prometheus:        http://localhost:9091"
	@echo "OCPI versions:     http://localhost:8080/ocpi/versions"

traffic: up       ## Steady traffic for the dashboard (Ctrl-C to stop)
	ROUNDS=0 RATE=40 SESSIONS=150 $(SIM)

logs:
	$(COMPOSE) logs -f app

screenshot:       ## PNG of the Grafana dashboard into docs/ (rendered server-side by Grafana)
	$(COMPOSE) up -d renderer grafana
	sleep 5
	curl -sf -o docs/grafana-dashboard.png \
	  "http://admin:admin@localhost:3000/render/d/ocpi-lite?orgId=1&from=now-15m&to=now&width=1800&height=880&kiosk=true&theme=dark&timeout=60"
	@echo "wrote docs/grafana-dashboard.png"

# ---- Kubernetes (kind + Helm) ------------------------------------------------
KIND_CLUSTER := ocpi-lite
OS := $(shell uname -s | tr A-Z a-z)
ARCH := $(shell uname -m | sed 's/x86_64/amd64/;s/aarch64/arm64/')

tools:            ## Download kind, helm and kubectl into .tools/ (no global install)
	mkdir -p .tools
	curl -sL -o .tools/kind https://kind.sigs.k8s.io/dl/v0.33.0/kind-$(OS)-$(ARCH)
	curl -sL -o .tools/kubectl https://dl.k8s.io/release/$$(curl -sL https://dl.k8s.io/release/stable.txt)/bin/$(OS)/$(ARCH)/kubectl
	curl -sL https://get.helm.sh/helm-v4.3.2-$(OS)-$(ARCH).tar.gz | tar xz -C .tools --strip-components=1 $(OS)-$(ARCH)/helm
	chmod +x .tools/*

kind-up:          ## Create a local Kubernetes cluster
	$(KIND) create cluster --name $(KIND_CLUSTER) --config deploy/kind/cluster.yaml

kind-load:        ## Build images and load them into kind (no registry needed)
	docker build --target app -t ocpi-lite:local .
	docker build --target simulator -t ocpi-lite-simulator:local .
	$(KIND) load docker-image ocpi-lite:local ocpi-lite-simulator:local --name $(KIND_CLUSTER)

deploy:           ## Install/upgrade the Helm chart
	$(HELM) upgrade --install ocpi-lite deploy/helm/ocpi-lite --namespace ocpi --create-namespace --wait --timeout 5m

kind-demo: kind-up kind-load deploy  ## Full Kubernetes demo: cluster, images, chart, simulator job
	$(KUBECTL) -n ocpi delete job ocpi-lite-simulator --ignore-not-found
	$(HELM) upgrade ocpi-lite deploy/helm/ocpi-lite -n ocpi --reuse-values --set simulator.enabled=true --wait
	$(KUBECTL) -n ocpi wait --for=condition=complete job/ocpi-lite-simulator --timeout=10m
	$(KUBECTL) -n ocpi logs job/ocpi-lite-simulator

kind-down:
	$(KIND) delete cluster --name $(KIND_CLUSTER)
