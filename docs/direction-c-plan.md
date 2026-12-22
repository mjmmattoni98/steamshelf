# Direction C: implementation plan

Direction C merges the games library (`/`) and the media library (`/media`) into one OmniShelf with
five screens: **Home** (lanes plus the “Tonight I have…” picker), **Library**, **Explore**, **Lists** and
**Stats**, plus a shared **title page** and **Settings**. Designs:
<https://claude.ai/artifact/JXVaTY96meqGsfjVahSc2b> (page “Direction C”).

The hard requirement is that nothing the two libraries do today is lost. The parity checklist at the
end is the definition of done.

## Where things are today

| Concern | Games | Media |
| --- | --- | --- |
| Row model | `GameItem` (`core/model/GameItem.kt`) | `Entry` + `Work` (`core/media/Media.kt`) |
| Filters | `LibraryFilter`, `LibraryQuery` (`core/model/LibraryFilter.kt`) | `Browse.kind` / `Browse.stage` only (`MediaHub.page`, `Section.SHELF`) |
| Status | `PlayStatus` + derived beaten/in progress | `Stage` (PENDING, ACTIVE, DONE, DROPPED) |
| Lists | `GameList(appIds)`, max 50, `LibraryRepository.lists` | `CollectionList(keys)`, max 100, inside `Shelf` |
| Recommendations | `GameRecommender` (`/recommendations`) | `Discovery.recommend` / `Discovery.home` (`/media?tab=HOME`) |
| Detail page | `/games/{appId}` (`GameViews.kt`) | `/media?key=` (`MediaViews.workPage`) |
| Web routes | `LibraryRoutes`, `GameRoutes`, `ListRoutes`, `RecommendationRoutes` | `MediaRoutes` |
| Android | `LibraryScreen`, `GameDetailScreen`, `ListsScreen`, `RecommendationsScreen` | `MediaScreen` (all sections) |

`Discovery` already projects owned games into media entries (`GameItem.asEntry`, keys `owned-<appId>`),
and `Shelf.apply(ADD)` already accepts `owned-<appId>` keys in collections. Direction C builds on that
projection instead of replacing either store: games stay in `LibraryRepository`, media stays in
`Shelf`, and a new read model joins them.

## Decisions

1. **One read model, two stores.** A new `ShelfItem` row wraps either a `GameItem` or an `Entry`. Writes
   still go to the store that owns the data (game status, HLTB and playtime to `LibraryRepository`;
   tracking to `Shelf`). No data migration is needed for titles.
2. **Universal filters plus a Games pack.** `ShelfFilter` holds the filters that work for every
   category. Its `games: GamePack` holds the game-only ones. A game must pass both; any other kind
   ignores the pack. A pack filter that is on while games are out of scope is shown as paused.
3. **Status.** Games map to `Stage` exactly as `asEntry` does today: dropped → DROPPED, beaten → DONE,
   playing or any playtime → ACTIVE, otherwise PENDING. The finer game states (played under 2 h, past
   main story, played in the last two weeks) stay in the Games pack. Hidden becomes universal: media
   entries gain `hidden: Boolean = false` (older clients ignore the unknown key; both JSON configs use
   `ignoreUnknownKeys`).
4. **Time to finish** is total minutes: HLTB main story for games, runtime for movies, episodes ×
   episode runtime for series and anime, pages ÷ reading pace for books (default 40 pages an hour).
   Buckets keep today's game boundaries and add **Under 2 h**. **Time left** subtracts progress.
5. **Tonight picker** produces a plan per title: finish a movie, the next N episodes, N pages, or a game
   session (“play for 2 h, ≈ 9 h left”). We don't have per-game session lengths, so the design's “one
   loop 22 min” copy becomes “session” copy. Each picker answer is an ordinary `ShelfFilter`, so
   “Open in Library” is a plain link.
6. **Lists unify into `Shelf.lists`.** Each `GameList` becomes a `CollectionList` with keys
   `owned-<appId>`, keeping its ID, name and order. Same-name lists merge with the existing order
   first. The limit becomes 100 lists. Until the migration ships, the Lists filter accepts IDs from
   both stores (both are UUIDs).
