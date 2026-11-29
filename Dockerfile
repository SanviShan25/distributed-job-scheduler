# The runtime JRE, pinned: the AOT cache (stage 3) only works with the exact JVM build that created it.
ARG JRE_IMAGE=eclipse-temurin:25.0.5_8-jre

# 1. The web app (web/), built with Node. Only this stage needs Node; the jar build and the runtime image don't.
FROM node:24.22.3-bookworm-slim AS web

WORKDIR /web
# Dependencies first, so this layer is reused until package.json / package-lock.json change.
COPY web/package.json web/package-lock.json web/.npmrc ./
RUN npm ci --no-audit --no-fund
COPY web/ ./
RUN npm run build

# 2. The Spring Boot jar, with the web app as its static files (served by WebAppConfig).
FROM maven:3.9.16-eclipse-temurin-25 AS build

WORKDIR /workspace
COPY pom.xml .
COPY src ./src
COPY --from=web /web/dist ./src/main/resources/static
RUN mvn -B -DskipTests package \
 && cp target/*.jar app.jar \
 && java -Djarmode=tools -jar app.jar extract --destination /extracted

# 3. Training run for Java's AOT cache (JEP 483/514/515). The app starts once against throw-away Postgres and
#    Redis, in the production configuration, and stops right after its Spring context is ready
#    (spring.context.exit=onRefresh). The JVM writes the classes it loaded and linked, and method profiles, to
#    app.aot. On a 0.1-CPU host this halves startup. Nothing from this stage but /app reaches the final image;
#    the credentials here are for a database that exists only during this build step.
FROM ${JRE_IMAGE} AS aot

RUN apt-get update \
 && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends postgresql redis-server \
 && rm -rf /var/lib/apt/lists/*
WORKDIR /app
COPY --from=build /extracted/ ./
COPY deploy/jvm-small.options ./
RUN set -eu; \
    pg_ctlcluster "$(ls /etc/postgresql)" main start; \
    su postgres -c "psql -q -c \"CREATE USER aot PASSWORD 'aot-training-only'\" -c 'CREATE DATABASE aot OWNER aot'"; \
    redis-server --daemonize yes --save '' --appendonly no; \
    SPRING_PROFILES_ACTIVE=api,worker,prod \
    DATABASE_URL=postgresql://aot:aot-training-only@127.0.0.1:5432/aot \
    REDIS_URL=redis://127.0.0.1:6379 \
    API_KEYS=aot-training-only \
    PULSECHECK_APP_BASE_URL=http://localhost:10000 \
    PULSECHECK_DEMO_ENABLED=true \
    MALLOC_ARENA_MAX=2 \
    java @jvm-small.options -XX:MaxMetaspaceSize=512m -XX:AOTCacheOutput=app.aot -Dspring.context.exit=onRefresh \
        -jar app.jar > /tmp/aot-training.log 2>&1 || { tail -50 /tmp/aot-training.log; exit 1; }; \
    grep -q "AOTCache creation is complete" /tmp/aot-training.log; \
    redis-cli shutdown nosave || true; \
    pg_ctlcluster "$(ls /etc/postgresql)" main stop

# 4. Runtime: the JRE, the extracted jar and its AOT cache.
FROM ${JRE_IMAGE}

WORKDIR /app
COPY --from=aot /app/ ./

# glibc creates a malloc arena per thread by default; two are plenty and save tens of MB on small hosts.
ENV MALLOC_ARENA_MAX=2
EXPOSE 8080
# The AOT cache is used when the JVM options match the training run (render.yaml passes the same
# jvm-small.options file through JDK_JAVA_OPTIONS); otherwise the JVM prints a warning and starts normally.
ENTRYPOINT ["java", "-XX:AOTCache=/app/app.aot", "-jar", "/app/app.jar"]
