# syntax=docker/dockerfile:1
# One Dockerfile, two images (targets): `app` and `simulator`.

# ---- build stage: full JDK + Gradle wrapper ---------------------------------
FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
# Copy build scripts first: dependency resolution is cached until they change.
COPY gradlew settings.gradle.kts build.gradle.kts gradle.properties ./
COPY gradle gradle
COPY app/build.gradle.kts app/
COPY simulator/build.gradle.kts simulator/
RUN ./gradlew --no-daemon -q :app:dependencies :simulator:dependencies > /dev/null
# Then the sources. Tests already ran in CI / `make test`; the image build only packages.
COPY app/src app/src
COPY simulator/src simulator/src
RUN ./gradlew --no-daemon -q :app:shadowJar :simulator:installDist -x test

# ---- runtime: the OCPI backend -----------------------------------------------
FROM eclipse-temurin:21-jre AS app
RUN groupadd --system ocpi && useradd --system --gid ocpi --uid 10001 ocpi
WORKDIR /app
COPY --from=build /src/app/build/libs/app-*-all.jar /app/app.jar
USER 10001
EXPOSE 8080
# Size the heap from the container's memory limit, not the host's.
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-XX:+ExitOnOutOfMemoryError", "-jar", "/app/app.jar"]

# ---- runtime: the partner simulator ------------------------------------------
FROM eclipse-temurin:21-jre AS simulator
COPY --from=build /src/simulator/build/install/simulator /opt/simulator
USER 10001
EXPOSE 9090
ENTRYPOINT ["/opt/simulator/bin/simulator"]
