# syntax=docker/dockerfile:1
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /app
COPY pom.xml .
COPY src ./src
RUN --mount=type=cache,target=/root/.m2 mvn -B -DskipTests package

FROM eclipse-temurin:21-jre-noble AS runtime
RUN apt-get update \
    && apt-get install -y --no-install-recommends curl jq \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --gid 10001 app \
    && useradd --uid 10001 --gid 10001 --create-home --no-log-init app
WORKDIR /app
ARG ADOT_VERSION
ARG ADOT_SHA256
RUN if [ -n "${ADOT_VERSION}${ADOT_SHA256}" ]; then \
      test -n "$ADOT_VERSION" && test -n "$ADOT_SHA256" \
      && mkdir -p /opt/otel \
      && curl -fsSL --retry 2 --connect-timeout 10 -o /opt/otel/aws-opentelemetry-agent.jar \
         "https://github.com/aws-observability/aws-otel-java-instrumentation/releases/download/v$ADOT_VERSION/aws-opentelemetry-agent.jar" \
      && echo "$ADOT_SHA256  /opt/otel/aws-opentelemetry-agent.jar" | sha256sum -c - \
      && chmod 0444 /opt/otel/aws-opentelemetry-agent.jar; \
    fi
COPY --from=build /app/target/*.jar /app/app.jar
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=60.0 -XX:+ExitOnOutOfMemoryError"
USER 10001:10001
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
