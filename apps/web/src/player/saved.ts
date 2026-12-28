import type { Repeat } from './engine';
import { FROM_TYPES } from './listens';
import type { PlayerSong, Source } from './source';

/**
 * The queue of a user, kept on the device so it is still there after a reload.
 * It holds no functions: `rest` says how to read the next pages of a list.
 */
export type SavedQueue = {
  source: Source | null;
  /** The source is a list, not a station. */
  list: boolean;
  once?: boolean;
  rest?: { offset: number; key: readonly unknown[] };
  /** The source's songs as they play. */
  songs: SavedSong[];
  /** For each of them its place in the order of the list, when it is shuffled. */
  order?: number[];
  at: number;
  /** The queued song that plays, and those that wait. */
  detour: PlayerSong | null;
  queued: PlayerSong[];
  position: number;
  /** The list has ended, and waits at its first song. */
  over?: boolean;
  /** The playing song is in the history already. */
  counted: boolean;
  repeat: Repeat;
  /**
   * The similar songs behind the list. They are apart from it, because an older
   * version does not know them: that one goes on with the list's last song.
   */
  similar?: {
    songs: SavedSong[];
    /** The one that plays, or that played before the queued one: then `at` is the list's last song. -1 before the first. */
    at: number;
    /** Those of a similar song that plays, instead of the two above. */
    position: number;
    counted: boolean;
  };
  /** The last songs that counted as played, which similar songs go by. */
  heard?: string[];
};
/** A song of the source: that is where it is from. */
export type SavedSong = Omit<PlayerSong, 'from'>;

/** Other versions are thrown away. */
const VERSION = 1;
/** The songs of a source that are kept: about 200 bytes each. */
const MAX_SONGS = 2000;
/** Of those, the ones to go back to. */
const MAX_BEFORE = 100;
/** Kept when the browser has no room for more. */
const FEW_SONGS = 200;

const storageKey = (userId: string) => `ownwave.queue.${userId}`;

/** What the player shows of a song, and what tells it apart. */
export function savedSong<T extends SavedSong>({ id, title, artist, artists, album, duration_seconds, release_id, liked, banned, similar, key }: T): SavedSong {
  return { id, title, artist, artists, album, duration_seconds, release_id, liked, banned, similar, key };
}

/** Keeps `max` songs around the playing one. `restAfter`: how to read on after a song that is kept. */
function cut(queue: SavedQueue, max: number, restAfter: (song: SavedSong) => SavedQueue['rest']): SavedQueue {
  const { songs, order, at } = queue;
  const similar = queue.similar && cutSimilar(queue.similar);
  if (songs.length <= max) return { ...queue, similar };
  const from = Math.max(0, at - Math.min(MAX_BEFORE, max / 2));
  const to = from + max;
  const kept = songs.slice(from, to);
  return {
    ...queue,
    songs: kept,
    at: at - from,
    order: order?.slice(from, to),
    // The songs that are left out behind it are read again. A shuffled list has them in no order the server knows.
    rest: order || to >= songs.length ? queue.rest : restAfter(kept[kept.length - 1]),
    // They follow the last song of the list only.
    similar: to >= songs.length ? similar : undefined,
  };
}

/** After hours there are hundreds. Those that played long ago are left out: the server knows them for a day. */
function cutSimilar({ songs, at, ...rest }: NonNullable<SavedQueue['similar']>): SavedQueue['similar'] {
  const from = Math.max(0, at - MAX_BEFORE);
  return { ...rest, songs: songs.slice(from), at: at - from };
}

/** Stores the queue, or that there is none. Without storage, or room in it, the queue lasts until the page closes. */
export function saveQueue(userId: string, queue: SavedQueue | null, restAfter: (song: SavedSong) => SavedQueue['rest'] = () => undefined) {
  for (const max of [MAX_SONGS, FEW_SONGS]) {
    try {
      localStorage.setItem(storageKey(userId), JSON.stringify(queue && { v: VERSION, ...cut(queue, max, restAfter) }));
      return;
    } catch {
      // full, or not there
    }
  }
  forgetQueue(userId); // an old one would come back instead
}

export function forgetQueue(userId: string) {
  try {
    localStorage.removeItem(storageKey(userId));
  } catch {
    // not there
  }
}

