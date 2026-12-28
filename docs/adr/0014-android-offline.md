# 0014: Android offline: downloads, and reports that come late

Status: accepted, in progress, 2026-12-28. Decisions 1 to 4 are those of issue
#175. Built so far: the server's part (issue #200, migration 047), which is what
this page describes. #202 adds the Android side.

## Context

The Android app only streams. Without a connection nothing plays, and plays and
likes are lost. Two things on the server stood in the way of downloads:

- `/api/stream/{id}` is made for playing. It allows 60 requests per minute per
  address, and the first request of a transcode has no length and ends like a
  finished file when the transcode fails.
- `/api/tracks/{id}/played` always used the current time, and a report that was
  sent twice counted twice.

The edge proxy bans addresses. Its public rules (CrowdSec's hub, read on
2026-12-28) count 400, 403 and 404 answers on different paths, more than 10 with
one forgiven every 10 seconds. Another rule counts GET requests whose last path
segment differs, more than 40 with two forgiven per second. A phone that fetched
`/api/stream/<id>` for a playlist would be banned by the second rule without a
single error.

## Decisions for all steps

1. **Android only.** The web player stays online only.
2. **Downloads are Opus 160 by default, and only on Wi-Fi.** Both can be changed.
3. **A phone never repeats a request that got a 4xx answer.**
4. **If two devices disagree on a like, the last one to reach the server wins.**

## Decisions for the server (#200)

5. **A download is a request of its own**, `GET /api/tracks/{id}/download`, and
   no parameter of the stream. A server from before it would ignore a parameter
   and send a stream, which can look finished when it is not. It answers an
   unknown path with a 404, and the web page is never sent under `/api`. The
   path ends in the same word for every song, which the crawl rule above needs.

6. **What a client does with an answer is told by its status**, and is written
   in `openapi.yaml`. Not ready is a 503 with `Retry-After`. A song that is gone
   is a 204, as a missing cover is. A 404 therefore only means that the server
   is too old. A download is finished when it had a 200 or 206, an `ETag` and
   all its bytes: a 204 has no `ETag`.

7. **A download waits up to 5 seconds for its file**, because apps give up on a
   silent connection after 10. A transcode that has begun goes on without the
   client, and the next request finds the file. One that waits for a slot takes
   none when the client leaves.
   When the music storage fails halfway, FFmpeg ends as if all was well, so the
   server looks for its message and throws the half file away.

8. **Playing goes first.** Downloads run at most half of the transcodes, and at
   least one. When a play finds no slot, the download that began last is stopped
   and starts again later, so plays have as many slots as without downloads, also
   when there is one in all. A play of a song that is being made for a download
   gets the sound as it is made, and that transcode then counts as a play. Files
   that are ready are not slowed down: see the figures in the pull request.

9. **Each user has a budget for downloads**, 300 requests and 5 more every
   second. It goes by user because two phones at home share an address. Parts
   and requests after a 503 count too. `Retry-After` is the time until the next
   request is allowed. (The limits by address always send 60 seconds, which is
   the longest it can take. They stay as they are for the installed apps.)

10. **The `ETag` names the bytes, the version names the sound.** They answer
    different questions, so they are two values.
    - `ETag`: may I go on with the part I have? For a transcode it is a hash of
      the file. FFmpeg writes a random number into every Ogg file, so two
      transcodes of one song differed. With its `bitexact` flags they are the
      same, so a download goes on after the cache threw the file away or the
      server was restarted. After an FFmpeg update that writes other bytes the
      hash differs, and the download starts again. For an original it is a hash
      of its size, times and inode. The change time is among them, because tag
      editors can keep the other two. An original that changes while it is sent
      ends the connection early.
    - A part is refused without `If-Range` or `If-Match` (428): it is the one
      mistake that would glue two files together without anybody noticing.

11. **A version changes when the download would sound different.** It holds the
    quality, the transcoder's setting, the gain, the size and time of the source
    file, and a hash of its sound as stored (FFmpeg's hash of the audio packets).
    | What happens | Version |
    | --- | --- |
    | New tags or cover, same sound | the same: only the hash counts |
    | Moved or renamed (it keeps its id) | the same |
    | No longer the best copy of its song | the same: a download is of a file |
    | Other audio in the file | changed |
    | Loudness measured again | changed from half a dB on; never for originals or without normalisation |
    | Another codec or bitrate for the quality | changed |
    | Another FFmpeg | the same |
    | Replaced by a file with another id, or deleted | `gone` |
    | The music folder is not mounted | the same, `there` |

12. **`POST /api/downloads/check` compares with the database first.** It takes up
    to 500 ids in one query. Only when a scan saw another size or time it reads
    the file, one at a time, and answers with a new version, so that this happens
    once. What is not known after 5 seconds is called `there`: a phone that
    keeps an old file for a day loses nothing. The work goes on for the next time.

13. **A phone deletes a download only for `gone`.** A scan that finds no music at
    all deletes no songs (ADR 0006), so an unmounted folder makes nothing `gone`.
    A scan that finds only a part of the music does delete the rest, with its
    likes and history. That was so before, and the check cannot tell it from
    songs that were really deleted.

14. **A download is not a play for the cache.** Reading a file for a download does
    not make it recent. A file that was made for a download and that nobody has
    played is the first to go once a client has it. So 200 downloads do not push
    out what others listen to, apart from the files that wait to be fetched. This
    is remembered until the server restarts. A file that is being sent can be
    removed from the cache: the open file stays readable until it has been sent.

15. **`/played` takes an id and a time**, with the rules of `listens` (#176): a
    known id counts once per user, a play may be 90 days old, and a time in the
    future becomes now. That is also the answer to a phone whose clock is ahead.
    `played_at` is the moment the play counted, not the start of the song, as for
    plays that are reported at once.

16. **A late play is never refused.** One that cannot be stored (its song is gone,
    it is too old, its id or time cannot be read) is left out with a 204, because
    a phone drops a report that gets a 4xx and repeats one that gets a 5xx. A play
    on a station that is gone is stored without the station.

17. **There is no request for many plays.** One takes a few milliseconds, no limit
    applies to it and no answer is a 4xx, so the outbox of #201 sends them one
    after the other, in order with the likes.

## Considered and not done

- **Slots for downloads next to those for plays.** Simpler than stopping one, but
  the server would then run more transcodes than it is set to.
- **A limit on downloads that are sent at once.** A connection that broke is
  noticed only after minutes, and would keep its place for so long.
- **A hash of the audio in the database.** The scan would have to read the whole
  library once. The few files that phones have and that change are read when it
  matters.
- **Waiting without an end for the file.** Phones and proxies close the
  connection, and the phone would not know why.

## Consequences

- Transcodes in the cache from before this change are other bytes than new ones.
  They stay in use, and a part of one that is made again starts over.
- When a server from before #200 gets a late play it ignores the id and the time,
  and counts it now. The app should send plays late only to a server that knows
  `/api/downloads/check`.
- The transcoder's settings are part of every version. Changing them makes every
  phone download everything again.
