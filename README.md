# OwnWave

An open-source, self-hosted smart radio. Turn a local library of lossless audio into personalized, continuous radio stations.

## What it does

- Scans a local music folder and extracts rich metadata and audio features (BPM, key, energy, valence).
- Builds stations from Spotify playlists: admins add public playlist URLs (the normal `open.spotify.com/playlist/…` link), OwnWave syncs them daily and finds each track in the local library. A station plays the local matches of one or more playlists plus library songs that sound like them, optionally only some genres. Playlists only grow: tracks Spotify rotates out are kept, and each playlist lists the tracks missing from the library. Admins can fix a match by hand (pick the local file, or mark a track as not in the library) and hide songs from a playlist's stations; syncs keep both.
- Gives every song one genre and at most one style (genre engine v2, [ADR 0008](docs/adr/0008-genre-engine-v2.md)) from file genre tags, MusicBrainz, Discogs and Last.fm genres, and an audio classifier that learns from trusted labels; songs it is unsure of join no genre station, and admins review and correct genres. It suggests stations per playlist and genre, and every genre or style with enough songs gets its own station that plays the whole library's songs of it.
- A station is live: it holds every library song matching its playlists and genres, plays them shuffled with songs you have not heard in the longest time first and the same artist at most once every four tracks, and reshuffles when the queue runs out. Several files of one song play as one, and no file is ever changed or deleted. A listener can take a song off one station without banning it everywhere.
- Starts a station from one artist: every song that credits them, joint credits included, plus similar songs from the library unless switched off ([ADR 0009](docs/adr/0009-artist-stations.md)). It is always personal, one per user and artist. The artist plays every second song. Start it from the artist's page or the New station window, in the web player or the Android app.
- Starts a station from one song: the song, then up to 50 songs from the library that sound like it, and it can go on with similar songs when a list ends ([ADR 0013](docs/adr/0013-stations-from-a-song.md)). Start it from the menu of any song, in the web player or the Android app.
- Starts a station from a playlist you made: its songs as they are now, taking turns with similar songs from the library unless switched off ([ADR 0013](docs/adr/0013-stations-from-a-song.md)). It is personal, one per playlist, and is deleted with the playlist. Start it from the page of the playlist, in the web player or the Android app.
- Makes up to six daily mixes for each user from what they like: 50 songs of one genre, about 20 of them songs they have not heard on OwnWave. They change every day, nobody else sees them, and they are among the user's stations in the web player and the Android app ([ADR 0013](docs/adr/0013-stations-from-a-song.md)).
- Makes a station called Rediscover for each user, with up to 100 songs they liked and have not heard for 60 days. It is renewed every day and shows once there are 15 such songs, so not in the first 60 days of a new server.
- Opens on a Home page made for each user, with stations as its largest part: what you played last, your daily mixes, your stations, artists to start a station of, new releases and genre stations ([ADR 0015](docs/adr/0015-home.md)). Everything on it plays with one press. In the web player and the Android app. Android Auto has the daily mixes and Rediscover under "Made for you", and "play my daily mix" starts one by voice.
- Plays any song or list in the web player and the Android app: pick a song in the library, your liked or recently played songs, a playlist, an artist's page or a release's page and the list goes on from there, or shuffle it. Both go on where you were after a reload or a restart. Put songs in the queue from the menu of any song, move them or take them out, and shuffle or repeat a list. When a list or a single song ends, similar songs follow, unless you switch that off. A station never ends ([ADR 0010](docs/adr/0010-playback-queue.md)).
- Lets each user make playlists of their own from library songs: add a song or a whole release from its menu, reorder, rename and undo. Nobody else sees them ([ADR 0012](docs/adr/0012-your-music.md)). In the web player and the Android app.
- Keeps the releases a user saves and the artists they follow in their Library, next to their liked songs and playlists, with sorting and a filter. A save goes along when a scan files the songs under another release. Android Auto has liked songs, playlists and saved releases under "Your music".
- Streams the original file or a cached transcode per client: Opus at 160, 96 or 64 kbps (phones on mobile data) or AAC 128 kbps, with seeking.
- Apps sign in with long-lived device tokens; a browse tree and voice search serve Android Auto. The API is described in [`services/go-api-server/openapi.yaml`](services/go-api-server/openapi.yaml).
- Tracks listening history and likes; banned tracks never play again unless you pick one yourself.
- Provides a Spotify-style responsive web player (desktop and phone) and an admin dashboard for scans, genres and users.

## Architecture

| Layer | Technology | Role |
|-------|------------|------|
| `apps/web` | Vite, React, Tailwind, React Query, typed client from the OpenAPI spec | Web UI and player (gapless, optional crossfade, lock-screen controls), served by the Go API |
| `services/go-api-server` | Go, Chi, pgx, FFmpeg | API (under `/api`), auth, streaming, stations and queues; serves the web UI |
| `services/python-analytics` | Python, FastAPI, Essentia, librosa | Internal API plus a worker that scans the library, extracts audio features and scores station genres |
| `database` | Postgres + pgvector | Data and the worker's task queue |

## Android app

A native app for phones and Android Auto lives in [`apps/android`](apps/android). Download the signed APK from the [Releases](https://github.com/FelixClements/OwnWave/releases) page (tags `v…`); install steps, including Android Auto, are in [`apps/android/README.md`](apps/android/README.md#install). It can keep stations, releases, playlists and liked songs on the phone to play them without a connection, and opens, searches and plays without one ([ADR 0014](docs/adr/0014-android-offline.md)).

## Quick start

Requires Docker and a folder of audio files.

```bash
cp .env.example .env
# Edit .env with your MUSIC_PATH and secrets

docker compose pull   # public images from ghcr.io/felixclements/ownwave
docker compose up -d
# Once healthy, open http://localhost:8080
# To build from source instead: just dev -d
```

## Development

```bash
# Go API
cd services/go-api-server
go test ./...
go build .

# Web UI (Vite + React; builds to dist/, which the Go image serves)
cd apps/web
npm install
npm test
npm run build

# Web UI with hot reload: start the stack, then run Vite's dev server,
# which proxies /api to Go at GO_API_URL (default http://localhost:8080)
npm run dev

# After changing services/go-api-server/openapi.yaml, regenerate the typed client
npm run generate:api

# Full smoke test (builds Docker images and checks /health)
just test
```

## Production

See [`docs/DEPLOY.md`](docs/DEPLOY.md) for:

- Caddy reverse proxy with automatic HTTPS
- Docker Compose override (`docker-compose.prod.yml`)
- Postgres backup and restore scripts

## CI/CD

A GitHub Actions workflow in `.github/workflows/ci.yml` lints and tests the Go code, builds the frontend, builds Docker images, and publishes them to GHCR on pushes to `main`.

## License

See `LICENSE`.
