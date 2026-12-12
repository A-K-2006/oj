FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /src
COPY . .
RUN --mount=type=cache,target=/root/.m2 mvn -q -pl common,judge-worker -am package -DskipTests

FROM eclipse-temurin:17-jre-jammy
RUN apt-get update \
    && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/*
# Root in-container is required for /var/run/docker.sock (ADR-07: socket access is
# host-root-equivalent; the untrusted code runs as uid 10001 in sibling containers).
WORKDIR /app
COPY --from=build /src/judge-worker/target/judge-worker-0.1.0.jar app.jar
EXPOSE 8090
ENTRYPOINT ["java", "-jar", "app.jar"]
