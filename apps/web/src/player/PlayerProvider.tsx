import { createContext, useCallback, useContext, useEffect, useMemo, useRef, useState, useSyncExternalStore, type ReactNode } from 'react';
import { ApiError, api, call } from '@/api/client';
import type { Listen, QueueTrack, Station, Track } from '@/api/types';
import { useQueryClient } from '@tanstack/react-query';
import { setBeforeLogout, useAuth } from '@/lib/auth';
import { showMessage } from '@/lib/message';
import { feedbackPages, fetchQueue, keys, songPages, useFeedback, useHideTrack } from '@/lib/queries';
import { getSettings, streamQuality, useSettings } from '@/lib/settings';
import { PlayerEngine, type Repeat } from './engine';
import { ListenTracker } from './listens';
import { forgetQueue, onForgotten, saveQueue, savedQueue, savedSong, type SavedQueue } from './saved';
import { ListReader, stationSource, type ListSong, type PlayerSong, type SongList, type Source } from './source';

/** A play counts (history, "recently played last") after this many seconds or half the track. */
const PLAY_COUNTS_AFTER = 30;

/** The queue is stored this long after a change. */
const SAVE_AFTER_MS = 1000;
/** Up next shows this many songs of the source. */
const SHOWN = 50;

type Song = Omit<PlayerSong, 'from'>;
const songsFrom = (songs: readonly Song[], from: Source): PlayerSong[] => songs.map((s) => ({ ...s, from }));
let queuedCount = 0;
/** Without its row: a queued song is not part of the list it was in. */
const queuedSong = ({ key: _row, ...song }: Song, from: Source): PlayerSong => ({ ...song, from, queued: ++queuedCount });

export type NowPlaying = {
  /** What was started last: it plays, or is still loading. */
  source: Source | null;
  /** What the player has the songs of. It goes on after the queued songs. */
  current: Source | null;
  track: PlayerSong | null;
  /** The songs the user queued, and those the source goes on with. */
  queued: readonly PlayerSong[];
  upcoming: readonly PlayerSong[];
  /** Whether songs come after `upcoming` that are not loaded yet. */
  more: boolean;
  playing: boolean;
  loading: boolean;
  /** Whether a list plays, which can be shuffled. A station has its own order. */
  list: boolean;
  shuffled: boolean;
  repeat: Repeat;
  /** What went wrong with the source that has this page. */
  error: { href: string; message: string } | null;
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
  start: () => void;
};

