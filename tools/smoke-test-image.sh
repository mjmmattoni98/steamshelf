#!/usr/bin/env bash
# Opens the signed-in pages of a built server image in Spanish and English, and fails if any of them breaks:
#
#   docker build -t steamshelf-server . && ./tools/smoke-test-image.sh [image]
#
# The tests run on the JVM, which has every language and class at hand. The native image only has what it was
# built with, so a page can pass every test and still answer 500 there. The image runs on sample data (see
# SmokeFixture.kt) without a network: nothing real is read or contacted. Needs Docker and a JDK 17.
set -euo pipefail

cd "$(dirname "$0")/.."
IMAGE=${1:-steamshelf-server}
NAME=steamshelf-smoke-$$
mkdir -p server/build/smoke
work=$(mktemp -d "$PWD/server/build/smoke/run.XXXXXX")
trap 'docker stop -t 2 "$NAME" >/dev/null 2>&1 || true' EXIT

echo "==> Preparing sample data"
./gradlew --console=plain -q -Psteamshelf.serverOnly=true :server:smokeFixture --args="$work" >"$work/fixture.log" 2>&1 ||
    { cat "$work/fixture.log"; exit 1; }
# Copied in rather than mounted; the server runs as its own user and has to write there.
chmod -R a+rwX "$work/data"
cookie=$(cat "$work/cookie")

echo "==> Starting $IMAGE"
docker create --rm --name "$NAME" --network none -e STEAMSHELF_ALLOW_HTTP=true "$IMAGE" >/dev/null
docker cp -q "$work/data/." "$NAME":/data
docker start "$NAME" >/dev/null
up=
for _ in $(seq 1 60); do
    docker exec "$NAME" curl -fs -o /dev/null http://127.0.0.1:8080/health 2>/dev/null && { up=1; break; }
    sleep 0.5
done
[ -n "$up" ] || { echo "The server didn't start:"; docker logs --tail 40 "$NAME" 2>&1 || true; exit 1; }

failures=0
fail() { echo "FAIL  $*"; failures=$((failures + 1)); }

# request <language> <path> [header]: the body goes to $work/body, the status to stdout.
request() {
    docker exec "$NAME" curl -s -m 20 -w '\n%{http_code}' -H "Accept-Language: $1" -H "Cookie: $cookie" \
        ${3:+-H "$3"} "http://127.0.0.1:8080$2" >"$work/response" || true
    tail -n 1 "$work/response"
    sed '$d' "$work/response" >"$work/body"
}

# expect <language> <path> <text>: the page has the text, as a fixed string.
expect() {
    request "$1" "$2" >/dev/null
    grep -qF -- "$3" "$work/body" || fail "$1 $2 doesn't contain: $3"
}

pages=(/ "/?t=hour&what=read" /library "/library?sort=name&view=list" "/library?category=game&deck=verified" /explore
    /lists /stats /recommendations /games/367520 /games/620 /titles/ol-OL893414W /titles/maze-44933 /settings
    /settings/integrations /settings/import /settings/backup /settings/library.csv "/stats?year=2026")
fragments=("/?t=half_hour&what=watch" "/library?status=active" "/library/more?sort=name&offset=1" "/media?key=owned-620&opinions=1"
    /titles/ol-OL893414W/related /titles/owned-620/related "/explore/sagas?q=dune")

for language in es en; do
    echo "==> Pages in $language"
    for page in "${pages[@]}"; do
        # A redirect fails too: it would mean the session wasn't accepted, and the login page proves nothing.
        status=$(request "$language" "$page")
        [ "$status" = 200 ] || { fail "$language $page answered $status"; continue; }
        # These two are only written in English so far.
        case $page in /settings | /recommendations | /settings/backup | /settings/library.csv) continue ;; esac
        grep -q "<html lang=\"$language\"" "$work/body" || fail "$language $page isn't in that language"
    done
    for fragment in "${fragments[@]}"; do
        status=$(request "$language" "$fragment" "HX-Request: true")
        [ "$status" = 200 ] || fail "$language $fragment (htmx) answered $status"
    done
done

# The average rating is 8.5: a decimal comma means Spanish formatting is really there, not a fallback.
expect es /stats '>8,5<'
expect en /stats '>8.5<'
expect es "/stats?year=2026" 'Marzo 2026'
expect en "/stats?year=2026" 'March 2026'

docker logs "$NAME" >"$work/server.log" 2>&1
if grep -oE "(UnsupportedFeature|MissingReflectionRegistration|MissingResourceRegistration)Error.*|MissingResourceException.*" \
    "$work/server.log" | sort | uniq -c >"$work/missing"; then
    fail "the image lacks something it needs:"
    cat "$work/missing"
fi

if [ "$failures" -gt 0 ]; then
    echo "==> $failures check(s) failed. The server's log is in $work/server.log"
    exit 1
fi
echo "==> All pages work in both languages"
