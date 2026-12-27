import { ApiError } from '@/api/client';
import type { PersonalPlaylist, PersonalPlaylistEntry, PersonalPlaylistSongs, Track } from '@/api/types';
import type { ListSong } from '@/player/source';

/** The server gives at most this many entries at a time, and takes at most this many songs in one change. */
const PAGE = 200;
const MAX_CHANGE = 1000;
/** A playlist that keeps changing while it is read is started again this often. */
const TRIES = 3;

/** An entry of a playlist. Its key is the id of the entry: a song can be on it twice. */
export type PlaylistSong = ListSong & {
  /** It shows, but the server has not said yes to it, so nothing can be done with it. */
  pending?: true;
};

/** Behind this entry, or in front. Without either: at the end. */
export type Place = { after?: string; first?: boolean };

type Answer = { playlist: PersonalPlaylist };
export type Added = { added: { id: string; track_id: string }[]; already_there: string[]; missing: string[] };
export type AddResult = Added & {
  /** The rest was refused, after this much was added. */
  stopped?: ChangeError;
};
/** Songs that were removed, and their old place. */
export type Run = PersonalPlaylistSongs;

/** What is asked of the server for one playlist. */
export type PlaylistRequests = {
  read: (offset: number, limit: number) => Promise<Answer & { entries: PersonalPlaylistEntry[] }>;
  add: (body: Run & { allow_duplicates?: boolean }) => Promise<Answer & Added>;
  remove: (ids: string[]) => Promise<Answer & { removed: Run[] }>;
  move: (id: string, place: Place) => Promise<PersonalPlaylist>;
  rename: (name: string) => Promise<PersonalPlaylist>;
  delete: () => Promise<unknown>;
};

/** Why a change did not happen, in words for the user. `again`: trying it once more may help. */
export class ChangeError extends Error {
  constructor(
    message: string,
    readonly again: boolean,
  ) {
    super(message);
  }
}

/** What a page shows. The songs are those from the start as far as they are loaded. */
export type PlaylistView = {
  playlist: PersonalPlaylist | null;
  songs: readonly PlaylistSong[];
  more: boolean;
  /** The next page is on its way, or could not be read. */
  reading: boolean;
  readFailed: boolean;
  /** It was deleted, here or on another device. */
  gone: boolean;
  /** It could not be read at all. */
  error: Error | null;
};

type Loaded = {
  playlist: PersonalPlaylist;
  songs: readonly PlaylistSong[];
  /** The songs are not those of this version: something happened that was not read yet. */
  behind?: boolean;
};

type Change = {
  /** The entry it moves. A later move of it takes the place of one that still waits. */
  moves?: string;
  /** Doing it twice is not the same as doing it once. */
  twice?: boolean;
  /** What shows until the server has answered. */
  show: (now: Loaded) => Loaded;
  /** Asks the server. The result has the playlist of each answer, and says how what was loaded has changed. */
  send: () => Promise<{ answers: PersonalPlaylist[]; songs?: (songs: readonly PlaylistSong[], whole: boolean) => readonly PlaylistSong[]; result: unknown }>;
  resolve: (result: never) => void;
  reject: (e: ChangeError) => void;
  promise: Promise<unknown>;
};

const statusOf = (e: unknown) => (e instanceof ApiError ? e.status : 0);
const secondsOf = (songs: readonly PlaylistSong[]) => songs.reduce((n, s) => n + (s.duration_seconds ?? 0), 0);
const songOf = ({ id, track }: PersonalPlaylistEntry): PlaylistSong => ({ ...track, key: id });
/** Only what a song is, not where it was found. */
const plain = ({ id, title, artist, artists, album, duration_seconds, release_id, liked, banned }: Track): Track => ({ id, title, artist, artists, album, duration_seconds, release_id, liked, banned });

/** The songs with others put at a place, or null when that is not in the part that is loaded. */
function putAt(songs: readonly PlaylistSong[], place: Place, put: readonly PlaylistSong[], whole: boolean): readonly PlaylistSong[] | null {
  let at = place.first ? 0 : songs.findIndex((s) => s.key === place.after) + 1;
  // Like the server: behind an entry that is gone is the end.
  if (!place.first && at === 0) at = whole ? songs.length : -1;
  return at < 0 ? null : [...songs.slice(0, at), ...put, ...songs.slice(at)];
}

