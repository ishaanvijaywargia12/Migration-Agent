# Image for `migration-agent serve`. Sandboxed builds are NOT run inside
# this container: it drives the host's Docker daemon via a mounted
# /var/run/docker.sock (Docker-outside-of-Docker), so build containers run
# as siblings on the host. See ServeCommand's Javadoc for the identical-path
# mount requirement that implies, and infra/README.md for the deployment.

FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY . .
RUN mvn -B -q -pl cli -am package -DskipTests

FROM eclipse-temurin:21-jre
RUN apt-get update \
    && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/*
WORKDIR /opt/springshift
COPY --from=build /src/cli/target/migration-agent.jar app/migration-agent.jar
COPY config/ config/
COPY docs/migration-notes/ docs/migration-notes/
# Ryuk needs a network path from this container back to a host-published
# port, which Docker-outside-of-Docker doesn't reliably provide; the server
# sweeps its own labelled orphan containers at startup instead.
ENV TESTCONTAINERS_RYUK_DISABLED=true
EXPOSE 8080
HEALTHCHECK --interval=30s --timeout=5s --start-period=20s \
    CMD curl -fsS http://localhost:8080/health || exit 1
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=50", "-jar", "/opt/springshift/app/migration-agent.jar", "serve"]
