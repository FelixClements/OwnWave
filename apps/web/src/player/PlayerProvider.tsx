import { createContext, useCallback, useContext, useEffect, useMemo, useRef, useState, useSyncExternalStore, type ReactNode } from 'react';
import { api, call } from '@/api/client';
import type { Listen, QueueTrack, Station, Track } from '@/api/types';
import { useQueryClient } from '@tanstack/react-query';
import { setBeforeLogout } from '@/lib/auth';
import { fetchQueue, keys, useFeedback, useHideTrack } from '@/lib/queries';
import { getSettings, streamQuality, useSettings } from '@/lib/settings';
import { PlayerEngine } from './engine';
import { ListenTracker } from './listens';
import { ListReader, shuffled, stationSource, type SongList, type Source } from './source';

/** A play counts (history, "recently played last") after this many seconds or half the track. */
const PLAY_COUNTS_AFTER = 30;

type Song = Track & Pick<QueueTrack, 'similar'> & { /** Its row, when it plays from a list. */ key?: string };
/** A queued song and what it is played from, so songs of several sources can share a queue. */
export type QueuedSong = Song & { from: Source };
const queued = (songs: Song[], from: Source): QueuedSong[] => songs.map((s) => ({ ...s, from }));

export type NowPlaying = {
  /** What was started last: it plays, or is still loading. */
  source: Source | null;
  track: QueuedSong | null;
  upcoming: readonly QueuedSong[];
  /** Whether songs come after `upcoming` that are not loaded yet. */
  more: boolean;
  playing: boolean;
  loading: boolean;
  /** What went wrong with the source that has this page. */
  error: { href: string; message: string } | null;
};

/**
 * One start of a source. Starting the same source again is a new one, so an
 * answer that comes late never changes a queue that was replaced meanwhile.
 */
