# Multi-stage (NFR-PERF-07): build the jar with Maven, run it on a slim JRE. Used as-is in dev and in CI images.
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /app
# Maven Central answers 429 Too Many Requests when many builds share an IP (CI runners). Retry 429/503 longer than
# Maven 3.9's default (3 tries, 5 s apart): 6 tries, 10 s apart and growing (about 3.5 min at worst).
ENV MAVEN_ARGS="-Daether.connector.http.retryHandler.count=6 -Daether.connector.http.retryHandler.interval=10000"
# CI passes MAVEN_MIRROR, a copy of Maven Central without its per-IP limit (Google's); left empty (compose, up.sh),
# Maven downloads from Maven Central as usual. Only the dev/build stages see it: the prod image has no Maven.
ARG MAVEN_MIRROR=
RUN if [ -n "$MAVEN_MIRROR" ]; then mkdir -p /root/.m2 && printf '<settings><mirrors><mirror><id>central-mirror</id>\
<mirrorOf>central</mirrorOf><url>%s</url></mirror></mirrors></settings>\n' "$MAVEN_MIRROR" > /root/.m2/settings.xml; fi
COPY pom.xml .
RUN mvn -B dependency:go-offline
COPY src ./src
RUN mvn -B -DskipTests package

FROM eclipse-temurin:21-jre-noble AS prod
RUN apt-get update \
    && apt-get install -y --no-install-recommends curl jq \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --gid 10001 app \
    && useradd --uid 10001 --gid 10001 --create-home --no-log-init app
WORKDIR /app
COPY --from=build /app/target/payment-simulator.jar /app/app.jar
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=60.0 -XX:+ExitOnOutOfMemoryError"
USER 10001:10001
EXPOSE 8089
ENV JAVA_OPTS=""
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]
