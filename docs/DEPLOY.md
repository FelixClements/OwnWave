# Production Deployment Guide

This guide covers deploying OwnWave on a single server using Docker Compose with a Caddy reverse proxy, automatic HTTPS, and scheduled backups.

The stack has five containers:

- `caddy`: TLS and the public entry point.
- `go`: the API under `/api`, audio streaming, and the static web UI.
- `python`: the internal analytics API (scan requests, genres, job status).
- `worker`: runs queued scans and analysis in `WORKER_CONCURRENCY` processes, and watches the music folder for changes.
- `db`: Postgres with pgvector, which also holds the worker's task queue.

## Requirements

- A Linux server with Docker and Docker Compose installed.
- A DNS `A` or `CNAME` record pointing to the server.
- Ports `80` and `443` available.
- A `music/` directory containing your audio files.

## 1. Environment

Copy the example file and edit it:

```bash
cp .env.example .env
```

Key variables:

```env
OWNWAVE_DOMAIN=ownwave.example.com
POSTGRES_PASSWORD=<openssl rand -hex 24>
ANALYTICS_API_SECRET=<openssl rand -hex 32>
ALLOWED_ORIGINS=https://ownwave.example.com
PUBLIC_APP_URL=https://ownwave.example.com
MUSIC_PATH=/path/to/music
# Optional: the setup token for the first account (empty = random, in the go log)
OWNWAVE_SETUP_TOKEN=<openssl rand -hex 16>
```

`POSTGRES_PASSWORD` and `ANALYTICS_API_SECRET` are required: `docker compose` refuses to start without them. The `go` and `python` services also refuse an `ANALYTICS_API_SECRET` shorter than 16 characters or equal to one of the old example values (`local-analytics-secret-change-me`, `replace-me-generate-analytics-secret-32ch`).

Postgres is published on `DB_BIND_ADDR:DB_HOST_PORT` (default `127.0.0.1:5432`) for local tools only. `DB_HOST_PORT` is a bare port number; a value with an address in it (the old `127.0.0.1:5433` form) makes `docker compose` fail with `invalid IP address`. Docker-published ports bypass ufw, so keep `DB_BIND_ADDR` on loopback. The prod overlay removes the port entirely.

### Optional: SoulLite

SoulLite, a separate self-hosted app, follows Spotify playlists. It downloads the tracks your library lacks into the shared music folder, then asks OwnWave to rescan. The link works in both directions:

- **OwnWave → SoulLite.** Set both of these variables to turn it on (it stays off if neither is set):

  ```env
  SOULLITE_URL=http://soullite:8080
  SOULLITE_API_KEY=sl_...
  ```

  - `SOULLITE_URL` is how the `go` container reaches SoulLite.
  - `SOULLITE_API_KEY` is a SoulLite API Key with `admin` scope, made in SoulLite under Settings → API Keys. A `read` key gets 403 on every follow.
  - Setting only one of the two, or a URL that is not http(s), stops `go` at startup.

  Once it is on, SoulLite follows each Spotify playlist an admin adds in OwnWave, on a daily schedule, and starts its first Sync right away. Deleting the playlist in OwnWave unfollows it in SoulLite, which keeps the downloaded files. On every start, OwnWave also sends all its playlists to SoulLite again. This catches up on anything missed while SoulLite was down, and SoulLite ignores playlists it already follows. A playlist you unfollow only in SoulLite therefore comes back on the next OwnWave restart: delete it in OwnWave instead. SoulLite errors are logged by `go` (`soullite ... failed`) and never fail the admin request. See [ADR 0003](adr/0003-soullite-follows-playlists.md).

- **SoulLite → OwnWave.** SoulLite calls `POST /api/admin/scan` with `Authorization: Bearer <token>`. The token must belong to an admin user. Use a device token from `POST /api/auth/device` (`{"username","password","device_name":"soullite"}`). It lasts 365 days and can be revoked under Settings → Devices. The scan only queues a job: while one is pending or running, a repeated call returns that same job.

## 2. Start the stack

```bash
docker compose -f docker-compose.yml -f docker-compose.prod.yml up -d
```