/**
 * One personal playlist: what the server has of it, and the changes on top of
 * that which it has not answered yet.
 *
 * Everything asked of the server takes turns, reading too. So the answer to a
 * change is about the order the user saw, a page belongs to the entries that
 * are loaded, and a late answer never puts back an older order. What shows is
 * always what the server had last, with the waiting changes made to it. One
 * that is refused is left out, and the others stay.
 *
 * Another device can change the playlist too. Its version tells: it is
 * compared before the first of some changes, with each page, and with the one
 * that the server had before each change. When it differs, the playlist is
 * read again before anything else is asked.
 */
export class PlaylistChanges {
  /** What the server had at its last answer. */
  private loaded: Loaded | null = null;
  private waiting: Change[] = [];
  private sending: Change | null = null;
  private running = false;
  private ended = false;
  /** What to read when it is its turn. */
  private toOpen = false;
  private toCheck = false;
  private toReadOn = false;
  private readFailed = false;
  private gone = false;
  private error: Error | null = null;
  /** The real ids of entries that were shown before the server made them. */
  private readonly ids = new Map<string, string>();
  private made = 0;
  private readonly listeners = new Set<() => void>();
  private shown: PlaylistView | null = null;

  /** `tell` gets the playlist after each answer, or null when it is gone. */
  constructor(
    private readonly requests: PlaylistRequests,
    private readonly tell: (playlist: PersonalPlaylist | null) => void = () => {},
  ) {}

  readonly subscribe = (listener: () => void) => {
    this.listeners.add(listener);
    return () => void this.listeners.delete(listener);
  };

  /** Stays the same object until something changes. */
  get view(): PlaylistView {
    if (!this.shown) {
      const now = this.loaded && this.waiting.reduce((l, c) => c.show(l), this.loaded);
      this.shown = {
        playlist: now?.playlist ?? null,
        songs: now?.songs ?? [],
        more: !!this.loaded && !this.whole,
        reading: this.toReadOn,
        readFailed: this.readFailed,
        gone: this.gone,
        error: this.error,
      };
    }
    return this.shown;
  }

  /** Reads the playlist for a page. If it was read before, asks whether it has changed. */
  open() {
    this.ended = false; // React's strict mode takes a page away once and puts it back
    if (this.loaded) this.toCheck = true;
    else this.toOpen = true;
    this.error = null;
    this.changed();
    void this.run();
  }

  loadMore() {
    if (!this.loaded || this.whole || this.toReadOn) return;
    this.toReadOn = true;
    this.readFailed = false;
    this.changed();
    void this.run();
  }

  /**
   * Adds songs. Those that are on it already are left out and reported, unless
   * `again`. Only then it is known what will be added, and shows at once.
   */
  add(tracks: readonly Track[], { place = {}, again }: { place?: Place; again?: boolean } = {}): Promise<AddResult> {
    const songs: PlaylistSong[] = tracks.map((t) => ({ ...plain(t), key: `new ${++this.made}`, pending: true }));
    const early = again ? songs : [];
    return this.change<AddResult>({
      twice: again,
      show: ({ playlist, songs }) => {
        const now = putAt(songs, this.real(place), early, songs.length >= playlist.song_count);
        return early.length ? { playlist: counted(playlist, early, 1), songs: now ?? songs } : { playlist, songs };
      },
      send: async () => {
        const to = this.real(place);
        const all: AddResult = { added: [], already_there: [], missing: [] };
        const answers: PersonalPlaylist[] = [];
        let next: Place = to;
        for (let i = 0; i < tracks.length; i += MAX_CHANGE) {
          try {
            const part = await this.requests.add({ track_ids: tracks.slice(i, i + MAX_CHANGE).map((t) => t.id), ...next, ...(again && { allow_duplicates: true }) });
            answers.push(part.playlist);
            all.added.push(...part.added);
            all.already_there.push(...part.already_there);
            all.missing.push(...part.missing);
            const last = part.added.at(-1);
            if (last) next = { after: last.id };
          } catch (e) {
            if (!answers.length) throw e;
            // The part before it is on the playlist: the user has to know, and can undo it.
            all.stopped = this.reason(e, null);
            this.toCheck = true;
            break;
          }
        }
        // The server leaves some out, but keeps the order.
        let at = 0;
        const entries = all.added.map(({ id, track_id }): PlaylistSong => {
          while (songs[at].id !== track_id) at++;
          const { pending: _, key, ...song } = songs[at++];
          this.ids.set(key, id);
          return { ...song, key: id };
        });
        return { answers, songs: (now, whole) => putAt(now, to, entries, whole) ?? now, result: all };
      },
    });
  }

