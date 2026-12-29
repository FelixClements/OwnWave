# OwnWave

A self-hosted music server that scans a music library, works out each song's genre and builds radio-style stations and playlists from it.

## Language

### Library

**Release**:
One published album or single as a whole, identified by its MusicBrainz release when known, otherwise by its folder and album title.
_Avoid_: album (when the release is meant), record

**Compilation**:
A release whose songs come from several artists, such as a "Various Artists" album.
_Avoid_: sampler, mix (unless it is a DJ mix)

**Artist**:
Someone credited on at least one song, identified by name regardless of case and accents. Two artists who share a name count as one, and a band name such as "Earth, Wind & Fire" is one artist.
_Avoid_: performer, credit (when one artist is meant)

**Main genres** (of an artist):
The genres that at least 20% of the artist's songs have as their genre, at most three.
_Avoid_: artist genres (that is a weak source)

**Joint credit**:
A song's artist line that names several artists, such as "Virtua; Akraa" or "A feat. B". The song belongs to each of them.
_Avoid_: collaboration, multi-artist

**Saved release**:
A release one user keeps in their library, as long as it takes. Nobody else sees that, not even an admin. When a scan files its songs under another release, the save goes along.
_Avoid_: favorite, liked release (likes are for songs), saved album

**Followed artist**:
An artist one user wants to hear new songs of. It is about songs in the library: nothing outside it is looked up. Nobody else sees who follows whom. An artist without songs stays for as long as someone follows them.
_Avoid_: subscribed artist, favorite artist

### Stations

**Artist station**:
A personal station a user starts from one artist, at most one per artist. It plays every song the artist is credited on and, unless switched off, similar songs.
_Avoid_: artist radio, artist mix, seed station

**Song station**:
A personal station a user starts from one song, at most one per song. It plays that song first and then up to fifty similar songs. It goes on without the song when that leaves the library.
_Avoid_: song radio, track station, seed station, similar track

**Playlist station**:
A personal station a user starts from one of their personal playlists, at most one per playlist. It plays the songs on it as they are now and, unless switched off, similar songs. It is deleted with the playlist.
_Avoid_: playlist radio, playlist mix, station from playlists (that is one of Spotify playlists)

**Daily station**:
A personal station that OwnWave makes for one user and renews every day: a daily mix or Rediscover. Nobody can change or delete it, and nobody else sees it.
_Avoid_: generated station, auto station (that is a genre station)

**Daily mix**:
A daily station of one genre: songs the user likes, and songs like those that they have not heard on OwnWave. A user has at most six.
_Avoid_: genre mix, your mix, made for you (that is what a screen may call the section)

**Rediscover**:
A daily station of up to 100 songs that the user gave a **like** and has not heard for 60 days, the one from longest ago first. It is only there with at least 15 of them.
_Avoid_: rediscovery, forgotten songs, throwback, daily mix (that is of one genre)

