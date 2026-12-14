# Two targets (NFR-PERF-07):
#   dev  (compose.yaml, up.sh): compiles and runs the mounted src with mvn spring-boot:run.
#   prod (default, CI images):  executable jar on a slim JRE, no Maven, no source.

FROM maven:3.9-eclipse-temurin-21 AS dev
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
EXPOSE 8087
CMD ["mvn", "-B", "spring-boot:run"]

# Tests run in CI before the image is built (they need Docker for Testcontainers).
FROM dev AS build
RUN mvn -B -DskipTests package \
    && cp target/*.jar /app/app.jar

FROM eclipse-temurin:21-jre AS prod
# curl: container healthcheck on /actuator/health (compose.prod.yaml).
RUN apt-get update \
    && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/* \
    && useradd --system --uid 10001 --home-dir /app app
WORKDIR /app
COPY --from=build /app/app.jar app.jar
USER app
EXPOSE 8087
# Heap and other JVM flags come from compose.prod.yaml (JAVA_OPTS).
ENV JAVA_OPTS=""
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]