  /** Removes entries. The answer is what `add` needs to put them back. */
  remove(keys: readonly string[]): Promise<Run[]> {
    const left = (songs: readonly PlaylistSong[]) => {
      const gone = new Set(keys);
      return songs.filter((s) => !gone.has(s.key));
    };
    return this.change<Run[]>({
      show: ({ playlist, songs }) => ({ playlist: counted(playlist, songs.filter((s) => keys.includes(s.key)), -1), songs: left(songs) }),
      send: async () => {
        const removed: Run[] = [];
        const answers: PersonalPlaylist[] = [];
        for (let i = 0; i < keys.length; i += MAX_CHANGE) {
          const part = await this.requests.remove(keys.slice(i, i + MAX_CHANGE));
          answers.push(part.playlist);
          removed.push(...part.removed);
        }
        return { answers, songs: left, result: removed };
      },
    });
  }

  /** Moves an entry behind another one, or to the front. */
  move(key: string, place: Place): Promise<void> {
    const moved = (songs: readonly PlaylistSong[]) => {
      const song = songs.find((s) => s.key === key);
      const { first, after } = this.real(place);
      if (!song || (!first && !songs.some((s) => s.key === after))) return songs;
      return putAt(songs.filter((s) => s !== song), { first, after }, [song], true)!;
    };
    return this.change<void>({
      moves: key,
      show: ({ playlist, songs }) => ({ playlist, songs: moved(songs) }),
      send: async () => ({ answers: [await this.requests.move(key, this.real(place))], songs: moved, result: undefined }),
    });
  }

  rename(name: string): Promise<void> {
    return this.change<void>({
      show: ({ playlist, songs }) => ({ playlist: { ...playlist, name }, songs }),
      send: async () => ({ answers: [await this.requests.rename(name)], result: undefined }),
    });
  }

  /** Deletes the playlist. That another device did so already is fine. */
  delete(): Promise<void> {
    return this.change<void>({
      show: (now) => now,
      send: async () => {
        await this.requests.delete().catch((e: unknown) => {
          if (statusOf(e) !== 404) throw e;
        });
        this.isGone();
        return { answers: [], result: undefined };
      },
    });
  }

  /** The user is gone: nothing more is sent, and nobody hears of what was. */
  dispose() {
    this.ended = true;
    this.waiting = [];
    this.listeners.clear();
  }

  private get whole() {
    return !!this.loaded && this.loaded.songs.length >= this.loaded.playlist.song_count;
  }

  private real({ first, after }: Place): Place {
    return first ? { first } : after === undefined ? {} : { after: this.ids.get(after) ?? after };
  }

  private changed() {
    this.shown = null;
    this.listeners.forEach((l) => l());
  }

  private change<T>(what: Pick<Change, 'moves' | 'twice' | 'show' | 'send'>): Promise<T> {
    if (this.ended) return new Promise(() => {});
    const last = this.waiting.at(-1);
    if (what.moves && last && last !== this.sending && last.moves === what.moves) {
      Object.assign(last, what);
      this.changed();
      return last.promise as Promise<T>;
    }
    let settle!: Pick<Change, 'resolve' | 'reject'>;
    const promise = new Promise<T>((resolve, reject) => (settle = { resolve: resolve as Change['resolve'], reject }));
    this.waiting.push({ ...what, ...settle, promise });
    // Another device may have changed it since the last answer.
    if (!this.running && this.loaded) this.toCheck = true;
    this.changed();
    void this.run();
    return promise;
  }

  /** Does one thing after the other until there is nothing left to do. */
  private async run() {
    if (this.running) return;
    this.running = true;
    while (!this.ended) {
      if (this.toOpen) await this.start();
      else if (this.toCheck) await this.check();
      else if (this.waiting.length) await this.send(this.waiting[0]);
      else if (this.toReadOn) await this.readOn();
      else break;
      if (!this.ended) this.changed();
    }
    this.running = false;
  }

