# 0011: Search results have one order for all kinds

Status: accepted, 2026-12-27. Built in the web player (issue #182) and the Android app (issue #185). Personal playlists were added in the web player (issue #187) and the Android app (issue #188).

## Context

A search finds stations, songs, artists and releases, and comes from two
requests: `/api/search/stations` and `/api/search`. Until now the top result
was always a station, however weak its match, and songs moved to another part
of the page when no station matched. Songs, artists and releases carry a
`match_rank` that can be compared. Stations do not.

## Decision

1. **The order is fixed**: top result, stations, songs, the user's own
   playlists, artists, releases. Stations and songs keep their place when there
   are none. The other sections only show when they have something.
2. **The top result is what has the best match rank, of any kind.** On a tie a
   station wins, because stations are the heart of OwnWave. Then a playlist of
   the user, who gave it that name, and then an artist, a release and a song:
   what has more music goes first. A banned song is never
   the top result, and something without a rank is not either.
3. **A station gets its rank in the client**, on the scale of the API:

   | Rank | Station |
   | --- | --- |
   | 0 | its name is the text |
   | 1 | its name starts with it, or is it once words such as "play" and "radio" are left out |
   | 2 | the text stands further on in its name, or in its genres |
   | 3 | it plays a matching playlist or artist: the server does not say how well those match |
   | 4 | the text is inside a word, or only a part of the text is a genre |

4. **The top result waits for both requests**, and so it never changes under
   the user's finger. The rest shows as soon as it is there, in its place. When
   one request fails, the other's results show and take part alone.
5. **Results belong to one text.** Those of the text before go at once.
6. **The top result is also in the list of its kind.** Otherwise that list
   would move when the top result is known.
7. **The filters are always there, one for each kind**, and are in the address.
   A filter stays when the text changes, and goes when the text is cleared. It
   shows everything the API gives, up to 20 (10 stations).
8. **A text is a recent search once the user presses Enter or a result.** The
   last 10 are kept on the device for each user, each once whatever its case
   and spaces, and are removed when the user signs out.

9. **Own playlists have a section of their own, "Your playlists"**, and a filter
   with that name (`?type=playlists` on the web). The top result says "Your
   playlist". Spotify playlists are not a result by themselves: they find the
   stations that play them, as before. So the two kinds never stand in one list.

## How the web player does it

- **`personal_playlists` may be missing** from the answer of `/api/search`. Then
  there are none.
- **The cover needs the version of the playlist**, which the search answer does
  not have. It comes from the list of the user's playlists, which is only read
  when the search has found one. Until then the letters of the name show.

## How the Android app does it

The rules are the same, with the same ranks and the same test cases. What
differs comes from the phone.

- **The filter is part of the page**, because an app has no address. It comes
  back with the text and the place in the list when the user goes back to the
  results, also after Android has ended the app.
- **The back button** first leaves the filter, then the text, then the page. On
  the web each filter is a step of its own; here "All" is one step away. A page
  that was opened with a text ends with that text, so there Back leaves it.
- **The keyboard's search key is Enter.** The keyboard closes with it, and when
  the user scrolls or uses a result. While it is open the list ends above it.
- **When both requests fail there is no place for a top result**: it would only
  push the two errors under the keyboard.
- **Recent searches are removed with the session**, not by a page, so also when
  the server ends it or another user signs in (see ADR 0010).
- **Voice search and Android Auto find stations only**, in the order of the
  server, as before. They do not find the user's own playlists.

## Considered options

- **`match_rank` for stations in the API.** Better in the long run, because it
  would be the same for all clients. It needs the station search to use the
  matching of `/api/search`, which changes what voice search finds.
- **Filters only for kinds with results.** Buttons would come and go while the
  user types, and the chosen one could disappear.
- **Keep the old results until the new ones are there.** Less flicker, but the
  user could press the top result of a text that is no longer there.
- **Own playlists before the songs**, or first of all. A user has few of them and
  finds them on the Playlists page; a text is far more often a song.
- **Own and Spotify playlists in one section.** They look alike and differ in who
  sees them and who can change them.
- **Count a search after a pause in typing.** "daf" and "daft" would be kept.
