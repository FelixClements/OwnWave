# 0009: Artist stations, with artists identified by name

Status: accepted, 2026-12-20. The artists (decisions 2 and 3) are built: issue #164, migration 039. The stations are not yet.

## Context

Users want to start a station from one artist. The redesign removed the old
seed stations, artist stations among them (`docs/redesign/PLAN.md`), and since
then a station plays playlists or a genre.

Two facts about the live library (9402 songs, 2026-12-20) shape this:

- **Most artists are small.** Of about 6600 artists, 469 have 5 or more songs
  and 39 have 20 or more. A station of one artist's songs alone would usually
  repeat within minutes.
- **There is no artist to point at.** A row in `artists` is a song's whole
  credit, so "Virtua; Akraa" is one row. About 2600 songs have several credited
  artists. Carl Cox is on 41 songs, 5 of them under his name alone.

These credits name several artists in one tag, separated by ";". When a file
has several artist tags instead, the scan keeps only the first, so such a song
counts for its first artist alone. Another 152 songs have a credit with "&",
"/", "," or "and" but no ";". Of those, 114 carry exactly one
MusicBrainz artist id and none carry several: they are nearly all band names,
such as AC/DC and Earth, Wind & Fire. About a third of all songs have no
MusicBrainz artist id.

## Decision

1. **Artist stations come back in a new form.** One artist, saved, not
   combined with playlists or genres. It plays every song that credits the
   artist and, unless switched off, similar songs.
2. **An artist is a name.** Names are compared without case, accents and extra
   spaces. Punctuation counts.
3. **A credit is split only at ";" and at "feat.", "ft." and "featuring".**
   Never at "&", "/", ",", "and", "x", "vs" or "with".
4. **Similar songs fill small stations.** There are as many as the artist has
   songs, or enough to reach 40 songs in total if that is more. They come from
   the neighbour lists of [ADR 0007](0007-incremental-picks.md), ranked by how
   many of the artist's songs list them, then by best similarity.
5. **The artist plays every second song** until their songs run out, starting
   with the first. Other artists keep the usual spacing.
6. **Artist stations are always personal**, at most one per user and artist.
   This is an exception: other stations an admin makes are shared.
7. **The station outlives the artist's songs.** When the last song goes, the
   station stays, empty, and fills again if songs return.

## Considered options

- **Only the artist's songs.** Simple, but too small for most artists. It
  remains available as the switch.
- **MusicBrainz ids as identity.** They would tell two artists with one name
  apart, but a third of the songs have none, so names would be needed anyway.
- **Splitting at every separator**, as the playlist matcher and the MusicBrainz
  lookup do. They only need a likely match. Here a wrong split would show "AC"
  and "DC" as artists.
- **An artist field on custom stations.** It raises questions about combining an
  artist with playlists and genres that nobody has asked for.
- **Enhance's limit of one similar song per own song.** It gives an artist with
  3 songs a station of 6.

## Consequences

- Two artists who share a name are one artist.
- A few real pairs written with "&" stay one artist, such as "Of Mice & Men &
  Sullivan King".
- The codebase splits credits by two rules on purpose: a loose one for matching
  and this strict one for identity.
- Retagging an artist under another name makes another artist. A station for the
  old name becomes empty.
- Changing decision 2 or 3 later changes which songs existing stations play.