  private async send(change: Change) {
    this.sending = change;
    try {
      const { answers, songs, result } = await change.send();
      if (this.ended) return;
      this.waiting.shift();
      const playlist = answers.at(-1);
      const { loaded } = this;
      if (loaded && playlist) {
        // Each answer has to go on from the version before it, or something else came in between.
        const follows = answers.every(({ previous_version: before }, i) => !before || before === (answers[i - 1] ?? loaded.playlist).version);
        const behind = loaded.behind || !follows;
        this.loaded = { playlist, songs: songs?.(loaded.songs, this.whole) ?? loaded.songs, behind };
        if (behind) this.toCheck = true;
      }
      if (playlist) this.tell(playlist);
      change.resolve(result as never);
    } catch (e) {
      if (this.ended) return;
      const status = statusOf(e);
      const lost = status === 0 || (status >= 500 && status !== 503);
      // What shows stays until it is known what the server has.
      let same: boolean | null = null;
      if (status !== 400) same = await this.check();
      if (this.ended) return;
      this.waiting.shift();
      const why = this.reason(e, same, change);
      change.reject(why);
      // The next ones would meet the same, and were made to an order that never was.
      if (lost || status === 503 || this.gone) this.waiting.splice(0).forEach((c) => c.reject(why));
    } finally {
      this.sending = null;
    }
  }

  /** `same`: whether the server has the playlist as it was before, if that is known. */
  private reason(e: unknown, same: boolean | null, change?: Change): ChangeError {
    const status = statusOf(e);
    if (this.gone || (status === 404 && !this.loaded)) {
      this.isGone();
      return new ChangeError('this playlist no longer exists', false);
    }
    if (status === 409 && change?.moves) return new ChangeError('another device changed this playlist. It shows what is on it now', false);
    if (status === 503) return new ChangeError((e as Error).message, true);
    if (status !== 0 && status < 500) return new ChangeError((e as Error).message, false);
    if (same === false) return new ChangeError('the server gave no answer. The playlist shows what is on it now', false);
    return new ChangeError(status ? (e as Error).message : 'the server cannot be reached', same ?? !change?.twice);
  }

  private isGone() {
    if (this.gone) return;
    this.gone = true;
    this.loaded = null;
    this.toOpen = this.toCheck = this.toReadOn = false;
    this.tell(null);
  }

  /** Reads the playlist again if its version is another one. Says whether it was the same, or null when that is not known. */
  private async check(): Promise<boolean | null> {
    this.toCheck = false;
    const { loaded } = this;
    if (!loaded) return null;
    try {
      if (loaded.behind) {
        await this.read(loaded.songs.length);
        return null;
      }
      const { playlist } = await this.requests.read(0, 1);
      if (this.ended) return null;
      const same = playlist.version === loaded.playlist.version;
      if (same) this.loaded = { ...loaded, playlist }; // the name can be new
      else await this.read(loaded.songs.length);
      return same;
    } catch (e) {
      if (statusOf(e) === 404 && !this.ended) this.isGone();
      return null; // the next page or change finds out
    }
  }

  private async start() {
    this.toOpen = false;
    try {
      await this.read(PAGE);
    } catch (e) {
      if (this.ended) return;
      if (statusOf(e) === 404 || statusOf(e) === 400) this.isGone();
      else this.error = e as Error;
    }
  }

  private async readOn() {
    const { songs, playlist, behind } = this.loaded!;
    try {
      const page = behind ? null : await this.requests.read(songs.length, PAGE);
      if (this.ended) return;
      if (page?.playlist.version !== playlist.version) await this.read(songs.length + PAGE);
      else this.loaded = { playlist: page.playlist, songs: [...songs, ...page.entries.map(songOf)] };
    } catch (e) {
      if (statusOf(e) === 404 && !this.ended) this.isGone();
      this.readFailed = true;
    }
    this.toReadOn = false;
  }

  /** Reads at least `count` songs from the start, all of one version. */
  private async read(count: number) {
    for (let tries = 1; ; tries++) {
      const { playlist, entries } = await this.requests.read(0, PAGE);
      const songs = entries.map(songOf);
      let same = true;
      while (same && songs.length < Math.min(count, playlist.song_count)) {
        const page = await this.requests.read(songs.length, PAGE);
        same = page.playlist.version === playlist.version && page.entries.length > 0;
        if (same) songs.push(...page.entries.map(songOf));
      }
      if (this.ended) return;
      // It keeps changing: what is there belongs together, and the page asks for more.
      if (same || tries === TRIES) {
        this.loaded = { playlist, songs };
        this.gone = false;
        this.tell(playlist);
        return;
      }
    }
  }
}

/** The playlist with these songs more (1) or less (-1). */
function counted(playlist: PersonalPlaylist, songs: readonly PlaylistSong[], by: 1 | -1): PersonalPlaylist {
  return { ...playlist, song_count: playlist.song_count + by * songs.length, duration_seconds: Math.max(0, playlist.duration_seconds + by * secondsOf(songs)) };
}