type PlayerValue = NowPlaying & {
  /** The source when it is a station. */
  station: Pick<Station, 'id' | 'name'> | null;
  /** `shown`: the queue the page shows, played as is instead of a fresh shuffle. */
  playStation: (station: Pick<Station, 'id' | 'name'>, shown?: QueueTrack[]) => Promise<void>;
  /** Plays a list from its first song or from the row with this key, or all of it shuffled. */
  playList: (list: SongList, how?: { from?: string; shuffle?: boolean }) => Promise<void>;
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

export const coverUrl = (trackId: string) => `/api/tracks/${encodeURIComponent(trackId)}/cover`;

export function PlayerProvider({ children }: { children: ReactNode }) {
  const settings = useSettings();
  const feedback = useFeedback();
  const hideTrack = useHideTrack();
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
    playing: false,
    loading: false,
    list: false,
    shuffled: false,
    repeat: 'off',
    error: null,
  });
  const [likes, setLikes] = useState<Record<string, boolean>>({});
  const [expanded, setExpanded] = useState(false);
  /** The last start, which may still be loading, and the one whose songs the engine has. */
  const started = useRef<Run | null>(null);
  const loaded = useRef<Run | null>(null);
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
  /** Reports a listen, at most once: a failed report is dropped (issue #201 may send it later). */
  async function report(listen: Listen | null) {
    // Signed out: the server would only refuse it.
    if (!listen || !qc.getQueryData(keys.me)) return;
    // keepalive: the page may be closing.
    await call(api.POST('/api/listens', { body: { listens: [listen] }, keepalive: true })).catch(() => {});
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
      onEnd: (reason) => void report(listens.end(reason)),
      onSound: (on) => listens.sound(on),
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
        if (!counted.current && position >= Math.min(PLAY_COUNTS_AFTER, duration / 2 || PLAY_COUNTS_AFTER)) {
          counted.current = true;
          const station_id = (track.from.type === 'station' && track.from.id) || '';
          void call(api.POST('/api/tracks/{id}/played', { params: { path: { id: track.id } }, body: { station_id } })).catch(() => {});
        }
      },
      onNeedMore: () => void loadMore(),
      onGiveUp: () => showMessage('Playback stopped: these songs could not be played'),
    });
  }
  const engine = engineRef.current;

  function sync() {
    const e = engineRef.current;
    if (!e) return;
    const run = loaded.current;
    setState((s) => ({
      ...s,
      current: run?.source ?? null,
      // While the source waits for more songs, the last one stays.
      track: e.current ?? (e.waiting || run?.asking ? s.track : null),
      queued: e.queued,
      upcoming: e.following.slice(0, SHOWN),
      more: !!run && (run.list?.more ?? true),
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
    const { source, order, at, detour, queued, position, over } = engineRef.current.state;
    if (!source.length && !detour) {
      saveQueue(userId, null);
      return;
    }
    const slim = (song: PlayerSong) => savedSong({ ...song, liked: latestLikes.current[song.id] ?? song.liked });
    const slimFrom = (song: PlayerSong) => ({ ...slim(song), from: song.from });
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
        at,
        detour: detour && slimFrom(detour),
        queued: queued.map(slimFrom),
        position,
        over: over || undefined,
        counted: counted.current,
        repeat: repeat.current,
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
    const { order } = saved;
    const shown = {
      source: songs,
      order: order ? songs.map((song, i) => [order[i], song] as const).sort(([a], [b]) => a - b).map(([, song]) => song) : null,
      at: saved.at,
      detour: saved.detour && queuedSong(saved.detour, saved.detour.from),
      queued: saved.queued.map((s) => queuedSong(s, s.from)),
      position: saved.position,
      over: saved.over,
      list: !run || run.list ? { more: !!run?.list?.more } : null,
    };
    repeat.current = saved.repeat;
    e.setRepeat(saved.repeat);
    e.restore(shown);
    counted.current = saved.counted;
    setState((s) => ({ ...s, source }));
    // Nothing has changed: another tab may be playing on.
    clearTimeout(saving.current.timer);
    saving.current = { changed: false, ended: false };
    void dropGone(new Set([...songs, ...shown.queued, ...(shown.detour ? [shown.detour] : [])]), e.current);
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
    if (ok) {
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
  }, [engine, settings.volume, settings.crossfade]);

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
    const comeBack = (e: PageTransitionEvent) => e.persisted && engine?.sounding && listens.sound(true);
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
      started.current = run;
      setState((s) => ({ ...s, source: run.source, loading: true, error: null }));
      let message = empty;
      const found = await songs().catch((e: unknown) => {
        message = e instanceof Error ? e.message : 'Could not load the songs';
        return null;
      });
      if (started.current !== run) return;
      if (found?.songs.length) {
        loaded.current = run;
        setState((s) => ({ ...s, loading: false }));
        engine.load(songsFrom(found.songs, run.source), found.index, true, run.list ? { more: run.list.more, shuffled: shuffle } : null);
        return;
      }
      // What was playing goes on, so that is what the player shows. It can be a queued song alone.
      if (engine.current || engine.waiting) started.current = loaded.current;
      const source = started.current?.source ?? null;
      setState((s) => ({ ...s, source, loading: false, error: { href: run.source.href, message } }));
    },
    [engine],
  );

  const playStation = useCallback(
    async (station: Pick<Station, 'id' | 'name'>, shown?: QueueTrack[]) => {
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
      await play({ source, asking: false, start: () => void playStation(station) }, songs, 'This station has no tracks yet.');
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
      if (engine && !engine.tracks.length && loaded.current?.list && !engine.waiting) {
        // It was the only song of the list. A queued one may still play.
        if (started.current === loaded.current) {
          started.current = null;
          setState((s) => ({ ...s, source: null }));
        }
        loaded.current = null;
        sync();
      }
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
    for (const [action, fn] of handlers) {
      try {
        ms.setActionHandler(action, fn);
      } catch {
        // unsupported action
      }
    }
  }, [engine]);

  const value = useMemo<PlayerValue>(
    () => ({
      ...state,
      repeat: state.repeat === 'all' && !state.list ? 'off' : state.repeat,
      station,
      playStation,
      playList,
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
    [state, station, playStation, playList, engine, enqueue, setShuffle, nextRepeat, like, ban, allow, hide, likes, expanded],
  );

  return <PlayerContext.Provider value={value}>{children}</PlayerContext.Provider>;
}

export function usePlayer(): PlayerValue {
  const v = useContext(PlayerContext);
  if (!v) throw new Error('usePlayer outside PlayerProvider');
  return v;
}
