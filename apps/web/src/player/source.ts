import type { Artist, ArtistPage, PersonalPlaylist, Playlist, PlaylistItem, PlaylistPage, QueueTrack, ReleasePage, Station, Track } from '@/api/types';
import { discsOf } from '@/lib/discs';
import type { PlayedFrom } from './listens';

/**
 * What the player plays: a station, or a list of songs (ADR 0010). Two
 * sources are the same when their page is.
 */
export type Source = PlayedFrom & {
  name: string;
  /** The page of the source in the app. */
  href: string;
};

export const stationSource = (s: Pick<Station, 'id' | 'name'>): Source => ({ type: 'station', id: s.id, name: s.name, href: `/station/${s.id}` });
export const artistSource = (a: Pick<Artist, 'id' | 'name'>): Source => ({ type: 'artist', id: a.id, name: a.name, href: `/artist/${a.id}` });
export const releaseSource = (r: Pick<ReleasePage, 'id' | 'title'>): Source => ({ type: 'release', id: r.id, name: r.title, href: `/release/${r.id}` });
export const playlistSource = (p: Pick<Playlist, 'id' | 'name'>): Source => ({ type: 'playlist', id: p.id, name: p.name, href: `/playlist/${p.id}` });
export const personalPlaylistSource = (p: Pick<PersonalPlaylist, 'id' | 'name'>): Source => ({ type: 'personal_playlist', id: p.id, name: p.name, href: `/personal-playlist/${p.id}` });

/** Whether they are the same. Similar songs link to the page of their list, but are not that list. */
export const sameSource = (a: Source | null | undefined, b: Source) => a?.href === b.href && (a.type === 'similar') === (b.type === 'similar');

/** A song in the player, and what it is played from: queued songs come from anywhere. */
export type PlayerSong = Track &
  Pick<QueueTrack, 'similar'> & {
    from: Source;
    /** Its row, when it plays from a list. */
    key?: string;
    /** Set on a queued song, and tells it from the same song queued again. */
    queued?: number;
  };

/** A song as a row of a list. The key tells rows apart: a song can be in a list twice. */
export type ListSong = Track & { key: string; /** In a list of plays. */ played_at?: string };

/** Reads at most `limit` rows of a list from the row at `offset`. */
export type LoadSongs = (offset: number, limit: number) => Promise<{ rows: ListSong[]; more: boolean }>;

/** A list of songs in the order it plays, as far as the page has loaded it. */
export type SongList = {
  source: Source;
  songs: readonly ListSong[];
  /** How to read on, unless the songs are the whole list. The key finds `load` again after a reload (`songPages`). */
  rest?: { offset: number; load: LoadSongs; key?: readonly unknown[] };
  /** The rows are plays, not songs: each song plays only once. */
  once?: boolean;
};

/** Where the songs are from that follow a list. A song that was found by search is a list of its own, and gives its title. */
export const similarSource = ({ source, songs }: SongList): Source => ({
  type: 'similar',
  name: `Similar to ${(source.type === 'search' && songs[0]?.title) || source.name}`,
  href: source.href,
});

/** The server takes at most this many songs to leave out. */
const MAX_LEFT_OUT = 11_000;

/**
 * The songs that must not come back as similar ones: `tracks` as they played,
 * and `ids` of the whole list, with those the user had banned. If there are too
 * many, those that are to come or played last count most.
 */
export function leftOut(queued: readonly { id: string }[], tracks: readonly { id: string }[], ids: Iterable<string>): string[] {
  const played = [...tracks].reverse();
  return [...new Set([...[...queued, ...played].map((t) => t.id), ...ids])].slice(0, MAX_LEFT_OUT);
}

const listSong = (song: Track): ListSong => ({ ...song, key: song.id });

/** Every song of an artist, release by release. */
export const artistList = (page: ArtistPage): SongList => ({ source: artistSource(page), songs: page.releases.flatMap((r) => r.songs.map(listSong)) });

/** The songs of a release in the order its page shows them. */
export const releaseList = (page: ReleasePage): SongList => ({ source: releaseSource(page), songs: discsOf(page.songs).flatMap((d) => d.songs.map(({ song }) => listSong(song))) });

