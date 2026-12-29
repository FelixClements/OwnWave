import { createContext, useCallback, useContext, useEffect, useMemo, useRef, useState, useSyncExternalStore, type ReactNode } from 'react';
import { ApiError, api, call, reasonOf } from '@/api/client';
import type { Artist, Listen, QueueTrack, Station, Track } from '@/api/types';
import { useQueryClient } from '@tanstack/react-query';
import { setBeforeLogout, useAuth } from '@/lib/auth';
import { quoted } from '@/lib/format';
import { showMessage } from '@/lib/message';
import { feedbackPages, fetchQueue, keys, refreshHome, songPages, useFeedback, useHideTrack, useSaveStation } from '@/lib/queries';
import { getSettings, streamQuality, useSettings } from '@/lib/settings';
import { PlayerEngine, playCounts, type Repeat, type Trouble } from './engine';
import { ListenTracker } from './listens';
import { forgetQueue, onForgotten, saveQueue, savedQueue, savedSong, type SavedQueue } from './saved';
import { ListReader, leftOut, similarSource, stationSource, type ListSong, type PlayerSong, type SongList, type Source } from './source';

/** The queue is stored this long after a change. */
const SAVE_AFTER_MS = 1000;
/** Up next shows this many songs of the source. */
const SHOWN = 50;
/** Similar songs go by this many of the last songs that counted as played. */
const GO_BY = 5;
/** A station that takes longer to start says so. */
const SLOW_MS = 700;

type Song = Omit<PlayerSong, 'from'>;
const songsFrom = (songs: readonly Song[], from: Source): PlayerSong[] => songs.map((s) => ({ ...s, from }));
let queuedCount = 0;
/** Without its row: a queued song is not part of the list it was in. */
const queuedSong = ({ key: _row, ...song }: Song, from: Source): PlayerSong => ({ ...song, from, queued: ++queuedCount });

export type NowPlaying = {
  /** What was started last: it plays, or is still loading. While similar songs play, that is what they are similar to. */
  source: Source | null;
  /** What the player has the songs of. It goes on after the queued songs. */
  current: Source | null;
  track: PlayerSong | null;
  /** The songs the user queued, and those the source goes on with. */
  queued: readonly PlayerSong[];
  upcoming: readonly PlayerSong[];
  /** Whether songs come after `upcoming` that are not loaded yet. */
  more: boolean;
  /** The name of the songs that can follow the list. */
  similar: string | null;
  /** The server knows none. */
  nothingSimilar: boolean;
  playing: boolean;
  loading: boolean;
  /** Whether a list plays, which can be shuffled. A station has its own order. */
  list: boolean;
  shuffled: boolean;
  repeat: Repeat;
  /** What went wrong with the source that has this page. */
  error: { href: string; message: string } | null;
  /** The song or artist whose station is being started. */
  starting: string | null;
};

/** The banned songs, to look them up: they are never played as this. */
const BANS: Source = { type: 'library', name: 'Banned songs', href: '/library?tab=banned' };

/**
 * One start of a source. Starting the same source again is a new one, so an
 * answer that comes late never changes a queue that was replaced meanwhile.
 */
type Run = {
  source: Source;
  /** The rest of a list; a station has none and is asked for more forever. */
  list?: ListReader;
  asking: boolean;
  /** The user shuffled the list and waits for the rest of it. */
  shuffling?: boolean;
  /** What its similar songs are from. */
  similar?: Source;
  start: () => void;
};