7. **URLs.** `/` becomes Home. `/library`, `/titles/{key}`, `/explore`, `/lists`, `/stats` and
   `/settings` are the new pages. Old URLs redirect: `/?play=…` (any legacy library parameter) →
   `/library?category=game&…`, `/games/{id}` (GET) → `/titles/owned-{id}`, `/media?tab=…` → the
   matching page, `/media?key=…` → `/titles/…`, `/recommendations` → `/`. Existing POST endpoints
   under `/games/{id}/…` and `/media/change` stay; the new views call them.
8. **Build behind new paths, then cut over.** New pages are built at their final paths where those are
   free (`/library`, `/titles`, `/explore`, `/stats`) and at `/home` for Home. The old pages keep
   working until the cutover phase switches `/`, `/lists` and the redirects in one change.
9. **Look.** Dark by default (`#0c0d10`), light theme through the existing colour-scheme setting, coral
   accent `#ff7a45`, Space Grotesk headings over Inter body, both self-hosted under
   `static/fonts/` with their OFL licences. One colour per category for covers and progress bars,
   always paired with a text label.
10. **Language.** The new web views are bilingual (ES/EN) through `PageChrome.locale`, like the media
   pages today. Game copy that is English-only today (`Text.kt`) gains Spanish as it moves.

## Changes made while building

- **Title pages.** Owned games keep `/games/{appId}` as their page (its htmx forms, polling and dialogs live
  there); `/titles/owned-{appId}` redirects to it. Media uses `/titles/{key}`. Both reuse the existing tested
  sections (game cards, tracking form, reviews panel) under the new header instead of rewriting them.
- **Lists (done).** Every list lives in `Shelf.lists` (`core/.../data/UnifiedLists.kt`). `GameList` is now a
  read-only view of the games in each list, so the game page, `GameRecommender`, `/api/v1/lists` and the old
  game-list screens keep working unchanged; their writes edit the shelf and leave media where they are. On the
  first start, `lists.json` is folded into the shelf by ID or name and kept as `lists-before-merge.json`, which
  also marks the merge as done. A phone paired with a server still shows the server's lists from its snapshot
  (an older server keeps them outside the shelf); leaving the server adopts them into the phone's shelf.
  Pairing sends the shelf only when it holds media, so a phone with game-only lists can still pair with a
  server too old for media.
- **Settings and the remaining older pages** (setup, integrations, errors) get the new header, fonts and
  colours through the shared layout; their sections were not regrouped.
- **Tonight** only offers a game “session” for games being played (status Playing, played in the last two
  weeks or last 30 days); otherwise every started game would fill the list. Results alternate categories.

- **Cleanup.** The old games library page, the old lists page and the old media page are gone, with their
  endpoints, client code and CSS; old URLs redirect. Android's duplicate game-lists screen is gone and the app
  starts dark (Light and System remain in Settings).
- **Modern Web Guidance review.** Native `<progress>` bars; the filter drawer contains scrolling and focuses its
  first filter (light dismiss keeps its fallback for browsers without `closedby`); fallback fonts use
  `font-size-adjust: from-font`; forced-colours and `prefers-contrast: more` rules keep states visible.

- **Design review.** Tonight's cards show the artwork. Its Library link opens everything the plans were picked
  from, without the time filter: that one is a title's whole length, and a plan can be a single sitting. Links
  into the Library from Home, Lists and Stats carry `visit=1` and don't replace the saved view. Games and media
  share one title header, with progress and status before the description. On phones the sections move to a bar at
  the bottom and chip rows scroll sideways. Read-only labels no longer look like chips.

## Phases

Each phase leaves the app working and tested. Old screens stay until phase 7.

### Phase 1 · Core read model and query (`core`)

New package `dev.steamshelf.shelf`:

- `ShelfItem`: key, kind, title, year, creator, image, stage, hidden, rating, minutesToFinish,
  minutesLeft, community and critic scores (normalised to 0–100 for filtering), genres (normalised
  names; Steam tag names for games), lastActivity, release, plus `game: GameItem?` / `entry: Entry?`.
- `ShelfIndex.build(games, tagNames, shelf, pagesPerHour)`: one row per owned game and per saved
  entry, cached by identity like `MediaHub.discoveryFor`.
