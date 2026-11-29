# The runtime JRE, pinned: the AOT cache (stage 3) only works with the exact JVM build that created it.
ARG JRE_IMAGE=eclipse-temurin:25.0.5_8-jre
# on = build with the AOT cache (about twice as fast to start on a 0.1-CPU host); off = plain jar, normal start.
# Plan B if the training run fails or is too slow on a build machine: docker build --build-arg AOT_CACHE=off .
# (on Render: an environment variable AOT_CACHE=off, which Render passes to the build as a build argument).
ARG AOT_CACHE=on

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

# 3a. AOT_CACHE=off: the extracted jar only. The JVM starts normally (no cache flag in aot.options).
FROM ${JRE_IMAGE} AS app-off

WORKDIR /app
COPY --from=build /extracted/ ./
COPY deploy/jvm-small.options ./
RUN : > aot.options

# 3b. AOT_CACHE=on: a training run for Java's AOT cache (JEP 483/514/515). The app starts once against
#     throw-away Postgres and Redis installed in this stage, in the production configuration, and stops right
#     after its Spring context is ready (spring.context.exit=onRefresh). The JVM writes the classes it loaded and
#     linked, and method profiles, to app.aot. Needs no other containers or network beyond the package download.
#     Nothing from this stage but /app reaches the final image; the credentials are for a database that exists
#     only during this one build step.
FROM ${JRE_IMAGE} AS app-on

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
    pg_ctlcluster "$(ls /etc/postgresql)" main stop; \
    echo "-XX:AOTCache=/app/app.aot" > aot.options

# BuildKit builds only the variant chosen here.
FROM app-${AOT_CACHE} AS app

# 4. Runtime: the JRE, the extracted jar and (with AOT_CACHE=on) its AOT cache.
FROM ${JRE_IMAGE}

WORKDIR /app
COPY --from=app /app/ ./

# glibc creates a malloc arena per thread by default; two are enough and keep native memory down on small hosts.
ENV MALLOC_ARENA_MAX=2
EXPOSE 8080
# aot.options holds "-XX:AOTCache=/app/app.aot", or nothing with AOT_CACHE=off. The cache is used when the JVM
# options match the training run (render.yaml passes the same jvm-small.options through JDK_JAVA_OPTIONS);
# otherwise the JVM logs why and starts without it.
ENTRYPOINT ["java", "@/app/aot.options", "-jar", "/app/app.jar"]
