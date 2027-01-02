# 0016: Playing on a Chromecast

Status: accepted, 2026-12-31. Built: the server part. The Android part is not
built yet.

## Context

The Android app should play on a TV or speaker with Google Cast. There the TV
fetches the songs itself, and the phone only says which. The TV cannot send the
`Authorization` header that the app uses, and an identity proxy in front of
OwnWave sends a request without it to a login page.

A test app was tried on a Chromecast HD on 2026-12-31, with a Pixel 10a on
Android 17. Opus, Vorbis, FLAC and MP3 played, also from servers that send no
CORS headers. It went on at the same place when it changed between the phone and
the TV. Between two songs were 0.4 to 1.2 seconds of silence.

## Decisions

1. **Google's own receiver, with Media3's `CastPlayer`.** A receiver of our own
   needs a registration with Google and a page to host, and nothing in the test
   asked for one.
2. **A cast token in the address.** `POST /api/me/cast-tokens` gives a signed-in
   app a token for `/api/cast/{token}/stream/{id}` and
   `/api/cast/{token}/tracks/{id}/cover`.
3. **It opens songs and covers, and nothing else.** An address ends up in logs and
   on the TV. So these tokens are a table of their own and not a kind of session:
   no other route knows them, and the token of a session does not work as one.
4. **It works for 24 hours, and use does not extend it.** The app sends up to 100
   songs ahead, which is about six hours. It asks for a new token in time, and the
   old one goes on working for the songs that the TV has already.
5. **It ends with the session that asked for it**: at a sign-out, a revoked device
   or a new password.
6. **`/api/cast/` is for these two routes only**, because a proxy lets that path
   through without its own login. The token is asked for outside of it.
7. **The first play waits for the whole file.** `/api/stream` sends a transcode
   while it is made, without a length, and a TV cannot go to a place in that. It
   has to when it takes over halfway through a song.
8. **Logs leave the token out**: those of the Go server, and the access and error
   logs of the `Caddyfile`.

## For the Android part

What the test showed:

- The player has no songs for a moment when another list starts, and songs that
  are added have no id until the next song begins. The service needs its own list.
- A song that cannot be played is skipped by the TV. The app hears that there was
  an error, not which, and the song after it can be announced twice.
- The app does not need the permission for the local network.
- When the TV is disconnected, playback pauses instead of going on on the phone.
- The volume buttons did nothing on this Chromecast, in other apps neither.

Not tried yet: an hour with the phone locked.
