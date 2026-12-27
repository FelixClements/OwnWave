# 0011: Search results have one order for all kinds

Status: accepted, 2026-12-27. Built in the web player (issue #182). The Android app follows the same rules (issue #185).

## Context

A search finds stations, songs, artists and releases, and comes from two
requests: `/api/search/stations` and `/api/search`. Until now the top result
was always a station, however weak its match, and songs moved to another part
of the page when no station matched. Songs, artists and releases carry a
`match_rank` that can be compared. Stations do not.

## Decision

1. **The order is fixed**: top result, stations, songs, artists, releases.
   Stations and songs keep their place when there are none.
2. **The top result is what has the best match rank, of any kind.** On a tie a
   station wins, because stations are the heart of OwnWave. Then an artist, a
   release and a song: what has more music goes first. A banned song is never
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

## Considered options

- **`match_rank` for stations in the API.** Better in the long run, because it
  would be the same for all clients. It needs the station search to use the
  matching of `/api/search`, which changes what voice search finds.
- **Filters only for kinds with results.** Buttons would come and go while the
  user types, and the chosen one could disappear.
- **Keep the old results until the new ones are there.** Less flicker, but the
  user could press the top result of a text that is no longer there.
- **Count a search after a pause in typing.** "daf" and "daft" would be kept.
