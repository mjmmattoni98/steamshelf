# syntax=docker/dockerfile:1
# SteamShelf's web server. Builds anywhere Docker runs, the Raspberry Pi included; the Android app (and the
# Android SDK) aren't needed. See docker-compose.yml and the README's "Web app" section.
#
# The default image is a GraalVM native executable: it starts instantly and needs a fraction of the JVM's
# memory. `docker build --target jvm .` builds the plain JVM image instead, e.g. to rule out a native-image
# problem. CI builds and publishes this image for every commit on main (see .github/workflows/ci.yml), so the Pi
# only has to pull it. The reflection and resource metadata native-image needs lives in
# server/src/main/resources/META-INF/native-image; regenerate it with tools/native-image-metadata.sh after
# changing what the server serializes or loads by name.

FROM eclipse-temurin:17-jdk-noble AS build
ARG VERSION=dev
WORKDIR /src
COPY gradlew settings.gradle.kts build.gradle.kts gradle.properties ./
COPY gradle gradle
COPY core core
COPY server server
# A modest heap and an in-process Kotlin compiler keep the build within a Raspberry Pi's memory.
# Locked: Gradle can't share its cache between containers, so a second build waits here instead of failing.
RUN --mount=type=cache,target=/root/.gradle,sharing=locked \
    ./gradlew --no-daemon --console=plain \
      -Psteamshelf.serverOnly=true \
      -Dorg.gradle.jvmargs="-Xmx1g -Dfile.encoding=UTF-8" \
      -Pkotlin.compiler.execution.strategy=in-process \
      -PversionName="${VERSION}" \
      :server:installDist

FROM ghcr.io/graalvm/native-image-community:25 AS native-build
ARG NATIVE_THREADS=2
WORKDIR /build
COPY --from=build /src/server/build/install/steamshelf-server/lib lib
# NATIVE_THREADS and -J-Xmx keep the image build within a Raspberry Pi's memory (it takes several minutes there).
# Only the build machine's locale is included by default; without es, formatting any number or month in Spanish
# throws UnsupportedFeatureError at run time.
# The heap cap matches the JVM image's -Xmx; pass -Xmx… as the container's command to change it.
RUN native-image \
      -cp "lib/*" \
      -o steamshelf-server \
      --no-fallback \
      --enable-url-protocols=http,https \
      -R:MaxHeapSize=128m \
      -H:IncludeLocales=en,es \
      -J-Xmx3g \
      --parallelism=${NATIVE_THREADS} \
      dev.steamshelf.server.MainKt

FROM ubuntu:noble AS base
RUN apt-get update \
    && apt-get install -y --no-install-recommends ca-certificates curl \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --system --gid 10001 steamshelf \
    && useradd --system --uid 10001 --gid steamshelf --home-dir /data --no-create-home --shell /usr/sbin/nologin steamshelf \
    && mkdir -p /data \
    && chown steamshelf:steamshelf /data
ENV STEAMSHELF_DATA_DIR=/data \
    STEAMSHELF_HOST=0.0.0.0 \
    STEAMSHELF_PORT=8080
VOLUME /data
EXPOSE 8080
# Starting a process in the container costs far more than the check itself, so it runs rarely once the server is up.
HEALTHCHECK --interval=5m --timeout=5s --start-period=30s --start-interval=5s CMD curl -fsS http://127.0.0.1:8080/health || exit 1

FROM eclipse-temurin:21-jre-noble AS jvm
RUN groupadd --system --gid 10001 steamshelf \
    && useradd --system --uid 10001 --gid steamshelf --home-dir /data --no-create-home --shell /usr/sbin/nologin steamshelf \
    && mkdir -p /data \
    && chown steamshelf:steamshelf /data
COPY --from=build /src/server/build/install/steamshelf-server /opt/steamshelf
ENV STEAMSHELF_DATA_DIR=/data \
    STEAMSHELF_HOST=0.0.0.0 \
    STEAMSHELF_PORT=8080
USER steamshelf
VOLUME /data
EXPOSE 8080
HEALTHCHECK --interval=5m --timeout=5s --start-period=30s --start-interval=5s CMD curl -fsS http://127.0.0.1:8080/health || exit 1
ENTRYPOINT ["/opt/steamshelf/bin/steamshelf-server"]

FROM base AS native
COPY --from=native-build /build/steamshelf-server /opt/steamshelf/steamshelf-server
USER steamshelf
ENTRYPOINT ["/opt/steamshelf/steamshelf-server"]
