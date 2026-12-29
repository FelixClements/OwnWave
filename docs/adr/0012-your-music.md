# 0012: Your music: personal playlists, saved releases and followed artists

Status: accepted, 2026-12-27. Personal playlists are built on the server (issue #186, migration 043) and in the web player (issue #187) and the Android app (issue #188). Saved releases and followed artists are built on the server (issue #189, migration 044) and in the web player (issue #190) and the Android app (issue #191), which also has it all in Android Auto.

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
3. **Following an artist does not look for releases outside the library.** The
   rest about saves and follows is [below](#saved-releases-and-followed-artists).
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

## Saved releases and followed artists

### Decision

1. **A save and a follow are private**, like a personal playlist: to anybody
   else, admins included, no answer of any endpoint depends on them.
2. **On and off are idempotent**, so a repeated request or a second device does no
   harm. A second save keeps the first date. Taking off always succeeds,
   also for something that has left the library or never was there. Saving or
   following something that is not there is a 404.
3. **The lists come whole**, newest first, and by id when the dates are equal, like
   the list of artists. Clients sort and filter them without asking again. They
   have what a card shows, and the number of songs is that of the page.
4. **A save belongs to the songs, not to the row in `releases`.** A scan makes a
   release again, with another id, when its files gain a MusicBrainz id or their
   folder or title changes. The save then goes along with its date.
   - **As long as the old release is there, the save stays on it.** A scan moves
     the files one by one, so for a while there are two releases. The list and the
     pages show the save on the old one until its last file has gone, and from
     that moment on the new one. There is no moment without it, and none
     with two.
   - **When only some files go elsewhere**, the save goes with them if they are more
     than half, all on one release. Otherwise it stays.
   - **When a release splits**, the save goes to the part with most of the files. It
     does not become two: nobody saved two.
   - **When two saved releases become one**, there is one save, with the older date.
   - **When all songs leave the library**, the save is kept but not listed: there is
     nothing to open or play. It is listed again, with its old date, when they
     return.
   - **A device that still has the old id** can take the save off with it.
5. **An artist whose songs have all gone stays in the list of who follows them**,
   with 0 songs, and has a page. An artist is little more than a name, and to
   unfollow one there must be something to press. To everybody else the artist does
   not exist, and once nobody follows them and no station uses them, they go.
   Songs tagged with another name have another artist ([ADR 0009](0009-artist-stations.md)),
   whom nobody follows yet.
6. **Search results and the releases on an artist's page do not say what is saved.**
   Only the page of the release or artist does. A client that needs it elsewhere
   has the whole list.

### How the server does it

- **A save remembers the files of its release**, and the MusicBrainz id, folder,
  title and album artist. Files keep their ids when they are tagged again or moved
  ([ADR 0005](0005-table-ownership.md)). So once the release is gone, the save is on
  the release that has most of its files.
- **Files can come back as new ones**: a library that was not mounted, or a tagger
  that changes and moves files at once. Then the save goes to the release with
  the same MusicBrainz id or, if it had none, with the same folder and title, or
  else to one that is newer than the save and has the same title and album artist.
- **Every reader works that out**, so no list waits for anything to run. After a
  scan `personal.SyncReleases`, a step of the pipeline, writes down where each save is
  now and which files its release has. Without that, a second change of the same
  release could not be followed. It also makes the decision about a part of the
  files, which readers leave to it. It may run in the middle of a scan: a file
  goes over only once, so more than half stays more than half.
- **A save has no foreign key to releases or tracks.** With one, the database would
  delete the save or refuse the scan. So a scan and a save never wait for each
  other either.
- **The step locks the table first** and takes nothing that others hold while they
  wait for the table. The deletion of a user holds the user and waits for the
  table, so the step leaves out users it cannot lock at once.
- **A follow locks the artist**, as an artist station does. So the artist sync either
  sees the follow and keeps the artist, or it was first, and the answer is a 404.

On a copy of the live library (8030 releases, 6499 artists), for a user with 5000
saves and 5000 follows, the list of saves takes 35 to 50 ms, about 100 ms just after a
scan made every release again, and that of follows 15 to 25 ms. For a user with 30
of each it is 6 ms and 2 ms. A release's page takes 6 ms more with 5000 saves and
1.5 ms with 30, an artist's page 0.1 ms. The step after a scan takes 75 ms with nothing
to do and 350 ms to move 5000 saves.

### Considered options

- **Identify a release by its title and artist, or its folder.** Those are what
  changes. Two editions of an album would share a save.
- **Save the songs, and show the releases they are on.** A split would give two saved
  releases, and songs that were added to a release later would not count.
- **Let the scan move the saves.** It knows best what it does to a release, but then
  Python writes a table of Go, and each scan would lock rows that users change.
- **Only the step after the scan, and lists that read the table.** A saved release
  would be missing for as long as a scan takes, which can be hours.
- **Show a release without songs**, greyed out. The title could be shown, but no
  cover, and a library that is not mounted would turn all of it grey. Artists do
  it differently because the page must stay for artist stations anyway.
- **Pages of a list on the server.** Sorting and filtering then have to be there as
  well, in every order a client wants.

### Consequences

- A release without a MusicBrainz id whose files were replaced by new ones in
  another folder **and** whose title or album artist changed at that moment is a new
  release to OwnWave. Its save is kept, but not seen again.
- A save of a release that never returns stays in the table until the user is
  deleted. It is one row.
- The date of a release (`releases.created_at`) is new when a scan makes it again. "New
  releases of the artists you follow" (#197) should go by the date of its songs.
- Who follows an artist and how many do (#194) is one look at an index.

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

### Saves, follows and the Library

- **One place turns them on and off** (`Switches`, in the shell), so a change goes on
  when the user leaves the page and ends when they sign out. It shows at once, on
  the button and in the lists.
- **For each release or artist there is one request at a time.** When it is answered,
  what the user wants by then is compared with what was sent, and only a difference
  is sent. So no request overtakes another, and it ends where the user left it
  however often they press. If the last request fails, the button goes back and a
  message says why. The page and the list are then read again, because without an
  answer it may have been done.
- **An answer from before the change does not undo it.** Reads of the list and of the
  page that are on their way are dropped, and both are read again.
- **Lists, release pages and artist pages are asked for again** whenever they are
  opened and when the user comes back to the window. That is how a change on another
  device shows.
- **The button's name for a screen reader stays the same** ("Save *title*"), and its
  state is "pressed". A name that changes as well would say the opposite. The word on
  it does change, to "Saved" or "Following".
- **Next to Follow the page says what it does not do**: nothing outside the library is
  looked up.
- **Unfollowing an artist without songs asks first**, unless the user has a station of
  them. Their page goes then, and nobody can follow them until there are songs again.
  Afterwards the user is in the list of artists. Such an artist has no Play button, and
  Start station only opens a station that is there.
- **A page or list with an old release id finds the new one.** The page's songs keep
  their ids, so the page of their artist tells which release has most of them now. From
  a list, it is the save with the same date. The page then becomes the new one, and a
  Save pressed on the old one goes there. If neither helps, the page says that the release
  was not found. `GET /api/tracks/{id}` would be the shorter way, but does not give
  the release.
- **The Library** has the tabs Liked songs, Playlists, Releases, Artists, All tracks,
  Recently played and Banned, and opens the first. The tab is in the address. All tracks
  was `/library` before: `/library?q=` still leads there, and links in stored queues are
  corrected when they are read.
- **Playlists are sorted by last used or name, releases and artists by when they were
  added or name**, each tab on its own. The choice stays in the browser, for whoever
  uses it, as it tells nothing about a user.
- **The filter text belongs to one visit of the page.** It is there again after going
  back and after a reload, but not in another tab of the Library. It is kept in the
  browser's history together with the user it is of, and not in the address, so the
  next user does not see it.
- **A filter finds names that have every word**, in any order, without looking at case,
  accents or signs: in a release's title and album artist, or an artist's name. By name,
  "The" at the start does not count, numbers go by their value, and letters with
  accents stand with those without.
- **Only the cards near the screen are drawn**, as thousands of them would make the filter
  slow and load every cover. When the card with the focus goes, the focus moves to the list.
- **An empty tab says how to fill it.** That is not what shows when nothing matches the
  filter or when the list could not be loaded.
- **Cards in search and on an artist's page have no Save button**, as they do not know
  whether it is on.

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
  so is Undo. The outbox ([ADR 0014](0014-android-offline.md)) does not take them.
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

### Saves, follows and the Library

These have the same rules as in the web player too: `Switches`, the names, the sorting
and the filter, with the same test cases. What differs:

- **When Android ends the app** in the middle of a save or a follow, the server has done
  what was asked last or not. A press that still waited for that answer is lost, and the
  app shows what the server says. Nothing about it is saved: a "save" that is sent
  hours later could undo a "take off" from another device.
- **A request is sent once**, for the same reason, and because a repeated "on" can arrive
  after an "off". This holds for everything the app changes on the server.
- **Without an answer the list is read again** before anything is said. If it was done
  after all, there is no message.
- **Sorting and the filter are in a bar at the bottom**, where the thumb is. It stays
  above the keyboard, and the lists have the rest of the screen.
- **The place in a list is a card, not a number**, with the cards that were before it. So
  the list stays where it is when something was taken off or added meanwhile. When Android
  ended the app, the place, the filter and the open page are there again, and a list of
  songs is loaded as far as it was, up to 1000.
- **An old release id finds the new release** as on the web. The page keeps the artist and
  the songs of the release with its saved state, so this also works after Android ended
  the app.
- **The bottom bar has "Playlists" as before**, with both kinds. The tab Playlists has the
  user's own, and a button that opens the others.

### Android Auto

Auto shows at most four folders at the top, and the server's tree has four. "Your music"
had to take the place of one:

```
before                          now
Stations                        Stations
Recently played                 Recently played
Genres                          Your music
Playlists                         Liked songs   (plays)
  a playlist's stations           Playlists     the user's own, by last used
                                  Releases      the saved ones, newest first
                                  Stations by playlist
                                    a playlist's stations
                                Genres
```

- **The stations by Spotify playlist moved into it.** Every station is in Stations anyway;
  Genres and Playlists only sort them. Of these two it is Playlists, because next to "Your
  music" that name would say the wrong thing, and it fits where the playlists are. It is one
  step deeper now, and its stations can be reached as before.
- **The app builds the tree**, from the lists that the Library has too. The server's tree did
  not change, so an app from before still gets its four folders.
- **A folder for each kind**, because Auto shows only the first items of a long list, and
  5000 saves would hide the playlists. So those first ones are the newest. Auto can ask for
  pages, and all pages of one visit come from one state of the list. If it asks for no
  pages, Media3 gives it what fits in 256 KB, about 430 releases.
- **A list plays as on its page**: from the first song, without banned ones, and with its
  own type and id in the listens. Playlists without songs are not shown.
- **What is known shows at once** and is read again in the background, at most every 10
  seconds. When a list changed, on this phone or elsewhere, the car is told to ask again.
  It is told as well when somebody signs in or out, and then nothing of the user before is
  left. Without a network a folder says so.
- **Only the app itself and car hosts see "Your music"**, by a package name that the system
  confirmed. Others that may browse, like notification listeners, get the server's tree. The
  cover of a personal playlist is for these two only as well, and has the version in its
  address.
- **Voice search finds stations only** ([ADR 0011](0011-search-results.md)).
- **Since issue #199 "Made for you" is at the top for who has daily stations**, and Genres
  is in "Your music" then ([ADR 0015](0015-home.md#android-auto)).

## Considered options

These are about personal playlists.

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
