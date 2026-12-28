# 0013: Stations made for one user, and what plays after a list

Status: accepted, 2026-12-28. Decisions 1 to 4 are those of issue #174 and hold
for its eight steps. Built so far: song stations and similar songs on the
server (issue #192, migration 045), and in the web player and the Android app
(issue #193). How a player uses them is in [ADR 0010](0010-playback-queue.md), rules 22 to 35.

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
   Android app show the same.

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

## Room for the next steps

Daily mixes and stations from a personal playlist can be custom stations with a
field of their own too. `Station.ofPlaylists` and `Request.refusePool` are the
two places that say what such a station is not.

## Consequences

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
