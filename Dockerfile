# syntax=docker/dockerfile:1
# Playd on a home server (WP15): the :server module on a jlink'd Java 17 runtime, for linux/amd64 and linux/arm64.
#   docker build -t playd .            (or: docker compose build)
# The build runs on the builder's own platform (the jar is the same everywhere); only the runtime is per platform.

FROM --platform=$BUILDPLATFORM node:22-bookworm-slim AS node

FROM --platform=$BUILDPLATFORM eclipse-temurin:17-jdk-noble AS build
# Node runs the TypeScript compiler for the report's page scripts (android/core/package.json).
COPY --from=node /usr/local/bin/node /usr/local/bin/node
COPY --from=node /usr/local/lib/node_modules /usr/local/lib/node_modules
RUN ln -s ../lib/node_modules/npm/bin/npm-cli.js /usr/local/bin/npm && ln -s ../lib/node_modules/npm/bin/npx-cli.js /usr/local/bin/npx
WORKDIR /src
COPY brand/ brand/
COPY android/ android/
WORKDIR /src/android
# Kotlin compiles inside one 1 GB Gradle process (no separate Kotlin daemon), so the build also fits a 2 GB machine such as a small NAS or a Pi.
RUN --mount=type=cache,target=/root/.gradle \
    ./gradlew --no-daemon --console=plain -q -Pplayd.serverOnly=true \
      -Dorg.gradle.jvmargs="-Xmx1g -Dfile.encoding=UTF-8" -Pkotlin.compiler.execution.strategy=in-process \
      :server:installDist

# A Java runtime with only the modules Playd uses (jdeps: java.base, java.desktop for ImageIO, java.sql, jdk.management; jdk.crypto.ec for
# HTTPS key exchange), from Alpine's OpenJDK 17 (musl; sqlite-jdbc bundles musl builds of SQLite). Built on the target platform, so its native
# libraries match. Alpine keeps the image small: the server budget (docs/PLAN.md, WP15) is 150 MB.
FROM alpine:3.25 AS jre
RUN apk add --no-cache openjdk17-jdk openjdk17-jmods binutils \
 && jlink --add-modules java.base,java.desktop,java.sql,jdk.management,jdk.crypto.ec \
      --strip-debug --no-man-pages --no-header-files --compress=2 --output /jre

FROM alpine:3.25
RUN addgroup -S -g 10001 playd && adduser -S -D -H -u 10001 -G playd -s /sbin/nologin playd \
 && mkdir -p /data /keys && chown playd:playd /data /keys && chmod 700 /keys
COPY --from=jre /jre /opt/java
COPY --from=build /src/android/server/build/install/playd /opt/playd
ENV JAVA_HOME=/opt/java \
    PATH=/opt/playd/bin:/opt/java/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
    PLAYD_DATA=/data
USER playd
# The play data, and the secrets key kept apart from it (a copy of /data alone holds no readable secret).
VOLUME ["/data", "/keys"]
EXPOSE 8473
ENTRYPOINT ["playd"]
CMD ["serve"]
