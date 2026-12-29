# 0014: Android offline: downloads, and reports that come late

Status: accepted, built, 2026-12-29. Decisions 1 to 4 are those of issue #175.
Built in five steps: the server's part (issue #200, migration 046), the outbox
of the Android app (issue #201), its downloads (issue #202), stations and lists
to download (issue #203), and an app that works without a connection (issue
#204).

## Context

The Android app only streams. Without a connection nothing plays, and plays and
likes were lost before the outbox. Two things on the server stood in the way of downloads:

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

## Decisions for the outbox (#201)

O1. **There is one way out.** Likes, bans, "Not in this station", plays and listens
    of every page, the notification, a headset and Android Auto go through the
    outbox, also online. So do un-like, "Allow again" and "Bring back": else an
    undo could arrive before what it undoes. Online an entry is sent at once.

O2. **An entry is on the disk before it is sent, and goes after a final answer.**
    It keeps its id, so a report that is sent twice counts once. A like, ban or hide
    that comes twice changes nothing, except that the song moves to the top of the
    liked or banned songs.

O3. **Order is by entry, first to last, by one sender.** Of several changes of the
    same thing of the same song only the last is sent, but one that is being sent
    stays as it is. Listens are the exception: they carry their own time and
    nothing depends on when they come, so all that wait go together, up to 100.
    The order is that of a file: the phone does not know which files are copies of
    one song.

O4. **What an answer means** is in `data/Answers.kt`, for the downloads of #202 too.
    | Answer | What the phone does |
    | --- | --- |
    | 204, or a 2xx with JSON | done |
    | 4xx, also 408 | drops the entry and goes on. After three in a row it pauses, because of the edge proxy |
    | 401 | stops after this one request; the entries stay |
    | 429, or 503 with `Retry-After` | waits so long, at most a day, also after a restart. A senseless value is a pause of our own |
    | other 5xx | goes on without what is about the same song. After three in a row it pauses |
    | none, a redirect, or a page | pauses |

    Pauses grow from 10 seconds to an hour, each cut by up to half at random. A new
    network, and opening the app, end them, but not a wait that the server asked for.

O5. **An entry that got a 500 for a week is given up.** A like of a song that is no
    longer in the library gets a 500 each time. Listens that fail are sent in
    smaller and smaller batches, so that one of them does not hold the others.

O6. **Late plays go only to a server that knows them.** The app asks with an empty
    `/api/downloads/check` before it sends one. It believes a yes for ten minutes,
    because a server can be rolled back, and a no for a day, because that is a 4xx.
    - A play of the last minute is sent without asking, so on an old server it
      counts now, as always.
    - On an old server late plays wait for its update, for up to 90 days. They hold
      nothing back and wake nobody.
    - One that an old server may have counted already is dropped.

O7. **Entries belong to a user at an address.** Another user, another server and
    the same user at another address of the same server do not send them: the phone
    cannot tell that two addresses are one server. A request carries its session,
    and is not sent when somebody else is signed in by then.
    - After a 401 they wait until the same user signs in again at the same address.
    - Signing out by hand sends them for up to 5 seconds, and then drops them.
    - After 90 days they go. The phone's clock has to say so twice, at least an hour
      apart, because it can be wrong for a moment.

O8. **Android wakes the app with JobScheduler**, which needs no new library and is
    what Media3 uses for downloads. The job waits for a connection and is still
    known after a restart of the phone; this needs `RECEIVE_BOOT_COMPLETED`. When the
    server cannot be reached all the same, the next tries are 5, 10, 20 minutes
    later, up to 5 hours. So entries can come up to 5 hours after the phone is back
    in the network of its server, and in Doze only in the next maintenance window,
    or at the latest when the app is opened. The job does not start on a network
    without internet: there the app sends only while it runs.

O9. **They are lines in a file of their own**, in a folder that is never in a
    backup. DataStore writes everything again for each change, and a database
    brings more than this needs. A change adds a line, and lines that cannot be read
    are passed over, so a damaged file or one of a later app stops nothing. At most
    5000 entries are kept: listens go first, then plays, then what the user chose.
    When the last entry of a user is gone, nothing about them stays in the file.

O10. **What the user chose goes over every answer, where answers come in**
    (`ChosenAnswers`, an OkHttp interceptor). A song says that it is liked or banned
    as the user left it, and a banned or hidden song is not in a queue. The lists
    of liked, banned and hidden songs leave out at once what was taken back, and
    show a new one when the server has it.

O11. **The user is told only when the server refuses a choice.** The heart then
    shows the truth again. Nothing is said about a play or a listen. Settings has
    one line while something waits.

## Decisions for the downloads on Android (#202)

D1. **The app downloads by itself, and not with Media3's download service**, which
    the issue named. That one stores what it reads in pieces in a cache:
    - When a server answers a part with the whole file, Media3 skips the bytes it
      has and goes on. A song that changed halfway becomes a mix of two.
    - It knows no 204, 412 or `Retry-After`, repeats a request after a 4xx, and
      takes an answer without a length for a whole file when it ends.
    - Its service is a foreground service of the type `dataSync`. Android 15 allows
      that for 6 hours a day, and not to begin after a restart of the phone.
    So the requests are OkHttp's, the files are files, and JobScheduler wakes the
    app. The rules of the server are in one place (`FileAnswer` in `data/Answers.kt`).

D2. **Files are in the app's own storage** (`noBackupFilesDir`), not in a cache, so
    Android never removes them. No other app can read them, and nothing about them
    is in a backup or in the log. Every user at an address has a folder, as in O7.

D3. **One list says what is here.** It is a file of lines like that of the outbox
    (O9), and is in memory while the app runs. A change is one line, however many
    songs it is about, so hundreds of songs come and go at once or not at all.
    - A song has one file, and lists have songs. It goes with the last list that
      has it. One that moves from a list to another in one change keeps its file.
    - It keeps the title, the artists and the release of a song, and one cover for
      each release, for the pages of #203 and #204.
    - Each line has a checksum. The file before the last rewrite stays, and fills
      the gaps when a line is damaged. Songs whose list is lost go to a list
      "Recovered downloads" and are not removed. When nothing can be read, the
      files go too, and the user is told.

D4. **A file counts when the list says so, after its last byte.** A part is in the
    list with its `ETag` before its first byte, and every file has a name of its
    own. The bytes are written to the disk for good after each megabyte, and only
    then more follow. After a crash a part goes on from the last full megabyte, so a
    broken connection costs less than one. A file that no line names is removed.

D5. **What an answer means for a song.**
    | Answer | What the phone does |
    | --- | --- |
    | 200 with `ETag`, version and length | takes the file from its start, also when it asked for a part |
    | 206 with the same `ETag` and the right place | goes on with the part |
    | 412, 416, or a 206 that does not fit | throws the part away and starts anew |
    | 204 | asks `/api/downloads/check`. Only `gone` there removes the song |
    | 500 | this song again after 6, 12, then 24 hours |
    | 503 with `Retry-After` | this song again after that, and others meanwhile. Three long waits in a row hold all |
    | 429 | nothing for that time, also after a restart |
    | 401 | stops. What is here stays |
    | 404, 405 | the server is too old. Asked again after a day, and the outbox knows it too |
    | other 4xx | never again for this song, unless the user says so. After three in a row it pauses |
    | none, a page, a redirect, 502 | after 2 and 4 seconds, then D8 |

    OkHttp repeats nothing by itself here, so a dead connection counts as no answer.
    Downloads have their own connections, and new ones after an error: Android closes
    those of an app that leaves the screen without telling it.

D6. **Only on Wi-Fi means not on a metered network**, which a hotspot is too. A song
    that is under way stops there and goes on later. With the switch off, mobile
    data is used, but never while roaming: nobody expects that bill.

D7. **At most two songs at once, and playing goes first.** While a song is streamed
    with less than 30 seconds ahead, downloads read nothing.

D8. **From Android 14 on it is a job that the user began.** It runs with the screen
    off, in Doze and with a battery saver, and has hours instead of the 10 minutes of
    a normal job. Android allows it only when the app is on the screen, so work that
    begins without it (the daily check, or a new try after a long wait) is a normal
    job, and becomes one that the user began when the app is opened. Android 9 to 13
    have only normal jobs: 200 songs take several of them there.
    - When the server cannot be reached, the next tries are 5, 10, 20 minutes later,
      up to 5 hours. Opening the app ends that pause.
    - The notification shows how far it is and has "Pause", which lasts until
      "Resume" in Settings. Without the permission for notifications the downloads
      go on unseen. #203 asks for it at the first download.
    - Android shows an app that works for the user in its list of active apps. "Stop"
      there ends the app and forgets the job; it is planned again at the next start.

D9. **500 MB stay free.** The size of a song is known only from the answer, so it is
    looked at before the first byte and then at each megabyte. The user is told once.
    It is tried again every 3 hours, without a request while the room is missing, and
    when the app is opened.

D10. **Once a day the phone asks what changed**, for up to 500 songs at a time, and
    reads the list of banned songs, because the check says nothing about bans. A song
    that changed plays from its old file until the new one is whole. No error, old
    server or wrong clock removes anything.

D11. **A banned song loses its file at once** and stays in its lists, so it comes back
    when it is allowed again. The server's list names the file that was banned. That
    another copy of it was banned is known when the song's list is read again (#203).

D12. **The player asks by the id of the file.** If the song is here it plays that file,
    whatever quality is chosen for streaming, and asks nothing. Another copy of the
    same song has another id and is streamed: a station names the best copy, which can
    change, and a release names its own. #203 puts the new ids in its lists.
    - Whether it is the file or the stream is decided when a song is loaded, and stays
      so for its jumps: a place in one is another place in the other.
    - The checksum of the file is compared first. A damaged or missing file is streamed
      and downloaded again, and skipped when there is no connection.

D13. **Another quality is for new downloads.** What is here stays: downloading it all
    again would surprise more than a mix of qualities. A song that changes on the
    server comes in the new one.

D14. **Signing out by hand asks, and then removes the downloads.** The folder gets
    another name first, which happens at once or not at all, so a phone that is
    switched off halfway removes the rest at the next start. After a 401 they stay for the
    same user at the same address, and play on (A6). Another user does not see or play them, and can
    remove them in Settings, which says how much they take.

## Decisions for stations and lists on Android (#203)

L1. **"Played" means played on this station.** The server's order is per station, so a
    station keeps a song that was only heard elsewhere. Plays of this phone count at
    once, also those that wait in the outbox. Those of other devices come from
    `/api/history`, in one request for all stations. A song that was skipped is not
    exchanged, as on the server.

L2. **A refresh exchanges only what was played.** `/queue` is in another order at each
    request, so its answer never replaces what is here. Songs not played yet stay, in
    their order. Then come new ones of the answer, then the played ones, longest ago
    first, and the list is cut at the number.
    - When nothing was played and the station did not change, `/queue` is not asked.
    - A station with fewer songs than the number keeps all of them.
    - After its rules changed, songs that are not in the answer go. An answer with 200
      songs may be a part of the station, so without such a change a song that is
      missing in it stays, unless it is hidden there.
    - What the player has, from the current song on, keeps its file until it is through.

L3. **Without an answer a station plays from its downloads.** Songs that had no turn come
    first, in the saved order, and then those heard longest ago. A turn is a song that
    began to sound there, also when it was skipped, and is written to the list at once.
    Songs of one artist are kept three apart, by the rule of the server. A lost file
    does not count for the three songs in a row that end a station.

L4. **No answer is no network, no connection, a page, a redirect or a 5xx.** A 401, a 429
    and any other 4xx are answers. Without a network the phone does not ask. With one
    it waits 4 seconds for the first song and 15 for a refill, and only for a station
    that is downloaded. When the server answers, the station plays as if it were not
    downloaded. One that began without it goes on with the server's songs, without the
    last 50, and with those last whose play still waits in the outbox. Since #204 the app
    often knows before it asks (A1), and then waits for nothing.

L5. **One number for all stations**: 50, 100 or 200, in Settings. A number for each would
    need a control on every page, for a choice that depends on the phone and not on the
    station. A smaller one takes songs off at once, played ones first.

L6. **A list changes only by a clear and whole answer.** All pages are read first. When
    the total or the version changes between two of them, it is read again. An error,
    a page that is empty though there should be songs, or a 401 changes nothing.
    - Something is gone when the list of the server does not name it and its own
      address says 404. Then its download goes. A release that a scan made again is
      found by one of its songs.
    - Of a Spotify playlist the songs found in the library are downloaded. A song that
      is in a playlist twice is one file.

L7. **The daily refresh is part of the daily check (D10)**, so there is one wake-up. One
    request each tells for all stations, all personal and all Spotify playlists what
    changed, and only those are read.
    - Of the liked songs the first page mostly tells it all, because the last liked
      come first and the total is known. They are read to the end once a week, or when
      the total does not fit.
    - Nothing tells whether a release changed, so five are read each day, those that
      waited longest first. At most ten Spotify playlists are.
    - A list that the server refuses, or fails at with a 500, stays as it is until the
      next day, and the others go on. After three such answers in a row the round ends.
    - Ten stations with three played, 450 liked songs and ten each of both playlists and
      releases take 16 requests, half a second apart, and those of D10.

L8. **What the user does counts at once.** A like, a hide and a page that has just been read
    change the list, and it is read again 5 seconds after the last such change. A
    song that is liked while the server is away counts at once when the phone knows it
    from another list. A hidden song leaves its station and another takes its place. A
    banned one loses its file (D11) and is replaced by the next daily refresh.

L9. **Two copies of a song are two files.** The API does not tell which files are the same
    song. A list that names another copy than before gets the new one, and the old file
    goes with it. In the library of ADR 0002 at most 30% of the songs of releases are
    not the best copy, so a station of 100 and a release it draws from have less than
    one song twice. A field for it can come when somebody misses the space.

L10. **What was asked for last is downloaded first**, each list in its own order, so a
    station can play after its first songs.

L11. **The app asks before a download that takes 1 GB, or more than there is room for.** The
    size is the length times the bit rate. The originals are taken as 900 kbit/s, and
    the text says that this is rough. Songs that are here count nothing. Liked songs
    have no limit: the question is there for that. Turning a download off asks when it
    has songs.

L12. **It is all in the list of D3**: which lists, their versions, the turns and the number.
    So it belongs to one user on one server, goes when they sign out, and is written
    with the songs in one line. An app from before this one reads the list without what
    it does not know, and after the next update the lists are read again.

L13. **The mark in a row is read for that song alone**, so a finished song draws one row
    anew. The page Downloads counts a song in the size of each list that has it, and
    once in the total, and says so.

## Decisions for using the app without a connection (#204)

A1. **One place knows whether the server can be asked**, `reach/Reach.kt`. The pages, the
    player, the search and the car go by it, and `ReachInterceptor` keeps every request to
    it, so nobody waits for a server that is known to be away. It gives a reason, and the
    first of these that is true counts:
    - *No connection*: Android has had no network for one second. From one network to
      the next there is none for a moment.
    - *Sign-in ended*: the server answered 401. That is not offline, but nothing can be
      asked until the user signs in again (A6).
    - *Only downloads*: the switch (A3).
    - *Server away*: there is a network, and no answer of OwnWave comes through it.
    - *Not allowed*: the same, and a missing permission is why (A9).

A2. **One failure switches nothing over.** After it, or when an answer takes 2 seconds, the
    app asks the server something small, without the token and on a connection of its
    own (`GET /api/setup/status`, 3 seconds). When that fails twice in a row, or hangs once,
    the server is away. So the app knows after about 1 second when it is refused, and
    after 5 when nothing comes back.
    - No answer is a broken or a hanging connection, a redirect, a page, a 502, a 504
      and a 503 without `Retry-After`: an edge proxy, or a Wi-Fi with a login page. A 4xx
      and a 503 with `Retry-After` are answers. A 500 says nothing about it.
    - While it is away the same question is asked again after 10 seconds, later once a
      minute, and only while somebody uses the app: it is open, it plays, or a car
      looked at a folder in the last minute. Otherwise the next one who opens it asks. Another
      network, "Try again" and an answer to a like ask at once.
    - A server that went away again within 30 seconds has to stay for 5 seconds before
      it counts as back. A connection that comes and goes switches the app over once.
    - A VPN that comes or goes is another network. The connections of the one before
      are closed: a request on such a one would wait until it gives up.

A3. **"Only downloads" is a switch of this phone**, in Settings and on the page Downloads.
    Nothing goes out for music, covers, pages, search and a car. Still sent are the outbox,
    the daily check and new downloads, by their own rule for Wi-Fi, and signing in and
    out. A song that streams when it is switched on ends with what was loaded of it.

A4. **A page shows the downloads when it has nothing of its own.** Pages are not stored.
    - A page that is open keeps what it shows. Cards on Home that cannot play say so
      ([ADR 0015](0015-home.md#in-the-android-app)). One that opens shows what is on the
      phone: Home the stations and then the lists, the Library, Playlists, a station, a
      list, and of an artist or a release the songs that are here. Search looks through the
      downloads. The Admin pages and the genres need the server, and say so.
    - A downloaded list shows all of its songs. Those that are not here are grey and
      TalkBack says so. A tap explains it, and playback passes them over. Of a list
      that is not downloaded nothing is known, so only its songs that came with other
      lists show, or a short text.
    - One line above the player says why, the same on every page. It is said once, when
      it changes, with "Turn off" or "Sign in" where that helps.
    - What needs the server says so when it is pressed. A form keeps what was typed.
    - When the server is back only the page that is open reads again, once, and in place.
      After bans that waited, it reads after the last one.

A5. **The line of the player holds only what can play** (ADR 0010).
    - When the server goes away, what is not here leaves the line. A list keeps such
      songs in their places, and a queued one waits, so a long list with few songs
      here tries none of the others. When it is back they return behind the song that
      is next already.
    - A song that streams plays what was loaded of it. Then the next one that is here
      plays, and no try counts for the three failures that stop playback (L3).
    - A station goes on with its downloaded songs, and back online with those of the
      server (L4). One that is not downloaded plays what is in its line and here. Then
      it stops and says why. Nothing else is played instead, and it does not begin
      again by itself.
    - After a restart the queue has the songs around the last one that are here. When
      that one is not here, the next one plays.
    - The headset and the system's button without a queue play the station that was
      played last on this phone. The station of a song and similar songs need the server.

A6. **A 401 ends the session, and does not sign out.** The token goes at once and is
    never sent again, also not after a restart. What was downloaded and what waits
    stays, and downloads play on. The app asks to sign in once, over what is open, and
    then the line has the button. After the same user signs in everything goes on. When it is
    another user, playback stops first, and nothing of the one before shows. Signing out by hand
    works as before (D14).
    - An older app finds no token and shows its login page.

A7. **Search finds in the downloads what the server would find among them**, in its
    order (ADR 0011): accents, parts of words, several words, and typos when there is
    little else. The texts are prepared once, away from the main thread. Stations and
    lists are found by name. The page says that only the downloads were searched.

A8. **A car shows the downloads in the tree that it knows** (`CarDownloads`): stations
    first, then "Made for you" with the daily ones, then "Your music". Songs that are not here are left out, and so is a list with
    none here. When the server goes away or comes back, the folders that were opened
    are announced as changed. A voice request searches the downloads.

A9. **The permission for the home network is asked for when a server turns out to need it**
    (#231). An app for Android 17 gets no answer from an address in the local network
    without `ACCESS_LOCAL_NETWORK`, and nothing tells it why
    ([documentation](https://developer.android.com/privacy-and-security/local-network-permission),
    [what is local](https://developer.android.com/privacy-and-security/local-network-definition)).
    - `LocalNetwork` is asked only after the server did not answer, so a server that can
      be reached never leads to the question. It says yes when the permission is missing,
      the phone is on Wi-Fi or a cable, and the name leads to a private, link-local
      or 100.64.0.0/10 address, or to an IPv6 address of the same network. A name in
      `.local` that cannot be found counts too: asking for it needs the permission.
    - A name is looked up each time. The same one can be private at home and public
      outside. What goes through a VPN is not local, and needs nothing.
    - The app asks by itself once, with the reason first: when signing in, or when it is
      open and finds out. After that the login page and the line above the player say
      what is wrong, with "Allow". When Android does not ask any more, that leads to the
      settings of the app.
    - The player, the downloads, the outbox and a car cannot ask. For them the server is
      away: downloads play, and the pauses between two tries are the same.
    - When a server in the home network is away and the permission is missing, nobody can
      tell which of the two it is. The app says that it is not allowed, and after the
      user has allowed it, that the server is away.

## Considered and not done

- **Asking for the permission at the start, or as soon as an address looks private.** Most
  servers have a public name, and some private addresses can be reached without it.
- **Asking the server every few seconds whether it is there.** It costs battery, and a
  request that fails tells the same.
- **Android's own check of a network (`NET_CAPABILITY_VALIDATED`).** It says whether there is
  internet. A server at home can be reached without it, and away with it.
- **Keeping the answers of all pages.** They would show songs that cannot play, and be
  out of date without saying so.
- **Another download when a station cannot go on.** Nobody asked for it.

- **Media3's downloads with a data source of our own.** It would have to undo what
  D1 lists, and the files would still be pieces in a cache with a database.
- **Room or SQLite for the list.** A few thousand songs fit in memory, and it would be
  a new library. The list of 2,000 songs is read in a moment: see the pull request.
- **WorkManager.** It uses JobScheduler, and adds a database and a library for one
  job.
- **Keeping the entries after signing out by hand.** Then the phone would still
  hold what somebody heard who has left it.
- **Slots for downloads next to those for plays.** Simpler than stopping one, but
  the server would then run more transcodes than it is set to.
- **Exchanging songs that were played anywhere.** A station would lose songs that it
  has not played, and the server would send the same ones again.
- **A second daily job for the lists.** It would wake the phone twice, and could run
  before the check that says which songs are gone.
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
  and counts it now. So the app sends plays late only to a server that knows
  `/api/downloads/check` (O6).
- The time of a play and of a listen is that of the phone's clock. When that is
  wrong they are at the wrong time in the history.
- Without a server in reach a new page shows only downloads, also when the answer
  of an hour ago would have been good enough.
- `/api/setup/status` is now asked by every phone that lost the server, without a
  sign-in. It has to stay open and small.
- The transcoder's settings are part of every version. Changing them makes every
  phone download everything again.