type PlayerValue = NowPlaying & {
  /** The source when it is a station. */
  station: Pick<Station, 'id' | 'name'> | null;
  /** `shown`: the queue the page shows, played as is instead of a fresh shuffle. */
  playStation: (station: Pick<Station, 'id' | 'name'>, shown?: QueueTrack[]) => Promise<void>;
  /** Plays a list from its first song or from the row with this key, or all of it shuffled. */
  playList: (list: SongList, how?: { from?: string; shuffle?: boolean }) => Promise<void>;
  /** Makes the station of a song, or takes the one there is, and plays it. A song that plays already plays on. */
  startStation: (song: Pick<Track, 'id'>) => Promise<void>;
  /** The same for an artist, from the start of the station. Fails with the reason when it cannot be made. */
  startArtistStation: (artist: Pick<Artist, 'id'>) => Promise<void>;
  toggle: () => void;
  /** Whether a list has ended and waits at its first song. A page then starts what it shows now, which may be more. */
  over: () => boolean;
  next: () => void;
  previous: () => void;
  seek: (seconds: number) => void;
  seekBy: (seconds: number) => void;
  /** Queues songs behind those queued before, or in front of them. `from`: where the user found them. */
  enqueue: (songs: readonly Track[], from: Source, first?: boolean) => void;
  /** These three change the queued songs only: nothing is skipped, hidden or banned. */
  dequeue: (song: PlayerSong) => void;
  moveQueued: (song: PlayerSong, to: number) => void;
  clearQueued: () => void;
  /** Mixes what is still to come of a list, or goes back to its order. */
  setShuffle: (on: boolean) => void;
  /** The next of off, all and one; "all" is for lists only. */
  nextRepeat: () => Repeat;
  like: (track: Track) => void;
  ban: (track: Track) => void;
  /** Lists play the song again. */
  allow: (track: Track) => void;
  /** Keep the song off the station it plays from, for this user. */
  hide: (song: PlayerSong) => void;
  liked: (track: Track) => boolean;
  banned: (track: Track) => boolean;
  expanded: boolean;
  setExpanded: (open: boolean) => void;
};

const PlayerContext = createContext<PlayerValue | null>(null);

/** Position updates (several per second) live outside React state. */
const time = {
  position: 0,
  duration: 0,
  listeners: new Set<() => void>(),
  set(p: number, d: number) {
    this.position = p;
    this.duration = d;
    this.listeners.forEach((l) => l());
  },
};
let timeSnapshot = { position: 0, duration: 0 };
export function usePlaybackTime() {
  return useSyncExternalStore(
    (l) => {
      time.listeners.add(l);
      return () => time.listeners.delete(l);
    },
    () => {
      if (timeSnapshot.position !== time.position || timeSnapshot.duration !== time.duration) {
        timeSnapshot = { position: time.position, duration: time.duration };
      }
      return timeSnapshot;
    },
  );
}

export function streamUrl(trackId: string): string {
  const s = getSettings();
  const q = new URLSearchParams({ quality: streamQuality(s) });
  if (!s.normalize) q.set('normalize', 'false');
  return `/api/stream/${encodeURIComponent(trackId)}?${q}`;
}

/** The server has this long to begin with its answer: it may have to convert the song first. */
const ANSWER_MS = 10_000;
/** Answers that are not about the song: too many requests, and a proxy that does not reach the server. */
const NOT_NOW = [401, 429, 502, 503, 504];

/** Asks for the song once more, only for the status of the answer: an audio element keeps that to itself. */
async function whyNot({ id }: Pick<Track, 'id'>): Promise<Trouble> {
  const s = getSettings();
  try {
    const { response } = await api.GET('/api/stream/{id}', {
      params: { path: { id }, query: { quality: streamQuality(s), normalize: s.normalize } },
      parseAs: 'stream',
      cache: 'no-store',
      signal: AbortSignal.timeout?.(ANSWER_MS),
    });
    void response.body?.cancel().catch(() => {});
    // The page of a proxy or of a Wi-Fi that wants a login is no song.
    return response.headers.get('Content-Type')?.startsWith('text/html') ? 'away' : 'none';
  } catch (e) {
    return e instanceof ApiError && !NOT_NOW.includes(e.status) ? 'broken' : 'away';
  }
}

export const coverUrl = (trackId: string) => `/api/tracks/${encodeURIComponent(trackId)}/cover`;

