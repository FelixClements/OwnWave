# OwnWave for Android

Native client: Kotlin, Jetpack Compose, Media3. Plan and decisions: [docs/redesign/ANDROID.md](../../docs/redesign/ANDROID.md).

Status: sign in, a Home made for you, stations, lists of songs (library, liked, recently played, artists, releases, playlists), playlists of your own, saved releases and followed artists, artist and release pages, stations from an artist, a song or a playlist of your own, similar songs after a list, search with filters and recent searches, background playback with like and ban, Android Auto with stations, your daily mixes and your own music, signed-in devices, downloads of stations and lists, use without a connection, and signed releases.

Home shows what your server puts together for you: what you played last, your daily mixes and Rediscover, your stations, artists to start a station of, new releases and genre stations. Press the button on a card to play it, or the rest of the card to open it. Pull down to refresh. The rules are in [ADR 0015](../../docs/adr/0015-home.md).

Stations, releases, playlists and liked songs have a **Download** switch on their page. A station keeps its next 100 songs (50 or 200 in **Settings**), plays them without a connection until all were heard, and then starts over. Once a day, and when something changes, the app brings downloads up to date: a station gets new songs for the played ones, and a list has what it has on the server. **Library > Downloads** shows all of them with their size and what failed, and plays or removes them. The app asks before a download of 1 GB or more.

Without a connection, or when your server does not answer, the app opens and works with what is on the phone: Home, the Library, the pages of downloaded stations and lists, search, and Android Auto. A line above the player says why. Songs of a downloaded list that are not on the phone are grey, and playback passes them over. When the connection drops, the next downloaded song plays, and a station goes on with its downloads. When it is back, everything goes on without stopping the song. **Only downloads**, in **Settings** and in **Library > Downloads**, does the same to save data. When your sign-in has ended, downloads play on and the app asks you to sign in again. The rules are in [ADR 0014](../../docs/adr/0014-android-offline.md#decisions-for-using-the-app-without-a-connection-204).

Downloads come only over Wi-Fi unless that is switched off in **Settings**, in Opus 160 unless another quality is chosen there, and go on with the screen off. They leave 500 MB of the phone free. Signing out removes them, after asking. Likes, bans, songs hidden on a station, and plays are kept on the phone and sent when the server can be reached again, also when the app is closed. Signing out sends them first, and drops what cannot be sent within a few seconds. The rules are in [ADR 0014](../../docs/adr/0014-android-offline.md#decisions-for-the-outbox-201).

## Install

1. On the phone, open the repository's [Releases](https://github.com/FelixClements/OwnWave/releases) page and download the newest `ownwave-<version>.apk` from the newest release (tags `v…`).
2. Open the APK. Android asks to allow installs from your browser or file manager the first time: allow it, then go back and install.
3. Start OwnWave and sign in with your server address (`https://…`), username and password.
4. To update, install a newer APK over the old one. You stay signed in. Every release is signed with the same key, so Android refuses an APK signed with any other key, including a debug build: uninstall first to switch (this signs you out).

Needs Android 9 or newer.

### Permissions

The app asks for two, and only when it needs them:

- **Nearby devices** (`ACCESS_LOCAL_NETWORK`), on Android 17 and newer: for a server at an address in your home network. Android keeps apps away from there without it. A server on the internet or behind a VPN does not need it. If you refused it, the app says so above the player and on the sign-in page, and **Allow** there leads to the right place. Your downloads play without it.
- **Notifications**, on Android 13 and newer: to show how far downloads are. They go on without it.

### Android Auto

Auto hides apps that were not installed from the Play Store until you allow them:

1. In the Android Auto settings on the phone, tap the version number about ten times to turn on developer mode.
2. In the menu (three dots), open **Developer settings** and turn on **Unknown sources**.
3. In Auto's **Customize launcher**, turn on OwnWave if it is off.

It has the folders **Stations**, **Recently played**, **Your music** and **Made for you**, with your daily mixes and Rediscover. Genres are in **Your music**. Until you have a daily mix, **Genres** is there in place of **Made for you**. By voice, "play my daily mix on OwnWave" plays the first mix, "play daily mix techno" the one of that genre, and "play rediscover" your Rediscover.

Some cars or head units block sideloaded apps anyway. Play Store distribution is not planned yet (see [ANDROID.md](../../docs/redesign/ANDROID.md#risks-and-open-questions)).

## Build

Needs JDK 21 and the Android SDK with platform 37 (`ANDROID_HOME` set, or `sdk.dir` in `local.properties`).

```sh
cd apps/android
./gradlew :app:assembleDebug          # app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:testDebugUnitTest :app:lintDebug
```

CI runs the same build and uploads the debug APK as the `ownwave-debug-apk` artifact.

## Release

Push a tag `v<major>.<minor>.<patch>` (for example `v0.2.0`) on a `main` commit. The `Release` workflow (`.github/workflows/release.yml`) runs the unit tests, builds `assembleRelease` with R8, signs it, tags the server images CI built for that commit with the version, and attaches `ownwave-<version>.apk`, the compose files and `SHA256SUMS` to a GitHub Release for that tag. Wait for the `CI/CD` run on `main` to finish first, or the image step fails (re-run it once CI is done). `versionName` comes from the tag; `versionCode` is the workflow's run number.

Signing reads these repository secrets. The keystore never goes into the repo:

| Secret | Value |
| --- | --- |
| `ANDROID_KEYSTORE_BASE64` | The release keystore (`.jks`), base64 encoded |
| `ANDROID_KEYSTORE_PASSWORD` | Keystore password |
| `ANDROID_KEY_ALIAS` | Key alias |
| `ANDROID_KEY_PASSWORD` | Key password |

Keep a backup of the keystore and its passwords outside GitHub. Losing it means every phone has to uninstall and reinstall to get updates.

To build a signed APK locally, set `OWNWAVE_KEYSTORE_FILE`, `OWNWAVE_KEYSTORE_PASSWORD`, `OWNWAVE_KEY_ALIAS` and `OWNWAVE_KEY_PASSWORD`, then run `./gradlew :app:assembleRelease -Pownwave.versionName=0.2.0 -Pownwave.versionCode=2`. Without `OWNWAVE_KEYSTORE_FILE` the release APK is unsigned.

## Modules

- `api`: Kotlin client generated on every build from `services/go-api-server/openapi.yaml` (openapi-generator, Retrofit, kotlinx.serialization). Nothing generated is checked in. A spec change that breaks the app breaks the build.
- `app`: the Android app (`io.github.felixclements.ownwave`).

## Signing in

The app asks for the server address, a username and a password. It signs in with `POST /api/auth/device` and keeps the device token in DataStore, encrypted with a key in the Android Keystore. The token is sent only to that server. A 401 signs the app out. **Settings** lists the account's signed-in devices and can sign the others out; the web app can too.

Release builds accept only `https://` servers. Debug builds also accept `http://`, for example a local dev server at `http://10.0.2.2:8080` from the emulator.

If a login gate (for example Authentik forward auth) sits in front of the server, it has to let `/api/*` requests with a Bearer token, and `POST /api/auth/device`, through. Otherwise the app shows "The server did not answer like OwnWave".