Caddy will automatically obtain and renew a TLS certificate for `OWNWAVE_DOMAIN` using Let's Encrypt.

### First account

Open `https://<OWNWAVE_DOMAIN>/setup` to create the admin account. The form asks for a **setup token**, so whoever reaches a fresh install first cannot take it over:

- If `OWNWAVE_SETUP_TOKEN` is set, enter that value. Use at least 16 random characters (`openssl rand -hex 16`); `go` logs a warning for a shorter one.
- Otherwise `go` makes a random token at each start and, while no account exists, writes it to its log:

  ```bash
  docker compose logs go | grep "SETUP TOKEN"
  ```

  A restart makes a new one. If the database is emptied while `go` runs, the token is logged again the first time the setup page loads.

The token only works while no account exists. After that, new accounts need an invite (see below), and you can remove `OWNWAVE_SETUP_TOKEN`.

## Transcode cache

Lower qualities (Opus 160/96/64 kbps, AAC 128 kbps) are transcoded once per track and kept in the `transcode_cache` volume, mounted at `/cache` in the `go` container. `TRANSCODE_CACHE_MB` (default 10240) caps its size; the least recently played files are deleted first, and before them those that were only made for downloads. Deleting the volume only costs re-transcoding.

Cover art is extracted from each song once, shrunk to at most 512 px, and kept in the same volume under `/cache/covers` (`COVER_CACHE_DIR`), so pages don't read the music storage for covers after the first view, even across restarts. It is not size-capped (thumbnails are tens of KB each); deleting it only costs re-extraction.

## 3. Reverse proxy and routing

Caddy (`Caddyfile`) proxies everything on `https://<OWNWAVE_DOMAIN>` to Go, which serves:

- `/api/*`: the API.
- Everything else: the web UI, a static Next.js export built into the Go image.

The browser always calls same-origin `/api`.

Prometheus metrics are available to authenticated admins at `/api/admin/metrics`. They are not mounted on the public Caddy routes.

## 4. Security model

- The browser talks to a single origin. Caddy proxies `/api/*` to Go. Go sets an HttpOnly `ownwave_session` cookie; JSON APIs never return the raw session token.
- Library, station, history, feedback, and stream endpoints require that cookie (or `Authorization: Bearer` for scripts).
- Stream URLs are cookie-gated (`/api/stream/{id}`). Unauthenticated requests return 401.
- A TV or speaker that plays for the Android app can send no cookie or header. Its songs and covers come from `/api/cast/<token>/…`, with a token that opens nothing else, works for 24 hours and ends with the sign-in that asked for it ([ADR 0016](adr/0016-chromecast.md)). An identity proxy in front of OwnWave (Authentik, Authelia) has to let `/api/cast/*` through, and any proxy that logs addresses should leave the token out, as `Caddyfile` does.
- The music catalog is shared, and so are Spotify playlists and the stations of them (only admins change them). Personal stations, listening history, and likes/bans are scoped to the signed-in user.
- The Go service reads Spotify playlists without a login (hourly check, daily sync per playlist), so it needs outbound HTTPS to `open.spotify.com`, `open.spotifycdn.com` and `api-partner.spotify.com`. It reads the `open.spotify.com/embed/playlist/…` page, then pages through every track with the web player's playlist query, the same way SoulLite does (ADR 0004). None of this is a documented API. If the full read fails, the sync keeps the embed page's tracks (about the first 100) and logs a warning; a failed sync is shown on the Playlists page and keeps the stored tracks.
- Python analytics is an internal service. Go authenticates to it with `X-Internal-Token` (`ANALYTICS_API_SECRET`).
- The first account (the admin) needs the setup token from `OWNWAVE_SETUP_TOKEN` or the `go` log, compared in constant time; see [First account](#first-account). After that, registration is invite-only.
- Admin maintenance endpoints require `is_admin`.
- Go sets standard security headers (CSP, frame denial, nosniff, etc.) on every response, so they apply behind any reverse proxy. HSTS is added when the session cookie is Secure (see below). CSP still includes `'unsafe-inline'` for Next.js.
- Go rejects state-changing requests (`POST`, `PUT`, `PATCH`, `DELETE`) that a browser sends from another origin, including sibling subdomains that `SameSite=Lax` cookies don't stop (Go's `http.CrossOriginProtection`, based on `Sec-Fetch-Site`/`Origin`). Origins in `ALLOWED_ORIGINS` are trusted. Clients that send neither header, such as the Android app and scripts with a bearer token, are not affected.
- New usernames are trimmed and must be 1–32 ASCII letters, digits, `.`, `_` or `-`, starting with a letter or digit. Logins trim the username too. Profile email and full name are trimmed and length-checked.
- `/api/setup/status` is public. It shows whether accounts exist (`has_users`, `setup_token_required`); only an admin who has not completed setup sees the library's track count. `/api/setup/summary` and `/api/setup/complete` need an admin.

