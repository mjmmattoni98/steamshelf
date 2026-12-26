#!/usr/bin/env bash
# Regenerates the GraalVM reachability metadata (reflection, resources, proxies…) that the native image needs,
# in server/src/main/resources/META-INF/native-image/dev.steamshelf/steamshelf-server.
#
# Run it from anywhere after changing what the server serializes, loads by name or reads as a resource; only
# Docker, curl and python3 are needed on the host. It runs on GraalVM's JVM with the native-image tracing agent:
#   1. the :core and :server tests, which cover the Steam/ProtonDB/HLTB parsing and every route;
#   2. the dev server (fake backends, the real CIO engine and startup path), driven through its main pages.
# The agent only records what actually runs, so code paths neither of these reach can fail in the native image.
set -euo pipefail

cd "$(dirname "$0")/.."
REPO=$PWD
OUT=server/src/main/resources/META-INF/native-image/dev.steamshelf/steamshelf-server
GRAAL_IMAGE=ghcr.io/graalvm/native-image-community:25@sha256:0d936f32bb8acb5bc60c41b33e05f064d7a6aaf36b726538296c54949bd4a3c0
JDK_IMAGE=eclipse-temurin:17-jdk-noble@sha256:e1023fefc4dc08fe5d48911edd23a43534c131cd06565857761a6485c59066c4
GRADLE_HOME_VOLUME=steamshelf-gradle-home
PORT=${STEAMSHELF_METADATA_PORT:-18080}  # override when 18080 is taken
AGENT_CONTAINER=steamshelf-metadata-agent

work=$(mktemp -d)
cleanup() {
    docker rm -f "$AGENT_CONTAINER" >/dev/null 2>&1 || true
    # The Gradle containers run as root and write into the checkout's build folders: hand them back.
    docker run --rm -v "$REPO":/src alpine:3@sha256:deacde40308b959536d03736c06b3d40e090189155a25fe244ec5c606cf9dc2e chown -R "$(id -u):$(id -g)" /src >/dev/null 2>&1 || true
    docker run --rm -v "$work":/work alpine rm -rf /work/graal /work/agent /work/dev-data >/dev/null 2>&1 || true
    rm -rf "$work"
}
trap cleanup EXIT

if curl -s -o /dev/null "http://127.0.0.1:$PORT/" 2>/dev/null; then
    echo "Port $PORT is already in use; set STEAMSHELF_METADATA_PORT to a free port." >&2; exit 1
fi

echo "==> Copying GraalVM's JDK out of $GRAAL_IMAGE"
docker run --rm -v "$work":/work --entrypoint sh "$GRAAL_IMAGE" -c 'cp -a "$JAVA_HOME" /work/graal'

# Test JVMs run on GraalVM with the agent; Gradle itself stays on JDK 17 (see gradle/gradle-daemon-jvm.properties).
# The caller filter drops what the test frameworks reflect on, which the server never does.
cat >"$work/caller-filter.json" <<'EOF'
{
  "rules": [
    {"includeClasses": "**"},
    {"excludeClasses": "org.junit.**"},
    {"excludeClasses": "junit.**"},
    {"excludeClasses": "org.gradle.**"},
    {"excludeClasses": "worker.org.gradle.**"},
    {"excludeClasses": "mockwebserver3.**"},
    {"excludeClasses": "kotlinx.coroutines.test.**"},
    {"excludeClasses": "io.ktor.server.testing.**"},
    {"excludeClasses": "dev.steamshelf.server.fake.**"}
  ]
}
EOF
AGENT="-agentlib:native-image-agent=config-merge-dir=/work/agent,caller-filter-file=/work/caller-filter.json"

cat >"$work/agent.init.gradle.kts" <<EOF
allprojects {
    tasks.withType<Test>().configureEach {
        executable = "/work/graal/bin/java"
        jvmArgs("$AGENT")
        outputs.upToDateWhen { false }
    }
    if (name == "server") {
        tasks.register("printDevClasspath") {
            val cp = project.extensions.getByType<SourceSetContainer>()["test"].runtimeClasspath
            doLast { file("/work/dev-classpath.txt").writeText(cp.asPath) }
        }
    }
}
EOF

# --no-parallel: test JVMs that merge into the same agent directory at the same time corrupt it.
echo "==> Running the tests with the tracing agent"
docker run --rm -v "$REPO":/src -v "$GRADLE_HOME_VOLUME":/root/.gradle -v "$work":/work -w /src "$JDK_IMAGE" \
    ./gradlew --no-daemon --no-parallel --console=plain -Psteamshelf.serverOnly=true \
    -Dorg.gradle.jvmargs="-Xmx1g -Dfile.encoding=UTF-8" -Pkotlin.compiler.execution.strategy=in-process \
    --init-script /work/agent.init.gradle.kts :core:test :server:test :server:printDevClasspath

echo "==> Starting the dev server with the tracing agent"
docker run -d --name "$AGENT_CONTAINER" --network host -e STEAMSHELF_PORT=$PORT \
    -v "$REPO":/src -v "$GRADLE_HOME_VOLUME":/root/.gradle -v "$work":/work -w /src "$JDK_IMAGE" \
    /work/graal/bin/java "$AGENT" -cp "$(cat "$work/dev-classpath.txt")" dev.steamshelf.server.DevServerKt /work/dev-data >/dev/null