/** The stored queue, unless there is none or it cannot be used. */
export function savedQueue(userId: string): SavedQueue | null {
  try {
    const stored: unknown = JSON.parse(localStorage.getItem(storageKey(userId)) ?? 'null');
    return isQueue(stored) ? linked(stored) : null;
  } catch {
    return null;
  }
}

/** "All tracks" was the library without a tab, which opens another one now. */
function linkOf(source: Source): Source {
  const [path, query] = source.href.split('?');
  if (path !== '/library' || new URLSearchParams(query).has('tab')) return source;
  return { ...source, href: `${path}?tab=tracks${query ? `&${query}` : ''}` };
}
const fromLinked = (song: PlayerSong): PlayerSong => ({ ...song, from: linkOf(song.from) });

/** A stored queue whose links are those of this version. */
const linked = (queue: SavedQueue): SavedQueue => ({
  ...queue,
  source: queue.source && linkOf(queue.source),
  detour: queue.detour && fromLinked(queue.detour),
  queued: queue.queued.map(fromLinked),
});

/** Tells `forgotten` when another tab signs this user out. Returns how to stop. */
export function onForgotten(userId: string, forgotten: () => void): () => void {
  const listen = (e: StorageEvent) => {
    if (e.storageArea === localStorage && e.newValue === null && (e.key === null || e.key === storageKey(userId))) forgotten();
  };
  window.addEventListener('storage', listen);
  return () => window.removeEventListener('storage', listen);
}

type Unknown = Record<string, unknown>;
const isObject = (v: unknown): v is Unknown => typeof v === 'object' && v !== null && !Array.isArray(v);
const isText = (v: unknown) => typeof v === 'string';
const isTextOrNone = (v: unknown) => v === undefined || typeof v === 'string';
const isPlace = (v: unknown, end: number) => Number.isInteger(v) && (v as number) >= 0 && (v as number) < end;

const isSource = (v: unknown) =>
  isObject(v) && FROM_TYPES.includes(v.type as Source['type']) && isTextOrNone(v.id) && (v.type !== 'station' || isText(v.id)) && isText(v.name) && isText(v.href);
const isSong = (v: unknown): v is Unknown =>
  isObject(v) &&
  isText(v.id) &&
  isText(v.title) &&
  [v.artist, v.album, v.key].every(isTextOrNone) &&
  (v.artists === undefined || (Array.isArray(v.artists) && v.artists.every((a) => isObject(a) && isText(a.id) && isText(a.name))));
const isQueuedSong = (v: unknown) => isSong(v) && isSource(v.from);

const isSimilar = (v: unknown) =>
  isObject(v) && Array.isArray(v.songs) && v.songs.every(isSong) && (v.at === -1 || isPlace(v.at, v.songs.length)) && typeof v.position === 'number' && v.position >= 0;

/** Whether it can be shown and played as it is: what is stored may be old or damaged. */
function isQueue(v: unknown): v is SavedQueue {
  if (!isObject(v) || v.v !== VERSION) return false;
  const { source, songs, order, at, detour, queued, position, rest, similar, heard } = v;
  if (!Array.isArray(songs) || !songs.every(isSong) || !Array.isArray(queued) || !queued.every(isQueuedSong)) return false;
  if (source === null ? songs.length > 0 : !isSource(source)) return false;
  if (detour !== null && !isQueuedSong(detour)) return false;
  // Something has to be the current song. Before a source's first song there can only be a queued one.
  if (similar !== undefined && !(source && v.list && isSimilar(similar))) return false;
  if (heard !== undefined && !(Array.isArray(heard) && heard.every(isText))) return false;
  if (!isPlace(at, songs.length) && !(at === -1 && (detour || ((similar as SavedQueue['similar'])?.at ?? -1) >= 0))) return false;
  if (order !== undefined && !(Array.isArray(order) && order.length === songs.length && order.every(Number.isFinite))) return false;
  if (rest !== undefined && !(isObject(rest) && Number.isInteger(rest.offset) && Array.isArray(rest.key))) return false;
  return typeof position === 'number' && position >= 0 && ['off', 'all', 'one'].includes(v.repeat as Repeat);
}
