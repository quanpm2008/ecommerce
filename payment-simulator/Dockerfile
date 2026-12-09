# Multi-stage (NFR-PERF-07): build the jar with Maven, run it on a slim JRE. Used as-is in dev and in CI images.
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /app
COPY pom.xml .
RUN mvn -B -Dmaven.wagon.http.retryHandler.count=3 dependency:go-offline
COPY src ./src
RUN mvn -B -Dmaven.wagon.http.retryHandler.count=3 -DskipTests package

FROM eclipse-temurin:21-jre AS prod
RUN useradd --system --uid 10001 --home-dir /app app
WORKDIR /app
COPY --from=build /app/target/payment-simulator.jar app.jar
USER app
EXPOSE 8089
ENV JAVA_OPTS=""
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]
