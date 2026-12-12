FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /src
COPY . .
RUN --mount=type=cache,target=/root/.m2 mvn -q -pl common,problem-service -am package -DskipTests

FROM eclipse-temurin:17-jre-jammy
RUN useradd --system --uid 10001 app
USER app
WORKDIR /app
COPY --from=build /src/problem-service/target/problem-service-0.1.0.jar app.jar
EXPOSE 8083
ENTRYPOINT ["java", "-jar", "app.jar"]
