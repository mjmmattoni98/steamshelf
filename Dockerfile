# syntax=docker/dockerfile:1
# SteamShelf/OmniShelf web server. Builds anywhere Docker runs, the Raspberry Pi included; the Android app (and the
# Android SDK) aren't needed. See docker-compose.yml and the README's "Web app" section.
#
# The default image is a GraalVM native executable: it starts instantly and needs a fraction of the JVM's
# memory. `docker build --target jvm .` builds the plain JVM image instead, e.g. to rule out a native-image
# problem. CI builds and publishes this image for every commit on main (see .github/workflows/ci.yml), so the Pi
# only has to pull it. The reflection and resource metadata native-image needs lives in
# server/src/main/resources/META-INF/native-image; regenerate it with tools/native-image-metadata.sh after
# changing what the server serializes or loads by name.
#
# Base images are pinned by multi-arch manifest digest (tag kept for readability) for reproducible builds.

ARG VERSION=dev
ARG GIT_COMMIT=unknown

FROM eclipse-temurin:17-jdk-noble@sha256:e1023fefc4dc08fe5d48911edd23a43534c131cd06565857761a6485c59066c4 AS build
ARG VERSION
ARG GIT_COMMIT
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
      -PgitCommit="${GIT_COMMIT}" \
      :server:installDist

FROM ghcr.io/graalvm/native-image-community:25@sha256:0d936f32bb8acb5bc60c41b33e05f064d7a6aaf36b726538296c54949bd4a3c0 AS native-build
WORKDIR /build
COPY --from=build /src/server/build/install/steamshelf-server/lib lib
# --parallelism and -J-Xmx keep the image build within a Raspberry Pi's memory (it takes several minutes there).
# CI's ARM runners need more heap after the extra server code; 6g still fits those machines.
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
      -J-Xmx6g \
      --parallelism=2 \
      dev.steamshelf.server.MainKt

FROM ubuntu:noble@sha256:541f4bc68ba6724c7bbf055e3f8e9fd1be134f690a5521a22e7904249ed82f09 AS base
ARG VERSION
ARG GIT_COMMIT
LABEL org.opencontainers.image.title="OmniShelf server" \
      org.opencontainers.image.source="https://github.com/mjmmattoni98/steamshelf" \
      org.opencontainers.image.version="${VERSION}" \
      org.opencontainers.image.revision="${GIT_COMMIT}"
RUN apt-get update \
    && apt-get install -y --no-install-recommends ca-certificates curl \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --system --gid 10001 steamshelf \
    && useradd --system --uid 10001 --gid steamshelf --home-dir /data --no-create-home --shell /usr/sbin/nologin steamshelf \
    && mkdir -p /data \
    && chown steamshelf:steamshelf /data
ENV STEAMSHELF_DATA_DIR=/data \
    STEAMSHELF_HOST=0.0.0.0 \
    STEAMSHELF_PORT=8080 \
    STEAMSHELF_GIT_COMMIT=${GIT_COMMIT}
VOLUME /data
EXPOSE 8080
# Starting a process in the container costs far more than the check itself, so it runs rarely once the server is up.
HEALTHCHECK --interval=5m --timeout=5s --start-period=30s --start-interval=5s CMD curl -fsS http://127.0.0.1:8080/health || exit 1

FROM eclipse-temurin:21-jre-noble@sha256:24993b031606539deb2743c4623a63285995177fcabbf8f99378a241dddab5f7 AS jvm
ARG VERSION
ARG GIT_COMMIT
LABEL org.opencontainers.image.title="OmniShelf server" \
      org.opencontainers.image.source="https://github.com/mjmmattoni98/steamshelf" \
      org.opencontainers.image.version="${VERSION}" \
      org.opencontainers.image.revision="${GIT_COMMIT}"
RUN groupadd --system --gid 10001 steamshelf \
    && useradd --system --uid 10001 --gid steamshelf --home-dir /data --no-create-home --shell /usr/sbin/nologin steamshelf \
    && mkdir -p /data \
    && chown steamshelf:steamshelf /data
COPY --from=build /src/server/build/install/steamshelf-server /opt/steamshelf
ENV STEAMSHELF_DATA_DIR=/data \
    STEAMSHELF_HOST=0.0.0.0 \
    STEAMSHELF_PORT=8080 \
    STEAMSHELF_GIT_COMMIT=${GIT_COMMIT}
USER steamshelf
VOLUME /data
EXPOSE 8080
HEALTHCHECK --interval=5m --timeout=5s --start-period=30s --start-interval=5s CMD curl -fsS http://127.0.0.1:8080/health || exit 1
ENTRYPOINT ["/opt/steamshelf/bin/steamshelf-server"]

FROM base AS native
COPY --from=native-build /build/steamshelf-server /opt/steamshelf/steamshelf-server
USER steamshelf
ENTRYPOINT ["/opt/steamshelf/steamshelf-server"]
