import type { Station, Track } from '@/api/types';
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

/** A song as a row of a list. The key tells rows apart: a song can be in a list twice. */
export type ListSong = Track & { key: string; /** In a list of plays. */ played_at?: string };

/** Reads at most `limit` rows of a list from the row at `offset`. */
export type LoadSongs = (offset: number, limit: number) => Promise<{ rows: ListSong[]; more: boolean }>;

/** A list of songs in the order it plays, as far as the page has loaded it. */
export type SongList = {
  source: Source;
  songs: readonly ListSong[];
  /** How to read on, unless the songs are the whole list. */
  rest?: { offset: number; load: LoadSongs };
  /** The rows are plays, not songs: each song plays only once. */
  once?: boolean;
};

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
  private readonly rows = new Set<string>();
  private readonly ids = new Set<string>();

  /** `from`: the row to start at, which plays even if it is banned. */
  constructor(
    private readonly list: SongList,
    private readonly banned: (song: ListSong) => boolean,
    from?: string,
  ) {
    const at = Math.max(0, list.songs.findIndex((s) => s.key === from));
    // What follows comes first, so that a song that is there twice is not left out of it.
    const following = this.fresh(list.songs.slice(at), from);
    const before = this.fresh(list.songs.slice(0, at));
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
      const songs = this.fresh(page.rows);
      this.offset += page.rows.length;
      this.more = page.more && this.rows.size > known;
      if (songs.length) return songs;
    }
    return [];
  }

  private fresh(rows: readonly ListSong[], from?: string): ListSong[] {
    return rows.filter((s) => {
      if (this.rows.has(s.key)) return false;
      this.rows.add(s.key);
      if ((this.list.once && this.ids.has(s.id)) || (s.key !== from && this.banned(s))) return false;
      this.ids.add(s.id);
      return true;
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

/**
 * The one row of a list to mark as playing: the row that plays when it is
 * this list's (`href`), else the first with the song.
 */
export function playingRow(rows: readonly ListSong[], href: string, playing: { id: string; key?: string; from?: Source } | null): string | undefined {
  if (!playing) return undefined;
  const same = rows.filter((r) => r.id === playing.id);
  return (playing.from?.href === href && same.find((r) => r.key === playing.key)?.key) || same[0]?.key;
}