export function PlayerProvider({ children }: { children: ReactNode }) {
  const settings = useSettings();
  const feedback = useFeedback();
  const hideTrack = useHideTrack();
  const { mutateAsync: saveStation } = useSaveStation();
  const qc = useQueryClient();
  // This is only drawn for a user, and drawn anew for the next one.
  const userId = useAuth().user?.id ?? '';
  const [state, setState] = useState<NowPlaying>({
    source: null,
    current: null,
    track: null,
    queued: [],
    upcoming: [],
    more: false,
    similar: null,
    nothingSimilar: false,
    playing: false,
    loading: false,
    list: false,
    shuffled: false,
    repeat: 'off',
    error: null,
    starting: null,
  });
  const [likes, setLikes] = useState<Record<string, boolean>>({});
  const [expanded, setExpanded] = useState(false);
  /** The last start, which may still be loading, and the one whose songs the engine has. */
  const started = useRef<Run | null>(null);
  const loaded = useRef<Run | null>(null);
  /** The station start that waits for the server, until something else is started. */
  const starting = useRef<{ id: string } | null>(null);
  /** The last songs of this source that counted as played, and the last one that made a sound. */
  const heard = useRef<string[]>([]);
  const sounded = useRef<string | null>(null);
  /** Bans since the lists were loaded, which may not have them yet. */
  const bans = useRef(new Map<string, boolean>());
  /** The playing song is in the history already. */
  const counted = useRef(false);
  const repeat = useRef<Repeat>('off');
  /** What the device keeps of the queue; `changed` since then. */
  const saving = useRef<{ changed: boolean; timer?: ReturnType<typeof setTimeout>; ended: boolean }>({ changed: false, ended: false });
  const latestLikes = useRef(likes);
  latestLikes.current = likes;

  const [listens] = useState(() => new ListenTracker());
  /** Reports a listen, at most once: a failed report is dropped (issue #201 may send it later). `played`: it counts as a play. */
  async function report(listen: Listen | null, played = false) {
    // Signed out: the server would only refuse it.
    if (!listen || !qc.getQueryData(keys.me)) return;
    // keepalive: the page may be closing.
    const sent = await call(api.POST('/api/listens', { body: { listens: [listen] }, keepalive: true })).then(
      () => true,
      () => false,
    );
    // What was played last comes first there.
    if (sent && played && !saving.current.ended) refreshHome(qc);
  }

  const engineRef = useRef<PlayerEngine<PlayerSong> | null>(null);
  if (!engineRef.current && typeof Audio !== 'undefined') {
    engineRef.current = new PlayerEngine<PlayerSong>((t) => streamUrl(t.id), {
      onTrack: (track) => {
        counted.current = false;
        listens.song(track.id, track.from);
        time.set(0, track.duration_seconds ?? 0);
        setLikes((l) => (track.id in l ? l : { ...l, [track.id]: !!track.liked }));
      },
      onChange: () => sync(),
      onEnd: (reason) => void report(listens.end(reason), counted.current),
      onSound: (on) => {
        listens.sound(on);
        if (on) sounded.current = engineRef.current?.current?.id ?? null;
      },
      onPlaying: (playing) => {
        setState((s) => (s.playing === playing ? s : { ...s, playing }));
        if (!playing) changed();
      },
      onTime: (position, duration) => {
        time.set(position, duration);
        const track = engineRef.current?.current;
        // A song that is only shown at a later position has not been heard.
        if (!track || !engineRef.current?.sounding) return;
        saving.current.changed = true; // stored when the page closes, not now
        if (!counted.current && playCounts(position, duration)) {
          counted.current = true;
          heard.current = [...heard.current.filter((id) => id !== track.id), track.id].slice(-GO_BY);
          const station_id = (track.from.type === 'station' && track.from.id) || '';
          void call(api.POST('/api/tracks/{id}/played', { params: { path: { id: track.id } }, body: { station_id } })).catch(() => {});
        }
      },
      onNeedMore: () => void loadMore(),
      onNeedSimilar: (answer) => void findSimilar(answer),
      // The music went on by itself for a while, so silence needs a reason. At the end of a list it does not.
      onNoMoreSimilar: (failed) => showMessage(failed ? 'Playback stopped: could not load more similar songs' : 'Playback stopped: there are no more similar songs'),
      onTrouble: whyNot,
      onAway: () => showMessage('Playback stopped: OwnWave does not answer. Press Play to try again.'),
      onGiveUp: () => showMessage('Playback stopped: these songs could not be played'),
    });
  }
  const engine = engineRef.current;

  /** What plays of a run: a list, or the similar songs after it. */
  function sourceOf(run: Run | null): Source | null {
    if (!run?.list || run !== loaded.current || !engineRef.current?.beyond) return run?.source ?? null;
    return similarTo(run);
  }
  const similarTo = (run: Run) => (run.similar ??= similarSource(run.list!.list));

  function sync() {
    const e = engineRef.current;
    if (!e) return;
    if (loaded.current?.list && !e.tracks.length && !e.waiting) {
      // Its only song was banned. A queued one may still play.
      if (started.current === loaded.current) started.current = null;
      loaded.current = null;
    }
    const run = loaded.current;
    const current = sourceOf(run);
    const last = started.current === run;
    setState((s) => ({
      ...s,
      source: last ? current : s.source,
      current,
      // While the source waits for more songs, the last one stays.
      track: e.current ?? (e.waiting || run?.asking ? s.track : null),
      queued: e.queued,
      upcoming: e.following.slice(0, SHOWN),
      more: !!run && (run.list?.more ?? true),
      similar: run?.list ? similarTo(run).name : null,
      nothingSimilar: e.dry,
      playing: e.playing,
      list: !!run?.list,
      shuffled: e.shuffled,
      repeat: repeat.current,
    }));
    changed();
  }

  /** The queue is stored soon, and at once when the page closes. */
  function changed() {
    const s = saving.current;
    s.changed = true;
    s.timer ??= setTimeout(save, SAVE_AFTER_MS);
  }

  function save() {
    const s = saving.current;
    clearTimeout(s.timer);
    s.timer = undefined;
    // Two tabs can be open: one that did nothing since leaves alone what the other one stored.
    if (!s.changed || s.ended || !engineRef.current) return;
    s.changed = false;
    const run = loaded.current;
    const { source, order, similar = [], at, detour, queued, position, over } = engineRef.current.state;
    if (!source.length && !similar.length && !detour) {
      saveQueue(userId, null);
      return;
    }
    const slim = (song: PlayerSong) => savedSong({ ...song, liked: latestLikes.current[song.id] ?? song.liked });
    const slimFrom = (song: PlayerSong) => ({ ...slim(song), from: song.from });
    // The place of a similar song is kept with it.
    const beyond = at - source.length;
    const apart = beyond >= 0 && !detour;
    const places = order && new Map(order.map((song, i) => [song, i]));
    saveQueue(
      userId,
      {
        source: run?.source ?? null,
        list: !run || !!run.list,
        once: run?.list?.list.once,
        rest: run?.list?.rest(),
        songs: source.map(slim),
        order: places ? source.map((song) => places.get(song)!) : undefined,
        at: Math.min(at, source.length - 1),
        detour: detour && slimFrom(detour),
        queued: queued.map(slimFrom),
        position: apart ? 0 : position,
        over: over || undefined,
        counted: !apart && counted.current,
        repeat: repeat.current,
        similar: similar.length ? { songs: similar.map(slim), at: Math.max(-1, beyond), position: apart ? position : 0, counted: apart && counted.current } : undefined,
        heard: run?.list && heard.current,
      },
      (song) => (song.key === undefined ? undefined : run?.list?.rest(song.key)),
    );
  }

  /** Shows the queue the device kept, paused. */
  function restore(saved: SavedQueue) {
    const e = engineRef.current;
    if (!e) return;
    const { source } = saved;
    const isBanned = (s: ListSong) => bans.current.get(s.id) ?? !!s.banned;
    let run: Run | null = null;
    if (source && saved.list) {
      const songs = saved.songs.map((s, i) => ({ ...s, key: s.key ?? `${i}` }));
      const pages = saved.rest && songPages(saved.rest.key);
      const list: SongList = { source, songs, once: saved.once, rest: pages && { offset: saved.rest!.offset, load: pages.load, key: pages.queryKey } };
      run = { source, list: new ListReader(list, isBanned), asking: false, start: () => void playList(list) };
    } else if (source) {
      run = { source, asking: false, start: () => void playStation({ id: source.id!, name: source.name }) };
    }
    started.current = loaded.current = run;
    const songs = source ? songsFrom(saved.songs, source) : [];
    const { order, similar } = saved;
    const beyond = similar && similar.at >= 0 ? similar : null;
    /** The song that plays: a similar one, unless the user had queued another. */
    const playing = beyond && !saved.detour ? beyond : saved;
    const shown = {
      source: songs,
      order: order ? songs.map((song, i) => [order[i], song] as const).sort(([a], [b]) => a - b).map(([, song]) => song) : null,
      similar: run?.list && similar && songsFrom(similar.songs, similarTo(run)),
      at: beyond ? songs.length + beyond.at : saved.at,
      detour: saved.detour && queuedSong(saved.detour, saved.detour.from),
      queued: saved.queued.map((s) => queuedSong(s, s.from)),
      position: playing.position,
      over: saved.over,
      list: !run || run.list ? { more: !!run?.list?.more } : null,
    };
    repeat.current = saved.repeat;
    e.restore(shown);
    e.setRepeat(saved.repeat);
    counted.current = playing.counted;
    heard.current = saved.heard ?? [];
    // Nothing has changed: another tab may be playing on.
    clearTimeout(saving.current.timer);
    saving.current = { changed: false, ended: false };
    void dropGone(new Set([...songs, ...(shown.similar ?? []), ...shown.queued, ...(shown.detour ? [shown.detour] : [])]), e.current);
  }

  /** Takes out what was deleted or banned since the queue was stored. Other songs that are gone are passed over when it is their turn. */
  async function dropGone(kept: ReadonlySet<PlayerSong>, current: PlayerSong | null) {
    const e = engineRef.current!;
    if (current) {
      await call(api.GET('/api/tracks/{id}', { params: { path: { id: current.id } } })).catch((error: unknown) => {
        if (error instanceof ApiError && error.status === 404) e.remove(current.id, (t) => t === current);
      });
    }
    const banned = new ListReader({ source: BANS, songs: [], rest: { offset: 0, load: feedbackPages('ban').load } }, () => false);
    while (banned.more) {
      const songs = await banned.next().catch(() => null);
      if (!songs) return;
      // One that was banned before was picked all the same.
      for (const { id } of songs) if (bans.current.get(id) !== false) e.remove(id, (t) => kept.has(t) && !t.banned);
    }
  }

  /** Finds songs to go on with after a list. The engine asks once, and drops an answer that comes too late. */
  async function findSimilar(answer: (songs: PlayerSong[] | null) => void) {
    const run = loaded.current;
    const e = engineRef.current;
    const allowed = (id: string | null) => id && !bans.current.get(id);
    const last = heard.current.filter(allowed);
    // Every song was skipped: the last one says at least what the user had chosen.
    if (!last.length && allowed(sounded.current)) last.push(sounded.current!);
    if (!run?.list || !e || !last.length) return answer([]); // no song made a sound
    const body = { track_ids: last, exclude_track_ids: leftOut(e.queued, e.tracks, run.list.ids) };
    const found = await call(api.POST('/api/similar-songs', { body })).catch(() => null);
    answer(found && songsFrom(found.songs.filter((s) => allowed(s.id)), similarTo(run)));
  }

  async function loadMore() {
    const run = loaded.current;
    const e = engineRef.current;
    if (!run || !e || run.asking) return;
    const { source, list } = run;
    run.asking = true;
    const songs: Song[] = [];
    let ok = true;
    do {
      const next = await (list ? list.next() : fetchQueue(source.id!)).catch(() => null);
      if (loaded.current !== run) return; // something else plays by now
      ok = !!next;
      songs.push(...(next ?? []));
      // A shuffled list needs all of it. That can be switched off, or on, meanwhile.
    } while (ok && list?.more && e.shuffled);
    run.asking = false;
    const { shuffling } = run;
    run.shuffling = false;
    const ranOut = !e.current;
    if (list) e.add(songsFrom(songs, source), list.more);
    else if (ok) e.append(songsFrom(songs, source));
    if (ok && !list && !songs.length) {
      // What it plays is gone: its playlist is empty, or the user took off every song.
      if (!ranOut) return; // asked again after the last song
      e.pause();
      setState((s) => ({ ...s, error: { href: source.href, message: 'This station has no songs right now' } }));
      showMessage(`Playback stopped: ${source.name} has no songs right now`);
    } else if (ok) {
      if (ranOut) setState((s) => ({ ...s, error: null }));
    } else if (ranOut && !e.current) {
      // The source has nothing left to play. Until then it goes on without the page, and asks again.
      if (!list) e.pause();
      setState((s) => ({ ...s, error: { href: source.href, message: 'Could not load more songs' } }));
      showMessage(`Playback stopped: could not load more songs of ${source.name}`);
    } else if (shuffling && e.shuffled) {
      showMessage(`Could not load all of ${source.name}: only a part of it is shuffled`);
    }
  }

  useEffect(() => {
    engine?.setVolume(settings.volume);
    engine?.setCrossfade(settings.crossfade);
    engine?.setPlayOn(settings.playOn);
  }, [engine, settings.volume, settings.crossfade, settings.playOn]);

  useEffect(() => () => engine?.dispose(), [engine]);

  useEffect(() => {
    saving.current.ended = false;
    const saved = savedQueue(userId);
    if (saved) restore(saved);
    // The last chance on a phone, which may end a page in the background.
    const hidden = () => document.visibilityState === 'hidden' && save();
    window.addEventListener('pagehide', save);
    document.addEventListener('visibilitychange', hidden);
    const stop = onForgotten(userId, () => (saving.current.ended = true));
    return () => {
      window.removeEventListener('pagehide', save);
      document.removeEventListener('visibilitychange', hidden);
      stop();
      save();
      saving.current.ended = true; // an answer may still come in
    };
    // Once: `userId` stays the same, see above.
  }, []);

  // The page may close now, or come back later from the browser's cache. It
  // cannot know, so the listen ends here. If the song goes on after all, the
  // rest of it is a listen of its own: no second is lost or sent twice.
  useEffect(() => {
    const leave = () => void report(listens.end('stopped'));
    const comeBack = (e: PageTransitionEvent) => {
      if (!e.persisted) return;
      engine?.recheck();
      if (engine?.sounding) listens.sound(true);
    };
    window.addEventListener('pagehide', leave);
    window.addEventListener('pageshow', comeBack);
    setBeforeLogout(() => {
      saving.current.ended = true;
      forgetQueue(userId);
      return report(listens.end('stopped'));
    });
    return () => {
      window.removeEventListener('pagehide', leave);
      window.removeEventListener('pageshow', comeBack);
      setBeforeLogout(async () => {});
    };
  }, [engine, listens, userId]);

  /** Hands the songs of a run to the engine, unless something else was started while they loaded. */
  const play = useCallback(
    async (run: Run, songs: () => Promise<{ songs: readonly Song[]; index: number }>, empty: string, shuffle?: boolean) => {
      if (!engine) return;
      starting.current = null;
      started.current = run;
      setState((s) => ({ ...s, source: run.source, loading: true, error: null }));
      let message = empty;
      const found = await songs().catch((e: unknown) => {
        message = reasonOf(e);
        return null;
      });
      if (started.current !== run) return;
      if (found?.songs.length) {
        loaded.current = run;
        heard.current = [];
        sounded.current = null;
        setState((s) => ({ ...s, loading: false }));
        engine.load(songsFrom(found.songs, run.source), found.index, true, run.list ? { more: run.list.more, shuffled: shuffle } : null);
        return;
      }
      // What was playing goes on, so that is what the player shows. It can be a queued song alone.
      if (engine.current || engine.waiting) started.current = loaded.current;
      const source = sourceOf(started.current);
      setState((s) => ({ ...s, source, loading: false, error: { href: run.source.href, message } }));
    },
    [engine],
  );

  const playStation = useCallback(
    async (station: Pick<Station, 'id' | 'name'>, shown?: QueueTrack[]) => {
      starting.current = null;
      const source = stationSource(station);
      if (started.current?.source.href === source.href && engine?.current) {
        engine.play();
        return;
      }
      const songs = async () => {
        // Play the list the station page shows: the server reshuffles on every fetch.
        const queue = shown?.length ? shown : await fetchQueue(station.id);
        // Used up: the page shows a fresh shuffle next time.
        qc.removeQueries({ queryKey: keys.queue(station.id) });
        return { songs: queue, index: 0 };
      };
      await play({ source, asking: false, start: () => void playStation(station) }, songs, 'This station has no songs right now');
    },
    [engine, qc, play],
  );

  const playList = useCallback(
    async (list: SongList, how: { from?: string; shuffle?: boolean } = {}) => {
      const reader = new ListReader(list, (s) => bans.current.get(s.id) ?? !!s.banned, how.from);
      const run: Run = { source: list.source, list: reader, asking: false, start: () => void playList(list, how) };
      const songs = async () => {
        let { songs } = reader;
        const { index } = reader;
        // Shuffling takes the whole list, so all of it is read first.
        while (reader.more && (how.shuffle || !songs.length) && started.current === run) songs = songs.concat(await reader.next());
        return { songs, index: how.shuffle ? 0 : index };
      };
      await play(run, songs, 'There is nothing to play here.', how.shuffle);
    },
    [play],
  );

  const startStation = useCallback(
    async (song: Pick<Track, 'id'>) => {
      if (!engine || starting.current?.id === song.id) return; // pressed twice
      const start = { id: song.id };
      starting.current = start;
      setState((s) => ({ ...s, starting: song.id }));
      const slow = setTimeout(() => showMessage('Starting the station…'), SLOW_MS);
      const replaced = () => starting.current !== start || saving.current.ended;
      try {
        const station = await saveStation({ body: { song_id: song.id } });
        if (replaced()) return;
        const source = stationSource(station);
        if (loaded.current?.source.href === source.href && engine.current) {
          showMessage(`The station ${quoted(station.name)} plays already`);
          await playStation(station);
          return;
        }
        const queue = await fetchQueue(station.id);
        if (replaced()) return;
        qc.removeQueries({ queryKey: keys.queue(station.id) }); // used up, as in playStation
        const run: Run = { source, asking: false, start: () => void playStation(station) };
        const { current } = engine;
        if (current && (current.id === song.id || current.id === station.song?.id)) {
          // It opens its station anyway. What it was started from stays as it is, so it is one listen.
          started.current = loaded.current = run;
          setState((s) => ({ ...s, loading: false, error: null }));
          engine.continueWith(songsFrom(queue.filter((t) => t.id !== current.id && t.id !== station.song?.id), source));
          showMessage(`Started the station ${quoted(station.name)}. This song plays on.`);
        } else if (queue.length) {
          await play(run, async () => ({ songs: queue, index: 0 }), '');
          showMessage(`Started the station ${quoted(station.name)}`);
        } else {
          showMessage(`The station ${quoted(station.name)} has nothing to play: you banned or hid all of its songs`);
        }
      } catch (e) {
        // The server says why a song cannot have a station.
        if (!replaced()) showMessage(e instanceof ApiError && [400, 409].includes(e.status) ? e.message : 'Could not start the station. Try again.');
      } finally {
        clearTimeout(slow);
        if (starting.current === start) starting.current = null;
        if (!starting.current) setState((s) => ({ ...s, starting: null }));
      }
    },
    [engine, qc, saveStation, play, playStation],
  );

  const startArtistStation = useCallback(
    async (artist: Pick<Artist, 'id'>) => {
      if (starting.current?.id === artist.id) return; // pressed twice
      const start = { id: artist.id };
      starting.current = start;
      setState((s) => ({ ...s, starting: artist.id }));
      try {
        const station = await saveStation({ body: { artist_id: artist.id } });
        if (starting.current === start && !saving.current.ended) await playStation(station);
      } finally {
        if (starting.current === start) starting.current = null;
        if (!starting.current) setState((s) => ({ ...s, starting: null }));
      }
    },
    [saveStation, playStation],
  );

  const like = useCallback(
    (track: Track) => {
      const remove = likes[track.id] ?? !!track.liked;
      setLikes((l) => ({ ...l, [track.id]: !remove }));
      changed();
      feedback.mutate(
        { id: track.id, feedback: 'like', remove },
        { onError: () => setLikes((l) => ({ ...l, [track.id]: remove })) },
      );
    },
    [likes, feedback],
  );

  const ban = useCallback(
    (track: Track) => {
      bans.current.set(track.id, true);
      feedback.mutate({ id: track.id, feedback: 'ban' }, { onError: () => bans.current.delete(track.id) });
      engine?.remove(track.id);
    },
    [engine, feedback],
  );

  const allow = useCallback(
    (track: Track) => {
      bans.current.set(track.id, false);
      feedback.mutate({ id: track.id, feedback: 'ban', remove: true }, { onError: () => bans.current.delete(track.id) });
    },
    [feedback],
  );

  const station = useMemo(() => (state.source?.type === 'station' ? { id: state.source.id!, name: state.source.name } : null), [state.source]);
  const hide = useCallback(
    (song: PlayerSong) => {
      const { from } = song;
      if (from.type !== 'station' || !from.id) return;
      hideTrack.mutate({ stationId: from.id, trackId: song.id });
      engine?.remove(song.id, (t) => t.from.href === from.href);
    },
    [engine, hideTrack],
  );

  const enqueue = useCallback(
    (songs: readonly Track[], from: Source, first = false) => {
      engine?.enqueue(songs.map((s) => queuedSong(s, from)), first);
      showMessage(first ? 'Plays next' : 'Added to queue');
    },
    [engine],
  );

  const setShuffle = useCallback(
    (on: boolean) => {
      engine?.shuffle(on);
      const run = loaded.current;
      if (!engine?.shuffled || !run?.list?.more) return;
      run.shuffling = true;
      void loadMore();
    },
    [engine],
  );

  const nextRepeat = useCallback(() => {
    const modes: Repeat[] = loaded.current?.list ? ['off', 'all', 'one'] : ['off', 'one'];
    // "All" that was set for a list is off to a station: indexOf says -1, and "one" is next.
    const at = Math.max(0, modes.indexOf(repeat.current));
    repeat.current = modes[(at + 1) % modes.length];
    engine?.setRepeat(repeat.current);
    return repeat.current;
  }, [engine]);

  // Lock screen, notification and headset controls.
  useEffect(() => {
    if (!('mediaSession' in navigator)) return;
    const ms = navigator.mediaSession;
    const t = state.track;
    if (t) {
      ms.metadata = new MediaMetadata({
        title: t.title,
        artist: t.artist ?? '',
        album: (t.from.type === 'station' ? t.from.name : t.album) ?? '',
        artwork: [{ src: coverUrl(t.id), sizes: '512x512', type: 'image/jpeg' }],
      });
      document.title = `${t.title}${t.artist ? ` · ${t.artist}` : ''} — OwnWave`;
    } else {
      document.title = 'OwnWave';
    }
    ms.playbackState = state.playing ? 'playing' : 'paused';
  }, [state.track, state.playing]);
  // The next user starts with an empty player.
  useEffect(
    () => () => {
      time.set(0, 0);
      document.title = 'OwnWave';
      if (!('mediaSession' in navigator)) return;
      navigator.mediaSession.metadata = null;
      navigator.mediaSession.playbackState = 'none';
    },
    [],
  );

  useEffect(() => {
    if (!engine || !('mediaSession' in navigator)) return;
    const ms = navigator.mediaSession;
    const handlers: [MediaSessionAction, MediaSessionActionHandler][] = [
      ['play', () => engine.play()],
      ['pause', () => engine.pause()],
      ['nexttrack', () => engine.next()],
      ['previoustrack', () => engine.previous()],
      ['seekto', (d) => d.seekTime != null && engine.seek(d.seekTime)],
    ];
    const set = (on: boolean) => {
      for (const [action, fn] of handlers) {
        try {
          ms.setActionHandler(action, on ? fn : null);
        } catch {
          // unsupported action
        }
      }
    };
    set(true);
    return () => set(false);
  }, [engine]);

  const value = useMemo<PlayerValue>(
    () => ({
      ...state,
      repeat: state.repeat === 'all' && !state.list ? 'off' : state.repeat,
      station,
      playStation,
      playList,
      startStation,
      startArtistStation,
      toggle: () => (engine?.current || engine?.waiting ? engine.toggle() : started.current?.start()),
      over: () => !!engine?.over,
      next: () => engine?.next(),
      previous: () => engine?.previous(),
      seek: (s) => {
        engine?.seek(s);
        changed();
      },
      seekBy: (s) => {
        if (!engine?.current) return;
        engine.seek(engine.position + s);
        changed();
      },
      enqueue,
      dequeue: (song) => engine?.dequeue(song),
      moveQueued: (song, to) => engine?.move(song, to),
      clearQueued: () => engine?.clear(),
      setShuffle,
      nextRepeat,
      like,
      ban,
      allow,
      hide,
      liked: (track) => likes[track.id] ?? !!track.liked,
      banned: (track) => bans.current.get(track.id) ?? !!track.banned,
      expanded,
      setExpanded,
    }),
    [state, station, playStation, playList, startStation, startArtistStation, engine, enqueue, setShuffle, nextRepeat, like, ban, allow, hide, likes, expanded],
  );

  return <PlayerContext.Provider value={value}>{children}</PlayerContext.Provider>;
}

export function usePlayer(): PlayerValue {
  const v = useContext(PlayerContext);
  if (!v) throw new Error('usePlayer outside PlayerProvider');
  return v;
}
