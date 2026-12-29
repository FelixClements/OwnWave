# 0010: The playback queue has a source: a station or a list

Status: accepted, 2026-12-27. Built in the web player (issues #180 and #181) and, by the same rules, in the Android app (issues #183 and #184). Similar songs after a list, 2026-12-28:
built in the web player and the Android app (issue #193).

## Context

Until now OwnWave played only stations. A song in the library, on an artist's
page or in a playlist could be looked at but not played. Stations stay the
heart of OwnWave, but a user who sees a song wants to hear it (roadmap, #172).

A station and a list of songs differ in ways a player has to know about. A
station is endless and orders itself. A list has an order the user can see,
and an end.

## Decision

1. **The queue has a source**: a station, or a list of songs such as a release,
   a playlist or the liked songs. Clicking a song plays its list from that song
   on. A search result plays only that song.
2. **Songs you queue yourself** play before the source goes on. "Add to queue"
   puts a song after the ones queued before, "Play next" puts it first.
3. **Starting another source keeps the songs you queued.** "Clear" removes them.
4. **A station refills itself and never ends. A list ends after its last song**,
   and similar songs can follow it (rules 22 to 32).
5. **A station keeps its own order**, so shuffle and "repeat all" are for lists
   only. "Repeat one" works for both.
6. **Taking a song out of the queue is not a ban, a hide or a skip.**
7. **Each device has its own queue.** Nothing is shared between devices.
8. **When nothing follows a list, it goes back to its first song after the last
   one and waits there, paused.** Play starts the list again. A shuffled list goes back to the first
   song of its shuffled order, a search result to itself.
   That is for the play button of the player. **Play on a page starts what the
   page shows now**, because the list may have more songs than when it was
   started.
9. **Shuffle takes the whole list**, also the part the page has not loaded. It
   reads the list first, page by page, and then starts.
10. **A list leaves out banned songs, unless the user picks one.** The picked
    song plays, and the list goes on without the other banned ones. Banning the
    song that plays goes on to the next. "Not in this station" only counts for
    stations: a list plays hidden songs, and does not offer the button.
11. **A list plays what its page shows, in that order.** Songs a page shows but
    the library does not have are passed over. A song that is in a list twice
    plays twice. Recently played is the exception: its rows are plays, not
    songs, so each song plays once. It plays the rows as they were when it was
    started, although the page grows while it plays.
12. **What was started last plays.** Songs that load late for something that has
    been replaced are dropped, also when it is the same list again.
13. **A queued song is not part of the source.** The source stands still while
    it plays, and goes on where it was. The song does not come back when the
    list starts again. Up next shows the queued songs apart, and only those can
    be taken out and moved.
14. **A station does not repeat a song you queued**: it leaves the song out of
    what is to come, as if the station had played it. A list still plays all of
    its songs, so a song queued from it plays twice.
15. **Going back from a queued song puts it first in the queue again.** Going
    back also leads to the queued songs that have played.
16. **In an empty player a queued song is shown and waits for Play.** After the
    last one the player is empty again. If a source is started before it has
    played, it is queued behind the song that was clicked.
17. **Shuffle belongs to the list that plays.** Switching it on mixes what is
    still to come, with the part that is not loaded. Switching it off goes on
    in the list's order after the current song. A list that is started in order
    switches it off.
18. **Repeat stays as it is set** when something else is started. "Repeat all"
    does nothing on a station and counts again for the next list. It loads the
    whole list before it starts again. A shuffled list gets a new order each
    round.
19. **"Repeat one" repeats a song that ends.** Next goes on. A song that cannot
    be played is passed over. Each time is a listen of its own.
20. **After a reload the player is as it was, paused.** That is kept on the
    device for each user, and removed when the user signs out. Songs that were
    deleted or banned since are left out.
21. **A player that stops by itself says so**, on whatever page the user is. A
    list that is over is no such case.

### Similar songs after a list

22. **When a list or a single song ends, songs that sound like it follow.** One
    setting switches that off. It is on by default and kept on the device, like
    the other settings of the player, because each device has its own queue
    (rule 7). It is in the settings, and next to the similar songs in Up next.
23. **They come after everything the user chose**: first the queued songs, then
    the list, then similar songs. Songs that were only queued, in an empty
    player, have no list, and nothing follows them.
24. **They are not part of the list.** Shuffle and "repeat all" leave them alone.
    What plays then is called "Similar to" and the name of the list, or the
    title of a song that was found by search. It links to the page of the list.
    **Play on that page starts the list**, as when something else plays. The
    play button of the player goes on with the similar song. Previous goes from
    the first similar song back to the last song of the list, and Next on again.
25. **With repeat on nothing follows and nothing is asked for.** Repeat can
    change at any time. "Repeat all" switched on while similar songs play starts
    the list again after the current song, without the queued songs and the
    similar ones. "Repeat one" repeats the similar song, and Next goes on with
    similar songs. On the last song of a list with "repeat one", Next ends the
    list.
26. **They are asked for once the last song of the list counts as played**
    (after 30 seconds, or half of it) and no queued song waits. A list that
    nobody hears to its end costs no request, and the next song can be loaded
    and faded in. If the song ends before that, because the user pressed Next,
    they are asked for then. While they play, more are asked for when 2 are
    left.
27. **They go by the last 5 songs that counted as played** since the list was
    started, queued and similar ones too. If none did, by the last song that
    made a sound. If none made a sound, nothing follows.
28. **Left out are all songs of the list**, also those that were not played or are
    banned, the queued songs, and the similar songs so far. The server takes
    11,000. If there are more, those that are to come and those that played last
    count. The server itself leaves out bans and what was heard in the last day.
29. **An answer that is no longer wanted changes nothing** (rule 12). That is so
    when something else was started, the list started again, the setting was
    switched off, or the user signed out. Songs that were queued or banned
    meanwhile are taken out of it.
30. **When there is no answer, the list ends as in rule 8.** At the end the player
    waits for an answer for at most 10 seconds. After an error it asks once more
    at the end, and not again, so a list costs at most 2 requests. "No songs" is
    an answer, and is not asked again. While similar songs play and 2 or fewer
    are left, each song asks once, because each is a new song to go by. The next
    list that ends asks as if nothing had happened.
    The end of a list is silent, whatever the reason. **Once similar songs have
    played, the player says why it stops** (rule 21): the music went on by
    itself, so the user does not expect it to end.
31. **Switching the setting off takes away the similar songs that are to come.**
    One that plays is the last, and then the list ends as in rule 8. Switching it
    on asks for new ones.
32. **They are listens of their own type**, `similar`, without an id, and no plays
    of a station. The songs of the list keep theirs.

### A station from a song

33. **Start station makes the station of a song, or takes the one there is, and
    plays it** ([ADR 0013](0013-stations-from-a-song.md)). It is in the menu of
    every song and in Now Playing. While similar songs play it is called "Make
    it a station" there.
34. **A song that plays already plays on without a break** and is the first of
    its station. Its listen stays that of the source it was started from. A
    paused song goes on from its place. Queued songs stay (rule 3).
35. **What played goes on until the station can start**, and when it cannot. The
    server says why a song has no station, and the player shows that text as it
    is. If something else is started meanwhile, that plays (rule 12), and the
    station is made all the same.

### A station from a playlist

36. **Start station on the page of a personal playlist** makes its station or takes
    the one there is, and plays it from its own queue. Play and Shuffle next to it
    play the playlist. The song that plays does not play on into it: a station that
    mixes many songs has no first one.
37. **A station whose playlist is empty or gone stops after the songs that are
    already in the queue**, and the player says so, as for any station that gives no
    more songs.

## Considered options

- **Stop at the end and keep the last song.** Play would then replay one song,
  or do nothing.
- **Start the list again by itself.** That is "repeat all", which the user
  should choose.
- **Shuffle only what is loaded.** Fast, but shuffling 2000 liked songs would
  only ever play the 100 newest.
- **Shuffle on the server.** A list of 2000 songs is 10 requests of 200, which
  is fine without a change to the API.
- **Keep banned songs in a list the user starts.** "Never play" would then not
  mean never.
- **Play a queued song from an empty player at once.** "Add to queue" would then
  sometimes start music and sometimes not.
- **One line of songs, with the queued ones put in.** Then shuffle, "repeat all"
  and a refill each have to know which songs are not theirs.
- **Move and take out the songs of the source too.** A station would refill what
  was taken out, and a list would no longer be what its page shows.
- **Ask for similar songs when a list starts.** Up next would show them earlier,
  but most lists are not heard to their end, and they would go by a song that
  may not have been played.
- **Play a station after the list.** It would be on the station lists without the
  user having made it, and goes by one song only.
- **Shuffle the similar songs too.** They come in an order that keeps artists
  apart, and shuffle is about the list.
- **Say so when no similar songs were found.** The user asked for nothing, and a
  list that ends is not a fault. Up next says it to those who look.
- **Keep the setting with the user, on the server.** A phone in a car and a
  computer at work do not want the same, and the API would need a place for it.
- **Keep the queue on the server**, so that devices share it. More to build and
  to keep in step, and nobody has asked for it.

## How the web player does it

- **Listens** say what they were played from: `station`, `artist`, `playlist`,
  `personal_playlist` and `release` with an id, `liked`, `library` and `search` without. Recently played counts
  as `library`, because the API names no value for it. The history gets a
  station only from a station's songs.
- **Pages.** The queue asks for the next page, up to 200 songs, when 2 songs are
  left. It asks by position, so when songs are added or removed meanwhile, one
  may be missed, but none plays twice. A page without a new row ends the list.
- **A page that fails** is asked for again at each following song. When the
  songs run out, the player stops and says so, and Play asks again.
- **One stream request per click.** The server allows 60 a minute. The next song
  of a list is loaded only after 3 seconds, so clicking through a list costs no
  more than the songs clicked. A station still loads it at once. After a change
  to the queue the right next song is loaded at once, and changes that follow
  within 3 seconds cost one more request together.
- **"Repeat one"** plays the loaded song again, without a request and without a
  crossfade.
- **Shuffle switched on** in a list that is partly loaded mixes what is there at
  once, and mixes in the rest when it has been read, in pages of 200. If that
  fails the player says that only a part is shuffled.
- **Songs that cannot be played** are passed over. A list stops after 3 in a
  row, or else a missing music folder would run through the whole list.
- **When a song does not come, the player asks the server why** (issue #231),
  because an audio element keeps the answer to itself. That is one more stream
  request, also when nothing arrives for 5 seconds: browsers try on for long
  without a word. A 4xx or a 500 is about the song, so it is passed over. No answer, a
  429, a 502 to 504 and a page are not: then the player stops, says so, and Play
  goes on at the same place. If the server has the song, it is loaded once more.
- **A next song that could not be loaded ahead** gets a second try 15 seconds before its
  turn and one more when it is due. No crossfade begins into a song that is not there.
- **An artist or a release that was found by search** is a list whose songs are
  not read yet. They are read when it is played, by the same rule as the next
  page of a list, so a late answer never replaces what was started meanwhile.
- **Marking.** One row of a list is marked as playing: the row that plays, or
  the first with that song when something else plays it.

- **What is kept** is one entry in the browser's storage: up to 2000 songs of the
  source (100 of them before the current one, about 200 bytes each), the queued
  songs, the position, and how to read the next pages. The rest of a longer list
  is read again. A shuffled one plays only what is kept. It is written a second
  after a change and when the page is hidden or closed, not while a song plays
  on. The way back to queued songs that have played is not kept.
- **Two tabs**: the one that changed something last is kept. Signing out in one
  removes it, and the other stops writing and shows the login page. When somebody
  signs in, the other tabs show that user too: they share the session.
- **After a reload** nothing is streamed or counted until Play. The current song
  and the bans are checked at once, other songs that are gone are passed over.
- **The song menu** is one component for every row. A new entry goes in one place.
- **Similar songs** stand behind the list in the engine's line of songs, with
  their number kept apart. So preloading, crossfade, going back and songs that
  cannot be played work as in a list, and the limit of 3 in a row counts for
  both.
- **The setting** is in the browser's storage with the others (`playOn` in
  `ownwave.settings`), for all users of that browser.
- **Stored with the queue** are the similar songs, at most 100 of them before the
  current one, and the songs they go by. They are in a field of their own. An
  older version, such as a tab that was not loaded again, does not know it and
  shows the list at its last song. If a similar song was put in the queue, that
  version starts with an empty player, as it does with other kinds of lists it
  does not know.
- **A list of more than 2000 songs** is not stored whole. After a reload the songs
  that were cut off can come back as similar ones, unless the server leaves them
  out.
- **When the end is reached and the answer is not here**, the last song stays on
  the screen, as while a list waits for its next page. In a tab in the background
  the wait can take a little longer than 10 seconds, because browsers slow down
  timers there.
- **Start station** says "Starting the station…" after 0.7 seconds. The same song
  pressed again meanwhile does nothing. The button in Now Playing stays where it
  is and keeps the focus.
- **A screen reader** hears when the similar songs begin.

## How the Android app does it

The rules are the same. What differs comes from the service, which plays without
a screen and can be killed at any time.

- **The service reads the list.** The screen hands over the part it has loaded,
  inside the app's process: a media controller carries at most about 1 MB. Only
  the app itself can start any list, and a car host those of the user
  ([ADR 0012](0012-your-music.md#android-auto)). Other trusted controllers have
  stations, and show and control a list.
- **The player holds a part of the list**, about 150 songs around the current
  one, and gets more as it gets near either end.
- **Resuming.** Android can kill the app, and then a headset, the notification
  or Android Auto starts it again. The saved song plays at once at its position,
  without waiting for the server, and the rest is read while it plays. Saved are
  the source, the song and its row, its place, the row the user picked, and the
  seed of a shuffled order: not the songs. The position is saved every 10
  seconds.
- **A list that changed since** goes on after the row that played. That row is
  looked for from 50 places before its old place on, in at most 5 pages. If it
  is gone, the list goes on from the old place. A song that was banned since is
  skipped.
- **A shuffled list keeps its order**, also after it was resumed: the order is
  computed from the seed and the row. New songs get a place in between.
- **A list that is over** is saved as such, so Play on a page also starts what
  the page shows after Android has ended the app. The play buttons of the mini
  player, Now Playing, the notification and a headset start the old list again.
- **"Play OwnWave"** goes on with what played last. A list goes on at its song
  and position, a station starts as before. Any other request searches stations.
- **Next on the last song** does nothing with the setting off. The song plays to
  its end, and then the list goes back to its first song. If similar songs can
  follow, Next is offered everywhere, in the notification, on a headset and in a
  car too, and asks for them.
- **An older app** that finds a saved list, or a kind of list it does not know,
  has nothing to resume. One from before the similar songs finds the list at its
  last song, from its start.
- **A play button with nothing saved** starts the station heard last. Android
  ends an app whose service does not show a notification within seconds, so the
  service shows one at once, whatever the server does. It asks for the station
  for at most 8 seconds. If there is none, or nobody is signed in, the service
  ends, and so does the notification.
- **Signing out removes what is saved**: the token, the song, the queue, the
  recent searches, and the answers and covers that are kept to load faster. That
  belongs to the session and not to the page that asked,
  so it also happens when the server ends the session, and it is done before
  another user is signed in.
- **Queued songs** are kept in the service, apart from the player's line of
  songs, which follows them. Each has a key of its own, so taking one out, moving
  it or playing it always means that one, also when a song is queued twice. One
  that was skipped to but never made a sound goes back to the front when
  something else is started.
- **What is saved for the queue** is a file of its own: the queued songs and
  repeat, written only when they change. Shuffle is part of the source: its seed,
  and the row and place it was switched on at. A queued song that is saved as
  playing is not also saved as waiting.
  When the last queued song ends an otherwise empty player, that song stays saved,
  from its start: a headset that starts the app needs something to play.
- **When the app is opened** with an empty player, it shows what is saved,
  paused. Nothing is streamed until Play. Bans are checked once then.
- **Shuffle switched on** shows at once, but the old order goes on until the list
  is read. If that fails it is off again, and the app says so.
- **"Repeat all"** puts one more round behind the list, because the player holds
  only a part of it. A shuffled round does not start with the song that just
  played. **"Repeat one"** is the player's own: it plays the song it has loaded.
  A song that ends within half a second counts as one that cannot be played.
- **The next song** waits 3 seconds after a change to the queue before it loads,
  also on a station, unless it was loaded already.
- **Notification, Bluetooth and Android Auto** show the changed queue and skip in
  it. They cannot switch shuffle or repeat, and cannot change the queue: that is
  for the app's own pages, where the user sees what it does. A controller that
  tries is refused.
- **A station with songs that cannot be played** stops after 3 in a row, like a
  list. One that has nothing left and gets no answer pauses, and Play asks again.
- **A player that stops by itself** says so in the open app. Without the app on
  the screen Android shows no such text, only the paused notification.
- **Similar songs** stand behind the list in the player's line of songs, and have
  their own source there. The round that "repeat all" puts behind the list and
  similar songs are never both there: what changes repeat or the setting takes
  the others out first.
- **To leave out the whole list** the service needs its ids, and the player holds
  only a part of it. If the list was started or resumed in the middle, the
  service reads it once more from the top before it asks, in pages of 200. That
  is one request for most lists, 15 for 3000 songs, and at most 55. It happens
  while the last song plays. If a page fails, that counts as a request for
  similar songs that failed (rule 30), and the second try goes on from that
  page.
- **While it waits at the end** the last song stays, and controllers see a player
  that is loading. So the service stays in the foreground, and the notification
  keeps its buttons: Pause ends the wait. The player itself has ended and lets
  the phone sleep, so the service holds a wake lock of its own, for at most 12
  seconds. It also answers in Doze.
- **What is saved of the similar songs** is with the queue: those to come and up
  to 50 before them, written when they change. With the position are the current
  one, and the songs that counted. The fields of a list still describe it, at
  its last song. Both are written when an answer arrives, so an app that is
  ended just after that does not ask again.
- **After Android ended the app** a similar song goes on at its position, and one
  that was waited for is asked for again when Play is pressed. A song that was
  playing on in its new station (rule 34) counts for the station then.
- **The setting** is on the device with those for the quality, and stays when the
  user signs out.
- **Start station** is a command to the service that only the app itself may
  send. The station is made and started also when the page or the app is left
  meanwhile. The request is never sent twice by itself. After 10 seconds without
  an answer the app says so, and trying again finds the station if it was made.
- **A song that plays on in its station** stays the item the player has loaded.
  Only the songs around it are replaced, and its source in the notification and
  in Now Playing.
- **A car** gets new stations in its list at once. What it can start is the same as
  before: a saved release, a playlist or the liked songs go on with similar songs,
  and its search still finds only stations.

## Consequences

- Starting something else always replaces the source. There is no way back to
  where the old one was.
- Music no longer stops by itself at the end of a list. Who wants that switches
  the setting off once on each device.
- An older app that finds a saved source of the type `similar` has nothing to
  resume. The server takes that type since issue #192.
- Shuffling a very long list takes a moment before the first song.
- Songs that are added to a list while it plays are only heard if they come
  after the part that is loaded.
- Releases (issue #182) are a list like the others: in the order of their page,
  disc by disc.
- Personal playlists (issues #187 and #188) are a list too, but one that the user changes
  while it plays. **What plays keeps the order it was started with**: a song that
  is moved, added or removed on the page is not moved, added or removed in the
  player. While the list plays or is paused part-way, Play goes on with it.
  Shuffle, or a press on another song, starts what the page shows.
  The part that is not loaded yet is read by position when it is its turn.
  Changes there are heard. A song may be missed then, but no entry plays twice.
  If the playlist is deleted, the list ends after the songs that are loaded, and
  no message says so.
