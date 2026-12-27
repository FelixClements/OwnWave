import type { Artist, PersonalPlaylistHit, ReleaseHit, SearchHit, Track } from '@/api/types';

/** The words of a text, as search compares them: without case, accents and punctuation. */
export const words = (text: string) =>
  text
    .normalize('NFKD')
    .replace(/[\p{M}'’]/gu, '')
    .toLowerCase()
    .split(/[^\p{L}\p{N}]+/u)
    .filter(Boolean);

/** The weakest `match_rank` of the API, that of a typo. */
const WEAKEST = 4;

/**
 * How well a station matches, on the scale of the API's `match_rank`: 0 is its
 * name, 1 the start of it, 2 further on in it or its genre. The server does
 * not say how well a playlist or an artist in it matches, so those are 3.
 * What is only a part of a word, or has only a part of the text, is 4.
 *
 * `searched`: the text the server looked for, without words such as "play"
 * and "radio". A station it only finds without them is no exact match.
 */
export function stationRank(text: string, hit: Pick<SearchHit, 'title' | 'subtitle' | 'reason'>, searched = text): number {
  const typed = words(searched);
  const wanted = typed.join(' ');
  if (!wanted) return WEAKEST;
  if (hit.reason === 'playlist' || hit.reason === 'artist') return 3;
  if (hit.reason === 'genre') {
    const genres = words(hit.subtitle ?? '');
    return typed.every((w) => genres.some((g) => g.startsWith(w))) ? 2 : WEAKEST;
  }
  const name = words(hit.title).join(' ');
  const rank = name === wanted ? 0 : name.startsWith(wanted) ? 1 : ` ${name}`.includes(` ${wanted}`) ? 2 : WEAKEST;
  return wanted === words(text).join(' ') ? rank : Math.max(1, rank);
}

/** What a search found, each kind with its best match first. */
export type Found = {
  text: string;
  /** What the server looked for to find the stations. */
  searched?: string;
  stations: readonly SearchHit[];
  /** The user's own. */
  playlists?: readonly PersonalPlaylistHit[];
  artists: readonly Artist[];
  releases: readonly ReleaseHit[];
  songs: readonly Track[];
  banned: (song: Track) => boolean;
};

export type TopResult = { kind: 'station'; hit: SearchHit } | { kind: 'playlist'; playlist: PersonalPlaylistHit } | { kind: 'artist'; artist: Artist } | { kind: 'release'; release: ReleaseHit } | { kind: 'song'; song: Track };

/**
 * The one result to show first: what matches best. On a tie a station wins,
 * because stations are the heart of OwnWave, then a playlist of the user, who
 * gave it that name, then an artist, a release and a song: what has more music
 * goes first. Never a banned song, and nothing the server gives no rank.
 */
export function topResult({ text, searched, stations, playlists = [], artists, releases, songs, banned }: Found): TopResult | null {
  const all: { rank?: number; result: TopResult }[] = [
    ...stations.map((hit) => ({ rank: stationRank(text, hit, searched), result: { kind: 'station' as const, hit } })),
    ...playlists.map((playlist) => ({ rank: playlist.match_rank, result: { kind: 'playlist' as const, playlist } })),
    ...artists.map((artist) => ({ rank: artist.match_rank, result: { kind: 'artist' as const, artist } })),
    ...releases.map((release) => ({ rank: release.match_rank, result: { kind: 'release' as const, release } })),
    ...songs.filter((s) => !banned(s)).map((song) => ({ rank: song.match_rank, result: { kind: 'song' as const, song } })),
  ];
  let best = Infinity;
  let top: TopResult | null = null;
  for (const { rank = Infinity, result } of all) if (rank < best) [best, top] = [rank, result];
  return top;
}
