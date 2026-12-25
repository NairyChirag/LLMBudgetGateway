FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY . .
RUN --mount=type=cache,target=/root/.m2 mvn -B -ntp -DskipTests package

FROM eclipse-temurin:21-jre-alpine AS fake-provider
USER 1000
WORKDIR /app
COPY --from=build /src/fake-provider/target/lib lib
COPY --from=build /src/fake-provider/target/fake-provider-0.1.0.jar app.jar
ENTRYPOINT ["java", "-cp", "app.jar:lib/*", "dev.budgetgateway.fake.FakeProvider"]

FROM eclipse-temurin:21-jre-alpine AS gateway
USER 1000
WORKDIR /app
COPY --from=build /src/gateway/target/gateway-0.1.0.jar app.jar
ENTRYPOINT ["java", "-jar", "app.jar"]
