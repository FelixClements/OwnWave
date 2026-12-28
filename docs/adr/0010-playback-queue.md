# 0010: The playback queue has a source: a station or a list

Status: accepted, 2026-12-27. Built in the web player (issues #180 and #181) and, by the same rules, in the Android app (issues #183 and #184).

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
4. **A station refills itself and never ends. A list ends after its last song.**
5. **A station keeps its own order**, so shuffle and "repeat all" are for lists
   only. "Repeat one" works for both.
6. **Taking a song out of the queue is not a ban, a hide or a skip.**
7. **Each device has its own queue.** Nothing is shared between devices.
8. **After its last song a list goes back to its first song and waits there,
   paused.** Play starts the list again. A shuffled list goes back to the first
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
21. **A player that stops by itself says so**, on whatever page the user is.

## Considered options

- **Stop at the end and keep the last song.** Play would then replay one song,
  or do nothing.
- **Go on with similar songs.** Wanted, and comes with issue #193.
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
  removes it, and the other stops writing.
- **After a reload** nothing is streamed or counted until Play. The current song
  and the bans are checked at once, other songs that are gone are passed over.
- **The song menu** is one component for every row. A new entry goes in one place.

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
- **Next on the last song** does nothing. The song plays to its end, and then the
  list goes back to its first song.
- **An older app** that finds a saved list, or a kind of list it does not know,
  has nothing to resume.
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

## Consequences

- Starting something else always replaces the source. There is no way back to
  where the old one was.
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