/** The local song of a track of a Spotify playlist that has one. */
export const itemSong = (i: PlaylistItem): ListSong => ({
  id: i.track_id!,
  key: i.spotify_track_id,
  title: i.local_title ?? i.title,
  artist: i.local_artist ?? i.artists.join(', '),
  artists: i.local_artists,
  duration_seconds: i.duration_seconds,
  release_id: i.release_id,
  liked: i.liked,
  banned: i.banned,
});

/** The songs of a Spotify playlist that are in the library, without those an admin hid. */
export const playlistList = ({ playlist, items }: PlaylistPage): SongList => ({ source: playlistSource(playlist), songs: items.filter((i) => i.track_id && !i.hidden).map(itemSong) });

/** The server gives at most this many songs at a time. */
const MAX_PAGE = 200;

/** Reads the songs of a list that are to be played: without banned ones, and no row twice. */
export class ListReader {
  /** What was loaded when it started, and where in it to start. */
  readonly songs: ListSong[];
  readonly index: number;
  /** Whether there may be songs to come. */
  more: boolean;
  private offset: number;
  /** Every row read, and the place in the list it was at. */
  private readonly rows = new Map<string, number>();
  /** The songs of the list, as far as it was read. */
  readonly ids = new Set<string>();

  /** `from`: the row to start at, which plays even if it is banned. */
  constructor(
    readonly list: SongList,
    private readonly banned: (song: ListSong) => boolean,
    from?: string,
  ) {
    const at = Math.max(0, list.songs.findIndex((s) => s.key === from));
    // What follows comes first, so that a song that is there twice is not left out of it.
    const following = this.fresh(list.songs.slice(at), at, from);
    const before = this.fresh(list.songs.slice(0, at), 0);
    this.songs = [...before, ...following];
    this.index = before.length;
    this.more = !!list.rest;
    this.offset = list.rest?.offset ?? 0;
  }

  /**
   * The next songs, or none when the list is over. It is over too when a page
   * brings no new row, so a server that repeats itself is not asked forever.
   */
  async next(): Promise<ListSong[]> {
    while (this.more && this.list.rest) {
      const page = await this.list.rest.load(this.offset, MAX_PAGE);
      const known = this.rows.size;
      const songs = this.fresh(page.rows, this.offset);
      this.offset += page.rows.length;
      this.more = page.more && this.rows.size > known;
      if (songs.length) return songs;
    }
    return [];
  }

  /** Where to read on after a reload: behind the row with this key, or behind all that was read. */
  rest(after?: string): { offset: number; key: readonly unknown[] } | undefined {
    const { rest } = this.list;
    if (!rest?.key || (!this.more && after === undefined)) return undefined;
    return { offset: after === undefined ? this.offset : (this.rows.get(after) ?? -1) + 1, key: rest.key };
  }

  private fresh(rows: readonly ListSong[], at: number, from?: string): ListSong[] {
    return rows.filter((s, i) => {
      if (this.rows.has(s.key)) return false;
      this.rows.set(s.key, at + i);
      if (this.list.once && this.ids.has(s.id)) return false;
      this.ids.add(s.id);
      return s.key === from || !this.banned(s);
    });
  }
}

/** The items in random order. */
export function shuffled<T>(items: readonly T[]): T[] {
  const out = [...items];
  for (let i = out.length - 1; i > 0; i--) {
    const j = Math.floor(Math.random() * (i + 1));
    [out[i], out[j]] = [out[j], out[i]];
  }
  return out;
}

/** The items of both in random order, but those of each in the order they have. */
export function interleaved<T>(a: readonly T[], b: readonly T[]): T[] {
  const out: T[] = [];
  let i = 0;
  let j = 0;
  while (i < a.length || j < b.length) {
    // Each place goes to one of the items that are left, all with the same chance.
    out.push(Math.random() * (a.length - i + b.length - j) < a.length - i ? a[i++] : b[j++]);
  }
  return out;
}

/**
 * The one row of a list to mark as playing: the row that plays when it is
 * this list's (`href`), else the first with the song.
 */
export function playingRow(rows: readonly ListSong[], href: string, playing: { id: string; key?: string; from?: Source } | null): string | undefined {
  if (!playing) return undefined;
  const same = rows.filter((r) => r.id === playing.id);
  return (playing.from?.href === href && same.find((r) => r.key === playing.key)?.key) || same[0]?.key;
}