- `ShelfFilter`, `GamePack`, `TimeBucket`, `ShelfSort` (`NAME`, `LAST_ACTIVITY`, `TIME_TO_FINISH`,
  `TIME_LEFT`, `USER_RATING`, `COMMUNITY`, `RELEASE`, `PLAYTIME`, `PROTONDB`, `STEAM_REVIEWS`;
  missing values sort last, as `LibraryQuery.keyed` does).
- `ShelfQuery.apply`, `ShelfQuery.genreOptions`, `ShelfStats` (count, hours spent, hours left, split
  by kind).
- `TonightPlanner.plan(index, budgetMinutes, what, where)` and `TonightPlanner.filterFor(…)`.
- `GamePack.from(LibraryFilter)` / `toLibraryFilter()` so saved game prefs and Android keep working.
- `Entry.hidden`.

Tests: stage mapping, pack pass-through for non-games, every existing `LibraryFilter` case expressed
through `GamePack` (port `LibraryQueryTest`), time buckets per kind, sorts with missing values,
Tonight plans per kind.

### Phase 2 · Web foundation (`server`)

- `static/c.css`: tokens (dark and light), type, layout, chips, drawer, covers, lanes. Loaded only by
  new pages so the old ones keep their look until cutover.
- Fonts under `static/fonts/` with licences.
- `views/c/Chrome.kt`: header nav (Home, Library, Explore, Lists, Stats, avatar → Settings), sync
  status, toasts region, skip link. Reuses the icon sprite and `respondHtmlPage`.
- `views/c/Strings.kt`: `t(es, en)` helper and shared labels (kinds, stages, buckets).
- `views/c/Covers.kt`: typeset cover (category colour plus title) with the stored artwork on top
  when available (`artworkUrl`).

### Phase 3 · Library (`/library`)

- `ShelfParams`: URL ⇄ `ShelfFilter`/sort/view (`category`, `status`, `time`, `rating`, `community`,
  `critics`, `list`, `genre`, `hidden`, and the pack's existing names: `play`, `proton`, `deck`,
  `players`, `controller`, `review`, `source`, `hltb_review`, `tag`). Legacy game URLs parse into the
  same model, which makes the `/` redirect a one-liner.
- Page: big heading with “N of M · ≈ X h left”, category chips, active-filter chips (pack ones
  labelled “Games”, dashed when paused), status sections (In progress, Pending, Completed, Dropped)
  or a flat sorted grid/list when a sort other than status is picked.
- “All filters” drawer as a `<dialog>`: universal groups, then the Games block (Will it run, Play,
  Store · reviews · data), tags search, “Show N titles” count updated live.
- Kept: infinite scroll (`/library/more`), Random pick (`/library/random`), quick chips (including
  “Check HLTB matches · N”, which switches to Games), hide/unhide, list/grid, saved last view.
- htmx as today: the form drives `hx-get` with `hx-select`, out-of-band count and chip updates.

### Phase 4 · Title page (`/titles/{key}`)

One template. Hero in the category colour with Continue/primary action and progress; then boxes:

- All kinds: status (Automatic option for games), rating, notes, lists, Fits tonight? (time to
  finish, next sitting), ratings and filtered reviews with AI summary, external links.
- Games: Will it run? (ProtonDB, Deck), HLTB times and the confirm / wrong game / not on HLTB flow,
  Steam match, alternative title, editable playtime for imported games, store details and tags.
- Series and anime: season/episode steppers, “Watched episode N”. Books: page or percent.
- Search previews (`key~searchId`) render the same page with a Save action.

Moves `GameViews` and `MediaViews.workPage` content into the new template; their POST endpoints stay.

### Phase 5 · Home and Tonight (`/home`, then `/`)

- The sentence picker (time, what, where) as three radio groups in a form; `hx-get /tonight` swaps
  the results and the “same as these filters” chips.
- Lanes: Pick up where you left off (ACTIVE by last activity), Fits in N (TonightPlanner), For you
  (merged `Discovery.recommend` and `GameRecommender` picks with their reasons), Your shelves
  (per-kind counts linking to `/library?category=…`).
- Free-text Recommend (local) and Ask AI (`/media/guide` logic moved to `/home/ask`), with the
  existing disclosure of what is sent.