### Post-deploy verification checklist

```bash
DOMAIN=https://ownwave.example.com

# Should return 401
curl -s -o /dev/null -w "%{http_code}" "$DOMAIN/api/tracks"

# Stream without a session cookie should return 401
curl -s -o /dev/null -w "%{http_code}" "$DOMAIN/api/stream/00000000-0000-0000-0000-000000000001"

# Should return 401 or 403
curl -s -o /dev/null -w "%{http_code}" -X POST "$DOMAIN/api/admin/scan"

# Registration without an invite (or, before the first account, without the
# setup token) should be forbidden
curl -s -o /dev/null -w "%{http_code}" -X POST "$DOMAIN/api/register" \
  -H 'Content-Type: application/json' \
  -d '{"username":"intruder","password":"password123"}'

# Public metrics should not be reachable
curl -s -o /dev/null -w "%{http_code}" "$DOMAIN/api/metrics"
```

Expected status codes: `401`, `401`, `401` or `403`, `403`, and `404` respectively.

`OWNWAVE_COOKIE_SECURE` marks the session cookie Secure and enables HSTS. When it is unset or empty, it is on whenever `PUBLIC_APP_URL` starts with `https://`; the prod compose overlay sets it to `true`. Set it to `false` only for plain-HTTP setups.

Invite flow:

1. Sign in as admin → Admin → Generate invite link.
2. Open the invite URL in a private window and create an account.
3. Confirm the new user can sign in and browse the library.

## 5. Backups

### Manual backup

```bash
./scripts/backup.sh /path/to/backup/dir
```

This produces a timestamped `pg_dump` SQL file.

### Scheduled backups

Add a cron job on the host:

```cron
0 3 * * * cd /opt/ownwave && ./scripts/backup.sh /var/backups/ownwave
```

## 6. Restore

Stop the app consumers, then restore from a backup:

```bash
./scripts/restore.sh /var/backups/ownwave/ownwave_backup_YYYYMMDD_HHMMSS.sql
```

## 7. Updates

CI publishes the `go` and `python` images to GHCR (`ghcr.io/felixclements/ownwave/{go,python}`) on every push to `main`, tagged `latest` and the commit SHA. A release tag `vX.Y.Z` also tags those images `X.Y.Z`. The published python image includes the genre models. To update, pull the new images and recreate the containers:

```bash
git pull   # only needed when the compose files changed
docker compose -f docker-compose.yml -f docker-compose.prod.yml pull
docker compose -f docker-compose.yml -f docker-compose.prod.yml up -d --remove-orphans
```

Database migrations are baked into the `go` image and run when it starts. To pin a release, set `OWNWAVE_IMAGE_TAG` to its version (for example `0.1.0`, see [Releases](https://github.com/FelixClements/OwnWave/releases)); to roll back, set it to an earlier version or commit SHA, and run the same two commands. Migrations are not rolled back. `docker-compose.yml` only pulls. To build from source instead, add the build overlay: `docker compose -f docker-compose.yml -f docker-compose.prod.yml -f docker-compose.build.yml up -d --build --remove-orphans`.

`--remove-orphans` removes containers of services that no longer exist. Upgrading from a release that used Redis and Celery removes the `web`, `redis` and `watcher` containers. Scans that were queued in Redis are not carried over; start a new scan from the admin page if one was in progress. The unused `redis_data` volume can then be deleted with `docker volume rm <project>_redis_data`.