type Run = {
  source: Source;
  /** The rest of a list; a station has none and is asked for more forever. */
  list?: ListReader;
  asking: boolean;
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
  next: () => void;
  previous: () => void;
  seek: (seconds: number) => void;
  like: (track: Track) => void;
  ban: (track: Track) => void;
  /** Lists play the song again. */
  allow: (track: Track) => void;
  /** Keep the song off the station that is playing, for this user. */
  hide: (track: Track) => void;
  liked: (track: Track) => boolean;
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
  const [state, setState] = useState<NowPlaying>({ source: null, track: null, upcoming: [], more: false, playing: false, loading: false, error: null });
  const [likes, setLikes] = useState<Record<string, boolean>>({});
  const [expanded, setExpanded] = useState(false);
  /** The last start, which may still be loading, and the one whose songs the engine has. */
  const started = useRef<Run | null>(null);
  const loaded = useRef<Run | null>(null);
  /** Bans since the lists were loaded, which may not have them yet. */
  const bans = useRef(new Map<string, boolean>());
  const counted = useRef<string | null>(null);

  const [listens] = useState(() => new ListenTracker());
  /** Reports a listen, at most once: a failed report is dropped (issue #201 may send it later). */
  async function report(listen: Listen | null) {
    // Signed out: the server would only refuse it.
    if (!listen || !qc.getQueryData(keys.me)) return;
    // keepalive: the page may be closing.
    await call(api.POST('/api/listens', { body: { listens: [listen] }, keepalive: true })).catch(() => {});
  }

  const engineRef = useRef<PlayerEngine<QueuedSong> | null>(null);
  if (!engineRef.current && typeof Audio !== 'undefined') {
    engineRef.current = new PlayerEngine<QueuedSong>((t) => streamUrl(t.id), {
      onTrack: (track) => {
        counted.current = null;
        listens.song(track.id, track.from);
        time.set(0, track.duration_seconds ?? 0);
        setLikes((l) => (track.id in l ? l : { ...l, [track.id]: !!track.liked }));
        sync();
      },
      onEnd: (reason) => void report(listens.end(reason)),
      onSound: (on) => listens.sound(on),
      onPlaying: (playing) => setState((s) => (s.playing === playing ? s : { ...s, playing })),
      onTime: (position, duration) => {
        time.set(position, duration);
        const track = engineRef.current?.current;
        if (track && counted.current !== track.id && position >= Math.min(PLAY_COUNTS_AFTER, duration / 2 || PLAY_COUNTS_AFTER)) {
          counted.current = track.id;
          const station_id = (track.from.type === 'station' && track.from.id) || '';
          void call(api.POST('/api/tracks/{id}/played', { params: { path: { id: track.id } }, body: { station_id } })).catch(() => {});
        }
      },
      onNeedMore: () => void loadMore(),
      onError: () => {},
    });
  }
  const engine = engineRef.current;

  function sync() {
    const e = engineRef.current;
    if (!e) return;
    const more = loaded.current?.list?.more ?? true;
    setState((s) => ({ ...s, track: e.current, upcoming: e.upcoming.slice(0, 50), more, playing: e.playing }));
  }

  async function loadMore() {
    const run = loaded.current;
    const e = engineRef.current;
    if (!run || !e || run.asking) return;
    const { source, list } = run;
    run.asking = true;
    const next = await (list ? list.next() : fetchQueue(source.id!)).catch(() => null);
    run.asking = false;
    if (loaded.current !== run) return; // something else plays by now
    if (list) {
      const waited = e.waiting;
      e.add(queued(next ?? [], source), list.more);
      // The list goes on without it for now, until it runs out.
      if (waited) setState((s) => ({ ...s, error: next ? null : { href: source.href, message: 'Could not load more songs' } }));
      if (!next) return;
    } else if (next) {
      e.append(queued(next, source));
    } else {
      return; // Asked again when the queue runs out.
    }
    sync();
  }

  useEffect(() => {
    engine?.setVolume(settings.volume);
    engine?.setCrossfade(settings.crossfade);
  }, [engine, settings.volume, settings.crossfade]);

  useEffect(() => () => engine?.dispose(), [engine]);

  // The page may close now, or come back later from the browser's cache. It
  // cannot know, so the listen ends here. If the song goes on after all, the
  // rest of it is a listen of its own: no second is lost or sent twice.
  useEffect(() => {
    const leave = () => void report(listens.end('stopped'));
    const comeBack = (e: PageTransitionEvent) => e.persisted && engine?.sounding && listens.sound(true);
    window.addEventListener('pagehide', leave);
    window.addEventListener('pageshow', comeBack);
    setBeforeLogout(() => report(listens.end('stopped')));
    return () => {
      window.removeEventListener('pagehide', leave);
      window.removeEventListener('pageshow', comeBack);
      setBeforeLogout(async () => {});
    };
  }, [engine, listens]);

  /** Hands the songs of a run to the engine, unless something else was started while they loaded. */
  const play = useCallback(
    async (run: Run, songs: () => Promise<{ songs: Song[]; index: number }>, empty: string) => {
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
        engine.load(queued(found.songs, run.source), found.index, true, run.list ?? null);
        return;
      }
      // What was playing goes on, so that is what the player shows.
      if (loaded.current && (engine.current || engine.waiting)) started.current = loaded.current;
      const { source } = started.current;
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
        let { songs, index } = reader;
        // Shuffling takes the whole list, so all of it is read first.
        while (reader.more && (how.shuffle || !songs.length) && started.current === run) songs = songs.concat(await reader.next());
        if (how.shuffle) [songs, index] = [shuffled(songs), 0];
        return { songs, index };
      };
      await play(run, songs, 'There is nothing to play here.');
    },
    [play],
  );

  const like = useCallback(
    (track: Track) => {
      const remove = likes[track.id] ?? !!track.liked;
      setLikes((l) => ({ ...l, [track.id]: !remove }));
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
      sync();
      if (engine && !engine.tracks.length && loaded.current?.list && !engine.waiting) {
        // It was the only song of the list.
        started.current = loaded.current = null;
        setState((s) => ({ ...s, source: null }));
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
    (track: Track) => {
      const { type, id } = loaded.current?.source ?? {};
      if (type !== 'station' || !id) return;
      hideTrack.mutate({ stationId: id, trackId: track.id });
      engine?.remove(track.id);
      sync();
    },
    [engine, hideTrack],
  );

  // Lock screen, notification and headset controls.
  useEffect(() => {
    if (!('mediaSession' in navigator)) return;
    const ms = navigator.mediaSession;
    const t = state.track;
    if (t) {
      ms.metadata = new MediaMetadata({
        title: t.title,
        artist: t.artist ?? '',
        album: station?.name ?? t.album ?? '',
        artwork: [{ src: coverUrl(t.id), sizes: '512x512', type: 'image/jpeg' }],
      });
      document.title = `${t.title}${t.artist ? ` · ${t.artist}` : ''} — OwnWave`;
    } else {
      document.title = 'OwnWave';
    }
    ms.playbackState = state.playing ? 'playing' : 'paused';
  }, [state.track, state.playing, station]);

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
      station,
      playStation,
      playList,
      toggle: () => (engine?.current || engine?.waiting ? engine.toggle() : started.current?.start()),
      next: () => engine?.next(),
      previous: () => engine?.previous(),
      seek: (s) => engine?.seek(s),
      like,
      ban,
      allow,
      hide,
      liked: (track) => likes[track.id] ?? !!track.liked,
      expanded,
      setExpanded,
    }),
    [state, station, playStation, playList, engine, like, ban, allow, hide, likes, expanded],
  );

  return <PlayerContext.Provider value={value}>{children}</PlayerContext.Provider>;
}

export function usePlayer(): PlayerValue {
  const v = useContext(PlayerContext);
  if (!v) throw new Error('usePlayer outside PlayerProvider');
  return v;
}
