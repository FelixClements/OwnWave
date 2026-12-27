# 0010: The playback queue has a source: a station or a list

Status: accepted, 2026-12-27. In the web player: playing a source (decisions 1, 4 and 8 to 12, issue #180). Queued songs, repeat and the rest of shuffle follow with issue #181. The Android app follows the same rules (issues #183 and #184).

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
- **Keep the queue on the server**, so that devices share it. More to build and
  to keep in step, and nobody has asked for it.

## How the web player does it

- **Listens** say what they were played from: `station`, `artist` and `playlist`
  with an id, `liked`, `library` and `search` without. Recently played counts
  as `library`, because the API names no value for it. The history gets a
  station only from a station's songs.
- **Pages.** The queue asks for the next page, up to 200 songs, when 2 songs are
  left. It asks by position, so when songs are added or removed meanwhile, one
  may be missed, but none plays twice. A page without a new row ends the list.
- **A page that fails** is asked for again at each following song. When the
  songs run out, the player stops and says so, and Play asks again.
- **One stream request per click.** The server allows 60 a minute. The next song
  of a list is loaded only after 3 seconds, so clicking through a list costs no
  more than the songs clicked. A station still loads it at once.
- **Songs that cannot be played** are passed over. A list stops after 3 in a
  row, or else a missing music folder would run through the whole list.
- **Marking.** One row of a list is marked as playing: the row that plays, or
  the first with that song when something else plays it.

## Consequences

- Starting something else always replaces the source. There is no way back to
  where the old one was.
- Shuffling a very long list takes a moment before the first song.
- Songs that are added to a list while it plays are only heard if they come
  after the part that is loaded.
- Releases (issue #182) and personal playlists (issue #187) are further lists and
  need no new rules.