base=http://127.0.0.1:$PORT
for _ in $(seq 1 120); do curl -fsS "$base/health" >/dev/null 2>&1 && break; sleep 1; done
curl -fsS "$base/health" >/dev/null

jar=$work/cookies.txt
# A failed request only means less coverage, so report it and carry on.
get() { curl -fsS -o /dev/null -b "$jar" -c "$jar" "$@" || echo "    (request failed: $*)"; }
post() { curl -fsS -o /dev/null -b "$jar" -c "$jar" -X POST "$@" || echo "    (request failed: POST $*)"; }

echo "==> Driving the dev server"
get "$base/login"
get "$base/manifest.webmanifest"
get "$base/favicon.ico"
for asset in $(cd "$REPO/server/src/main/resources/static" && find . -type f ! -name "*.txt" | sed "s|^\./||"); do get "$base/static/$asset"; done
get -L "$base/dev/sign-in"
post "$base/setup" --data-urlencode api_key=0123456789ABCDEF0123456789ABCDEF -d language=english -d country=US
post "$base/sync"
curl -sS -m 5 -b "$jar" "$base/events" >/dev/null || true
sleep 10
for page in / "/?t=hour&what=play&where=steam_deck" /library "/library?category=game&status=never&protondb=platinum&sort=playtime" \
    "/library/more?offset=24" "/library?view=list&category=book" /library/random /random /explore /stats /settings /lists \
    /recommendations; do
    get "$base$page"
done
app_id=$(curl -fsS -b "$jar" "$base/library?category=game" | grep -oE '/games/[0-9]+' | head -1 | cut -d/ -f3 || true)
title_key=$(curl -fsS -b "$jar" "$base/library" | grep -oE '/titles/[^"?]+' | head -1 | cut -d/ -f3 || true)
[ -n "$title_key" ] && get "$base/titles/$title_key"
if [ -n "$app_id" ]; then
    get "$base/games/$app_id"
    post "$base/games/$app_id/status" -d status=playing
fi
token=$(curl -fsS -b "$jar" -c "$jar" -X POST "$base/settings/api-token" \
    | grep -oE 'id="api-token-value"[^>]*><code>[^<]+' | sed 's/.*<code>//' || true)
if [ -n "$token" ]; then
    get -H "Authorization: Bearer $token" "$base/api/v1/library"
    get -H "Authorization: Bearer $token" "$base/api/v1/media"
fi

echo "==> Stopping the dev server so the agent writes its output"
docker stop -t 30 "$AGENT_CONTAINER" >/dev/null
docker logs "$AGENT_CONTAINER" 2>&1 | grep -E 'ERROR|Exception' | head -20 || true

echo "==> Writing $OUT"
rm -rf "$OUT"
mkdir -p "$OUT"
docker run --rm -v "$work":/work alpine sh -c 'cat /work/agent/*.json >/dev/null && chmod -R a+rX /work/agent'
cp "$work"/agent/*.json "$OUT"/
# Keep the metadata about the server, not about the test-only fakes the agent saw at startup.
python3 - "$OUT" <<'EOF'
import json, pathlib, sys
skip = ("mockwebserver3.", "org.junit.", "dev.steamshelf.server.fake.", "dev.steamshelf.server.DevServer",
        "kotlinx.coroutines.test.", "io.ktor.server.testing.", "org.gradle.", "worker.org.gradle.")
def keep(entry):
    if not isinstance(entry, dict):
        return True
    name = entry.get("type") or entry.get("name") or entry.get("glob") or ""
    if isinstance(name, dict):
        if "lambda" in name:
            name = name["lambda"].get("declaringClass", "")
        elif "proxy" in name:
            name = name["proxy"][0]
        else:
            name = ""
    if name.startswith("steam/") or name == "logback-test.xml":  # test fixtures
        return False
    if not isinstance(name, str):
        return True
    test_class = name.startswith("dev.steamshelf.") and (name.endswith("Test") or "Test$" in name)
    return not (name.startswith(skip) or test_class)
for path in pathlib.Path(sys.argv[1]).glob("*.json"):
    data = json.loads(path.read_text())
    if isinstance(data, dict):
        for key, value in data.items():
            if isinstance(value, list):
                data[key] = [e for e in value if keep(e)]
    elif isinstance(data, list):
        data = [e for e in data if keep(e)]
    # Serve every static file, not only those the run happened to fetch (fonts load from CSS, in browsers only).
    if isinstance(data, dict) and isinstance(data.get("resources"), list):
        res = [e for e in data["resources"] if not str(e.get("glob", "")).startswith("static/")]
        # The native library jansi loads depends on the CPU: keep it for both the Pi (arm64) and x86_64 builds.
        res = [e for e in res if "/jansi/internal/native/" not in str(e.get("glob", ""))]
        data["resources"] = res + [{"glob": "static/**"},
                                   {"glob": "org/fusesource/jansi/internal/native/Linux/arm64/libjansi.so"},
                                   {"glob": "org/fusesource/jansi/internal/native/Linux/x86_64/libjansi.so"}]
    path.write_text(json.dumps(data, indent=2) + "\n")
EOF
echo "==> Done: $(command ls "$OUT" | tr '\n' ' ')"
