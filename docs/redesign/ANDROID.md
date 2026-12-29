# Android app: implementation plan

Detail for [Phase 5 of the redesign plan](PLAN.md#phase-5-android-app).

## Status (2026-11-11)

| Step | State |
| --- | --- |
| Plan and decisions | ✅ Done (this file). |
| Authentik gate bypass for app API calls (Caddy) | ✅ Done and checked live. See [the blocker section](#blocker-getting-past-the-authentik-gate). |
| PR 1: scaffold, client, sign-in, station list | ✅ Merged: [PR #87](https://github.com/FelixClements/OwnWave/pull/87). |
| PR 2: playback | ✅ Merged: [PR #88](https://github.com/FelixClements/OwnWave/pull/88). On the emulator with a real account: stations play, the queue and covers load, and a play was recorded. Still to check on a phone: an hour with the screen off, lock screen and Bluetooth controls, the notification's like and ban buttons. |
| PR 3: Android Auto | ✅ Merged: [PR #89](https://github.com/FelixClements/OwnWave/pull/89). Build, 52 unit tests and lint pass. The smoke test `AutoBrowseSmokeTest` (platform `MediaBrowser`, the same path as Auto) passed against the real server: 4 tabs with the Auto hints, stations with readable covers, genres and playlists, search, and voice. Still to check: the DHU or a car (it was not installed), thumbs in Auto, and resume after the app was stopped. |
| PR 4: signed release | ✅ Merged: [PR #90](https://github.com/FelixClements/OwnWave/pull/90). The release workflow, signing from secrets, the devices list in Settings (7 tests, 59 in all) and the install steps. A signed `assembleRelease` with R8 was built and checked locally with a throwaway key. Release keystore and secrets created 2026-12-04; the workflow is now `.github/workflows/release.yml` on tags `v*` and also tags the server images. First release: `v0.1.0`. |
| Playing lists | ✅ Built ([issue #183](https://github.com/FelixClements/OwnWave/issues/183), [ADR 0010](../adr/0010-playback-queue.md#how-the-android-app-does-it)). See [Playing a list](#playing-a-list-issue-183). |
| Home, "Made for you" in Auto, voice for daily mixes | ✅ Built ([issue #199](https://github.com/FelixClements/OwnWave/issues/199), [ADR 0015](../adr/0015-home.md#in-the-android-app)). See [Home](#home-issue-199). Still to check: the DHU or a car. |
| Artist pages and artist stations | ✅ Built ([issue #167](https://github.com/FelixClements/OwnWave/issues/167), [ADR 0009](../adr/0009-artist-stations.md)). See [Artists](#artists-issue-167). |

### Picking this up later

- **Build:** `cd apps/android && ./gradlew :app:assembleDebug :app:testDebugUnitTest :app:lintDebug`. You need JDK 21 and the SDK platform `android-37.0`. On the dev box, the toolchain is in `~/Android`: JDK, Gradle and an SDK with platforms 36 and 37.0.
- **Emulator:** the AVD `t3_pixel` (Android 16), opened through the T3 Device panel. Install with `ANDROID_SERIAL=emulator-5554 ./gradlew :app:installDebug`. The DHU for Android Auto (SDK extras `extras;google;auto`) needs a desktop window, and a phone with the real Android Auto app: the AVD has only its stub, and the app comes from the Play Store, which needs an account.
- **Without a server:** a small proxy between the emulator and a dev server, which refuses, hangs or answers 502, shows more than flight mode does, and counts requests. `adb shell cmd connectivity airplane-mode enable` is flight mode.
- **The permission for the home network** needs an emulator with Android 17 (`system-images;android-37.0;google_apis;x86_64`). There `10.0.2.2` counts as an address in the home network, and nothing answers from it without the permission. `adb shell pm clear` and `pm revoke … android.permission.ACCESS_LOCAL_NETWORK` begin anew.
- **Bars smoke test:** `BarsSmokeTest` checks the icons of the status bar and the navigation bar in both themes. It runs like the next one and needs no sign-in.
- **Auto smoke test:** sign in on the emulator, then `./gradlew :app:installDebug :app:installDebugAndroidTest` and `adb shell am instrument -w io.github.felixclements.ownwave.test/androidx.test.runner.AndroidJUnitRunner`. Do not use `connectedDebugAndroidTest`: it uninstalls the app afterwards and so deletes the sign-in (this happened once, which left an unused device token on the server). Wait a minute between two runs: the server gives 60 songs a minute, and then answers 429.
- **Versions:** they are pinned in `apps/android/gradle/libs.versions.toml`. Notes from the scaffold:
  - `kotlinx-coroutines` is 1.10.2 because 1.12.0 could not be resolved from Maven Central.
  - openapi-generator is 7.26.0 because 7.27.0 was too new.
  - Current Coil and AndroidX releases need compileSdk 37.
- **Open infra items** (wiki `todo/backlog`):
  - A CrowdSec parser for OwnWave app traffic (see Risks).
  - An OwnWave fix so it trusts only `X-Real-IP`. Caddy strips `True-Client-IP` in the meantime.

## Goal

A native app that plays OwnWave stations on the phone and in Android Auto, using the client API from Phase 3 (device tokens, quality profiles, browse tree, voice search).

In v1:

- Sign in with server URL, username and password. Sign out.
- List stations (shared and own, recent first) and play one.
- Background playback with notification, lock screen and Bluetooth controls.
- Like and ban the current song. A ban skips it.
- Wi-Fi and mobile-data quality settings.
- Android Auto: browse tree, voice search, thumbs up/down, resume the last station.

Not in v1: offline downloads (built later: [ADR 0014](../adr/0014-android-offline.md)), registration and invites, admin pages, creating or editing stations, crossfade, playlist pages.

## Decisions

| Topic | Decision |
| --- | --- |
| Application id | `io.github.felixclements.ownwave`, which is also the root package. It is permanent, because a new id is a separate install. |
| Language and UI | Kotlin, Jetpack Compose, Material 3, dark theme matching the web UI. |
| Playback | Media3 ExoPlayer and `MediaLibraryService`. One service serves the phone UI, the notification, Bluetooth and Android Auto. |
| API client | Generated at build time from `services/go-api-server/openapi.yaml` by the openapi-generator Gradle plugin. Generator `kotlin`, library `jvm-retrofit2`, `kotlinx_serialization`, coroutines. Output goes to `build/` and is never checked in. A spec change that breaks the app breaks the compile, so the client cannot drift. |
| HTTP | One OkHttp client with an auth interceptor, shared by Retrofit, ExoPlayer (`OkHttpDataSource`), Coil and the artwork provider. |
| Token storage | DataStore, with the token encrypted by an AES-GCM key held in the Android Keystore. This replaces EncryptedSharedPreferences from PLAN.md, because `androidx.security:security-crypto` is deprecated. |
| Dependency injection | A small hand-written `AppContainer`, with no Hilt. The app has about ten collaborators. |
| SDK levels | `minSdk` 28, `compileSdk` and `targetSdk` 37. Current AndroidX, Coil and Media3 releases require compileSdk 37. |
| Build | Gradle wrapper committed in `apps/android`, version catalog `gradle/libs.versions.toml`, and the newest stable AGP, Kotlin and Media3 when the project is scaffolded. |

## Blocker: getting past the Authentik gate

**✅ Resolved on 2026-11-10 with option 1.** The `ownwave.silver-sand.com` block in the edge VPS's `/etc/caddy/Caddyfile` skips `forward_auth` in two cases:
- the path starts with `/api/` (an exact, case-sensitive check) and the request has an `Authorization: Bearer …` header;
- the request is `POST /api/auth/device`.

Those requests still go through `edge` (AppSec). Client-sent `X-Authentik-*` and `True-Client-IP` headers are stripped from them. `True-Client-IP` is stripped because chi's `RealIP` trusts it, and that would make the sign-in rate limit spoofable. Caddy's `path()` matcher was not used, because it ignores case: `/API/me` slipped past the gate.

Checked live:
- Without a token, `/` and `/api/me` get 302 to Authentik.
- `/api/me` with `Bearer x` gets OwnWave's own 401.
- A real device token works.

Details, backups and the CrowdSec analysis are on the wiki (`infrastructure/vps`, `apps/ownwave`, changelog). The original analysis follows.

`https://ownwave.silver-sand.com` is behind Caddy `forward_auth` to Authentik (`silver-sand-admin`, MFA), and the API is not on the LAN (only `10.200.200.2:8090` on wg0). An app request with `Authorization: Bearer` gets a 302 to the Authentik login. Android Auto runs on mobile data, so the app has to use the public URL.

This has to be fixed before PR 1 can be tested on a real phone. Options:

1. **Recommended.** In Caddy, skip `forward_auth` for `/api/*` requests that carry an `Authorization: Bearer` header, and for `POST /api/auth/device`. OwnWave checks the token itself: tokens are hashed and revocable, and login is limited to 10 per minute per IP. The browser keeps the gate, because it sends cookies, not Bearer headers. Anyone can send the header, but they only reach OwnWave's own auth.
2. Add a second host (for example `ownwave-api.silver-sand.com`) with no gate that serves `/api/*` only. Same exposure as option 1, clearer logs, and one more DNS name and certificate.
3. Authentik outpost tokens or a VPN on the phone. This is heavy for the car, so it is not recommended.

CrowdSec bans bursts of 4xx responses (`http-probing`; this happened on 2026-11-04 with cover 404s). The app has to avoid such bursts. On the first 401 it stops every request and asks to sign in again. It never retries 4xx responses, and it caches covers on disk. Covers without art already return 204.

Once the Caddy change is made, it goes in the infra wiki (`apps/ownwave`, `infrastructure/vps`, changelog).

## Project layout

✅ = exists.

```
apps/android/
  ✅ settings.gradle.kts, build.gradle.kts, gradle/libs.versions.toml, gradlew
  ✅ api/                    generated client only (kotlin library module)
  ✅   build.gradle.kts      openApiGenerate from ../../../services/go-api-server/openapi.yaml
  app/src/main/kotlin/io/github/felixclements/ownwave/
  ✅ OwnWaveApp.kt           Application, builds AppContainer, Coil ImageLoader on the shared OkHttp
  ✅ AppContainer.kt         OkHttp (no redirects, 50 MB cache), APIs, stores, repositories
  ✅ MainActivity.kt         Loading / login / home by SessionState
  ✅ auth/                   Session, SessionStore (DataStore + TokenCipher/Keystore), AuthInterceptor,
                             AccountRepository (login/logout), ServerUrl (parse + same-origin check)
  ✅ data/                   ApiFactory (Retrofit per server), StationRepository
  ✅ data/                   PlaybackRepository (queue, plays, like, ban), SettingsStore (PR 2)
  ✅ ui/                     theme, login, home, SignedInApp, player (mini player, now playing), settings
  ✅ playback/
  ✅   PlaybackService.kt     MediaLibraryService + MediaLibrarySession.Callback
  ✅   MediaIds.kt            station:/track: media ids, ownwave://track/<id> URIs
  ✅   PlaybackQueue.kt       what plays next, for a station and a list: starting, paging, ends, bans, resuming; pure Kotlin
  ✅   ListQueue.kt           the songs of a list in the order they play, also shuffled; pure Kotlin
  ✅   Source.kt              what plays: a station or a list, its songs and pages
  ✅   ListStarts.kt          hands a list from the page to the service, inside the process
  ✅   PreloadDelay.kt        the next song of a list loads after 3 s
  ✅   StationQueue.kt        refill, dedupe, rounds of small stations; pure Kotlin
  ✅   ItemExtras.kt          credited artists and the similar mark on a MediaItem, for the phone UI
  ✅   PlayReporter.kt        30 s or half-track rule -> POST /played, listens -> POST /listens
  ✅   QualityPolicy.kt       network -> Quality
  ✅   StreamResolver.kt      ownwave://track/<id> -> https URL with current quality
  ✅   Commands.kt            LIKE / BAN session commands, PLAY_LIST / BAN_CHANGED for the app itself
  ✅   BrowseTree.kt          /api/browse -> browse entries (Auto): node check, 60 s cache, paging, search picks
  ✅   CarTree.kt             that tree with "Your music" and "Made for you" in it, for car hosts and the app; pure Kotlin
  ✅   DailyRequest.kt        "play my daily mix" and the like; pure Kotlin
  ✅ data/HomeSections.kt    what of GET /api/home the app can show, and a Home for older servers; pure Kotlin
  ✅ data/HomeFeed.kt        the Home of a session: when to ask, and what may move on the page; pure Kotlin
  ✅ ui/home/                HomeScreen, and HomeCards (a card for each type of item)
  ✅ data/SongLists.kt       the pages of a list, for the screens and the player
  ✅ artwork/ArtworkUris.kt   content://…artwork/<kind>/<id> <-> api/<kind>/<id>/cover
  ✅ artwork/ArtworkProvider.kt  content:// proxy for covers (Auto, notification, phone UI)
  ✅ playback/DownloadsFirst.kt  a downloaded song plays from its file, everything else from the stream
  ✅ downloads/              Downloads (what is wanted, what is here, one run), DownloadedSong and DownloadsFile (the list),
                             DownloadServer (the requests), DownloadJob (JobScheduler, notification), SavedCovers
  ✅ downloads/              ListRefresh (keeps lists up to date), ListServer (its requests), StationOrder (what a station
                             keeps and plays; pure Kotlin), DownloadSwitches (what a page asks for), ListStatus (progress, sizes)
  ✅ playback/StationSongs.kt  the songs of a station: from the server, or from the downloads without an answer
  ✅ playback/CarDownloads.kt  what a car shows and finds without the server; pure Kotlin
  ✅ reach/                  Reach (whether the server can be asked, and why not), ReachInterceptor (keeps requests to it)
  ✅ downloads/DownloadSearch.kt, data/TextSearch.kt  search through the downloads, by the rules of the server; pure Kotlin
  ✅ ui/offline/             the line above the player, the pages made of downloads, "Sign in again"
  ✅ ui/downloads/           DownloadSwitch (the same on each page), DownloadMarks (the mark in a row), DownloadsScreen
  ✅ data/ResumeStore.kt     last station or list, track (with its artists) and position (DataStore "resume")
  app/src/androidTest/…/AutoBrowseSmokeTest.kt  manual smoke test against a signed-in device
```

There are two modules because generated code is large and compiles slowly. Keeping it in `:api` keeps `:app` builds incremental.

## How it works

### Sign in (✅ PR 1)

The login screen asks for a server URL, a username and a password.

- **Server URL:** reduced to its origin. `https://` is added when no scheme is given. `http://` is allowed only in debug builds, for a dev server such as `http://10.0.2.2:8080`. The release network security config is HTTPS only.
- **Sign-in:** calls `POST /api/auth/device` with `device_name = Build.MODEL` and stores `{server, token, user}`.
- **Bearer header:** `AuthInterceptor` adds it only to requests with the stored scheme, host and port.
- **401:** the app forgets the token and asks to sign in again, over what is open. Downloads play on, and what waits in the outbox stays (`SessionStore.expire`, issue #204). Another user who signs in starts from nothing.
- **Sign out:** calls `POST /api/logout`, then clears the session.
- **Redirects:** OkHttp does not follow them. A 3xx, or a non-JSON 200, shows "The server did not answer like OwnWave" (a login gate in front of the server).
- **Backups:** off (`allowBackup=false`, data extraction rules exclude everything), because the token is bound to this device's Keystore key.

### Playing a station (✅ PR 2)

How it was built, where it differs from the plan below:
- The UI plays a station by setting one MediaItem with id `station:<id>`. `onSetMediaItems` in the service swaps it for the station queue, so Auto (PR 3) can use the same path.
- **Like and ban:** the session publishes the current track's like state in its session extras, and the phone UI reads it from there. In the notification, like sits in the back-secondary slot and ban in the overflow.
- **Unlike:** the generated `PlaybackApi.deleteFeedback` cannot work, because Retrofit refuses `@Body` on `@DELETE`. `ApiFactory.FeedbackApi` makes that one call with `@HTTP(method = "DELETE", hasBody = true)`. A unit test covers it.
- **No retries on 4xx:** ExoPlayer's default load policy retries failed loads. `NoRetryOnClientErrors` stops that for 4xx responses.
- **Errors:** a track the server cannot serve (4xx other than 401/429, or a file that cannot be parsed or decoded) is removed and skipped, at most 3 in a row. Network errors and 429 pause playback instead. When the server is away, or after a 401, the downloads go on (issue #204).
- **Sign-out:** the service watches the session. Signing out, or another user, stops the player and clears the queue.
- **Length while transcoding:** the first play of a track in a new quality has no known length. The UI then shows the queue's `duration_seconds` and disables seeking.
- **Settings:** Wi-Fi offers original, high, normal and low. Mobile data offers high, normal and low. `aac` is not offered.

The plan:

- Playing a station calls `GET /api/stations/{id}/queue` (up to 200 tracks) and sets them as the player's MediaItems.
- A MediaItem's id is `track:<trackId>|station:<stationId>` and its URI is `ownwave://track/<trackId>`. A `ResolvingDataSource` turns that URI into `<server>/api/stream/<id>?quality=<q>` when the track loads. The quality therefore follows the network at load time, and saved items never contain the host or the token.
- **Refill:** when the player is 3 items from the end, the app fetches the queue again and appends tracks that are not among the last 50 played. A station keeps playing without end.
  - A station of 50 songs or fewer has nothing left to append at some point. It then starts another round: the songs that waited longest come first, so each song returns only after all the others. A station of one song repeats it. The rules are those of the web player (`engine.ts`).
- **Quality:** `QualityPolicy` checks `NET_CAPABILITY_NOT_METERED`. Defaults are `high` (Opus 160) on Wi-Fi and `normal` (Opus 96) on mobile data. Both can be changed in Settings. `original` is only offered for Wi-Fi.
- **Plays:** `PlayReporter` reports a play once per item, after 30 s or half the track (the same rule as the web player).
- **Listens:** every song that made a sound is also reported once when it ends or is left, as a listen (issue #177). `PlayReporter` counts the seconds from `onIsPlayingChanged`, so pauses, buffering, lost audio focus and jumps add nothing, and Media3's transition reason says how it ended. The listen that is running when Android kills the app is lost.
- **Without a connection:** plays, listens, likes, bans and hidden songs go into the outbox (`outbox/`, issue #201), which keeps them on the disk and sends them in order when the server can be reached, also when the app is gone. The rules are in [ADR 0014](../adr/0014-android-offline.md#decisions-for-the-outbox-201).
- **Downloads:** pages say which lists are wanted with `Downloads.change`, and a job downloads their songs, two at a time (`downloads/`, issue #202). `DownloadsFirst` gives the player the file of a song that is here, without a request. Constant bitrate seeking is on, because AAC files and some MP3 files have no index; streams of them can now seek too. The rules are in [ADR 0014](../adr/0014-android-offline.md#decisions-for-the-downloads-on-android-202).
- **Downloaded stations and lists** (issue #203): `StationSongs` asks the server, and takes the downloads when it gives no answer, in the order of `StationOrder.offline`. The service tells `Downloads` which songs had their turn and which are in the player's line. `ListRefresh` runs with the daily check and after a change, and replaces only what was played. The rules are in [ADR 0014](../adr/0014-android-offline.md#decisions-for-stations-and-lists-on-android-203).
- **Without the server** (issue #204): `Reach` knows whether it can be asked and why not, and `ReachInterceptor` keeps every request to that. `PlaybackQueue.reachChanged` leaves only songs that are here in the player's line, and brings the others back. `onAway` goes to the next one that is here. The rules are in [ADR 0014](../adr/0014-android-offline.md#decisions-for-using-the-app-without-a-connection-204).
- **Like and ban:** custom `SessionCommand`s, shown through `setMediaButtonPreferences` (heart and block icons) in the notification and in Auto. Ban removes the item and skips. Both go through the outbox.
- **Buffering:** `DefaultLoadControl` with a modest buffer (about 30 s minimum, 120 s maximum). It is enough for tunnels in the car without fetching a whole track over mobile data. The first play of a track in a new quality streams while the server transcodes it (no Content-Length), so the seek bar may be unknown until the transcode is cached.
- **Audio focus and noisy audio:** `setAudioAttributes(..., handleAudioFocus = true)` and `setHandleAudioBecomingNoisy(true)`.

### Playing a list (issue #183)

The rules are in [ADR 0010](../adr/0010-playback-queue.md). How it was built:

- A page puts the list in `ListStarts` and sends `PLAY_LIST` with its number. `ControllerAccess.isOwnApp` keeps that command, and `BAN_CHANGED`, to the app itself.
- `PlaybackQueue` decides what plays next, for stations too. It talks to the player through `QueuePlayer`, so its tests need no player. Everything that loads belongs to one start (`Run`), so a late answer cannot change what was started after it.
- A list's media id is `track:<trackId>|<type>[:<id>]|<row>`. The type and id go to `/api/listens`; the row tells a song apart that is in the list twice.
- `songPage` reads the pages, for the screens and for the player.
- The position is not part of `PlayerUiState`, so rows are not drawn again while a song plays.

### Android Auto (✅ PR 3)

How it was built:

- **Browse:** `onGetChildren` passes the node id to `/api/browse` unchanged. `BrowseTree` refuses unknown node ids locally, so they never reach the server as 404s (CrowdSec counts 404s). It caches each node for 60 s, because Auto asks again on every screen change, and failures are not cached. Folders are browsable, and stations are playable `station:<id>` items. Paging is done locally and cannot overflow when Auto asks for `Int.MAX_VALUE` items.
- **Root hints:** folders show as lists and stations as a grid. `android.media.browse.SEARCH_SUPPORTED` turns on Auto's search button. The server root has 4 tabs (Stations, Recently played, Genres, Playlists), and Auto shows no more. Since #191 the app puts "Your music" there and the server's Playlists into it ([ADR 0012](../adr/0012-your-music.md#android-auto)). Since #199 "Made for you" is there for who has daily stations, and Genres is in "Your music" then. `CarTree.limit` takes the number of folders that the car shows from the root hints ([ADR 0015](../adr/0015-home.md#android-auto)).
- **Signed out:** browse and search return `ERROR_SESSION_AUTHENTICATION_EXPIRED` with "Sign in to OwnWave on your phone", which Auto shows.
- **Voice:** a `searchQuery` in `onSetMediaItems` plays the first playable hit of `/api/search/stations`. An empty query ("play OwnWave") goes on with the list that played last, or else plays the last station, or the most recent one. The activity also has the `MEDIA_PLAY_FROM_SEARCH` filter (lint requires it) and sends the query to the service through a `MediaController`. Requests for a daily station go through `DailyRequest` first ([ADR 0015](../adr/0015-home.md#voice)).
- **Resume:** a `ResumePoint` (station or list, track and its metadata, position) is saved on every track change and pause, and every 10 s. `onPlaybackResumption` gives only that track at its position, so it starts at once. The queue reads the rest while it plays. When `isForPlayback` is false, nothing is fetched. A `MediaButtonReceiver` lets a Bluetooth play button start it. Sign-out clears the point.
- **Without the server** (issue #204): `CarDownloads` answers from the downloads, in the same tree, and voice and search look through them. When `Reach` changes, the folders that were opened are announced with `notifyChildrenChanged`. Only browsers that subscribe the way of `MediaBrowserCompat` hear of that, as a car does: a plain platform `MediaBrowser` gets the children once.
- **Artwork:** every cover, including track covers in the notification and the phone UI, is a `content://` URI from `ArtworkProvider`. The provider allows 4 fetches at a time, so a grid of covers does not burst the server. Only `stations`, `playlists`, `tracks`, `releases` and `personal-playlists` with plain ids are allowed, and the last only for the app itself and car hosts. It serves only `image/*` responses. A 204 or 404 gets a generated placeholder PNG. The session's bitmap loader reads `content://` through `DefaultDataSource`.
- **Thumbs:** the like and ban `CommandButton`s from PR 2 are the custom actions Auto shows. Not yet checked in Auto.

The original plan:


- `onGetLibraryRoot` and `onGetChildren` map `GET /api/browse?node=…` one to one. A `BrowseItem` becomes a MediaItem with `isBrowsable` and `isPlayable` set. The root has 4 tabs at most (Stations, Recent, Genres, Playlists), which fits Auto's tab limit.
- Selecting a playable `station:<id>` goes through `onSetMediaItems`, which loads the station queue as above.
- **Voice:** in `onSetMediaItems`, a request with `requestMetadata.searchQuery` calls `GET /api/search/stations?q=` and plays the first hit. `onSearch` and `onGetSearchResult` serve Auto's search screen with the same endpoint.
- **Resume:** the last station id and track are saved on every transition. `onPlaybackResumption` rebuilds the queue from them, so Auto and the system media controls resume where playback stopped.
- **Artwork:** Auto loads artwork URIs itself and cannot send the Bearer header. `ArtworkProvider` (authority `io.github.felixclements.ownwave.artwork`, exported, read-only, images only) serves `content://…/track/<id>` and `…/station/<id>`. It fetches through the shared OkHttp client, which has a 50 MB disk cache. On a 204 it serves a bundled placeholder.
- `automotive_app_desc.xml` declares `media`, and the manifest has the `MediaLibraryService` intent filters.

### Phone UI

- **Login.** ✅
- **Home:** Jump back in (`browse?node=recent`), Genre stations, Your stations. Each card shows the cover and the track count, and a tap plays it. Replaced in [issue #199](#home-issue-199). ✅ Partly done in PR 1:
  - Done: a grid with "Stations" (custom) and "Genre stations", covers from `/api/stations/{id}/cover`, song counts, pull-to-refresh, and sign out in the menu.
  - ✅ PR 2: "Jump back in" (up to 6 recent stations) and tap to play.
- **Mini player and now playing:** cover, title and artist, like and ban, progress, the next items in the queue. ✅ PR 2 (the next 5 items).
- **Settings:** quality on Wi-Fi and on mobile data, signed-in devices (`GET/DELETE /api/me/devices`, with the current one marked), sign out. ✅ PR 2: quality and sign out. ✅ PR 4: the devices list. This device comes first and is marked; the others can be signed out after a confirm. A 404 counts as already signed out.
- The UI talks to the service through `MediaController`. It never holds its own player.

### Home (issue #199)

The rules are in [ADR 0015](../adr/0015-home.md#in-the-android-app). How it was built:

- `HomeFeed` belongs to the session, like `AppData`, and holds two answers: the one that shows and the newest. While the user is at the page, a newer answer only changes the cards that are there (`inPlace`). The page, the car and voice read the same feed, so the car needs no request of its own for the daily stations.
- `sectionsOf` leaves out the types and items that the app does not know. The generated models read `type` as text, so a new one never fails the whole answer.
- `homeCard` makes what a card shows, plays and opens for each type of item. Playing goes through the same functions as the page of that thing.
- `homeOf` makes a Home from `/api/stations` and `/api/browse?node=recent` for a server that has no `/api/home`.
- The cover of a daily station has the day in its address (`?day=` on the page, `?v=` in `ArtworkUris`), so Coil, OkHttp and the car load it again each day.

### Artists (issue #167)

- **Artist screen** (`Route.Artist`, `artist/<id>`): cover, name, songs, releases, main genres, "Start station" and the songs by release, for viewing only. `POST /api/stations` with `artist_id` answers with the station the user already has, so the button both creates and plays.
- **Links:** `ArtistLinks` shows every credited artist of a song as its own link, in Search, the Library, playlists, station lists, the mini player and now playing. Without known artists it shows the credit as plain text. A link is never inside another button: touches and TalkBack would mix them up.
- **Artists in the player:** the phone UI needs the artists' ids, which a MediaItem has no field for. They travel in its metadata extras (`ItemExtras`) and in the `ResumePoint`. The notification, the lock screen and Android Auto show the plain credit.
- **Artist station:** the station screen links to the artist, counts the artist's and the similar songs, switches similar songs and marks them with a star. The editor has a Playlists and an Artist tab for a new station; an existing artist station changes only its name and the switch.
- **Back** returns to the page as it was left (search text, scroll position, loaded library pages): `SignedInApp` keeps the state of every page on the back stack, also after the system stops the app.
- **Android Auto** has no new screens. Artist stations come with the others from `/api/browse` and `/api/search/stations`.

### Songs (issue #193)

- **Start station** is in `SongMenu` and in now playing. `Commands.START_STATION` goes to the service, which makes the station and plays it (`PlaybackQueue.startSongStation`).
- **Playlist station (issue #196):** `PlaylistStationButton` is on the page of a playlist, and on the page of a downloaded one without the server. There it plays the station when that is downloaded, and else says why not. A downloaded station knows its playlist from the rules in its mark (`Shelf.stationOf`), so it is read again when the playlist changes and goes when it is deleted.
- **Similar songs after a list** are the service's work too: `PlaybackQueue` asks for them and `SimilarQueue` holds them. The rules are in [ADR 0010](../adr/0010-playback-queue.md).

## Testing

- **JVM unit tests:** `StationQueue` (refill, dedupe), `PlayReporter` (30 s and half-track thresholds, once per item), `QualityPolicy`, `StreamResolver`, `AuthInterceptor` (host check, 401 handling), and the repositories against OkHttp `MockWebServer` with recorded JSON shaped by the spec.
  - ✅ PR 1 has 13 tests:
    - `ServerUrlTest`: parsing and the same-origin check.
    - `AccountRepositoryTest`: success, 401, 429, a 302 gate, an HTML page, 503, and Bearer only for the signed-in server with sign-out on 401.
  - ✅ PR 2 adds 25 tests, for 38 in all: `MediaIdsTest`, `StationQueueTest`, `PlayReporterTest`, `QualityPolicyTest`, `StreamResolverTest`, and `PlaybackRepositoryTest` (MockWebServer: queue, a failure that is not retried, ids that are not UUIDs are never sent, play body, like POST and unlike DELETE with body, ban).
  - ✅ PR 3 adds 14 tests, for 52 in all:
    - `ArtworkUrisTest`: the mapping and what is refused (other paths, traversal, other hosts).
    - `CarTreeTest`: "Your music", its order and pages, and what is left after signing out. `CarListQueueTest`: a list that a car starts.
    - `BrowseTreeTest`: entries, known nodes only, the cache and its TTL with failures not cached, paging without overflow, the voice pick, search dedupe.
    - `StationRepositoryTest`: browse node, a failure that is not retried, the search query trimmed, a blank search sends nothing.
  - ✅ PR 4 adds 7 tests, for 59 in all: `DeviceRepositoryTest` (this device first, failures not retried, an HTML page, DELETE path, 404 counts as done, never revokes this device or a non-UUID id).
  - ✅ Artists: the route's encoding and the back stack (`WebParityTest`), the artist and create calls (`StationRepositoryTest`), saved songs with and without artists (`ResumeStoreTest`), cached pages after a station is saved or deleted (`AppDataTest`), and whole plays of stations of 1 to 120 songs (`StationQueueTest`).
  - ✅ Outbox: `AnswersTest` (what each answer means, `Retry-After`, pauses), `OutboxTest` (a server, a phone and a clock that are not real), `OutboxFileTest`, `ChosenAnswersTest`, and the requests in `PlaybackRepositoryTest`.
  - ✅ Downloads: `DownloadsTest` (a server, a phone, a disk and an Android that starts jobs, with a clock that is not real), `DownloadsFileTest`, `DownloadRequestsTest` (the requests, and the whole way to a file, against `MockWebServer`), and `FileOrStreamTest`.
  - ✅ Stations and lists to download: `StationOrderTest`, `DownloadedStationTest` and `DownloadedListTest` (refreshing, with a server that changes, fails and forgets), `ListRequestsTest` (against `MockWebServer`), `StationSongsTest` (with and without an answer), `DownloadSwitchesTest`, and `DownloadMarksTest`.
  - ✅ Without the server: `ReachTest` (a clock and a server that are not real), `ReachInterceptorTest` (against `MockWebServer`), `OfflineQueueTest` (the connection goes and comes during stations and lists), `CarDownloadsTest`, `TextSearchTest`, `DownloadSearchTest`, `ShowsDownloadsTest`, and the ended session in `SessionStoreTest` and `AccountRepositoryTest`.
  - ✅ Home: `HomeSectionsTest` (unknown types, a new user, an older server), `HomeFeedTest` (when it asks and what moves, with a clock that is not real), `HomeColumnsTest`, `DailyRequestTest`, and the folder "Made for you" in `CarTreeTest` and `CarDownloadsTest`.
- **Smoke test (manual):** `AutoBrowseSmokeTest`, 12 tests against a signed-in device (see "Picking this up later"). It is not run in CI.
- **Manual:** emulator or phone through the T3 device panel. Android Auto through the Desktop Head Unit (DHU, in the SDK extras) with "unknown sources" turned on in Auto's developer settings.
- `openapi_test.go` already keeps the spec complete. The Android build checks that the spec still generates and compiles against the app.

## CI and release

- A new `android` job in `.github/workflows/ci.yml`: Temurin 21, `gradle/actions/setup-gradle`, then in `apps/android` run `./gradlew :app:assembleDebug :app:testDebugUnitTest :app:lintDebug`.
  - ✅ Done in PR 1. It runs on every push and PR (no path filter; about 3.5 minutes) and uploads the debug APK as the `ownwave-debug-apk` artifact (kept 14 days).
- **Release** (last PR): on a tag `android-v*`, build `assembleRelease`, signed with a keystore from repository secrets (base64 keystore plus passwords; it never touches the repo or the wiki), and attach the APK to the GitHub Release. `versionName` comes from the tag and `versionCode` from the run number.
  - ✅ Done in PR 4: `.github/workflows/android-release.yml`. It checks the tag is `android-vX.Y.Z`, runs the unit tests, builds and signs with the secrets `ANDROID_KEYSTORE_BASE64`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS` and `ANDROID_KEY_PASSWORD`, and attaches `ownwave-X.Y.Z.apk` plus `SHA256SUMS`. `app/build.gradle.kts` reads `OWNWAVE_KEYSTORE_*` from the environment and `-Pownwave.versionName`/`-Pownwave.versionCode`; without a keystore the release APK is unsigned. Steps: [apps/android/README.md](../../apps/android/README.md#release).

## PR sequence

1. ✅ **Scaffold, client and login.** Gradle project, `:api` generation (spike this first; see Risks), theme, `AppContainer`, `SessionStore`, the login screen, a Home that lists stations (with no playback), and the CI build job. Done when a debug APK signs in against the real server and lists stations. This needs the Caddy fix. **Done:** [PR #87](https://github.com/FelixClements/OwnWave/pull/87). The acceptance check passed on 2026-11-10 (emulator, real account).
2. ✅ **Playback.** Merged: [PR #88](https://github.com/FelixClements/OwnWave/pull/88); the phone checks are still open (see Status). `PlaybackService`, `StreamResolver`, `StationQueue` refill, `QualityPolicy`, `PlayReporter`, like and ban, the mini player and now playing screen, and the Settings quality options. Done when a station plays for an hour with the screen off, controls work from the lock screen and Bluetooth, and plays show up in web history.
3. ✅ **Android Auto.** Merged: [PR #89](https://github.com/FelixClements/OwnWave/pull/89); the DHU, car and thumbs checks are still open (see Status). `BrowseTree`, `ArtworkProvider`, voice search, resume, and the Auto manifest bits. Done when the DHU browses all 4 tabs with covers, "play techno on OwnWave" starts a station, and thumbs work.
4. ✅ **Release.** Merged: [PR #90](https://github.com/FelixClements/OwnWave/pull/90). Signed release build, the GitHub Release on tag, the devices screen, README install steps, and an infra wiki entry.

## Risks and open questions

- **Generator and OpenAPI 3.1.** Checked on 2026-11-10: openapi-generator 7.26.0 (`kotlin`, `jvm-retrofit2`, `kotlinx_serialization`) generates the whole spec as it is, including the nullable unions, `QueueTrack` and the inline `loginDevice` body, and it compiles. The only addition was OkHttp's logging interceptor. If a later spec change breaks generation, the fix order is `openapiNormalizer` rules first, then named components in the spec, and hand-written models last.
- **CrowdSec and app traffic.** Requests that skip Authentik have no `authentik_user` tag, so the `local/authentik-user-ok` whitelist does not cover them.
  - Fast browsing (Auto's grids, cover loads, skipping) could trip `http-crawl-non_statics` (about 40 distinct paths in a burst), and 404s add to `http-probing`.
  - Failed sign-ins trip `http-generic-401-bf` after about 6 quick failures, which is intended.
  - The proposed fix, not applied yet, is a parser `local/ownwave-app-ok` that skips 2xx/3xx responses on `/api/` when the request has an `Authorization` header. Watch for bans during PR 2 and PR 3 testing.
- **Rate limits.** Streams are limited to 60 per minute per IP. Seeks on a cached file are new Range requests, and skipping fast in the car adds more. This is probably fine (⚠ not measured). If it is not, raise the limit for Bearer clients.
- **Exported artwork provider.** Any app on the phone could read cover images through it. This is acceptable for personal use. The stricter option is `grantUriPermission` to the Auto packages only.
- **Play Store.** It is only needed if a head unit blocks sideloaded apps. It needs a privacy policy and Auto review, and is deferred.