**Similar song**:
A library song that sounds like the artist's songs but does not credit the artist (on an artist station), that sounds like the songs on a playlist and is not on it (on a playlist station), or that sounds like the song a station starts from or the last songs that played.
_Avoid_: library pick (that is a playlist's), recommendation, related song

### Home

**Home**:
The first page of the web player and the Android app, for one user. The server decides what is on it.
_Avoid_: dashboard, feed, start page

**Section**:
A group of cards on Home with a type and a title, such as Made for you. One without anything to show is left out.
_Avoid_: shelf, carousel, row

**Jump back in**:
The section with what the user last played from: stations, releases, playlists and artists. A **daily station** is not in it.
_Avoid_: recently played (those are songs), continue listening

**Stations to try**:
The section with artists the user listens to often and has no **artist station** of. Choosing one starts it.
_Avoid_: recommended, suggested stations (those are an admin's, of Spotify playlists)

**New in your library**:
The section with releases that came into the library in the last 30 days, by the dates of their songs.
_Avoid_: new releases (that would be by the date of the release), recently added

### Taste

**Liking**:
How much one user likes a song, worked out from their like, the times they heard it to its end, and their skips. Older ones count for less, and any copy of the song counts. Only daily mixes go by it. A **like** is the heart the user presses, and one part of it.
_Avoid_: score, rating, affinity

### Playlists

**Spotify playlist**:
A playlist on Spotify that an admin added. Everyone sees it, stations can be built from it, and it follows Spotify: songs it lists need not be in the library.
_Avoid_: playlist (when a personal one could be meant), shared playlist

**Personal playlist**:
A playlist one user made from library songs. Nobody else sees it, not even an admin, and nothing that works with Spotify playlists knows of it.
_Avoid_: private playlist, custom playlist, user playlist

**Entry** (of a personal playlist):
One place on it, with a song. A song that was added twice has two entries.
_Avoid_: item (that is a Spotify playlist's), track, row

**Last used** (of a personal playlist):
When songs were last added to it, or when it was made. Playing, sorting and renaming it do not count.
_Avoid_: last changed, recently played

### Playback

**Queue**:
The songs a device plays one after another: first the queued songs, then the rest of the source. Each device has its own.
_Avoid_: up next (that is the part still to come), playlist

**Source** (of the queue):
What the user started: a station, or a list. The player shows its name, and while similar songs play after a list, what they are similar to.
_Avoid_: context, origin, outside source (that gives genres)

**List**:
Songs in a fixed order with an end, such as a playlist, an artist's songs or the liked songs. It ends after its last song, unlike a station. Similar songs can follow it, but are not part of it.
_Avoid_: collection, playlist (that is one kind of list)

**Queued song**:
A song the user put in the queue. It plays before the source goes on, and stays when another source is started.
_Avoid_: up next, manual queue

### Search

**Match rank**:
How well something fits the text of a search, from 0 (its name is the text) to 4 (only with a typo). It is comparable between songs, artists, releases and stations.
_Avoid_: score, relevance

**Top result**:
The one result with the best match rank of any kind. On a tie a station goes first, then a personal playlist, an artist, a release and a song. It is never a banned song.
_Avoid_: best match, featured result

**Recent search**:
A text the user searched for on this device and used: they pressed Enter or one of its results. A pause while typing is none.
_Avoid_: search history (the history counts songs)

### Listening

**Listen**:
One time a user played a song: when it started, how many seconds were really heard, how it ended and what it was played from. A song on repeat is a new listen each time.
_Avoid_: play (that is what the history counts, from 30 seconds or half the song), stream, scrobble

**Skip**:
A listen that ended because the user went to the next song or removed this one before 30 seconds or half the song, whichever is shorter, had been heard. Going back, starting something else or stopping is not a skip.
_Avoid_: dislike, next (that is the button)

**Late play**:
A play that a phone reports afterwards, because it was offline. It counts from when the song was played, and once however often it is sent.
_Avoid_: offline play, delayed play

### Offline

**Outbox**:
What the user did on a phone that the server does not know yet: likes, bans, songs hidden on a station, plays and listens. It is sent in order, belongs to one user on one server, and goes when the user signs out.
_Avoid_: queue (that is what plays next), sync, pending changes

**Download**:
A whole song that an app keeps to play without a connection, as the original or in one of the stream qualities. It is of one file, so a better copy of the song changes nothing about it.
_Avoid_: offline copy (a copy is another file of the song), cached song

**Downloaded song**:
A song that some list wants on this phone, with its download when that is here. It is kept once, however many lists have it.
_Avoid_: saved song (saving is for releases)

**Downloaded station**, **Downloaded list**:
A station, or a release, a playlist or the liked songs, that the user keeps on this phone. Of a station it is the next songs, 100 unless set otherwise, and of a list all of them. It is kept up to date.
_Avoid_: offline station, synced playlist

**Turn** (on a downloaded station):
That a song began to sound on this station on this phone, also when it was skipped. Without a connection songs that had no turn come first. Only a song that also counts as played is exchanged for a new one.
_Avoid_: heard mark, played flag

**Refresh** (of a downloaded station or list):
Bringing it to what the server has now, once a day and after a change. Songs not played yet stay on a station.
_Avoid_: sync, reload (that is a page)

**Offline** (of the app):
The app cannot or may not ask the server, and goes on with its downloads. It has a reason: no connection, the server is away, the app is not allowed on the home network, or "Only downloads" is on.
_Avoid_: disconnected, airplane mode (that is one cause of it)

**Server away**:
The phone has a network, and no answer of OwnWave comes through it: it is refused, nothing comes back, or something in front of the server answers.
_Avoid_: server down (it may only be out of reach)

**Not allowed on the home network**:
The server is at an address in the home network, and Android 17 or newer keeps the app from it because the user has not given the permission for it. It looks like a server that is away, but the user can end it.
_Avoid_: blocked, server away (that is when nobody knows more)

**Only downloads**:
The switch with which the user keeps the app offline, to save data. Likes, plays and new downloads are still sent and fetched.
_Avoid_: offline mode, data saver

**Ended session**:
The server no longer knows the sign-in of this phone. It is not offline and not signed out: downloads play on, what waits in the outbox stays, and the app asks to sign in again.
_Avoid_: logged out, expired user

**Part**:
The beginning of a download that is not finished. It never plays.
_Avoid_: chunk, half download

**Version** (of a download):
What a download was made from. It becomes another one when the song would sound different if it were downloaded again, and not when only its tags or its place in the music folder changed.
_Avoid_: ETag (that names the exact bytes, to go on with a part), revision

### Genres

**Genre**:
A broad kind of music a listener would pick a station by, such as House, Techno, Pop or Metal. Every style belongs to exactly one genre.
_Avoid_: station genre, family, category

**Style**:
A narrower kind of music within one genre, such as Deep House under House or Black Metal under Metal.
_Avoid_: subgenre, substyle

**Genre station**:
A shared station OwnWave makes for a genre once enough songs have it as their genre (shown from 25 songs, hidden below 20). It plays every such song of the library; unsure songs are on none.
_Avoid_: auto station, library station

**Style station**:
A genre station for a style: it plays every song whose style is that style, under the same threshold. It is listed on its genre's page, after the genre's own station. Songs with a genre but no style are only on the genre station.
_Avoid_: substation, sub-genre station

**Main genres** (of a station):
For a station of chosen playlists with no genres of its own: the genres that at least 20% of its songs have as their genre, at most three. The station is listed under them on genre tiles and pages, after the genre's own station, and found by them in search.
_Avoid_: inferred genres, auto genres

**Fence**:
The set of genres a song may still end up in, narrowed by weak hints such as a broad tag. Nothing outside a song's fence can become its genre.
_Avoid_: constraint, filter, allowed genres

**Genre tag**:
The genre text written in a music file's own tags, such as "Techno" or "Pop/Rock".
_Avoid_: file genre, ID3 genre

**Broad tag**:
A genre tag that names only a wide area (such as "Electronic", "Pop/Rock" or "Dance") and does not pick out a single genre.
_Avoid_: generic tag

**Correction**:
An admin's choice of genre for one song, for all songs of a release, or for all of an artist's songs. It beats every other source; the most specific one wins.
_Avoid_: override, manual genre

**Trusted label**:
A genre known well enough to teach the classifier: a correction, or a genre tag that names exactly one genre. Broad tags and untagged songs are never trusted labels.
_Avoid_: ground truth, training tag

**Strong source**:
A source that names one specific genre or style for a song: a correction, a specific genre tag, a Discogs style, or a MusicBrainz recording or album genre.
_Avoid_: primary source, authoritative source

**Weak source**:
A source that only narrows a song's fence and never picks its genre: a broad tag, the artist's genres, or Last.fm tags.
_Avoid_: hint, secondary source

**Outside source**:
A web service whose genres are looked up by ID only and cached: MusicBrainz, Discogs and Last.fm. Each can be switched off, and Discogs and Last.fm need a key; the admin "Outside sources" page overrides the server's environment for both.
_Avoid_: external API, provider, online source

**Classifier**:
The part that guesses a song's genre from how it sounds, by comparing it with similar-sounding songs that have trusted labels. It only decides when no strong source does.
_Avoid_: audio model, AI, genre model

**Release lean**:
A song with no strong source takes the genre that at least 70% of its release's decided songs share, if that genre is inside its fence. Compilations never lean.
_Avoid_: album vote, album genre

**Unsure song**:
A song whose sources do not agree well enough to pick a genre. It joins no genre station until an admin reviews it.
_Avoid_: unknown, unclassified