### Phase 6 · Explore, Lists, Stats, Settings

- **Explore** (`/explore`): the `Section.SEARCH` flow with grouped results, library badges
  (in library, completed, owned on Steam), Discover by theme, manual add, store imports link.
- **Lists** (`/lists`): list migration (decision 6) in `LibraryRepository` plus `Shelf`, the covers
  strip, ordered rows with drag and keyboard reorder, rename, delete, random pick, open in Library.
  `/api/v1/lists` keeps answering older Android builds by projecting game keys back to appIds.
  `GameRecommender`'s list reason reads the unified lists.
- **Stats** (`/stats`): `Discovery.summary()` with the new layout (KPIs, status by category bars,
  rating by month, favourite themes, top rated, activity history).
- **Settings**: same sections and endpoints as `/settings` and `/settings/integrations`, regrouped
  into Account & sync, Game libraries, Reviews & AI, Android app, Appearance, Data & about.

### Phase 7 · Cutover

- `/` serves Home; legacy redirects from decision 7; `NavSection` and the top bar switch to the new
  chrome everywhere.
- Delete `LibraryViews`, `MediaViews` (except shared helpers that moved), `RecommendationViews`,
  `ListViews`, the old CSS blocks and app.js handlers that no longer have markup.
- Update `README.md` and `OMNISHELF.md`.

### Phase 8 · Android

- Bottom navigation: Home, Library, Explore, Lists; Stats and Settings from Home's top bar.
- `ShelfViewModel` on `ShelfIndex`/`ShelfQuery` (shared core code), replacing `LibraryViewModel`'s
  query path. Filter sheet with the Games block. Title screen merging `GameDetailScreen` and the
  media detail. Tonight picker on Home.
- Linked mode keeps the offline copy and revision checks as today.

## Risks

- **Saved views and bookmarks.** Covered by legacy URL parsing plus redirects, tested in
  `LibraryParamsTest`/`ServerTest`.
- **List migration** touches two stores. Run it once at load behind a marker file, keep the old
  `lists.json` as a backup, and cover merges in `GameListsTest`.
- **Performance.** 5,000 entries plus a large game library: cache `ShelfIndex` by input identity and
  reuse the sorted-result cache pattern from `LibraryPage`.
- **Android API compatibility.** Keep `/api/v1` shapes; add fields only.

## Parity checklist

| Today | Direction C |
| --- | --- |
| Search library, `/` shortcut | Library search field, same shortcut |
| Play status filter (8 states), show hidden | Status (universal) + Games › Play; Hidden universal |
| ProtonDB, Steam Deck | Games › Will it run |
| Time to beat buckets, HLTB needs review | Time to finish (all kinds) + Games › HLTB needs review |
| Players, full controller | Games › Play |
| Steam reviews 70/80/90 %+ | Games › Store · reviews · data (and Community score for all) |
| Steam tags (match all) | Genres & tags (Steam tags + catalog genres) |
| Library source | Games › Store |
| Custom list filter, list chips | Lists filter (universal) |
| Your rating filter | Your rating (universal) |
| Quick chips | Library chips + Home picker |
| 9 sorts + direction | `ShelfSort` + direction |
| List / grid | List / grid |
| Backlog maths | “N of M · ≈ X h left”, split by kind |
| Random pick | Library and Lists Random pick |
| Hide / unhide | Same, now for every kind |
| Game page: playtime, HLTB times, ProtonDB, Deck, store info, links | Title page, game boxes |
| Status Automatic/Playing/Finished/Dropped/Hidden | Title page status |
| HLTB and Steam match fixing, alternative title, imported playtime | Title page, game boxes |
| Media tracking: stage, progress, season, rating, notes, remove | Title page |
| Reviews: sources, language, sentiment, spoilers, sort, show all, AI summary | Title page reviews |
| Explore catalogs, topics, manual add | Explore |
| Media Home recommendations, Ask AI | Home lanes and picker |
| Game recommendations (modes, rate) | Home For you lane (+ rate from title page) |
| Game lists and collections | Lists |
| Stats dashboard | Stats |
| Settings and AI & reviews | Settings |
| Sync status, stop, events | Header sync status |
