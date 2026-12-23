# OmniShelf

OmniShelf extends SteamShelf on Android and the self-hosted web app. Track **games, movies, series,
anime and books**, compare community reviews and critic scores, and make lists across categories.
Games and media share one library. On the web, **Home** (`/`) asks how much time you have tonight and
suggests what fits; **Library** (`/library`) lists everything together. Its **All filters** drawer keeps every
games filter (**ProtonDB**, Steam Deck, **HowLongToBeat**, players, store, Steam reviews) in a **Games** block that
only narrows games. Old `/` and `/media` links redirect to the matching page. Android opens on the multimedia home screen.

Saved covers are downloaded in the background and kept on disk on the server and on Android.
Search previews and imported game artwork share a separate 128 MiB allowance per installation.
Previously saved covers are filled in automatically. No configuration is needed.

Open **IA y opiniones** in Settings on the web or a paired Android device to connect TMDB, Trakt and
OpenRouter's free models. Credentials entered here are encrypted on the server. Steam and TMDB
load Spanish and English reviews together. See [Guía de OmniShelf](OMNISHELF.md) for catalog coverage, privacy,
recommendations and local models. Existing installs keep the Android package and server data volume.

## Games

- **Sign in through Steam** (OpenID, on Steam's own login page) or paste your SteamID / profile URL.
- **Other game libraries**: import Ubisoft Connect, GOG, Epic Games, EA, Battle.net, PlayStation and
  Nintendo Switch into the same library. Imported games are automatically matched against Steam for
  artwork, store metadata, Steam Deck status and ProtonDB ratings (falling back to HowLongToBeat
  artwork for titles not on Steam), alongside HowLongToBeat times and custom game statuses. If an
  imported title is abbreviated or misses a match, you can search Steam manually or set an alternative
  title on the game page to re-match artwork, ProtonDB and HowLongToBeat automatically.
- **Library**: list or grid of every game you own, with playtime, last played, ProtonDB tier,
  Steam Deck status and HowLongToBeat time on each card, plus a progress bar showing how much of a
  typical main-story run you've played.
- **Filters** (combine freely; options within a group are OR-ed, groups are AND-ed):
  - Play status: never played, played < 2 h, started but not beaten, playing, past main story, finished, played in the last 2 weeks,
    dropped; plus "show hidden games"
  - ProtonDB: native Linux, Platinum, Gold, Silver, Bronze, Borked, no reports
  - Steam Deck: Verified, Playable, Unsupported, Unknown
  - Time to beat (HLTB main story): < 5 h, 5–15 h, 15–40 h, 40 h+, no data; "match needs review" for
    automatic HLTB matches that are only a fuzzy fit
  - Players: single-player, co-op, multiplayer, local/split screen, full controller support
  - Steam review score (70 / 80 / 90 %+)
  - Steam tags (searchable, must match all selected)
- **Quick chips** for the common cases: Never played, In progress, Finished, Runs great on Linux, Deck Verified, Under 15 h,
  Played recently, and "Check HLTB matches" when some matches are uncertain.
- **Sorting** by name, playtime, last played, time to beat, time left to beat, ProtonDB rating,
  Steam reviews or release date.
- **Backlog maths**: the header shows hours played and roughly how many hours are left to beat the
  games currently shown.
- **Random pick** (dice icon) from whatever the filters leave.
- **Game page**: playtime (incl. Steam Deck / Linux), HLTB main / extras / completionist times with poll
  counts, ProtonDB tier with trend and confidence, Deck status, platforms, player modes, controller
  support, tags and description, plus links to the Steam store, SteamDB, ProtonDB and HLTB.
  For games imported from another library, you can set or clear the total playtime on this page.
- **Fix HLTB matches**: matching is by name, so an uncertain automatic match shows a warning on its HLTB
  badge. On the game page, tap "It's right" to accept it, or "Wrong game?" to search HLTB and pick the right
  entry (or mark it as not on HLTB). Matches you pick or confirm are never overwritten.
- **Your status**: on the game page, mark a game Playing (still on the backlog, even past a typical run),
  Finished (counts as beaten whatever the playtime), Dropped (off the backlog and out of "in progress") or
  Hidden (out of the list, stats and random pick, for soundtracks, tools and the like). Automatic, the
  default, derives "beaten" from playtime vs. HLTB. Statuses and hand-picked matches survive "Clear cache"
  and "Refresh everything", and are removed on sign-out.
- **Custom lists**: create prioritized lists (such as "Play next") to keep track of the games you want to
  play right away. Add or remove games from any game's page or the Lists screen, reorder them, rename or delete
  lists, and filter your library (or pick a random game) by any list. Lists sync between the Raspberry Pi server
  and the Android app.
- Everything is cached on the device; ratings and times refresh in the background. Steam store text and
  tag names follow the device language (English where Steam has no translation).

## Your history

- **One-tap logging**: Home's cards log the next episodes, the pages read or a finished title, with Undo.
- **Diary** (in Stats): what you finished and when, with rewatches, rereads and replays, and a review of each year.
  Dates are filled in when a status changes and can be corrected on each title's page. Titles finished before this
  existed get their date from the activity history when it has one.
- **Episodes**: the server looks up season lengths and air dates of the series and anime you save. Home shows what is
  coming up, and a show still on air stays in progress when you catch up with it.
- **Sagas**: after you finish a volume, Home suggests the next one.
- **Notes and dates for games**, and Library search also finds text in your notes.
- **Saved views**: keep any combination of Library filters under a name, on the web and Android.
- **Import** Goodreads (`.csv`), Letterboxd (`.zip`) and MyAnimeList (`.xml` or `.xml.gz`) exports from **Settings →
  Backup and import**. Titles are looked up first, and nothing is saved until you check the result.
- **Backup**: download or restore everything you have made, without keys or tokens, or export it as a spreadsheet.
  Signing out deletes the library, so download a backup first.

## Setup

1. Install the APK (see below) and open the app.
2. Tap **Sign in through Steam** (or enter your SteamID64 / profile URL).
3. Get a free Steam Web API key at <https://steamcommunity.com/dev/apikey>
   (any domain name works, e.g. `localhost`), paste it, and tap **Connect**.

The key is required because Steam only exposes a full library with playtime through its Web API.
It's stored only on the device (excluded from backups) and only sent to `api.steampowered.com`.
If you use another account's SteamID, that profile's *Game details* must be public.

The first sync fetches store data and ProtonDB ratings in seconds; HowLongToBeat lookups run at a
polite pace (~80 games/minute), so a 1,000-game library takes about 10–15 minutes the first time.
The sync runs in the background with a progress notification (with a Stop button), so you can leave the
app; if Android stops it, it resumes later. On Android 13+ the app asks once to show that notification;
saying no is fine, the sync runs anyway. Progress is saved every few seconds, and results are cached for a
month.

The library refreshes when you open the app (or return to it) and the last sync is more than six hours
old, or when the device language changed. Turning ProtonDB or HowLongToBeat on in Settings fetches it
straight away, and changing "Include free games" reloads the library; if a sync is running, it does an
extra pass at the end to pick the change up. Turning a source off stops it mid-sync.

## Import other libraries

After Steam setup, open **Settings → Other game libraries** on Android or web. Choose Ubisoft Connect,
GOG, Epic Games, EA, Battle.net, PlayStation or Nintendo Switch, then enter one title per line. You can add a tab and the
total minutes played after a title. Omit the minutes if you don't have playtime data.

To import a connected library in bulk from [Playnite](https://api.playnite.link/docs/) on Windows:

1. Set up the provider under **Add-ons → Extension settings → Libraries** and update your Playnite
   library. The Epic Games, GOG, Ubisoft Connect, EA and Battle.net integrations are available as Playnite library
   add-ons. For consoles, use the [PlayStation](https://github.com/XenorPLxx/playnite-library-psn)
   or [Nintendo](https://github.com/XenorPLxx/playnite-library-nintendo) library add-on.
2. Copy [tools/playnite-exporter](tools/playnite-exporter) into `%AppData%\Playnite\Extensions` (or
   the `Extensions` folder next to a portable Playnite install), then restart Playnite.
3. In Playnite's desktop view, filter by **Library** to one provider. Select the games to import,
   right-click the selection, and choose **Copy game list for SteamShelf**.
4. Paste the list into the corresponding platform in SteamShelf and save it. To import on Android,
   transfer the copied text to your phone first.

Each import replaces that platform's list. Titles that are still present keep their game statuses,
known playtime and hand-picked HowLongToBeat matches. Repeat the export when the provider's library
changes. SteamShelf
stores library snapshots and doesn't sign in to these providers. Imported titles are automatically
matched against the Steam store for artwork, store details, ProtonDB ratings and Steam Deck status,
falling back to HowLongToBeat artwork when a title isn't on Steam.

### Sync Epic and GOG from Heroic

Sign into Epic Games and GOG in Heroic and refresh its library. In SteamShelf's **web** app, open
**Settings → Other game libraries → Sync from Heroic**. A server running on the same Linux machine
automatically detects Heroic's native or Flatpak cache. Click again after refreshing Heroic to update
SteamShelf. Existing statuses, HowLongToBeat matches and known playtime are kept for titles still in
the cache. Missing, empty or unreadable caches are skipped.

The SteamShelf server needs access to Heroic's `store_cache` directory. If Heroic runs on a different
machine, copy or mirror only `legendary_library.json` and `gog_library.json` to a directory on the server.
Set `STEAMSHELF_HEROIC_CACHE_DIR` to that directory. For Docker, add a `compose.override.yml` and change
`/path/to/store_cache` to the absolute path on the Docker host:

```yaml
services:
  steamshelf:
    environment:
      STEAMSHELF_HEROIC_CACHE_DIR: /heroic-cache
    volumes:
      - /path/to/store_cache:/heroic-cache:ro
```

Restart the server after configuring the path. The web app works from your phone's browser as well.

## Web app (Raspberry Pi + Tailscale)

The same library, filters and game pages in a browser, served from your own machine. The server runs the
app's sync code (same sources, see `core/`), so it keeps the library, ratings and times fresh every six
hours whether or not a browser is open, and the slow first HowLongToBeat pass doesn't need your phone.

Differences from the app: you sign in through Steam on Steam's own page, and that sign-in also guards the web
app. The first Steam account that signs in owns the server; any other account is turned away. The store
language and country are set in Settings, where the phone follows the device language.

### Sharing the Raspberry Pi library with the Android app

You can connect the Android app to your Raspberry Pi server (over Tailscale HTTPS) so the web app and phone
share media progress, ratings, lists, imported platforms, game statuses and HowLongToBeat matches.

1. In the web app, open **Settings → Mobile app & API** and click **Create access token**. Copy the token
   and note your server address (e.g. `https://raspberrypi.your-tailnet.ts.net`).
2. In the Android app, either choose **OmniShelf server** on the sign-in screen, or open **Settings →
   OmniShelf server → Connect to server** if you're already signed in.
3. Paste your server address and access token and tap **Connect**.

When connecting an existing Android setup for the same Steam account, local game statuses and manual
HowLongToBeat matches are merged into the server without overwriting changes already saved on the server.
The app downloads the full library only when something in it changed since the last time.
While offline, it shows the last downloaded library and keeps your edits to titles, lists, game statuses and
ratings, which it sends when the server is back. If a title changed on both sides, Home asks which version to keep.
Changing a HowLongToBeat or Steam match still needs the server.
Revoking the token or signing out on the server immediately invalidates mobile access.

**On the Raspberry Pi** (any 64-bit Raspberry Pi OS, or any Linux machine with Docker and Tailscale):

```sh
git clone <this repository> steamshelf && cd steamshelf
docker compose pull && docker compose up -d   # downloads the server image and starts it
./deploy/tailscale-serve.sh                   # once: publishes it on your tailnet with HTTPS
```

The script prints the address, e.g. `https://raspberrypi.your-tailnet.ts.net`. It uses port 443 when
`tailscale serve` isn't already using it for something else on the Pi, and the first free port from 8443 up
otherwise. Open it on any device in your tailnet, **Sign in through Steam**, then paste your Steam Web API key
(as for the app).
HTTPS through `tailscale serve` needs **MagicDNS** and **HTTPS certificates** turned on in the Tailscale
admin console (DNS page); `tailscale serve` prints a link to do that if they're off.

- **Updating:** `git pull && docker compose pull && docker compose up -d`. CI publishes the image a few minutes
  after each commit on `main`. Your data is in the `steamshelf-data` volume and survives updates
  (`docker compose down -v` deletes it). To go back to an earlier commit, put its full hash in `.env` as
  `STEAMSHELF_IMAGE_TAG=<hash>` and run the last two commands again.
- **Logs:** `docker compose logs -f`.
- **Native image:** the server runs as a GraalVM native executable, which starts instantly and uses a fraction
  of the JVM's memory. To run your own changes, build it with `docker compose up -d --build`; that takes 10-20
  minutes and about 3 GB of memory on a Raspberry Pi 5. If
  something works in `./gradlew :server:runDev` but fails in the container, put `STEAMSHELF_BUILD_TARGET=jvm`
  in `.env` and run `docker compose up -d --build` to switch to the JVM image, then run
  `./tools/native-image-metadata.sh`, which regenerates the reflection metadata the native image needs
  (`server/src/main/resources/META-INF/native-image`). Rerun it after changing what the server serializes.
- **Port 8080 taken on the Pi?** Put `STEAMSHELF_HOST_PORT=8090` in a `.env` file next to
  `docker-compose.yml` and run `docker compose up -d`. If you had already published SteamShelf, remove the old
  entry first (`sudo tailscale serve --https=<port> off`) and run `./deploy/tailscale-serve.sh` again.
- **Exposure:** the container only listens on `127.0.0.1`, so only `tailscale serve` (and so only your
  tailnet) can reach it. The API key stays in the volume and is only sent to `api.steampowered.com`.
  Session cookies are signed, HTTPS-only and last 90 days; signing out in Settings ends every session.
- **Phone home screen:** in the browser menu, "Add to Home screen" / "Install app" gives it an icon and its
  own window.

Server settings (environment variables, all optional; see `docker-compose.yml`):

| Variable | Default | Meaning |
| --- | --- | --- |
| `STEAMSHELF_PORT` | `8080` | Port inside the container. |
| `STEAMSHELF_DATA_DIR` | `/data` | Where the API key, settings and cache are kept. |
| `STEAMSHELF_PUBLIC_URL` | worked out per request | The address browsers use. Only needed behind a proxy that doesn't pass the host and `X-Forwarded-Proto`, which `tailscale serve` does. |
| `STEAMSHELF_ALLOW_HTTP` | `false` | Allow signing in over plain HTTP (local development only). |

**Working on the web app:** `./gradlew :server:runDev` starts it on <http://localhost:8080> against a fake
Steam, ProtonDB and HowLongToBeat with a sample library. Open <http://localhost:8080/dev/sign-in> to sign in
without a Steam account (that route exists only in this dev launcher), then enter
`0123456789ABCDEF0123456789ABCDEF` as the API key. `./gradlew :server:installDist` builds a runnable copy
in `server/build/install/steamshelf-server` if you'd rather run it without Docker (Java 17 or newer).

## Building

Requirements: a JDK 17 installed (it doesn't need to be the default) and the Android SDK with
platform `android-37.0`. Gradle 9.8 can't run builds on JDK 27 yet, so
`gradle/gradle-daemon-jvm.properties` tells it to find and use an installed JDK 17 for the build,
whatever `java` on your PATH is.

```sh
./gradlew assembleDebug                         # app/build/outputs/apk/debug/app-debug.apk
./gradlew :core:test :server:test               # unit tests (offline, against local fake servers)
./gradlew lintDebug                             # Android lint
LIVE_API_TESTS=1 ./gradlew :core:test --tests '*LiveApiTest*'   # checks Steam/ProtonDB/HLTB still work
```

For a phone, build the release APK: `./gradlew assembleRelease` gives
`app/build/outputs/apk/release/app-release.apk` (~2 MB, minified, noticeably smoother than the debug
build). Install it with `adb install -r app/build/outputs/apk/release/app-release.apk`, or copy the file to
the phone and open it (Android asks once to allow installs from that app).

**Signing.** Without any configuration the release APK is signed with this machine's debug key
(`~/.android/debug.keystore`), so new builds install over old ones and keep your data. To sign with your
own key, create `keystore.properties` next to `settings.gradle.kts` (it's git-ignored, as are `*.jks`,
`*.keystore` and `*.p12`):

```properties
# relative to the project root, or an absolute path
storeFile=release.jks
storePassword=…
keyAlias=…
keyPassword=…
```

or set `STEAMSHELF_KEYSTORE`, `STEAMSHELF_KEYSTORE_PASSWORD`, `STEAMSHELF_KEY_ALIAS` and
`STEAMSHELF_KEY_PASSWORD` (handy in CI). Switching keys means uninstalling the old build first.

**Version.** `versionCode` and `versionName` are in `gradle.properties`. Raise both for every APK you hand out:
Android won't install one with a lower `versionCode` than the app on the phone, and only says "App not
installed". `-PversionCode=…` or `ORG_GRADLE_PROJECT_versionCode` override them for one build.

**CI.** `.github/workflows/ci.yml` runs the unit tests and lint, builds the debug APK, and builds and
smoke-tests the web server's Docker image for x86-64 and 64-bit ARM on every push and pull request. On `main`, the
tested images are published to `ghcr.io/mjmmattoni98/steamshelf-server`. That includes opening the signed-in
pages in Spanish and English on sample data; run it yourself with `./tools/smoke-test-image.sh` after
`docker build -t steamshelf-server .`. `.github/workflows/live-api.yml` runs the live API tests every Monday (and on demand from the
Actions tab), as an early warning when HowLongToBeat, ProtonDB or Steam change something.

## How it works

| Source | Endpoint | Notes |
| --- | --- | --- |
| Steam library | `IPlayerService/GetOwnedGames` | Needs your API key. |
| Steam store data | `IStoreBrowseService/GetItems` | Public, batched 50 games per call: Deck status, platforms, tags, reviews, player modes, artwork. Requested in the device language. |
| Steam tag names | `IStoreService/GetTagList` | Public, in the device language. |
| ProtonDB | `protondb.com/api/v1/reports/summaries/{appid}.json` | Unofficial but stable; what ProtonDB's site and browser extensions use. |
| HowLongToBeat | `howlongtobeat.com/api/search/site` | No public API. The app uses the website's own search (token from `…/init`). HLTB renames this endpoint every few months; when that happens the app re-discovers the new path from the site's JavaScript automatically. |

Code layout, by Gradle module:

`core/` is the code the app and the web server share: plain Kotlin/JVM with no Android dependencies
(`core/src/main/java/dev/steamshelf`).

- `data/steam`, `data/protondb`, `data/hltb`: API clients. `HltbMatcher` maps Steam names to HLTB entries
  (edition suffixes stripped, edit distance + word overlap, release year as a tie-breaker).
- `data/LibraryRepository`: the single source of truth, including the sync status. Syncs, caches to JSON
  files (written at most every few seconds and when the app goes to the background), refreshes stale entries.
- `model`: games, filters and sorting (`LibraryFilter`, `LibraryQuery`), all plain Kotlin and unit tested.

`app/` is the Android app (`app/src/main/java/dev/steamshelf`):

- `sync`: `SyncWorker` hosts the sync as long-running WorkManager work with a foreground notification.
- `ui`: Jetpack Compose screens (login, library, filters, game page, settings). All text is in
  `res/values/strings.xml`; `ui/common/Labels.kt` maps the model's enums to it.

`server/` is the web app (`server/src/main/kotlin/dev/steamshelf/server`), a Ktor server that renders HTML
with kotlinx.html and uses [htmx](https://htmx.org) (vendored in `resources/static`) for in-page updates:

- `ServerContainer`: the counterpart of the app's `AppContainer`, plus the six-hourly auto-sync.
- `Auth`: Steam OpenID sign-in, the owner lock, signed session cookies and the same-origin check for POSTs.
- `library/LibraryParams`: the library view (filters, sort, search, layout) as URL parameters, so views can
  be bookmarked and Back works. The library page is one GET form: htmx swaps the results and the server
  answers with the canonical URL.
- `routes`, `views`: pages and the htmx fragments they swap in. `Text.kt` has the English text, matching the
  app's `strings.xml`.
- `resources/static`: `app.css` (the app's colours, light and dark), `app.js` (image fallbacks, the filter
  sheet, the match dialog, and live sync progress from `/events`, a server-sent event stream).

Tests: the model and matcher are tested directly. The API clients and the repository run against a local
MockWebServer standing in for Steam, ProtonDB and HowLongToBeat (recorded Steam responses are in
`core/src/test/resources`), with virtual time from kotlinx-coroutines-test. The server tests
(`server/src/test`) run the whole web app in Ktor's test engine against a fake backend
(`fake/FakeBackend.kt`, which `runDev` uses too).

Not affiliated with Valve, ProtonDB or HowLongToBeat.
