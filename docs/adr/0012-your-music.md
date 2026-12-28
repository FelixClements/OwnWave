# 0012: Your music: personal playlists, saved releases and followed artists

Status: accepted, 2026-12-27. Personal playlists are built on the server (issue #186, migration 043) and in the web player (issue #187) and the Android app (issue #188). Saved releases and followed artists (#189 to #191) follow.

## Context

Playlists come from Spotify, and only admins can add them. Users want
playlists of their own, and to keep the releases and artists they care about
(roadmap, #173).

"Playlist" is a loaded word in the code. Sync, matching, library picks, "all
playlists" stations, suggestions and SoulLite all read the `playlists` table,
and each of them would do something wrong with a playlist that one user made.

A playlist is also the first thing in OwnWave that several devices of one user
change at the same time, while a library scan may be deleting its songs.

## Decision

1. **A personal playlist is made by one user, seen only by that user, and holds
   library songs.** A Spotify playlist stays shared and managed by admins.
2. **It has its own tables**, `personal_playlists` and
   `personal_playlist_entries`, so nothing that reads `playlists` can see it.
3. **Following an artist does not look for releases outside the library.**
4. **Anybody else gets the 404 of a playlist that does not exist**, admins
   included, on every endpoint.
5. **An entry has its own id.** Moving and removing name entries, never places
   in the list, so they stay right when another device changed it. A song can
   be on a playlist twice.
6. **A move says which entry to follow, or "first".** If the entry to move is
   gone, or the one to follow, nothing moves and the client reads the playlist
   again.
7. **Songs are added together, in the order given.** Those on the playlist
   already are reported and left out, unless the client asks to add them anyway.
   A song counts as on it through any of its copies, and one that comes twice in
   a request is on it the second time. Songs that are not in the library are
   reported and left out.
8. **At most 10,000 songs on a playlist, and 1000 in one request.** An addition
   that does not fit is refused as a whole.
9. **An entry shows and plays the file that was added**, not the song's best
   copy. Liked songs and Spotify playlists do the same. A like, ban or play of it
   counts for the song as everywhere (ADR 0002).
10. **An entry goes when its file leaves the library**, also when the song has
    another copy. A moved file keeps its entries (ADR 0005).
11. **Banned songs stay on the playlist and are marked.** Clients pass over them
    (ADR 0010).
12. **Last used is when songs were last added**, or when the playlist was made.
    The list is in that order. It is there for "Add to playlist", and a playlist
    that is only played or sorted is not what the user is filling.
13. **A version tells whether the entries changed**, whoever changed them. A
    station made from a playlist (#196) and downloads (#203) need that. It says
    that something changed, not what: a client compares the entry ids.
14. **Two playlists may have the same name.** A name has 1 to 100 characters.
15. **The cover is that of the first song that has one**, of the first 50.
16. **Search finds the user's own playlists by name**, ranked as in
    [ADR 0011](0011-search-results.md). The clients decide where they show them.

## How the server does it

- **Changes to one playlist take turns.** Each starts by locking the playlist's
  row, for that user. That is also the check that it is theirs, in the
  transaction of the change.
- **Positions are numbers with room between them** (2^32). An added or moved
  entry gets a number between its neighbours, so a move writes one entry. After
  about 32 moves to the same spot there is no room left, and all entries are
  numbered again. Two entries can never have one position: the database checks.
- **A change never waits for a library scan while it holds something.** A scan
  deletes many files at once and with them their entries, in an order nobody
  knows. If a change waited for one of those while it held another, both would
  wait for ever, and Postgres would end one of them, maybe the scan. So a change
  asks for songs and entries without waiting. If one is taken, it lets go of all,
  and starts again 50 ms later. After 5 seconds it gives up with a 503.
- **The version is a counter and the number of entries.** The counter goes up
  with each change by the user. When the database deletes entries, the counter
  stays, but there are fewer: no two states share both. So deleting a file need
  not write to the playlists it was on, which would make a scan wait for them.
  `updated_at` is only for changes by the user.
- **The answer to a change also has the version just before it**
  (`previous_version`), or the present one if nothing changed. A client that had
  another version has missed something, even if it asked a moment ago. It is
  worked out from the state after the change: one revision less, and the entries
  after it without those it made and with those it removed. A scan can delete
  entries while a change is on its way, and then the two differ, as they should.
  Read at the start of the change, the version before would hide that.
- **Reading** is by page, up to 200 songs by offset, like the other lists.
  Playlist and page come from one moment, so their version belongs to the page.
- **Undo.** An addition answers with the new entries, which can be removed. A
  removal answers with what it took away as runs of songs, each with the entry
  it followed. Sending those back as an addition, with duplicates allowed, puts
  them in their old place. They are new entries. If the entry they followed is
  gone too, they go to the end: a song that is not where it was is better than a
  song that is lost.

On a copy of the live library (9527 files), with 300 playlists of 100 songs and
one of 10,000, the list of all of them takes 15 ms. Of the long one, a page
takes 20 to 23 ms, all pages one after another 1.1 s, a move 15 to 19 ms, and a
move that numbers all entries again about 150 ms. Search takes 10 to 20 ms more.

## How the web player does it

- **One place changes a playlist**: `PlaylistChanges`, one for each playlist, in
  the shell of the app. So a change, and its undo, goes on when the user leaves
  the page. It ends when the user signs out.
- **Everything asked about one playlist takes turns**, reads too. What shows is
  the last answer of the server with the waiting changes on top. So a late answer
  or two quick moves never make a song jump back. Moves of one song that still
  wait become one.
- **Before the first change of a burst the version is compared**, with a page of
  one entry. If another device changed the playlist, it is read again and the
  change is made to what is there now.
- **Each answer is compared too.** If its `previous_version` is not the version
  that was loaded, another device or a scan came in between, and the songs that
  are loaded are not those of the new version. So the loaded part is read again
  before the next change is sent, with the waiting changes still showing on top.
  In an addition of several parts, each part has to follow on the one before.
  If that reading fails, the client remembers that it is behind, and reads
  before the next page or change. Without the field, from an older server, only
  the check before a burst is left.
- **A refused change is taken back, and a message says why.** After a refusal the
  version is compared too: a move that lost its neighbour shows what is there
  now, and a change without an answer (a 502, no network) may have been made.
  A 503 or no answer also takes back the changes that waited behind it: they
  were made to an order that never was. Trying again is left to the user.
- **A move and a removal show at once.** A song that is added shows when the
  server has answered, because it alone knows what is on the playlist already
  and what has left the library. Undo of a removal, and "Add again", do show at
  once.
- **Long playlists** are read in pages of 200 while the user scrolls or drags,
  and only the rows near the screen are drawn. When the version of a page is
  another one than that of the pages before, reading starts again, at most three
  times. A song can only be moved to where the page is loaded; dragging to the
  edge scrolls and loads on.
- **"Add to playlist"** asks for the list of playlists and nothing about each.
  The answer to the addition says what was on it already. If that is everything,
  the same window asks whether to add again. If it is a part of a release, the
  rest is added and a message gives both numbers.
- **A new playlist whose songs could not be added stays**, empty and first in the
  window, so that trying again does not make a second one.
- **Undo is in the message**, for 10 seconds, longer while the pointer or the focus
  is on it, and with the key U from anywhere. It works once. If it fails, the
  message says so and offers to try again when that can help. Undo of an addition
  to a new playlist removes the songs and keeps the playlist.
- **The two kinds** have their own section on the Playlists page: "Your playlists"
  and "From Spotify". Pages, cards and the top result of a search say "Your
  playlist" or "Spotify playlist".

## How the Android app does it

The rules are the same, with the same `PlaylistChanges` and the same test cases.
What differs comes from the phone.

- **What the user does with playlists belongs to the session**, not to a screen.
  So a change, its message and its Undo outlive the page and a turn of the phone.
  They end when the session does, also when the server ends it. The API answers
  and covers that are kept on the disk are removed then too.
- **When Android ends the app** in the middle of a change, the server has made it
  or not. Nothing about it is saved, and the page reads the playlist again, so it
  never shows a change that was not made. Changes that still waited are lost, and
  so is Undo. Keeping them is part of the offline work (#201).
- **A change is sent once.** OkHttp sends a request again when its connection
  breaks, also when the server has it already. An added song would then be there
  twice. So these requests cannot be repeated, and a broken connection is a
  change without an answer: the playlist is read again.
- **The message** stands above the keyboard, the mini player and Now Playing. With
  Undo it stays for 10 seconds, or for as long as the accessibility settings of
  the phone ask for.
- **A song is dragged by its handle**, so a finger on the rest of the row scrolls.
  The handle is left of the menu button, away from the edge where the back gesture
  starts. TalkBack has "Move up", "Move down" and "Remove" on the row.
- **Android Auto** shows and resumes a personal playlist that plays, but does not
  list them.

## Considered options

- **Rows in `playlists` with an owner.** One table less, but every query on it,
  now and later, would have to leave personal ones out. One that forgets shows
  them to everyone.
- **Positions 1, 2, 3.** A move in a playlist of 10,000 would write up to 10,000
  rows.
- **Moving by index.** Two devices would move the wrong song.
- **Show the best copy.** The page of the release a user added from would then
  play another file than the playlist, and entries would change by themselves
  after a scan.
- **Move an entry to another copy when its file goes.** Kinder, but likes, bans,
  hides and history do not do it either (ADR 0002). It should come for all of
  them or none.
- **Keep removed entries for a while**, so that undo brings back the same ones.
  Every reader would have to leave them out, and something would have to clean
  them up.
- **Refuse to add when the entry to follow is gone**, as a move does. An undo
  would then fail when it is needed.
- **A trigger that writes a date to the playlist when an entry goes.** The scan
  would then lock playlists while changes lock songs.
- **Names that are unique per user.** One more way to fail, for something the
  user can see and change.

## Not planned

Shared or collaborative playlists, folders, public links and own cover pictures.

## Consequences

- A song whose file was replaced by a better one, in another folder and of
  another size, leaves personal playlists.
- A file that is added to a playlist during a scan that has just imported it
  under a new path can lose that entry: when the scan sees that the file was only
  moved, it keeps the old track and drops the new one. The entries of the old
  track stay.
- A playlist can hold a song twice without the user having asked for it, when a
  scan finds later that two files are copies.
- The cover can be out of date for as long as a browser keeps it. Clients add
  the version to its address.
