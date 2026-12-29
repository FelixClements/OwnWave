# 0013: Stations made for one user, and what plays after a list

Status: accepted, 2026-12-28. Decisions 1 to 4 are those of issue #174 and hold
for its eight steps. Built so far: song stations and similar songs on the
server (issue #192, migration 045), and in the web player and the Android app
(issue #193), and on the server daily mixes (issue #194, migration 047) and
Rediscover (issue #195, migration 048), and stations from a personal playlist on the server,
in the web player and in the Android app (issue #196, migration 049). How a player
uses songs, similar songs and playlists is in [ADR 0010](0010-playback-queue.md), rules 22 to 37.

## Context

A user who likes a song wants more like it, and a list that ends leaves
silence. Artist stations ([ADR 0009](0009-artist-stations.md)) showed that the
neighbour lists of [ADR 0007](0007-incremental-picks.md) answer "what sounds
like this" well and fast. The redesign removed the "similar track" stations
that existed before (`docs/redesign/PLAN.md`). They compared audio features by
their own code, for a page of their own. This does not bring them back.

## Decisions for all steps

1. **A song station starts from one song. When a list ends, similar songs
   follow**, unless the user has switched that off.
2. **Daily mixes and Rediscover are personal stations that OwnWave makes once a
   day.** Nobody edits them.
3. **Taste comes from likes, finished listens and skips.** It shapes these new
   stations only. The order of the stations there were before does not change.
4. **The server decides what is on Home**, so that the web player and the
   Android app show the same. What that is, is in [ADR 0015](0015-home.md).

## Decisions for song stations

5. **A song station plays the song, then up to 50 songs like it.** These are
   the first 20 songs of its neighbour list, then the songs near those. It is
   always personal, for admins too, and there is one per user and song. Making
   it again, from any copy of the song, returns the one there is.
6. **No artist has more than every fourth song**, a joint credit counting for
   each of its artists, and no song is on it in two edits.
7. **The song opens the station when it is started**, and then takes its turn
   like the others.
8. **The station outlives the song and goes on playing.** It takes the song
   back when it returns.
9. **Similar songs without a station** are worked out on request, and nothing
   is stored.
10. **To clients it is a custom station with a `song`**, as an artist station
    has an `artist`: a new value of `kind` would break installed Android apps.

## Which songs

The nearest 20 come first, by similarity. Only 20 count, as on artist
stations, because some lists have grown longer for a playlist. That is not
enough for a station, so their own lists are read too. Such a song has no known
similarity to the first one, only the way to it: its similarity to a song in
between, times that song's to the first.

Ways to rank this second round were compared on a copy of the live library
(9402 songs with a list). 767 lists had grown to 80 entries or more, so there
the real similarity of many of these songs is known. "Out of order" is the
share of stations where a song comes before one that is closer to the first
song by more than 0.05.

| Score | Mean similarity | Mean over genres | Out of order | Same genre | Genres | Artists |
| --- | --- | --- | --- | --- | --- | --- |
| Best way | 0.8273 | 0.8112 | 0% | 56.2% | 4.1 | 54.0 |
| Number of ways, then best way (as artist stations do) | 0.8302 | 0.8129 | 43% | 56.7% | 4.1 | 53.9 |
| Sum of all ways | 0.8301 | 0.8128 | 45% | 56.7% | 4.1 | 54.0 |
| Best way, plus 0.02 for each further way, at most 0.1 | 0.8301 | 0.8128 | 10% | – | – | – |
| **Best way, plus 0.01 for each further way, at most 0.05** | **0.8299** | **0.8128** | **0%** | **56.6%** | **4.1** | **53.8** |

Counting the ways finds better songs, and a small bonus finds nearly all of
them while a song that is clearly closer always stays in front. How many
songs a station has does not depend on the score. These 767 songs are not an
even sample: about half of them are of one genre. The mean over genres gives
each genre the same weight, and ranks the scores the same way.

Two rules then pass over a song, and the next one takes the place:

- **An artist who has 13 of the 51 songs**, every fourth. Without this, 981 of
  9402 stations would have an artist too often to keep their songs apart. It
  costs 0.0003 of similarity.
- **A song with the title of one that is there and an artist in common**, by the
  rule library picks have: another edit, or a file whose length differs too much
  for a copy. Without this, 2100 stations (22%) would play a song in two edits.

With all of this, 8808 of the 9402 songs find 50 others, 300 find 25 to 49, 118
find 10 to 24, 57 find fewer, and 119 (1.3%) find none.

The set follows from the lists alone, ties going by id. It is the same each
time while the library does not change, and a user's bans and hides take songs
out without others taking their place.

**It is stored with the station**, unlike that of an artist station. A song
station depends on one single list, so without a copy it would be empty while
that list is missing. It also makes counting 200 stations one cheap query. The
pipeline works the sets out again after the lists and writes those that
changed.

## What a station points at

A user picks a file, and the station is for a song. It stores the file, and
asks the `songs` view which song that is:

- **Another file becomes the best copy.** The station plays it at once. Nothing
  is written.
- **Two songs that each have a station turn out to be one.** Both stay and play
  the same: the user may have named them, and has a history on each. Making a
  station of the song returns the older one.
- **They are split again.** Each goes on with its own file.
- **The file is replaced by another row.** A file that only moved keeps its row
  ([ADR 0005](0005-table-ownership.md)). For one that did not, the pipeline
  looks for a file with the same recording, by the rule that makes two files
  copies (title and version, a shared artist, a length within 2 seconds). The
  station keeps the song's title, artist and length for this. Making the station
  again does the same, so that no second one arises before the pipeline has run.

There is no foreign key to `tracks`, and none for the similar songs. A cascade
would delete the station, and any foreign key would make scans and stations
wait for each other's locks. One station per song is not a unique index
either, because which files are one song changes: creating takes a lock on the
user's row, which reports of plays do not wait for.

## When the song leaves the library

The station keeps its name and plays the similar songs that are still there.
`song.in_library` is false, so that clients can say so. An artist station in
the same case is empty. The difference is that an artist's songs are what that
station is about, and its similar songs are chosen for all of them. Here one
song of 51 is missing, and the others still fit.

It also keeps its songs while its song has no neighbour list, as during a new
analysis, or an empty one.

## The first song and the pages

Clients ask for the queue in the same way to start a station and to go on with
it. So the server tells the two apart by the user's history. The station goes
on when the last thing the user heard was on it, not longer ago than that song
lasts and ten minutes, and at least half of its songs were heard since its own
song. Otherwise it starts, and the song comes first.

Both mistakes are small. Taking "goes on" for a start puts the song on top of a
page, and the clients leave it out as one of the last 50 they played. That
happens to a user who skips most songs. Taking a start for "goes on" needs a
user who stops after half a station and starts it again within minutes. They
hear the songs they have not heard yet.

After the song come those the user has never heard on the station, the nearest
first. Other stations shuffle these. The rest is as on every station: heard
longest ago first, and what was heard in the last day at the end.

An artist comes at most once in four songs. When that cannot be, as on a small
station, all artists are kept as far apart as is possible for the whole
station: once in three, once in two.

When the user banned the song or hid it on the station, the station starts with
the nearest song instead. Its name and cover stay.

## A song that has no station

Making one gives an error with a text that clients can show as it is. A
station without songs would look like a fault.

| Case | Status |
| --- | --- |
| Not in the library | 400 |
| Not analysed yet | 409 |
| The analysis failed | 409 |
| Analysed, and nothing is near it | 409 |

## Similar songs without a station

`POST /api/similar-songs` takes the last 1 to 10 songs that played and up to
11,000 songs to leave out: the longest personal playlist, and 1000 more. That is
about 430 KB. It answers with up to 20 songs, in the form of a station's queue.

- **The songs** are those near each of the last ones in turn, so that one song
  with a dense neighbourhood does not take over. When few are left, the search
  goes on to songs up to four steps away.
- **Left out** are the last songs, the songs to leave out, bans, and what the
  user heard or skipped in the last day, each with all its copies. Other edits of
  these songs are left out as well.
- **The artists of the last songs count** for the distance between artists.
- **It does not run in a circle.** What was heard is left out, and each request
  starts from other songs. In 8 runs on the data copy of 60 requests each (1200
  songs, 80 hours) no song came twice. The first 100 songs had 4 to 9 genres.
- **No songs is a normal answer** with a reason: `not_analysed`,
  `nothing_similar` or `not_in_library`. The user pressed nothing for this, so
  there is no text for them. Only a malformed request is an error.

## Considered options

- **Only the song's own list.** 21 songs is little more than an hour.
- **A live search by embedding** for the nearest 50. It gives the exact
  similarity, but only the pipeline reads embeddings since ADR 0007, and it
  would need rules of its own for copies and missing songs.
- **Growing the list to 50** for each song with a station. Then a station would
  not be there until the pipeline has run.
- **Work the set out when it is asked for**, as artist stations do. See above.
- **Refuse to take the station's song out of the library**, or delete the station
  with it. A scan would depend on stations, or a user would lose a station
  because a file was replaced.
- **Merge the two stations of songs that became one.** It would delete something
  the user made, and could not be undone when the songs are split again.
- **A parameter that says "start"** on the queue. Installed apps do not send it.
- **`GET` for similar songs.** Thousands of ids do not fit in an address.

## Decisions for daily mixes

11. **A daily mix has 50 songs of one genre: about 30 the user likes and 20
    like those that they have not heard on OwnWave.** Of songs nobody is sure
    about the genre is not known, so they are on none.
12. **The genres they like most get one, at most six**, each genre with at
    least 15 songs they like. A user with less has none, and that is no error.
13. **They are made once a day and stay the same until the next**, by the first
    background run after 4 in the morning, for users who listened in the last 30
    days. (Rediscover also for others, see 20.)
14. **To clients a mix is a custom station with `made_for_you`.** That holds for
    every daily station; `made_for_you.type` says which sort. Nobody can change
    or delete one, admins included. They get a 409 with a text to show.
15. **A mix keeps its id from day to day**, and so its history and hides. When
    a day has none for the genre, it is not listed, but not deleted either.

## What the user likes

`internal/stations/liking.go` is the only place that says how much a user likes
a song, next to `taste.go`, which says what they banned, hid and heard. In
points:

| What | Points |
| --- | --- |
| Like | 3 |
| Heard to the end | 1 each time, at most 3 together |
| Skipped | −1 each time |
| Banned | never counts |

Each is worth half after 90 days. A like stays worth 1 at least: the heart is
there until the user takes it off. A song counts as liked from 0.5 points, so
one that was heard to the end once is liked for 90 days, unless it was skipped
since. All copies count for the song, and so does a file that is no longer the
best copy.

**What a play is.** There are two records. `listens` (ADR 0005) says how a play
ended. `listening_history` is older and has no word on that: clients add a row
after 30 seconds or half the song. Newer clients write both, so a listen takes
the nearest row of the same song with it, and a play counts once.

- **Heard to the end** is a listen that ended with `finished` and in which at
  least half was heard, or one that ended in the last tenth of the song for
  another reason.
- **A skip** is what it is on the other pages: `next` or `removed` before the
  point where a play counts. `previous`, `replaced` and `stopped` say nothing
  about the song, nor does `next` after that point.
- **A row of the history without a listen** counts as heard to the end when the
  next row follows about when the song ended: up to 20 seconds sooner, because
  songs fade into each other, or 10 minutes later. Each row is written at the
  same point of its song, so the time between two rows is the length of the
  first when that played on. In the data the gaps are of two clear sorts, about
  the length of the song, or much less. After the last play before a break
  nobody knows, and it does not count.

**Why not every row.** Most plays come from a station and are not a choice. The
issue's starting values make each row of the history worth 1, and then every
song that was ever heard for 30 seconds is liked. Others were compared on a copy
of the live library: of songs that were played again, how many were then heard to
the end, among those that counted as liked by then and among the others.

| A row of the history is worth | Known songs that are liked | Heard to the end again: liked / others | Genres with a mix |
| --- | --- | --- | --- |
| 1, always (issue #194) | 100% | 45% / – | 6 |
| **1 when heard to the end** | **51%** | **65% / 26%** | **6** |
| the same, and −0.5 when left before | 49% | 64% / 27% | 6 |
| the same, and −1 when left before | 49% | 63% / 29% | 6 |
| 1 when heard to the end, 0.5 when unknown | 52% | 63% / 25% | 6 |
| 1 always, and liked from two plays | 14% | 48% / 44% | 3 |
| 1 when heard to the end, and liked from two | 5% | 55% / 44% | 0 |

Which plays count makes the difference, and the points hardly any. A point off
for a song that was left halfway adds nothing, and the issue does not have it.
Asking for more than one play leaves too little. With the issue's reading, 42%
of the liked songs on the mixes of one day had no play that is known to have
gone to the end. These are the plays of one user, so the points stay those of
the issue.

How a song sounds or who made it does not count. Songs near one that was heard
to the end were hardly more often heard to the end themselves.

## Which songs are on a mix

1. **The genres** are ordered by the points of their liked songs, by a song's
   main genre. A genre that has a mix keeps it down to 12 liked songs, so that
   it does not come and go.
2. **The liked songs** are drawn anew for each day: a song with twice the
   points is twice as likely to come before another, and the songs of the mix
   before come last. At most two in three are on a mix (but at least 10), so
   that some are left for the next day.
3. **The new songs** are found from these liked songs through the neighbour lists,
   two rounds as for a song station. They have the same main genre, and the user
   never liked, banned or heard them: by both records, on any station or list,
   through any copy, be it for a second. Another edit of a known song is not
   new. Those of the mix before come last here too. There are at most two for
   three liked ones.
4. **Too few new songs**: liked ones take their place, as far as rule 2 allows.
   Too few of both: the mix is shorter, with at least 10 songs, or is not made.
5. **No artist has more than 5 songs**, a joint credit counting for each. Every
   fourth, as on a song station, let one artist have 9 of 50.
6. **They take turns**: three liked and two new in every five, a liked one first.
   Then songs are moved, or left out if need be, until every artist is at most
   once in four songs. Artist stations only try that.
7. **No song is on two mixes of a day**, by title and artist, so not in two edits
   either. A remix is a song of its own, as everywhere.
8. What the user hid on the genre's station is not on its mix.

The draw is seeded with the user, the genre and the day. So the same input gives
the same mixes on the same day, and another day gives others. On the data copy
three of the six mixes had no song of the day before, and the others 7 to 15 of
23 to 50, as they have fewer liked songs.

**Listening to a mix counts like any listening**, for the history, for the
liking and for the next mixes. A new song that was heard to the end is a liked
one from then on. The mixes do not become narrower by that: at most 3 points
count, the songs of the day before go last, and the draw gives each its turn. In
a run of 60 days on the data copy, with a user who hears 12 songs of each mix
every day and likes some songs and not others, the mixes stayed at 300 songs in
total, and there were 1645 different songs in 4335 plays. A rule by which the
plays on mixes count only once was tried and left out. It gave 1641 songs, and
for a user who hears the mixes in full, they shrank to half in 60 days, because
skips then outweigh.

## A day of a mix

- **The day starts at 4 in the morning** in the time zone `OWNWAVE_TIMEZONE`
  (default UTC), so that the songs do not change on somebody who listens until
  late. All users have the same one: the server does not know where they are.
- **The pipeline makes them** in its background runs, which come at startup, after
  a scan and at least every hour, also when a step before failed. So they do
  not wait for a scan, and a server that was off makes them when it is back.
  Days in between are not made up for.
- **`daily_station_runs` has the last day each user's were made for**, also
  when there was too little for one. Each user has a transaction of their own
  that takes the day first. A second run, or a second server during an update,
  waits for that and finds nothing to do. A user whose run fails is tried again
  by the next one, and the others go on.
- **It holds no lock that a play, a like, a ban or a scan waits for.**
- **A user who comes back after 30 days** gets mixes with the first background
  run after their first play.

**What it plays.** The songs in the order they were made. What the user heard or
skipped on the mix since then comes after the others, longest ago first. So a
mix that is started again goes on where it was, and after its last song it goes
round. A ban or a hide takes a song out at once, and no other takes its place.

**A client that is playing while the mix is renewed** asks for more under the
same id and gets the new songs. One that has the id of a mix that is no longer
made plays its last songs. Nothing ends in an error.

**The name** is that of the genre and "daily mix", such as "Jazz daily mix",
so it differs from the genre's own station. **The cover** is that of the first
of its songs that has one, so it changes with them. Clients may keep a cover for
an hour, but not past 4 in the morning.

**Where it is listed.** With the user's stations, after the ones they made, and
in the same place for Android Auto. Installed apps have no other place to show
it. `made_for_you` lets a client give it a section of its own, as Home will
(#197). It is not among a genre's stations. In a search, the other stations come
first, unless "daily" is said.

## Considered options for daily mixes

- **A new `kind`.** The installed Android apps read `kind` as an enum and would
  fail on the whole list.
- **A user table with a time zone each.** Nobody has asked, and a client would
  have to send it.
- **Work a mix out when it is asked for**, from the day as the seed. A like or a
  ban would change all of it during the day.
- **Delete the mixes and make new ones each day.** A client would play an id that
  is gone, and history and hides would go too.
- **An advisory lock for the run.** One slow user would hold up the others, and
  it does not tell a second server that the day is done.
- **Give each mix a cover of its own.** Nothing here draws pictures.

## Decisions for Rediscover

16. **Rediscover has the songs the user liked and has not heard for 60 days**, at
    most 100, the one from longest ago first. With fewer than 15 there is none.
17. **Only the like counts, not the liking.** The points above say what a user
    may want to hear now, and they fade in the very time that a song needs to
    get here.
18. **Any play ends the rest**, on any station, list or client, by either record,
    through any copy, and be it for a second.
19. **It is a daily station like the mixes**, made in the same run by the same
    code: private, not to be changed, with the same id every day. Its `type` is
    `rediscover`. It has no genre.
20. **It is also made for users who have stopped listening.**

## Which songs are on Rediscover

- **The like** is that of the song, on whichever copy, and the latest counts when
  there are several: the user knew the song then. So a song that is unliked and
  liked again is liked from the second time on. That only matters for a song
  that was never played.
- **The last play counts, and not a later like.** A song that was heard 70 days
  ago and liked yesterday is on it.
- **A skip after a second is a play too.** Otherwise a song that the user skips
  here would come first again every morning. Clients report only songs that
  made a sound. A song that was skipped is back after 60 days, like the others.
- **The 60 days are full at the start of the day** (4 in the morning), and a play
  or a like at that very moment, 60 days before, is old enough. It does not
  matter at what hour the run comes. They are days in the server's time zone, so
  60 days in which summer time begins are an hour shorter.
- **Plays that arrive late count from when they were.** A song that was heard
  offline yesterday leaves with the next run. What was made for today stays as
  it is. A like has no time of its own (ADR 0014) and counts from when it
  arrives.
- **Not on it**: banned songs, those the user hid on this station, and those that
  are no longer in the library. None of them counts for the 15. A song that is
  not analysed is on it, and so is one of no known genre: the like is enough.
- **Two edits of a song the user likes are never on it together**, as on the other
  stations. The one that rested longest is, and the other has its turn once
  that one was heard. A play of one edit does not count for the other: they
  chose both.
- **Songs from the same moment go by their id**, so the same likes and plays give
  the same songs in the same order.
- **An artist can have any number of the songs.** The user chose each of them. The
  queue keeps artists apart as on every station, and leaves out nothing for
  that. When one artist has more than half of the songs, theirs follow each
  other.

## How long Rediscover lasts

It has the liked songs less those heard in the last 60 days, and shows 100 of
them. So it stays full as long as 100 liked songs are left that the user did not hear
in 60 days, on any station. With fewer it gets shorter as they listen to it. Somebody
with 300 songs like that, who hears ten of them a day:

| Day | Songs on it |
| --- | --- |
| 1 to 21 | 100 |
| 22 to 29 | 90, and ten fewer each day |
| 30 to 61 | None: ten are left |
| 62 to 90 | 20: the ten that are left, and each day ten that come back |

The station that comes back is the same one, with its id, its history and what
the user hid on it. There is no lower limit for one that exists, as mixes have:
the issue wants 15, and a station that shrinks every day would only reach the
lower limit a day later.

A new server has none for 60 days.

## A user who stopped, and is back

Mixes end 30 days after the last play. For Rediscover that is the time when it
gets full, and it should be there when the user opens the app again, not an hour
after their first play. So the daily run also takes users who have not
listened, when they have at least 15 likes that are old enough or a daily station
that is still listed.

Such a run takes the day without making mixes. If the user listens again that
day, the next run makes the mixes, as before, and leaves Rediscover as it is.
`daily_station_runs.listened` tells the two apart. It is why there is a
migration.

## What Rediscover plays

As a mix: in the order of the day, and what was heard or skipped since then after
the others. There is one difference. On a mix only plays on that mix count. Here
all do, because a song that was heard an hour ago somewhere else is not one to
rediscover. It stays on the station until the next day, as the songs of a day do
not change.

**In a search** its name finds it, or the start of it. "Rediscover" contains
"disco", so "disco" does not find it, and "Rediscover" does not find the stations
of the style Disco. If the user has no Rediscover, "play Rediscover" finds
nothing, rather than playing Disco. A user's own station with the same
name comes first.

## Considered options for Rediscover

- **Leave out plays of a few seconds.** See above: a skipped song would come first
  again the next day.
- **Count a like that is later than the last play.** A user who likes a song they
  see in a list has not heard it.
- **The earliest like.** It would show a song that was liked again yesterday.
- **60 times 24 hours before the run.** A run at noon would have other songs than
  one at 4.
- **At most five songs per artist, as on a mix.** A mix draws from many songs. Here
  it would hide what the user liked, and it is not the longest ago first.
- **Take the day only for users who listened**, and work Rediscover out for the
  others in every run. It needs no migration, but every hourly run would do it
  again for everybody who has stopped.
- **Keep the last one for users who stopped.** Songs they heard in their last
  weeks would be missing, and a user with few likes would have none.

## Decisions for playlist stations

21. **A playlist station plays the songs of one personal playlist and similar
    songs, taking turns.** How many similar songs there are, and which, goes by
    the rules of artist stations ([ADR 0009](0009-artist-stations.md)), with the
    same switch.
22. **It is personal, for admins too, with at most one per playlist.** Starting it
    again returns the one there is, as it is.
23. **It follows the playlist by itself.** Nothing of the playlist is stored with
    the station, so a change counts from the next time a client asks for the
    queue.
24. **It goes by the name of the playlist** until the user gives it another. Given
    the playlist's name again, it follows it again. Its cover is the playlist's.
25. **An empty playlist leaves the station there, and it plays nothing.** An empty
    playlist cannot start one.
26. **It is deleted with its playlist**, and the clients say so before.
27. **To clients it is a custom station with a `personal_playlist`**, as an artist
    station has an `artist`.

## Which songs are on a playlist station

- **A song that is on the playlist twice, or in two copies, is on the station once**
  and plays as its best copy, as on every station. Two edits both play: the user
  put both there.
- **At most 200 songs of the playlist lead to similar songs**, the first by id. A
  playlist can hold 10,000. Ids are random, so these are an even sample of the
  playlist, and the same one until it changes. All other songs of the playlist
  still play.
- **How many**: as many as the playlist has songs, or up to 40 in total when that is
  more. A playlist of one song gives a station of up to 21, as an artist with one
  song does. Most of a small station is similar songs, and it says so with its
  counts.
- **A similar song is never one of the playlist**, in any copy. It can be another
  edit of one: on the data copy that is 0.9% of them.
- **A song that was never analysed** plays and leads to nothing. One that leaves
  the library leaves the playlist (ADR 0012) and so the station.
- **A banned or hidden song leaves, and no other takes its place.** If it is on the
  playlist, it still leads to similar songs, so a ban does not change what else
  plays.
- **Order**: a song of the playlist and a similar song in turn, a playlist song
  first, until one sort runs out. Each sort takes turns by the rules of all
  stations. The same artist is kept apart across both.

## When the playlist changes

- **An added song** can play with the next page of the queue. Clients ask for one
  when three songs are left, and when the station is started. A song that was
  taken off can still play from a queue that a client already has.
- **A change of the playlist does not wait for the station**, and the station takes
  no lock on the playlist when it plays. Making the station waits for nothing but a
  playlist that is just being deleted.
- **`updated_at` of the station moves with the playlist**, so that a phone with the
  station downloaded sees that it is another one now.
- **Deleting it locks the station, its history and its hides first**, without
  waiting. If a scan holds one of them, the delete is tried again. Otherwise the
  two could each wait for the other.
- **No client can undo the deletion of a playlist**, so there is nothing to bring
  back for the station. A history keeps the plays, without the station. A client
  that plays it goes on with the songs it has and then says that it stopped.

## Who sees it

The playlist is private ([ADR 0012](0012-your-music.md)), and so is all of this. For
anybody else, admins included, the station, its cover and its songs do not exist.
A playlist of another user gives the same 404 as one that does not exist.
"All playlists" stations, genre stations and the editor's list of playlists read
`playlists`, which has no personal ones.

An app from before #196 shows it as a custom station without genres. Its Enhance
button is the similar songs switch. Its editor offers Spotify playlists, and
saving them gives a text that says what does change.

## Considered options for playlist stations

- **Store the similar songs with the station**, as a song station does. That one
  depends on a single list. Here many songs lead to them, and storing would have to
  follow each change of the playlist.
- **All songs of the playlist lead to similar songs.** For 5,000 songs that took
  longer than the rest of the queue, for songs of the same kind.
- **The songs added last, or the first on the list, lead to them.** Adding ten songs
  of one album would turn the station to that album, and a move in the list would
  change what plays.
- **Another song for a banned one.** Each ban would change the set, and counts would
  not be those of the page.
- **Similar songs of what was there, when the playlist is empty.** The server would
  have to remember songs that the user took off.
- **Delete the station with the last song.** A user who clears a playlist to fill it
  anew would lose its history and hides.
- **Copy the name once.** Two names for one thing after a rename, though the user
  gave only one.
- **Keep the station when the playlist is deleted.** It would play nothing for ever.
- **A button in the menu or in the station editor.** The page of the playlist is
  where the user is, and the editor would need a second list of playlists.

## Room for the next steps

A further sort of daily station is another value of `stations.daily` and of
`made_for_you.type`, which clients take for a daily station without knowing it,
and another step in `MakeDailyStations`. Home (#197, [ADR 0015](0015-home.md))
has the daily stations in a section of their own, in their order: the mixes, then
Rediscover.

## Consequences

- On the data copy, making a playlist station takes 3 to 25 ms. Its queue takes
  15 to 24 ms for playlists up to 100 songs, 52 ms for 1,000 and 67 ms for 5,000. In
  a station list each adds about 4.5 ms, because its songs are counted anew: a list
  of 200 with 115 songs each on average takes 1.1 s, where 200 artist stations add
  0.2 s. One query for all of them was tried and took 0.8 to 1.0 s.
- A phone that has more than 200 songs to choose from cannot tell from the queue
  that a song left the playlist. A downloaded one stays until it was played.
- After a rollback to a version from before migration 049 without its down
  migration, playlist stations are custom stations that play nothing. The down
  migration deletes them.
- A station follows the library after a pipeline run, not at once. A new song
  that sounds like the first one is on it after the next scan.
- Android apps from before issue #193 show a song station as a custom station
  without genres. Their Enhance button is on and changes nothing, and their
  editor refuses playlists with a clear text.
- **The page of a song station names its song**, with a link to its release if it
  has one. It has no Enhance button, and its editor has only the name. When the
  song is not in the library, it says that the station plays on without it. With
  fewer than 10 songs it says that the station repeats quickly, as on an artist
  station. The preview is not shuffled, because the order is by likeness.
- A song that is tagged with another title keeps its station and its name.
- On the data copy, making a station takes 11 ms and its queue 4 ms. Listing 200
  song stations adds about 30 ms to a list, where 200 artist stations add about
  190 ms. Bringing 2000 stations in line takes 1.4 s, in the background.
- On the data copy, one user's mixes take 0.2 s once a day, those of 50 users
  11 to 20 s, one after the other. A run with nothing to do takes 8 ms. Six
  mixes add 1 to 2 ms to a station list, and the queue of one takes 4 to 9 ms.
- Installed web players and Android apps show a mix among the user's own
  stations, with buttons to edit, enhance and delete. Those get the text of the
  409. Issues #197 to #199 change that.
- Those clients say "All genres" on Rediscover, as on every custom station
  without a genre.
- On the data copy with made-up users who have 5,000 likes and 3,000 plays each,
  Rediscover takes about 10 ms for each user once a day. The run for 50 of them
  took 30 to 37 s with it and 30 to 34 s without, nearly all of it for the mixes.
  When all 50 have stopped listening it takes 2 s. Its queue takes 13 ms, and in
  a station list (about 150 ms) it makes no difference that can be measured.
- After a rollback to a version from before migration 048 without its down
  migration, Rediscover is listed with an empty `type` until the next day's run,
  and then no more. The down migration deletes it.
- After a rollback to a version from before migration 047 without its down
  migration, mixes are custom stations that play nothing. The down migration
  deletes them.
