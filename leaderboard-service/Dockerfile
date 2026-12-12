FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /src
COPY . .
RUN --mount=type=cache,target=/root/.m2 mvn -q -pl common,leaderboard-service -am package -DskipTests

FROM eclipse-temurin:17-jre-jammy
RUN useradd --system --uid 10001 app
USER app
WORKDIR /app
COPY --from=build /src/leaderboard-service/target/leaderboard-service-0.1.0.jar app.jar
EXPOSE 8086
ENTRYPOINT ["java", "-jar", "app.jar"]
