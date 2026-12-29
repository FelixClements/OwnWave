import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { LOOKAHEAD, PlayerEngine, type AudioLike, type Trouble } from './engine';
import { ListenTracker } from './listens';

class FakeAudio implements AudioLike {
  src = '';
  currentTime = 0;
  duration = NaN;
  paused = true;
  ended = false;
  error?: unknown;
  networkState?: number;
  readyState?: number;
  volume = 1;
  preload: '' | 'none' | 'metadata' | 'auto' = '';
  loads = 0;
  private handlers = new Map<string, Set<() => void>>();
  play = vi.fn(async () => {
    this.paused = false;
    this.emit('play');
  });
  pause = vi.fn(() => {
    if (!this.paused) {
      this.paused = true;
      this.emit('pause');
    }
  });
  load = vi.fn(() => {
    this.loads++;
  });
  addEventListener(type: string, fn: () => void) {
    if (!this.handlers.has(type)) this.handlers.set(type, new Set());
    this.handlers.get(type)!.add(fn);
  }
  removeEventListener(type: string, fn: () => void) {
    this.handlers.get(type)?.delete(fn);
  }
  emit(type: string) {
    this.handlers.get(type)?.forEach((fn) => fn());
  }
  /** Plays to `t` seconds of a `d`-second track. */
  at(t: number, d = 200) {
    this.duration = d;
    this.currentTime = t;
    this.emit('timeupdate');
  }
}

type T = { id: string; duration_seconds?: number };
const tracks = (...ids: string[]): T[] => ids.map((id) => ({ id, duration_seconds: 200 }));

function setup() {
  const a = new FakeAudio();
  const b = new FakeAudio();
  const events = { onTrack: vi.fn(), onNeedMore: vi.fn(), onPlaying: vi.fn(), onError: vi.fn() };
  const engine = new PlayerEngine<T>((t) => `/api/stream/${t.id}`, events, [a, b]);
  const playing = () => (a.src.endsWith(engine.current?.id ?? '?') && !a.paused ? a : b);
  return { a, b, engine, events, playing };
}

/**
 * An engine with a ListenTracker, wired as in PlayerProvider. The clock and
 * the positions are apart on purpose: only the clock counts.
 */
function listening() {
  let ms = 0;
  const tracker = new ListenTracker(() => ms);
  const heard: [string, number, string][] = [];
  const elements = [new FakeAudio(), new FakeAudio()] as [FakeAudio, FakeAudio];
  const engine: PlayerEngine<T> = new PlayerEngine<T>(
    (t) => t.id,
    {
      onTrack: (t) => tracker.song(t.id, { type: 'station', id: 's1' }),
      onSound: (on) => tracker.sound(on),
      onEnd: (reason) => {
        const l = tracker.end(reason);
        if (l) heard.push([l.track_id, l.seconds_heard, l.end_reason]);
      },
    },
    elements,
  );
  const active = () => (engine as unknown as { active: FakeAudio }).active;
  return {
    engine,
    heard,
    active,
    /** The active element makes sound for that long. */
    hear: (seconds: number) => {
      active().emit('playing');
      ms += seconds * 1000;
    },
    wait: (seconds: number) => (ms += seconds * 1000),
  };
}

describe('PlayerEngine', () => {
  beforeEach(() => vi.useFakeTimers());
  afterEach(() => vi.useRealTimers());

  it('plays the first track and preloads the next one in the other element', () => {
    const { a, b, engine, events } = setup();
    engine.load(tracks('1', '2', '3', '4', '5'));
    expect(a.src).toBe('/api/stream/1');
    expect(a.play).toHaveBeenCalled();
    expect(b.src).toBe('/api/stream/2');
    expect(b.loads).toBe(1);
    expect(events.onTrack).toHaveBeenLastCalledWith({ id: '1', duration_seconds: 200 }, 0);
    expect(events.onNeedMore).not.toHaveBeenCalled();
  });

  it('switches to the preloaded element when a track ends (no reload)', () => {
    const { a, b, engine } = setup();
    engine.load(tracks('1', '2', '3', '4', '5'));
    a.emit('ended');
    expect(engine.current?.id).toBe('2');
    expect(b.play).toHaveBeenCalled();
    expect(b.loads).toBe(1);
    expect(a.src).toBe('/api/stream/3'); // a now preloads the one after
  });

  it('asks for more tracks when the queue runs low, and continues once they arrive', () => {
    const { a, b, engine, events } = setup();
    engine.load(tracks('1', '2', '3', '4'));
    expect(events.onNeedMore).not.toHaveBeenCalled();
    a.emit('ended'); // now at 2: 2 left = LOOKAHEAD
    expect(LOOKAHEAD).toBe(2);
    expect(events.onNeedMore).toHaveBeenCalledTimes(1);

    b.emit('ended');
    a.emit('ended'); // at 4, the last
    const last = engine.current?.id === '4' ? b : a;
    expect(engine.current?.id).toBe('4');
    last.emit('ended'); // ran out
    expect(engine.current).toBeNull();

    engine.append(tracks('4', '5', '6'));
    expect(engine.current?.id).toBe('5'); // 4 just played: not again
  });

  it('skips tracks still ahead or just played when appending', () => {
    const { engine } = setup();
    engine.load(tracks('1', '2', '3'));
    engine.append(tracks('1', '2', '3', '9'));
    expect(engine.upcoming.map((t) => t.id)).toEqual(['2', '3', '9']);
  });

  it('removes a banned upcoming track and skips a banned current one', () => {
    const { engine, b } = setup();
    engine.load(tracks('1', '2', '3', '4'));
    engine.remove('2');
    expect(engine.upcoming.map((t) => t.id)).toEqual(['3', '4']);
    expect(b.src).toBe('/api/stream/3');
    engine.remove('1');
    expect(engine.current?.id).toBe('3');
  });

  it('previous restarts after 3 seconds, otherwise goes back', () => {
    const { a, engine } = setup();
    engine.load(tracks('1', '2', '3', '4'));
    engine.next();
    const now = engine.current!;
    expect(now.id).toBe('2');
    const el = a.src.endsWith('/2') ? a : (engine as unknown as { active: FakeAudio }).active;
    el.at(10);
    engine.previous();
    expect(engine.current?.id).toBe('2');
    expect(el.currentTime).toBe(0);
    engine.previous();
    expect(engine.current?.id).toBe('1');
  });

  it('crossfades into the next track before the current one ends', () => {
    const { a, b, engine, events } = setup();
    engine.setVolume(0.8);
    engine.setCrossfade(4);
    engine.load(tracks('1', '2', '3', '4'));
    a.at(150);
    expect(b.play).not.toHaveBeenCalled();
    a.at(196.5);
    expect(b.play).toHaveBeenCalled();
    expect(engine.current?.id).toBe('2');
    expect(events.onTrack).toHaveBeenLastCalledWith(expect.objectContaining({ id: '2' }), 1);
    vi.advanceTimersByTime(2000);
    expect(b.volume).toBeCloseTo(0.4, 1);
    expect(a.volume).toBeCloseTo(0.4, 1);
    vi.advanceTimersByTime(2100);
    expect(b.volume).toBeCloseTo(0.8);
    expect(a.paused).toBe(true);
    expect(a.src).toBe('/api/stream/3'); // a preloads the next one again
  });

  it('pause stops a crossfade and keeps the current track', () => {
    const { a, b, engine } = setup();
    engine.setCrossfade(4);
    engine.load(tracks('1', '2', '3'));
    a.at(197);
    engine.pause();
    expect(b.paused).toBe(true);
    expect(a.paused).toBe(true);
    expect(engine.playing).toBe(false);
  });

  it('skips a track that fails to load', () => {
    const { a, engine, events } = setup();
    engine.load(tracks('1', '2', '3'));
    a.emit('error');
    expect(events.onError).toHaveBeenCalledWith(expect.objectContaining({ id: '1' }), expect.any(Error));
    expect(engine.current?.id).toBe('2');
  });

  describe('a pause that did not come from the player', () => {
    /** The browser stops an element: when the page goes into its back/forward cache, or a headset is unplugged. */
    const stop = (el: FakeAudio) => {
      el.paused = true;
      el.emit('pause');
    };

    it('needs one press on Play to go on', () => {
      const { a, engine, events } = setup();
      engine.load(tracks('1', '2', '3', '4', '5'));
      a.at(50);
      stop(a);
      expect(engine.playing).toBe(false);
      expect(events.onPlaying).toHaveBeenLastCalledWith(false);
      a.play.mockClear();
      engine.toggle();
      expect(a.play).toHaveBeenCalledTimes(1);
      expect(events.onPlaying).toHaveBeenLastCalledWith(true);
      expect(a.currentTime).toBe(50);
    });

    it('is noticed too when the browser says nothing', () => {
      const { a, engine, events } = setup();
      engine.load(tracks('1', '2', '3', '4', '5'));
      a.at(50);
      a.paused = true;
      engine.recheck();
      expect(events.onPlaying).toHaveBeenLastCalledWith(false);
      engine.toggle();
      expect(a.paused).toBe(false);
    });

    it('changes nothing when the song plays on, or was paused before', () => {
      const { a, engine, events } = setup();
      engine.load(tracks('1', '2', '3', '4', '5'));
      events.onPlaying.mockClear();
      engine.recheck();
      expect(engine.playing).toBe(true);
      expect(events.onPlaying).not.toHaveBeenCalled();
      engine.pause();
      engine.recheck();
      engine.toggle();
      expect(a.paused).toBe(false);
    });

    it('ends a crossfade, and Play goes on with the song that was coming in', () => {
      const { a, b, engine, events } = setup();
      engine.setVolume(0.8);
      engine.setCrossfade(5);
      engine.load(tracks('1', '2', '3', '4', '5'));
      a.at(196);
      vi.advanceTimersByTime(1000);
      expect(engine.current?.id).toBe('2');
      stop(b);
      stop(a);
      expect(events.onPlaying).toHaveBeenLastCalledWith(false);
      vi.advanceTimersByTime(5000);
      expect(b.volume).toBeCloseTo(0.8);
      a.play.mockClear();
      b.play.mockClear();
      engine.toggle();
      expect(b.play).toHaveBeenCalledTimes(1);
      expect(a.play).not.toHaveBeenCalled(); // the old one does not come back
    });

    it('is not the one at the end of a song, nor a late word of an earlier one', () => {
      const { a, engine } = setup();
      engine.load(tracks('1', '2', '3', '4', '5'));
      a.ended = true;
      stop(a);
      expect(engine.playing).toBe(true); // 'ended' follows
      a.ended = false;
      a.paused = false;
      a.emit('pause'); // it plays again since
      expect(engine.playing).toBe(true);
    });
  });

  describe('when a song does not come', () => {
    type Internals = { active: FakeAudio; standby: FakeAudio };
    /** An engine whose server is `why` for each song, and what it asked for. */
    function doubting(why: Trouble | ((id: string) => Trouble) = 'none') {
      const audio = [new FakeAudio(), new FakeAudio()] as [FakeAudio, FakeAudio];
      const server = { why: typeof why === 'function' ? why : () => why };
      const asked: string[] = [];
      const loaded: string[] = [];
      const events = {
        onTrack: vi.fn(),
        onPlaying: vi.fn(),
        onEnd: vi.fn(),
        onGiveUp: vi.fn(),
        onAway: vi.fn(),
        onTrouble: vi.fn(async (t: T) => {
          asked.push(t.id);
          return server.why(t.id);
        }),
      };
      const engine = new PlayerEngine<T>((t) => (loaded.push(t.id), `/api/stream/${t.id}`), events, audio);
      const inside = engine as unknown as Internals;
      return {
        engine,
        events,
        server,
        asked,
        loaded,
        active: () => inside.active,
        standby: () => inside.standby,
        /** The active one plays, at this second. */
        at: (seconds: number) => {
          inside.active.emit('playing');
          inside.active.at(seconds);
        },
        /** Errors come, and so do the answers why. */
        fails: async (el: FakeAudio) => {
          el.emit('error');
          await vi.advanceTimersByTimeAsync(0);
        },
      };
    }
    const list = { more: false };

    it('stops at the place where the stream broke off when the server is away, and Play goes on there', async () => {
      const { engine, events, active, at, fails, asked, loaded, server } = doubting('away');
      engine.load(tracks('1', '2', '3'), 0, true, list);
      at(100);
      const before = loaded.length;
      await fails(active());
      expect(engine.playing).toBe(false);
      expect(events.onPlaying).toHaveBeenLastCalledWith(false);
      expect(events.onAway).toHaveBeenCalledTimes(1);
      expect(events.onEnd).toHaveBeenCalledTimes(1);
      expect(engine.current?.id).toBe('1');
      expect(engine.position).toBe(100);
      expect(active().src).toBe(''); // the browser stops asking too
      active().emit('error'); // which says so
      await vi.advanceTimersByTimeAsync(120_000);
      expect(asked).toEqual(['1']);
      expect(loaded).toHaveLength(before);

      server.why = () => 'none';
      engine.toggle();
      expect(active().src).toBe('/api/stream/1');
      expect(active().currentTime).toBe(100);
      expect(active().paused).toBe(false);
      expect(engine.playing).toBe(true);
    });

    it('stops at the next song when only that one could not be loaded', async () => {
      const { engine, events, active, standby, at, fails, server } = doubting('away');
      engine.load(tracks('1', '2', '3'), 0, true, list);
      at(10);
      expect(standby().src).toBe('/api/stream/2');
      await fails(standby());
      expect(engine.playing).toBe(true); // the song that plays is here
      expect(events.onAway).not.toHaveBeenCalled();
      active().emit('ended');
      expect(engine.current?.id).toBe('2');
      expect(active().src).toBe('/api/stream/2');
      expect(active().loads + active().play.mock.calls.length).toBeGreaterThan(0);
      await fails(active());
      expect(engine.playing).toBe(false);
      expect(engine.current?.id).toBe('2');
      expect(events.onAway).toHaveBeenCalledTimes(1);
      expect(events.onGiveUp).not.toHaveBeenCalled();
      server.why = () => 'none';
      engine.toggle();
      expect(active().paused).toBe(false);
      expect(active().src).toBe('/api/stream/2');
    });

    it('plays the next song when the server is back by then', async () => {
      const { engine, active, standby, at, fails } = doubting('away');
      engine.load(tracks('1', '2', '3'), 0, true, list);
      at(10);
      await fails(standby());
      active().emit('ended');
      at(1);
      expect(engine.current?.id).toBe('2');
      expect(engine.playing).toBe(true);
    });

    it('loads the next song ahead a second time near the end, and not more often', async () => {
      const { engine, standby, at, fails, loaded, asked } = doubting('away');
      engine.load(tracks('1', '2', '3'), 0, true, list);
      at(10);
      await fails(standby());
      for (let s = 11; s < 180; s++) at(s);
      expect(loaded).toEqual(['1', '2']);
      for (let s = 180; s < 200; s++) {
        at(s);
        if (standby().src) await fails(standby());
      }
      expect(loaded).toEqual(['1', '2', '2']);
      expect(asked).toEqual(['2', '2']);
    });

    it('does not fade into a song that is not there', async () => {
      const { engine, active, standby, at, fails } = doubting('away');
      engine.setCrossfade(5);
      engine.load(tracks('1', '2', '3'), 0, true, list);
      at(10);
      await fails(standby());
      at(181); // the second try
      await fails(standby());
      at(196);
      vi.advanceTimersByTime(3000);
      expect(engine.current?.id).toBe('1');
      expect(active().volume).toBe(1);

      // Nor into one that still loads.
      const slow = doubting();
      slow.engine.setCrossfade(5);
      slow.engine.load(tracks('1', '2', '3'), 0, true, list);
      slow.at(10);
      Object.assign(slow.standby(), { networkState: 2, readyState: 0 });
      slow.at(196);
      expect(slow.engine.current?.id).toBe('1');
      Object.assign(slow.standby(), { readyState: 4 });
      slow.at(196.5);
      expect(slow.engine.current?.id).toBe('2');
    });

    it('passes over a song that the server does not have, without asking for it again', async () => {
      const { engine, events, active, standby, at, fails, loaded, asked } = doubting((id) => (id === '2' ? 'broken' : 'none'));
      engine.load(tracks('1', '2', '3', '4'), 0, true, list);
      at(10);
      await fails(standby());
      for (let s = 11; s < 200; s++) at(s);
      active().emit('ended');
      expect(engine.current?.id).toBe('3');
      expect(active().paused).toBe(false);
      expect(events.onAway).not.toHaveBeenCalled();
      expect(loaded).toEqual(['1', '2', '3']);
      expect(asked).toEqual(['2']);
    });

    it('stops after three songs in a row that the server does not have', async () => {
      const { engine, events, active, standby, at, fails, asked } = doubting((id) => (id === '1' ? 'none' : 'broken'));
      engine.load(tracks('1', '2', '3', '4', '5', '6'), 0, true, list);
      at(10);
      await fails(standby());
      active().emit('ended'); // 2 is passed over
      await fails(active()); // 3
      await fails(active()); // 4
      expect(engine.playing).toBe(false);
      expect(engine.current?.id).toBe('4');
      expect(events.onGiveUp).toHaveBeenCalledTimes(1);
      expect(asked).toEqual(['2', '3', '4']);
    });

    it('loads a stream that broke off once more when the server is there', async () => {
      const { engine, events, active, at, fails, loaded } = doubting('none');
      engine.load(tracks('1', '2', '3'), 0, true, list);
      at(100);
      await fails(active());
      expect(engine.current?.id).toBe('1');
      expect(active().currentTime).toBe(100);
      expect(active().paused).toBe(false);
      expect(events.onAway).not.toHaveBeenCalled();
      at(101);
      await fails(active()); // the file is damaged there
      expect(engine.current?.id).toBe('2');
      expect(loaded.filter((id) => id === '1')).toHaveLength(2);
    });

    it('asks when nothing arrives for a while, as the browser tries on without a word', async () => {
      const { engine, events, active, at, asked } = doubting('away');
      engine.load(tracks('1', '2', '3'), 0, true, list);
      at(100);
      await vi.advanceTimersByTimeAsync(60_000);
      expect(asked).toEqual([]); // it plays
      active().emit('waiting');
      for (let i = 0; i < 10; i++) {
        await vi.advanceTimersByTimeAsync(3000);
        active().emit('progress'); // slow, but something comes
      }
      expect(asked).toEqual([]);
      await vi.advanceTimersByTimeAsync(5000);
      expect(asked).toEqual(['1']);
      expect(engine.playing).toBe(false);
      expect(engine.position).toBe(100);
      expect(events.onAway).toHaveBeenCalledTimes(1);
    });

    it('waits on for a slow song that the server has, and asks less and less', async () => {
      const { engine, events, at, asked } = doubting('none');
      engine.load(tracks('1', '2', '3'), 0, true, list);
      await vi.advanceTimersByTimeAsync(120_000);
      expect(engine.playing).toBe(true);
      expect(engine.current?.id).toBe('1');
      expect(asked.length).toBeLessThanOrEqual(5);
      at(1);
      expect(events.onAway).not.toHaveBeenCalled();
    });

    it('does not ask while it is paused', async () => {
      const { engine, asked, at, active } = doubting('away');
      engine.load(tracks('1', '2', '3'), 0, true, list);
      at(5);
      active().emit('waiting');
      engine.pause();
      await vi.advanceTimersByTimeAsync(60_000);
      expect(asked).toEqual([]);
    });

    it('says nothing when the user paused before the answer', async () => {
      const { engine, events, active, at } = doubting('away');
      engine.load(tracks('1', '2', '3'), 0, true, list);
      at(100);
      active().emit('error');
      engine.pause();
      await vi.advanceTimersByTimeAsync(0);
      expect(events.onAway).not.toHaveBeenCalled();
      engine.play();
      expect(active().currentTime).toBe(100);
      expect(active().src).toBe('/api/stream/1');
    });

    it('forgets the question when something else is started', async () => {
      const { engine, events, active, at } = doubting('away');
      engine.load(tracks('1', '2', '3'), 0, true, list);
      at(100);
      active().emit('error');
      engine.load(tracks('7', '8', '9'), 0, true, list);
      await vi.advanceTimersByTimeAsync(0);
      expect(events.onAway).not.toHaveBeenCalled();
      expect(engine.current?.id).toBe('7');
      expect(engine.playing).toBe(true);
    });

    it('takes a source that was emptied or replaced on purpose for no failure', async () => {
      const { engine, active, standby, at, asked } = doubting('away');
      engine.load(tracks('1', '2', '3'), 0, true, list);
      standby().emit('error'); // it was emptied
      at(10);
      standby().error = null; // the word of what was there before
      standby().emit('error');
      active().error = null;
      active().emit('error');
      await vi.advanceTimersByTimeAsync(0);
      expect(asked).toEqual([]);
      active().emit('ended');
      expect(engine.current?.id).toBe('2');
      expect(engine.playing).toBe(true);
    });

    it('stops a station too, instead of running through its songs', async () => {
      const { engine, events, active, at, fails, asked } = doubting('away');
      engine.load(tracks('1', '2', '3', '4', '5', '6'));
      at(10);
      engine.next();
      await fails(active());
      expect(engine.current?.id).toBe('2');
      expect(asked).toEqual(['2']);
      expect(events.onAway).toHaveBeenCalledTimes(1);
    });

    it('counts only the seconds that were heard', async () => {
      let ms = 0;
      const tracker = new ListenTracker(() => ms);
      const heard: [number, string][] = [];
      const audio = [new FakeAudio(), new FakeAudio()] as [FakeAudio, FakeAudio];
      const engine = new PlayerEngine<T>(
        (t) => t.id,
        {
          onTrack: (t) => tracker.song(t.id, { type: 'library' }),
          onSound: (on) => tracker.sound(on),
          onEnd: (reason) => {
            const l = tracker.end(reason);
            if (l) heard.push([l.seconds_heard, l.end_reason]);
          },
          onTrouble: async () => 'away',
        },
        audio,
      );
      engine.load(tracks('1', '2'), 0, true, list);
      audio[0].emit('playing');
      ms += 30_000;
      audio[0].at(30);
      audio[0].emit('error');
      ms += 8000; // until the answer
      await vi.advanceTimersByTimeAsync(0);
      expect(heard).toEqual([[30, 'stopped']]);
      engine.play();
      audio[0].emit('playing');
      ms += 12_000;
      engine.next();
      expect(heard).toEqual([[30, 'stopped'], [12, 'next']]);
    });
  });

  describe('when the station plays all its tracks again', () => {
    const ids = (n: number) => Array.from({ length: n }, (_, i) => `t${i}`);
    const shuffled = <X,>(list: X[], seed: number) => {
      let x = seed;
      return list.map((v) => [(x = (x * 1103515245 + 12345) % 2147483648), v] as const).sort((a, b) => a[0] - b[0]).map(([, v]) => v);
    };

    /** Plays `plays` tracks of a station; the server answers every request with `page`. */
    function listen(size: number, plays: number, page: (request: number) => string[] = () => ids(size)) {
      const heard: string[] = [];
      let requests = 0;
      let wanted = false;
      const a = new FakeAudio();
      const engine = new PlayerEngine<T>((t) => t.id, { onTrack: (t) => heard.push(t.id), onNeedMore: () => (wanted = true) }, [a, new FakeAudio()]);
      const answer = () => {
        if (!wanted) return;
        wanted = false;
        requests++;
        engine.append(tracks(...page(requests)));
      };
      engine.load(tracks(...page(0)));
      answer();
      while (heard.length < plays && engine.current) {
        engine.next();
        answer();
      }
      return { heard, requests, engine };
    }

    /** The fewest other tracks between two plays of one. */
    const closest = (heard: string[]) => {
      const last = new Map<string, number>();
      let min = Infinity;
      heard.forEach((id, i) => {
        if (last.has(id)) min = Math.min(min, i - last.get(id)! - 1);
        last.set(id, i);
      });
      return min;
    };

    it.each([1, 2, 3, 4, 10, 40, 50, 51, 52, 53, 54, 60])('keeps a station of %i tracks going, each after all the others or 50 of them', (size) => {
      // The server shuffles every page.
      const { heard, requests } = listen(size, 400, (n) => shuffled(ids(size), n + 1));
      expect(heard).toHaveLength(400);
      expect(new Set(heard).size).toBe(size);
      expect(closest(heard)).toBeGreaterThanOrEqual(Math.min(50, size - 1));
      expect(requests).toBeLessThanOrEqual(400);
    });

    it('keeps the order of the page: new tracks first, then the ones queued longest ago', () => {
      const { engine } = setup();
      engine.load(tracks('a', 'b', 'c'));
      engine.append(tracks('x', 'a', 'y', 'b', 'c'));
      expect(engine.upcoming.map((t) => t.id)).toEqual(['b', 'c', 'x', 'y']);
      engine.next();
      engine.next();
      engine.append(tracks('y', 'x', 'c', 'b', 'a'));
      expect(engine.upcoming.map((t) => t.id)).toEqual(['x', 'y', 'a', 'b', 'c', 'x', 'y']);
    });

    it('plays the songs that are left after the station shrinks', () => {
      const { heard } = listen(8, 40, (n) => (n ? ids(8).slice(0, 3) : ids(8)));
      expect(heard.slice(0, 8)).toEqual(ids(8));
      expect(new Set(heard.slice(8))).toEqual(new Set(ids(3)));
      expect(closest(heard.slice(8))).toBe(2);
    });

    it('adds only songs not among the last 50 on a large station', () => {
      const { engine } = setup();
      engine.load(tracks(...ids(200)));
      for (let i = 0; i < 197; i++) engine.next();
      const page = [...ids(200)].reverse();
      engine.append(tracks(...page));
      expect(engine.upcoming.map((t) => t.id)).toEqual(['t198', 't199', ...page.slice(53)]);
    });

    it('asks once for an empty page and then stops', () => {
      const { heard, requests, engine } = listen(2, 50, (n) => (n ? [] : ids(2)));
      expect(heard).toEqual(['t0', 't1']);
      expect(requests).toBe(3); // at each track start, and when it ran out
      expect(engine.current).toBeNull();
      engine.next();
      expect(engine.current).toBeNull();
    });

    it('asks at most once per track, however small the pages', () => {
      const { engine, events } = setup();
      engine.load(tracks('1'));
      expect(events.onNeedMore).toHaveBeenCalledTimes(1);
      for (let i = 0; i < 20; i++) engine.append(tracks('1'));
      expect(events.onNeedMore).toHaveBeenCalledTimes(1);
    });

    const active = (engine: PlayerEngine<T>) => (engine as unknown as { active: FakeAudio }).active;

    it('stops when none of its tracks can be played', async () => {
      const { engine, events } = setup();
      events.onNeedMore.mockImplementation(() => queueMicrotask(() => engine.append(tracks('1', '2', '3'))));
      engine.load(tracks('1', '2', '3'));
      for (let i = 0; i < 20; i++) {
        active(engine).emit('error');
        await Promise.resolve();
      }
      expect(engine.current).toBeNull();
      expect(events.onNeedMore.mock.calls.length).toBeLessThan(10);
    });

    it('tries a track that failed again after another one played', () => {
      const { engine } = setup();
      engine.load(tracks('1', '2', '3'));
      active(engine).emit('error');
      engine.append(tracks('1', '2', '3'));
      expect(engine.upcoming.map((t) => t.id)).toEqual(['3', '2', '3']);
      active(engine).at(5);
      engine.next();
      engine.append(tracks('1', '2', '3'));
      expect(engine.upcoming.map((t) => t.id)).toEqual(['2', '3', '1', '2', '3']);
    });

    it('drops a banned track everywhere it is still to come', () => {
      const { engine, b } = setup();
      engine.load(tracks('1', '2'));
      engine.append(tracks('1', '2'));
      engine.remove('2');
      expect(engine.upcoming.map((t) => t.id)).toEqual(['1']);
      expect(b.src).toBe('/api/stream/1');
      engine.append(tracks('3'));
      engine.remove('1');
      expect(engine.current?.id).toBe('3');
      expect(engine.upcoming).toEqual([]);
    });
  });

  describe('when similar songs follow a list', () => {
    type Answer = (tracks: T[] | null) => void;
    /** Makes a sound as soon as it plays, as a browser that has the song. */
    class SoundingAudio extends FakeAudio {
      constructor() {
        super();
        this.addEventListener('play', () => this.emit('playing'));
      }
    }
    const active = (engine: PlayerEngine<T>) => (engine as unknown as { active: FakeAudio }).active;
    const standby = (engine: PlayerEngine<T>) => (engine as unknown as { standby: FakeAudio }).standby;
    const upcoming = (engine: PlayerEngine<T>) => engine.upcoming.map((t) => t.id);

    function list(ids: string[], index = ids.length - 1, more = false) {
      const answers: Answer[] = [];
      const events = { onTrack: vi.fn(), onNeedMore: vi.fn(), onPlaying: vi.fn(), onGiveUp: vi.fn(), onNoMoreSimilar: vi.fn(), onNeedSimilar: vi.fn((answer: Answer) => void answers.push(answer)) };
      const engine = new PlayerEngine<T>((t) => `/api/stream/${t.id}`, events, [new SoundingAudio(), new SoundingAudio()]);
      engine.setPlayOn(true);
      engine.load(tracks(...ids), index, true, { more });
      return { engine, events, answers, asked: () => answers.length, end: () => active(engine).emit('ended') };
    }
    /** At the last song of the list, with similar songs loaded. */
    function loaded(ids = ['1', '2'], similar = ['a', 'b', 'c', 'd']) {
      const l = list(ids);
      active(l.engine).at(40);
      l.answers[0](tracks(...similar));
      return l;
    }

    it('asks once the last song counts as played, and once only', () => {
      const { engine, asked, end } = list(['1', '2'], 0);
      active(engine).at(150);
      end();
      active(engine).at(29);
      expect(asked()).toBe(0);
      active(engine).at(30);
      active(engine).at(31);
      active(engine).at(150);
      expect(asked()).toBe(1);
    });

    it('does not ask before the song makes a sound: a stored one tells its position first', () => {
      const onNeedSimilar = vi.fn();
      const engine = new PlayerEngine<T>((t) => t.id, { onNeedSimilar }, [new FakeAudio(), new FakeAudio()]);
      engine.setPlayOn(true);
      engine.restore({ source: tracks('1', '2'), order: null, at: 1, detour: null, queued: [], position: 150, list: { more: false } });
      engine.play();
      active(engine).at(150);
      expect(onNeedSimilar).not.toHaveBeenCalled();
      active(engine).emit('playing');
      active(engine).at(151);
      expect(onNeedSimilar).toHaveBeenCalledTimes(1);
    });

    it('asks after half of a short song, before a crossfade could start', () => {
      const { engine, asked } = list(['1']);
      active(engine).at(9.9, 20);
      expect(asked()).toBe(0);
      active(engine).at(10, 20);
      expect(asked()).toBe(1);
    });

    it('goes on without a gap: the first one is preloaded, and fades in', () => {
      const { engine, events, end } = loaded();
      expect(engine.beyond).toBe(false);
      expect(upcoming(engine)).toEqual(['a', 'b', 'c', 'd']);
      expect(standby(engine).src).toBe('/api/stream/a');
      const next = standby(engine);
      end();
      expect(active(engine)).toBe(next);
      expect(engine.current?.id).toBe('a');
      expect(engine.beyond).toBe(true);
      expect(engine.playing).toBe(true);
      expect(events.onNeedMore).not.toHaveBeenCalled();

      const fading = loaded();
      fading.engine.setCrossfade(5);
      active(fading.engine).at(196);
      expect(fading.engine.current?.id).toBe('a');
    });

    it('waits for songs that come late, and plays them', () => {
      const { engine, answers, asked, end } = list(['1']);
      active(engine).at(40);
      end();
      expect(engine.waiting).toBe(true);
      expect(engine.playing).toBe(true);
      expect(asked()).toBe(1);
      answers[0](tracks('a', 'b'));
      expect(engine.current?.id).toBe('a');
      expect(active(engine).paused).toBe(false);
    });

    it('asks at the end when next comes before that, also while paused', () => {
      const { engine, answers, asked } = list(['1']);
      active(engine).at(5);
      engine.pause();
      engine.next();
      expect(asked()).toBe(1);
      answers[0](tracks('a'));
      expect(engine.current?.id).toBe('a');
      expect(engine.playing).toBe(false);
      expect(active(engine).paused).toBe(true);
    });

    it('stops waiting after ten seconds, and drops the answer that comes then', () => {
      const { engine, answers, end } = list(['1', '2']);
      active(engine).at(40);
      vi.advanceTimersByTime(60_000); // the song plays on: that is no waiting
      end();
      vi.advanceTimersByTime(9_900);
      expect(engine.waiting).toBe(true);
      vi.advanceTimersByTime(200);
      expect(engine.over).toBe(true);
      expect(engine.playing).toBe(false);
      answers[0](tracks('a'));
      expect(engine.current?.id).toBe('1');
      expect(upcoming(engine)).toEqual(['2']);
    });

    it('asks a second time at the end after an error, and then stops as a list does', () => {
      const { engine, events, answers, asked, end } = list(['1', '2']);
      active(engine).at(40);
      answers[0](null);
      active(engine).at(100);
      active(engine).at(190);
      expect(asked()).toBe(1);
      end();
      expect(asked()).toBe(2);
      answers[1](null);
      expect(engine.over).toBe(true);
      expect(engine.current?.id).toBe('1');
      expect(events.onNoMoreSimilar).not.toHaveBeenCalled();
      vi.advanceTimersByTime(60_000);
      expect(asked()).toBe(2);
      // The next end of the list asks again.
      engine.play();
      engine.next();
      active(engine).at(40);
      expect(asked()).toBe(3);
      answers[2](tracks('a'));
      end();
      expect(engine.current?.id).toBe('a');
    });

    it('does not ask again at the end when there are none', () => {
      const { engine, answers, asked, end } = list(['1', '2']);
      active(engine).at(40);
      expect(engine.dry).toBe(false);
      answers[0]([]);
      expect(engine.dry).toBe(true);
      end();
      expect(asked()).toBe(1);
      expect(engine.over).toBe(true);
    });

    it('refills when two are left, once per song, and never loops', () => {
      const { engine, events, answers, asked, end } = loaded(['1'], ['a', 'b', 'c']);
      end(); // a: two are left
      active(engine).at(1);
      expect(asked()).toBe(2);
      answers[1](null);
      active(engine).at(2);
      expect(asked()).toBe(2);
      end(); // b
      active(engine).at(1);
      expect(asked()).toBe(3);
      answers[2](tracks('d', 'e', 'f'));
      active(engine).at(40);
      expect(upcoming(engine)).toEqual(['c', 'd', 'e', 'f']);
      expect(asked()).toBe(3);
      for (let i = 0; i < 4; i++) end();
      active(engine).at(1);
      answers[3](null);
      end();
      expect(asked()).toBe(5);
      answers[4](null);
      expect(engine.current?.id).toBe('1');
      expect(engine.over).toBe(true);
      expect(upcoming(engine)).toEqual([]);
      expect(events.onNoMoreSimilar.mock.calls).toEqual([[true]]);
    });

    it('says that they have ended when there are no more', () => {
      const { engine, events, answers, end } = loaded(['1'], ['a']);
      end();
      active(engine).at(1);
      answers[1]([]);
      end();
      expect(engine.over).toBe(true);
      expect(events.onNoMoreSimilar.mock.calls).toEqual([[false]]);
    });

    it('leaves out songs that are there already, and takes nothing twice', () => {
      const { engine, answers } = list(['1', '2']);
      active(engine).at(40);
      engine.enqueue(tracks('q'));
      answers[0](tracks('2', 'a', 'q', 'a', '1', 'b'));
      expect(upcoming(engine)).toEqual(['q', 'a', 'b']);
    });

    it('plays queued songs first, also those that are queued while they are asked for or play', () => {
      const { engine, answers, asked, end } = list(['1']);
      engine.enqueue(tracks('q'));
      active(engine).at(150);
      expect(asked()).toBe(0); // there is a song to come
      end();
      expect(engine.current?.id).toBe('q');
      active(engine).at(40);
      expect(asked()).toBe(1);
      end();
      expect(engine.waiting).toBe(true);
      engine.enqueue(tracks('r'));
      expect(engine.current?.id).toBe('r');
      answers[0](tracks('a', 'b', 'c', 'd'));
      expect(engine.current?.id).toBe('r');
      end();
      expect(engine.current?.id).toBe('a');
      engine.enqueue(tracks('c')); // it does not come again
      end();
      expect(engine.current?.id).toBe('c');
      expect(upcoming(engine)).toEqual(['b', 'd']);
    });

    it('nothing follows songs that were queued into an empty player', () => {
      const answers: Answer[] = [];
      const engine = new PlayerEngine<T>((t) => t.id, { onNeedSimilar: (a) => void answers.push(a) }, [new SoundingAudio(), new SoundingAudio()]);
      engine.setPlayOn(true);
      engine.enqueue(tracks('q'));
      engine.play();
      active(engine).at(40);
      active(engine).emit('ended');
      expect(answers).toHaveLength(0);
      expect(engine.current).toBeNull();
      expect(engine.playing).toBe(false);
    });

    it('goes back to the last song of the list, and on again', () => {
      const { engine, end } = loaded();
      end();
      engine.previous();
      expect(engine.current?.id).toBe('2');
      expect(engine.beyond).toBe(false);
      engine.next();
      expect(engine.current?.id).toBe('a');
      engine.next();
      engine.previous();
      expect(engine.current?.id).toBe('a');
    });

    it('do not follow while the list still has songs to load', () => {
      const { engine, asked, events } = list(['1'], 0, true);
      active(engine).at(40);
      expect(asked()).toBe(0);
      engine.next();
      expect(asked()).toBe(0);
      engine.add([], false); // the last page was empty
      expect(asked()).toBe(1);
      expect(events.onNeedMore).toHaveBeenCalled();
    });

    it('do not follow a station', () => {
      const { engine, asked } = list(['1', '2', '3']);
      engine.load(tracks('s'), 0);
      active(engine).at(40);
      engine.next();
      expect(asked()).toBe(0);
    });

    describe('with repeat', () => {
      it.each(['all', 'one'] as const)('%s does not ask, and off asks again', (mode) => {
        const { engine, asked, end } = list(['1', '2']);
        engine.setRepeat(mode);
        active(engine).at(40);
        expect(asked()).toBe(0);
        end();
        expect(engine.current?.id).toBe(mode === 'all' ? '1' : '2');
        engine.setRepeat('off');
        if (mode === 'all') end();
        active(engine).at(40);
        expect(asked()).toBe(1);
      });

      it('one that is on ends the list when next is pressed on its last song', () => {
        const { engine, asked } = loaded();
        engine.setRepeat('one');
        expect(upcoming(engine)).toEqual([]);
        engine.next();
        expect(engine.over).toBe(true);
        expect(asked()).toBe(1);
      });

      it('all near the end starts the list again, and what was loaded is not played', () => {
        const { engine, end } = loaded();
        engine.setRepeat('all');
        expect(upcoming(engine)).toEqual(['1', '2']);
        engine.setRepeat('off');
        expect(upcoming(engine)).toEqual(['a', 'b', 'c', 'd']);
        engine.setRepeat('all');
        end();
        expect(engine.current?.id).toBe('1');
        engine.setRepeat('off');
        expect(upcoming(engine)).toEqual(['2']);
      });

      it('all while similar songs play starts the list again after this one', () => {
        const { engine, end } = loaded();
        end();
        engine.setRepeat('all');
        expect(upcoming(engine)).toEqual(['1', '2']);
        end();
        expect(engine.current?.id).toBe('1');
        expect(engine.beyond).toBe(false);
      });

      it('one while similar songs play repeats this one, and next goes on', () => {
        const { engine, end } = loaded();
        end();
        engine.setRepeat('one');
        end();
        expect(engine.current?.id).toBe('a');
        expect(upcoming(engine)).toEqual(['b', 'c', 'd']);
        engine.next();
        expect(engine.current?.id).toBe('b');
      });

      it('all while the player waits for them starts the list at once', () => {
        const { engine, answers, end } = list(['1', '2']);
        active(engine).at(40);
        end();
        engine.setRepeat('all');
        expect(engine.current?.id).toBe('1');
        expect(engine.playing).toBe(true);
        answers[0](tracks('a'));
        expect(upcoming(engine)).toEqual(['2', '1']);
      });
    });

    describe('with shuffle', () => {
      it('they stay behind the list, in their order', () => {
        const { engine, end } = loaded(['1', '2', '3']);
        engine.seek(0);
        engine.previous();
        engine.previous();
        engine.shuffle(true);
        expect(upcoming(engine).slice(0, 2).sort()).toEqual(['2', '3']);
        expect(upcoming(engine).slice(2)).toEqual(['a', 'b', 'c', 'd']);
        engine.shuffle(false);
        expect(upcoming(engine)).toEqual(['2', '3', 'a', 'b', 'c', 'd']);
        for (let i = 0; i < 4; i++) end();
        expect(engine.current?.id).toBe('b');
        for (const on of [true, false]) {
          engine.shuffle(on);
          expect(engine.current?.id).toBe('b');
          expect(upcoming(engine)).toEqual(['c', 'd']);
        }
        engine.previous();
        engine.previous();
        expect(engine.current?.id).toBe('3');
      });

      it('a shuffled list that is over waits at one of its own songs', () => {
        const { engine, answers, end } = list(['1', '2', '3'], 0);
        engine.shuffle(true);
        end();
        end();
        active(engine).at(40);
        answers[0](tracks('a'));
        end();
        engine.setPlayOn(false);
        end();
        expect(['1', '2', '3']).toContain(engine.current?.id);
        expect(engine.over).toBe(true);
        expect(engine.tracks).toHaveLength(3);
      });
    });

    describe('when it is switched off', () => {
      it('takes away what was loaded, and on brings it back with a new request', () => {
        const { engine, asked, end } = loaded();
        engine.setPlayOn(false);
        expect(upcoming(engine)).toEqual([]);
        active(engine).at(60);
        expect(asked()).toBe(1);
        engine.setPlayOn(true);
        active(engine).at(61);
        expect(asked()).toBe(2);
        engine.setPlayOn(false);
        end();
        expect(engine.over).toBe(true);
      });

      it('drops an answer that is on its way', () => {
        const { engine, answers } = list(['1', '2']);
        active(engine).at(40);
        engine.setPlayOn(false);
        answers[0](tracks('a'));
        engine.setPlayOn(true);
        expect(upcoming(engine)).toEqual([]);
      });

      it('lets the similar song that plays end, and then the list is over', () => {
        const { engine, events, end } = loaded();
        end();
        engine.setPlayOn(false);
        expect(engine.current?.id).toBe('a');
        expect(engine.playing).toBe(true);
        expect(upcoming(engine)).toEqual([]);
        end();
        expect(engine.over).toBe(true);
        expect(engine.current?.id).toBe('1');
        expect(events.onNoMoreSimilar).not.toHaveBeenCalled(); // the user did it
      });

      it('ends a list that waits for them', () => {
        const { engine, end } = list(['1', '2']);
        active(engine).at(40);
        end();
        engine.setPlayOn(false);
        expect(engine.over).toBe(true);
        expect(engine.playing).toBe(false);
      });

      it('leaves a list as it was before there were similar songs', () => {
        const { engine, asked } = list(['1', '2']);
        engine.setPlayOn(false);
        active(engine).at(150);
        engine.next();
        expect(engine.over).toBe(true);
        expect(asked()).toBe(0);
      });
    });

    describe('when a song is banned', () => {
      it('goes on to the next similar one', () => {
        const { engine, end } = loaded();
        end();
        engine.remove('b');
        expect(upcoming(engine)).toEqual(['c', 'd']);
        engine.remove('a');
        expect(engine.current?.id).toBe('c');
        expect(engine.beyond).toBe(true);
        engine.remove('1');
        expect(engine.current?.id).toBe('c');
        engine.previous();
        expect(engine.current?.id).toBe('2');
      });

      it('goes on to the next similar one with "repeat one" too', () => {
        const { engine, end } = loaded();
        end();
        engine.setRepeat('one');
        engine.remove('a');
        expect(engine.current?.id).toBe('b');
      });

      it('goes on when it was the only song of the list, and then the player is empty', () => {
        const { engine, end } = loaded(['1'], ['a', 'b']);
        end();
        engine.remove('1');
        expect(engine.current?.id).toBe('a');
        engine.previous();
        expect(engine.current?.id).toBe('a');
        engine.setPlayOn(false);
        end();
        expect(engine.current).toBeNull();
        expect(engine.playing).toBe(false);
        expect(engine.waiting).toBe(false);
      });

      it('leaves an empty player when it was the only song and nothing is loaded', () => {
        const { engine, answers, end } = list(['1']);
        active(engine).at(40);
        end(); // it waits
        engine.remove('1');
        expect(engine.current).toBeNull();
        expect(engine.waiting).toBe(false);
        expect(engine.playing).toBe(false);
        answers[0](tracks('a'));
        expect(engine.current).toBeNull();
      });
    });

    it('stops after three in a row that cannot be played, and asks for no more', () => {
      const { engine, events, asked, end } = loaded(['1'], ['a', 'b', 'c', 'd', 'e', 'f']);
      end();
      for (let i = 0; i < 3; i++) active(engine).emit('error');
      expect(events.onGiveUp).toHaveBeenCalledTimes(1);
      expect(engine.playing).toBe(false);
      expect(asked()).toBe(1);
    });

    it('drops an answer for a list that was replaced, and after the player is gone', () => {
      const { engine, answers, end } = list(['1']);
      active(engine).at(40);
      engine.load(tracks('1'), 0, true, { more: false }); // the same again
      answers[0](tracks('old'));
      expect(upcoming(engine)).toEqual([]);
      active(engine).at(40);
      end();
      engine.dispose();
      const sounding = active(engine).play.mock.calls.length;
      answers[1](tracks('a'));
      expect(active(engine).play.mock.calls.length).toBe(sounding);
      expect(engine.current).toBeNull();
    });

    it('comes back after a reload, in the list and beyond it', () => {
      const { engine, end } = loaded();
      const again = () => {
        const other = list(['x']);
        other.engine.restore(engine.state);
        return other;
      };
      expect(upcoming(again().engine)).toEqual(['a', 'b', 'c', 'd']);
      end();
      const { engine: later, asked } = again();
      expect(later.current?.id).toBe('a');
      expect(later.beyond).toBe(true);
      expect(later.playing).toBe(false);
      expect(asked()).toBe(0);
      later.previous();
      expect(later.current?.id).toBe('2');
      // Switched off in the meantime: only the song that is shown stays.
      const off = list(['x']).engine;
      off.setPlayOn(false);
      off.restore(engine.state);
      expect(off.current?.id).toBe('a');
      expect(upcoming(off)).toEqual([]);
    });

    describe('goes on with a station from the song that plays', () => {
      it('without a request or a break', () => {
        const { engine, events, end } = loaded();
        end();
        active(engine).at(50);
        const element = active(engine);
        const { calls } = element.play.mock;
        const [plays, started] = [calls.length, events.onTrack.mock.calls.length];
        engine.enqueue(tracks('q'));
        engine.continueWith(tracks('s1', 's2', 's3', 's4'));
        expect(active(engine)).toBe(element);
        expect(element.currentTime).toBe(50);
        expect(calls.length).toBeLessThanOrEqual(plays + 1);
        expect(events.onTrack.mock.calls.length).toBe(started);
        expect(engine.beyond).toBe(false);
        expect(upcoming(engine)).toEqual(['q', 's1', 's2', 's3', 's4']);
        end();
        end();
        expect(engine.current?.id).toBe('s1');
        engine.previous();
        engine.previous();
        engine.previous();
        expect(engine.current?.id).toBe('a'); // it is the station's first song
      });

      it('from its place when it was paused or only shown', () => {
        const { engine } = loaded();
        const { engine: later } = list(['x']);
        active(engine).at(70);
        later.restore(engine.state);
        later.continueWith(tracks('s1', 's2', 's3'));
        expect(later.playing).toBe(true);
        expect(active(later).src).toBe('/api/stream/2');
        expect(active(later).currentTime).toBe(70);
      });

      it('and asks for more when that has few songs', () => {
        const { engine, events } = loaded();
        engine.continueWith(tracks('s1'));
        expect(events.onNeedMore).toHaveBeenCalledTimes(1);
        engine.append(tracks('2', 's1'));
        expect(upcoming(engine).slice(0, 3)).toEqual(['s1', '2', 's1']);
      });
    });
  });

  describe('when a list plays', () => {
    const active = (engine: PlayerEngine<T>) => (engine as unknown as { active: FakeAudio }).active;
    const standby = (engine: PlayerEngine<T>) => (engine as unknown as { standby: FakeAudio }).standby;
    const ids = (engine: PlayerEngine<T>) => engine.tracks.map((t) => t.id);
    /** Every song that was requested, in order. */
    function requesting() {
      const requests: string[] = [];
      const events = { onTrack: vi.fn(), onNeedMore: vi.fn(), onPlaying: vi.fn(), onError: vi.fn() };
      const element = () =>
        Object.defineProperty(new FakeAudio(), 'src', {
          set(v: string) {
            this.url = v;
            if (v) requests.push(v);
          },
          get() {
            return this.url ?? '';
          },
        });
      return { requests, events, engine: new PlayerEngine<T>((t) => t.id, events, [element(), element()]) };
    }

    it('starts in the middle, and goes on from there', () => {
      const { engine, events } = setup();
      engine.load(tracks('1', '2', '3', '4'), 2, true, { more: false });
      expect(engine.current?.id).toBe('3');
      active(engine).emit('ended');
      expect(engine.current?.id).toBe('4');
      engine.previous();
      engine.previous();
      expect(engine.current?.id).toBe('2');
      expect(events.onNeedMore).not.toHaveBeenCalled();
    });

    it('is over while it waits at its first song after the end, and at no other time', () => {
      const { engine } = setup();
      engine.load(tracks('1', '2'), 0, false, { more: false });
      expect(engine.over).toBe(false); // it has not played yet
      const end = () => {
        engine.play();
        engine.next();
        expect(engine.over).toBe(false);
        engine.next();
        expect(engine.over).toBe(true);
      };
      end();
      const { engine: later } = setup();
      later.restore(engine.state);
      expect(later.over).toBe(true);
      engine.next(); // the second song, paused
      expect(engine.over).toBe(false);
      engine.previous();
      expect(engine.over).toBe(true);
      end();
      engine.seek(50);
      expect(engine.over).toBe(false);
      engine.seek(0);
      engine.play();
      engine.pause();
      expect(engine.over).toBe(false); // it has started again
      end();
      engine.enqueue(tracks('q'));
      expect(engine.over).toBe(true);
      engine.next();
      expect(engine.over).toBe(false);
      engine.load(tracks('3'), 0, false, { more: false });
      expect(engine.over).toBe(false);
    });

    it.each(['ended', 'next'])('stops after its last song (%s), ready to start again', (how) => {
      const { engine, events } = setup();
      engine.load(tracks('1', '2'), 1, true, { more: false });
      if (how === 'ended') active(engine).emit('ended');
      else engine.next();
      expect(engine.current?.id).toBe('1');
      expect(engine.playing).toBe(false);
      expect(active(engine).paused).toBe(true);
      expect(events.onPlaying).toHaveBeenLastCalledWith(false);
      expect(events.onTrack).toHaveBeenCalledTimes(2);
      expect(events.onNeedMore).not.toHaveBeenCalled();
      engine.play();
      expect(active(engine).paused).toBe(false);
      expect(active(engine).src).toBe('/api/stream/1');
    });

    it('does not fade out of its last song', () => {
      const { engine } = setup();
      engine.setCrossfade(4);
      engine.load(tracks('1'), 0, true, { more: false });
      active(engine).at(198);
      expect(engine.playing).toBe(true);
      expect(active(engine).volume).toBe(1);
    });

    it('takes more songs as they are, also ones it just played', () => {
      const { engine, events } = setup();
      engine.load(tracks('1', '2'), 0, true, { more: true });
      expect(events.onNeedMore).toHaveBeenCalledTimes(1);
      engine.add(tracks('1', '3', '1'), false);
      expect(ids(engine)).toEqual(['1', '2', '1', '3', '1']);
      for (let i = 0; i < 4; i++) engine.next();
      expect(events.onNeedMore).toHaveBeenCalledTimes(1);
    });

    it('waits at the end of what is loaded, then goes on', () => {
      const { engine, events } = setup();
      engine.load(tracks('1'), 0, true, { more: true });
      const last = active(engine);
      engine.next();
      expect(engine.current).toBeNull();
      expect(engine.waiting).toBe(true);
      expect(last.paused).toBe(true);
      expect(events.onPlaying).toHaveBeenLastCalledWith(true);
      engine.add(tracks('2'), false);
      expect(engine.current?.id).toBe('2');
      expect(active(engine).paused).toBe(false);
      expect(engine.waiting).toBe(false);
    });

    it('ends when the last page turns out empty', () => {
      const { engine } = setup();
      engine.load(tracks('1', '2'), 1, true, { more: true });
      engine.next();
      engine.add([], false);
      expect(engine.current?.id).toBe('1');
      expect(engine.playing).toBe(false);
    });

    it('asks for a page that failed once per song, and at the end when play is pressed', () => {
      const { engine, events } = setup();
      engine.load(tracks('1', '2', '3'), 0, true, { more: true });
      engine.add([], true); // failed
      expect(events.onNeedMore).toHaveBeenCalledTimes(1);
      engine.next();
      engine.add([], true);
      engine.next();
      engine.add([], true);
      expect(events.onNeedMore).toHaveBeenCalledTimes(3);
      engine.next();
      expect(events.onNeedMore).toHaveBeenCalledTimes(4);
      engine.add([], true);
      expect(engine.waiting).toBe(true);
      expect(engine.playing).toBe(false);
      expect(events.onPlaying).toHaveBeenLastCalledWith(false);
      expect(events.onNeedMore).toHaveBeenCalledTimes(4);
      engine.toggle();
      expect(events.onNeedMore).toHaveBeenCalledTimes(5);
      engine.add(tracks('4'), true);
      expect(engine.current?.id).toBe('4');
      expect(active(engine).paused).toBe(false);
    });

    it('goes back to its last song from the wait for more', () => {
      const { engine } = setup();
      engine.load(tracks('1', '2'), 1, true, { more: true });
      active(engine).at(199);
      active(engine).emit('ended');
      engine.previous();
      expect(engine.current?.id).toBe('2');
    });

    it('a banned song is gone for good, also from what was played', () => {
      const { engine } = setup();
      engine.load(tracks('1', '2', '3', '2', '4'), 2, true, { more: false });
      active(engine).at(10);
      expect(standby(engine).src).toBe('/api/stream/2');
      engine.remove('2');
      expect(ids(engine)).toEqual(['1', '3', '4']);
      expect(engine.current?.id).toBe('3');
      expect(standby(engine).src).toBe('/api/stream/4');
      active(engine).emit('ended');
      expect(engine.current?.id).toBe('4');
      expect(active(engine).src).toBe('/api/stream/4');
    });

    it('keeps the preloaded song when an earlier one is banned', () => {
      const { engine } = setup();
      engine.load(tracks('1', '2', '3'), 1, true, { more: false });
      active(engine).at(10);
      const loads = standby(engine).loads;
      engine.remove('1');
      expect(standby(engine).loads).toBe(loads);
      active(engine).emit('ended');
      expect(engine.current?.id).toBe('3');
      expect(active(engine).src).toBe('/api/stream/3');
      expect(active(engine).paused).toBe(false);
    });

    it('banning the playing song goes on with the next, and the only one leaves nothing', () => {
      const { engine, events } = setup();
      engine.load(tracks('1', '2'), 0, true, { more: false });
      engine.remove('1');
      expect(engine.current?.id).toBe('2');
      expect(engine.playing).toBe(true);
      const sounding = active(engine);
      engine.remove('2');
      expect(engine.current).toBeNull();
      expect(engine.waiting).toBe(false);
      expect(engine.playing).toBe(false);
      expect(sounding.paused).toBe(true);
      expect(events.onPlaying).toHaveBeenLastCalledWith(false);
      engine.play();
      expect(engine.playing).toBe(false);
    });

    it('requests one song per click, and the next one once a song plays on', () => {
      const { engine, requests } = requesting();
      const list = tracks('1', '2', '3', '4', '5', '6');
      for (const i of [0, 3, 1]) engine.load(list, i, true, { more: false });
      engine.next();
      expect(requests).toEqual(['1', '4', '2', '3']);
      active(engine).at(1);
      expect(requests).toHaveLength(4);
      active(engine).at(5);
      active(engine).at(6);
      expect(requests).toEqual(['1', '4', '2', '3', '4']);
    });

    it('fades into the right song even when that one was not preloaded', () => {
      const { engine } = setup();
      engine.setCrossfade(1);
      engine.load(tracks('9'), 0, true, { more: false });
      engine.load(tracks('1', '2'), 0, true, { more: false });
      active(engine).at(2, 2.5);
      expect(engine.current?.id).toBe('2');
      expect(active(engine).src).toBe('/api/stream/2');
    });

    it('stops when several songs in a row cannot be played, and play tries again', () => {
      const { engine, requests, events } = requesting();
      engine.load(tracks('1', '2', '3', '4', '5', '6'), 0, true, { more: true });
      for (let i = 0; i < 20; i++) active(engine).emit('error');
      expect(requests).toEqual(['1', '2', '3']);
      expect(engine.current?.id).toBe('3');
      expect(engine.playing).toBe(false);
      expect(events.onPlaying).toHaveBeenLastCalledWith(false);
      engine.play();
      expect(requests).toEqual(['1', '2', '3', '3']);
      expect(engine.playing).toBe(true);
    });

    it('does not run around a list in which nothing can be played', () => {
      const { engine, requests } = requesting();
      engine.load(tracks('1', '2'), 0, true, { more: false });
      for (let i = 0; i < 20; i++) active(engine).emit('error');
      expect(requests).toEqual(['1', '2', '1']);
      expect(engine.playing).toBe(false);
    });

    it('skips one song that cannot be played', () => {
      const { engine } = setup();
      engine.load(tracks('1', '2', '3', '4', '5', '6', '7', '8'), 0, true, { more: false });
      for (let i = 0; i < 3; i++) {
        active(engine).emit('error');
        active(engine).at(1);
        engine.next();
      }
      expect(engine.current?.id).toBe('7');
      expect(engine.playing).toBe(true);
    });

    it('a station after a list asks for more again and never ends', () => {
      const { engine, events } = setup();
      engine.load(tracks('1'), 0, true, { more: false });
      engine.load(tracks('a', 'b'));
      expect(events.onNeedMore).toHaveBeenCalledTimes(1);
      engine.append(tracks('a', 'b'));
      expect(engine.upcoming.map((t) => t.id)).toEqual(['b', 'a', 'b']);
    });
  });

  describe('listens', () => {
    it('ends a song that played out as finished, and one the user skipped as next', () => {
      const { engine, heard, hear, active } = listening();
      engine.load(tracks('1', '2', '3', '4'));
      hear(200);
      active().emit('ended');
      expect(heard).toEqual([['1', 200, 'finished']]);
      hear(12);
      engine.next();
      expect(heard.slice(1)).toEqual([['2', 12, 'next']]);
      engine.next(); // 3 had not made a sound yet
      expect(heard).toHaveLength(2);
    });

    it('goes on with the same listen when previous only restarts the song', () => {
      const { engine, heard, hear, active } = listening();
      engine.load(tracks('1', '2', '3'));
      engine.next();
      hear(10);
      active().at(10);
      engine.previous();
      expect(heard).toEqual([]);
      hear(2);
      active().at(2);
      engine.previous();
      expect(engine.current?.id).toBe('1');
      expect(heard).toEqual([['2', 12, 'previous']]);
    });

    it('counts neither a pause nor a stall nor the part jumped over', () => {
      const { engine, heard, hear, wait, active } = listening();
      engine.load(tracks('1', '2'));
      hear(10);
      engine.pause();
      wait(500);
      engine.play();
      wait(3); // buffering before it sounds again
      hear(5);
      engine.seek(180);
      active().emit('waiting');
      wait(4);
      hear(20);
      active().emit('ended');
      expect(heard).toEqual([['1', 35, 'finished']]);
    });

    it('a crossfade finishes the old song, and only the new one counts from then on', () => {
      const { engine, heard, hear, wait, active } = listening();
      engine.setCrossfade(4);
      engine.load(tracks('1', '2', '3'));
      hear(196);
      const old = active();
      old.at(196);
      expect(heard).toEqual([['1', 196, 'finished']]);
      hear(2);
      old.emit('waiting'); // the old song says nothing about the new one
      wait(2);
      vi.advanceTimersByTime(5000);
      expect(old.paused).toBe(true);
      wait(6);
      old.emit('ended');
      engine.next();
      expect(heard.slice(1)).toEqual([['2', 10, 'next']]);
    });

    it('counts a pause during a crossfade as a pause', () => {
      const { engine, heard, hear, wait, active } = listening();
      engine.setCrossfade(4);
      engine.load(tracks('1', '2', '3'));
      hear(196);
      active().at(196);
      hear(1);
      engine.pause();
      wait(100);
      engine.next();
      expect(heard.slice(1)).toEqual([['2', 1, 'next']]);
    });

    it('removing the current song ends it as removed; another song ends nothing', () => {
      const { engine, heard, hear } = listening();
      engine.load(tracks('1', '2', '3', '4'));
      hear(8);
      engine.remove('3');
      expect(heard).toEqual([]);
      engine.remove('1');
      expect(heard).toEqual([['1', 8, 'removed']]);
      expect(engine.current?.id).toBe('2');
    });

    it('loading something else ends the song as replaced, and dispose as stopped, once', () => {
      const { engine, heard, hear } = listening();
      engine.load(tracks('1', '2'));
      hear(8);
      engine.load(tracks('3', '4'));
      expect(heard).toEqual([['1', 8, 'replaced']]);
      hear(9);
      engine.dispose();
      engine.dispose();
      expect(heard.slice(1)).toEqual([['3', 9, 'stopped']]);
    });

    it('a song that fails is a listen only if it was heard', () => {
      const { engine, heard, hear, active } = listening();
      engine.load(tracks('1', '2', '3'));
      active().emit('error');
      expect(heard).toEqual([]);
      hear(40);
      active().emit('error');
      expect(heard).toEqual([['2', 40, 'stopped']]);
      expect(engine.current?.id).toBe('3');
    });

    it('counts one song queued twice in a row as two listens', () => {
      const { engine, heard, hear, active } = listening();
      engine.load(tracks('1'));
      engine.append(tracks('1'));
      hear(200);
      active().emit('ended');
      hear(50);
      engine.next();
      expect(heard).toEqual([
        ['1', 200, 'finished'],
        ['1', 50, 'next'],
      ]);
    });

    it('reports the last song of the queue once', () => {
      const { engine, heard, hear, active } = listening();
      engine.load(tracks('1'));
      hear(200);
      active().emit('ended');
      expect(engine.current).toBeNull();
      engine.next();
      engine.load(tracks('2'));
      engine.dispose();
      expect(heard).toEqual([['1', 200, 'finished']]);
    });

    it('a list that ended reports its last song once, and the first one only when it plays again', () => {
      const { engine, heard, hear, active } = listening();
      engine.load(tracks('1', '2'), 1, true, { more: false });
      hear(200);
      active().emit('ended');
      expect(heard).toEqual([['2', 200, 'finished']]);
      engine.dispose();
      expect(heard).toHaveLength(1);
    });

    it('knows whether the current song makes a sound right now', () => {
      const { engine, hear, active } = listening();
      engine.load(tracks('1', '2'));
      expect(engine.sounding).toBe(false);
      hear(1);
      expect(engine.sounding).toBe(true);
      active().emit('waiting');
      expect(engine.sounding).toBe(false);
      hear(1);
      active().paused = true; // paused by the browser, before it says so
      expect(engine.sounding).toBe(false);
    });
  });

  /** The same helpers for what the user changes: queued songs, shuffle, repeat and a restored queue. */
  const active = (engine: PlayerEngine<T>) => (engine as unknown as { active: FakeAudio }).active;
  const standby = (engine: PlayerEngine<T>) => (engine as unknown as { standby: FakeAudio }).standby;
  const ids = (list: readonly T[]) => list.map((t) => t.id);
  const list = (more = false) => ({ more });
  const played = (engine: PlayerEngine<T>, limit = 20) => {
    const heard: string[] = [];
    while (engine.playing && engine.current && heard.length < limit) {
      heard.push(engine.current.id);
      active(engine).at(10);
      active(engine).emit('ended');
    }
    return heard;
  };
  /** What plays has to be what was loaded for it. */
  const loadedRight = (engine: PlayerEngine<T>) => expect(active(engine).src).toBe(`/api/stream/${engine.current!.id}`);
  /** An engine that says which songs it asked the server for. */
  function counting(events: ConstructorParameters<typeof PlayerEngine<T>>[1] = {}) {
    const requests: string[] = [];
    const element = () => {
      let url = '';
      return Object.defineProperty(new FakeAudio(), 'src', { get: () => url, set: (v: string) => ((url = v), v && requests.push(v)) });
    };
    return { requests, engine: new PlayerEngine<T>((t) => t.id, events, [element(), element()]) };
  }

  describe('with queued songs', () => {
    it.each(['a station', 'a list'])('plays them before %s goes on, in the order they were queued', (what) => {
      const { engine } = setup();
      engine.load(tracks('1', '2', '3', '4', '5'), 0, true, what === 'a list' ? list() : null);
      engine.enqueue(tracks('a'));
      engine.enqueue(tracks('b'));
      engine.enqueue(tracks('c'), true);
      expect(ids(engine.queued)).toEqual(['c', 'a', 'b']);
      expect(ids(engine.upcoming)).toEqual(['c', 'a', 'b', '2', '3', '4', '5']);
      expect(played(engine, 6)).toEqual(['1', 'c', 'a', 'b', '2', '3']);
    });

    it('plays a song queued while a station refills exactly once, as the next one', () => {
      const { engine, events } = setup();
      engine.load(tracks('1', '2', '3'));
      expect(events.onNeedMore).toHaveBeenCalledTimes(1);
      engine.enqueue(tracks('q'));
      engine.append(tracks('4', 'q', '5', '6')); // the page has it as well
      expect(ids(engine.upcoming)).toEqual(['q', '2', '3', '4', '5', '6']);
      expect(played(engine, 7)).toEqual(['1', 'q', '2', '3', '4', '5', '6']);
    });

    it('keeps the station at its place for a refill that comes while a queued song plays', () => {
      const { engine } = setup();
      engine.load(tracks('1', '2'));
      engine.enqueue(tracks('q', 'r'));
      engine.next();
      expect(engine.current?.id).toBe('q');
      engine.append(tracks('3', 'q', 'r', '4'));
      expect(ids(engine.upcoming)).toEqual(['r', '2', '3', '4']);
      expect(played(engine, 5)).toEqual(['q', 'r', '2', '3', '4']);
    });

    it('does not play a station song again that was queued', () => {
      const { engine } = setup();
      engine.load(tracks('1', '2', '3', '4', '5'));
      engine.enqueue(tracks('4'));
      expect(played(engine, 5)).toEqual(['1', '4', '2', '3', '5']);
    });

    it('keeps the songs of a small station apart in its next round, also after one was queued', () => {
      const { engine } = setup();
      engine.load(tracks('1', '2', '3'));
      engine.enqueue(tracks('3'));
      engine.next();
      engine.append(tracks('3', '1', '2'));
      const heard = played(engine, 7);
      expect(heard.slice(0, 2)).toEqual(['3', '2']);
      heard.forEach((id, i) => expect(heard.slice(i + 1, i + 3)).not.toContain(id));
    });

    it('plays a list song at its own place too: a list plays all its rows', () => {
      const { engine } = setup();
      engine.load(tracks('1', '2', '3'), 0, true, list());
      engine.enqueue(tracks('3'));
      expect(played(engine)).toEqual(['1', '3', '2', '3']);
    });

    it('plays a song that is queued twice twice, and takes out one of them at a time', () => {
      const { engine } = setup();
      engine.load(tracks('1', '2'), 0, true, list());
      const twice = tracks('q', 'q', 'q');
      engine.enqueue(twice);
      engine.dequeue(twice[1]);
      expect(engine.queued).toEqual([twice[0], twice[2]]);
      expect(played(engine)).toEqual(['1', 'q', 'q', '2']);
    });

    it('plays what is queued behind the last song of a list, and then the list is over', () => {
      const { engine } = setup();
      engine.load(tracks('1', '2'), 1, true, list());
      engine.enqueue(tracks('q'));
      expect(played(engine)).toEqual(['2', 'q']);
      expect(engine.current?.id).toBe('1');
      expect(engine.playing).toBe(false);
      engine.play();
      expect(played(engine)).toEqual(['1', '2']); // q does not come back
    });

    it('plays them while a list waits for its next page, and goes on with the page', () => {
      const { engine, events } = setup();
      engine.load(tracks('1'), 0, true, list(true));
      engine.next();
      expect(engine.waiting).toBe(true);
      engine.enqueue(tracks('q', 'r'));
      expect(engine.current?.id).toBe('q');
      expect(active(engine).paused).toBe(false);
      engine.add(tracks('2', '3'), false);
      expect(engine.current?.id).toBe('q');
      expect(played(engine)).toEqual(['q', 'r', '2', '3']);
      expect(events.onNeedMore).toHaveBeenCalled();
    });

    it('plays them after a page failed, and asks for it again at the end', () => {
      const { engine, events } = setup();
      engine.load(tracks('1'), 0, true, list(true));
      engine.add([], true);
      engine.enqueue(tracks('q'));
      engine.next();
      expect(engine.current?.id).toBe('q');
      engine.add([], true);
      const asked = events.onNeedMore.mock.calls.length;
      engine.next();
      expect(engine.waiting).toBe(true);
      expect(events.onNeedMore).toHaveBeenCalledTimes(asked + 1);
      engine.add(tracks('2'), false);
      expect(engine.current?.id).toBe('2');
      expect(engine.playing).toBe(true);
    });

    it('goes back over a queued song, and forward again the same way', () => {
      const { engine } = setup();
      engine.load(tracks('1', '2', '3', '4', '5'), 0, true, list());
      engine.enqueue(tracks('q', 'r'));
      const way = ['1', 'q', 'r', '2', '3'];
      const go = (step: () => void) => (step(), engine.current!.id);
      expect(way.slice(1).map(() => go(() => engine.next()))).toEqual(way.slice(1));
      expect(way.slice(1).map(() => go(() => engine.previous()))).toEqual([...way].reverse().slice(1));
      expect(ids(engine.queued)).toEqual(['q', 'r']);
      expect(ids(engine.upcoming)).toEqual(['q', 'r', '2', '3', '4', '5']);
      expect(way.slice(1).map(() => go(() => engine.next()))).toEqual(way.slice(1));
      loadedRight(engine);
    });

    it('restarts a queued song that has played for a while, as any other', () => {
      const { engine } = setup();
      engine.load(tracks('1', '2'));
      engine.enqueue(tracks('q'));
      engine.next();
      active(engine).at(10);
      engine.previous();
      expect(engine.current?.id).toBe('q');
      expect(engine.position).toBe(0);
    });

    it('bans a queued song everywhere, playing or not', () => {
      const { engine } = setup();
      engine.load(tracks('1', 'q', '2'), 0, true, list());
      engine.enqueue(tracks('q', 'r', 'q'));
      engine.remove('q');
      expect(ids(engine.upcoming)).toEqual(['r', '2']);
      engine.next();
      expect(engine.current?.id).toBe('r');
      engine.remove('r');
      expect(engine.current?.id).toBe('2');
      expect(engine.playing).toBe(true);
      engine.previous();
      expect(engine.current?.id).toBe('1');
    });

    it('goes on with the queued songs when the playing one is banned', () => {
      const { engine } = setup();
      engine.load(tracks('1', '2', '3'), 1, true, list());
      engine.enqueue(tracks('q'));
      engine.remove('2');
      expect(engine.current?.id).toBe('q');
      expect(played(engine)).toEqual(['q', '3']);
    });

    it('takes a song off one source only when told so', () => {
      const { engine } = setup();
      const station = tracks('1', '2', '3', '4');
      engine.load(station);
      const own = tracks('2');
      engine.enqueue(own);
      engine.remove('2', (t) => station.includes(t));
      expect(ids(engine.upcoming)).toEqual(['2', '3', '4']);
    });

    it('stay when something else is started, after the song that was clicked', () => {
      const { engine } = setup();
      engine.load(tracks('1', '2', '3', '4'));
      engine.enqueue(tracks('q', 'r'));
      engine.load(tracks('a', 'b', 'c'), 1, true, list());
      expect(played(engine)).toEqual(['b', 'q', 'r', 'c']);
      engine.play();
      engine.enqueue(tracks('s', 't'));
      engine.next();
      expect(engine.current?.id).toBe('s');
      engine.load(tracks('x', 'y'), 0, true, list());
      expect(ids(engine.upcoming)).toEqual(['t', 'y']); // s was playing, so it had its turn
    });

    it('can be moved and cleared', () => {
      const { engine } = setup();
      engine.load(tracks('1', '2', '3', '4'));
      const queued = tracks('a', 'b', 'c', 'd');
      engine.enqueue(queued);
      engine.move(queued[3], 0);
      expect(ids(engine.queued)).toEqual(['d', 'a', 'b', 'c']);
      engine.move(queued[3], 2);
      expect(ids(engine.queued)).toEqual(['a', 'b', 'd', 'c']);
      engine.move(queued[0], 99);
      expect(ids(engine.queued)).toEqual(['b', 'd', 'c', 'a']);
      engine.next(); // b plays now, so it is no longer there to move
      engine.move(queued[1], 2);
      engine.dequeue(queued[1]);
      expect(engine.current?.id).toBe('b');
      expect(ids(engine.queued)).toEqual(['d', 'c', 'a']);
      engine.clear();
      expect(ids(engine.upcoming)).toEqual(['2', '3', '4']);
    });

    it('come into an empty player, which waits for play, and leave it empty again', () => {
      const { engine, events } = setup();
      engine.enqueue(tracks('q'));
      engine.enqueue(tracks('r'));
      expect(engine.current?.id).toBe('q');
      expect(engine.playing).toBe(false);
      expect(active(engine).paused).toBe(true);
      engine.play();
      expect(played(engine)).toEqual(['q', 'r']);
      expect(engine.current).toBeNull();
      expect(engine.playing).toBe(false);
      expect(events.onPlaying).toHaveBeenLastCalledWith(false);
      expect(events.onNeedMore).not.toHaveBeenCalled();
      engine.enqueue(tracks('s'));
      expect(engine.current?.id).toBe('s');
    });

    it('are not lost when a source starts before they were ever played', () => {
      const { engine } = setup();
      engine.enqueue(tracks('q', 'r'));
      engine.load(tracks('1', '2'), 0, true, list());
      expect(played(engine)).toEqual(['1', 'q', 'r', '2']);
    });

    it('take a song out without a listen, a skip or a stop', () => {
      const { engine, heard, hear } = listening();
      engine.load(tracks('1', '2', '3', '4'));
      hear(5);
      const queued = tracks('q', 'r', 's');
      engine.enqueue(queued);
      engine.dequeue(queued[0]);
      engine.move(queued[2], 0);
      engine.clear();
      expect(heard).toEqual([]);
      expect(engine.playing).toBe(true);
      engine.next();
      expect(heard).toEqual([['1', 5, 'next']]);
    });
  });

  describe('the preloaded song', () => {
    const settle = () => vi.advanceTimersByTime(5000);
    const edits: [string, (e: PlayerEngine<T>) => void][] = [
      ['add', (e) => e.enqueue(tracks('q'))],
      ['play next', (e) => (e.enqueue(tracks('q')), e.enqueue(tracks('r'), true))],
      ['remove', (e) => (e.enqueue(tracks('q', 'r')), settle(), e.dequeue(e.queued[0]))],
      ['reorder', (e) => (e.enqueue(tracks('q', 'r')), settle(), e.move(e.queued[1], 0))],
      ['clear', (e) => (e.enqueue(tracks('q', 'r')), settle(), e.clear())],
      ['shuffle on', (e) => e.shuffle(true)],
      ['shuffle off', (e) => (e.shuffle(true), settle(), e.shuffle(false))],
      ['repeat all at the end', (e) => (e.load(tracks('8', '9'), 1, true, list()), e.setRepeat('all'))],
      ['repeat off at the end', (e) => (e.load(tracks('8', '9'), 1, true, list()), e.setRepeat('all'), settle(), e.setRepeat('off'))],
      ['repeat one', (e) => e.setRepeat('one')],
      ['ban', (e) => e.remove('2')],
      ['ban of a queued song', (e) => (e.enqueue(tracks('q', '3')), settle(), e.remove('q'))],
      ['the next page', (e) => (e.load(tracks('9'), 0, true, list(true)), e.add(tracks('10'), false))],
      ['a shuffled next page', (e) => (e.shuffle(true), settle(), e.add(tracks('10', '11', '12', '13', '14'), false))],
    ];

    it.each(edits)('is the next one after %s', (_name, edit) => {
      const { engine } = setup();
      engine.load(tracks('1', '2', '3', '4', '5', '6'), 0, true, list());
      active(engine).at(10);
      edit(engine);
      active(engine).at(20);
      settle();
      const next = engine.upcoming[0];
      if (next) expect(standby(engine).src).toBe(`/api/stream/${next.id}`);
      active(engine).at(199);
      engine.next();
      if (next) expect(engine.current).toBe(next);
      loadedRight(engine);
    });

    it.each(edits)('is never a stale one right after %s', (_name, edit) => {
      const { engine } = setup();
      engine.load(tracks('1', '2', '3', '4', '5', '6'), 0, true, list());
      active(engine).at(10);
      edit(engine);
      const next = engine.upcoming[0];
      engine.next(); // before anything new was loaded
      if (next) expect(engine.current).toBe(next);
      loadedRight(engine);
    });

    it.each(edits.filter(([name]) => name !== 'repeat one'))('fades into the right song after %s', (_name, edit) => {
      const { engine } = setup();
      engine.setCrossfade(4);
      engine.load(tracks('1', '2', '3', '4', '5', '6'), 0, true, list());
      active(engine).at(10);
      edit(engine);
      const next = engine.upcoming[0];
      const old = active(engine);
      old.at(197);
      if (!next) return expect(active(engine)).toBe(old);
      expect(engine.current).toBe(next);
      loadedRight(engine);
      expect(active(engine).paused).toBe(false);
      settle();
      expect(old.paused).toBe(true);
    });

    it.each(edits)('is the next one after %s in the middle of a crossfade', (_name, edit) => {
      const { engine } = setup();
      engine.setCrossfade(4);
      engine.load(tracks('0', '1', '2', '3', '4', '5', '6'), 0, true, list());
      const old = active(engine);
      old.at(197);
      expect(engine.current?.id).toBe('1');
      vi.advanceTimersByTime(1000);
      const sounding = active(engine);
      edit(engine);
      if (active(engine) === sounding && !old.paused) expect(old.src).toBe('/api/stream/0'); // the old song fades on
      active(engine).at(10);
      settle();
      active(engine).at(20);
      const next = engine.upcoming[0];
      if (next) expect(standby(engine).src).toBe(`/api/stream/${next.id}`);
      engine.next();
      loadedRight(engine);
    });

    it('is loaded twice at most for many changes in a row, and not for one behind it', () => {
      const { engine, requests } = counting();
      engine.load(tracks('1', '2', '3', '4', '5', '6'), 0, true, list());
      active(engine).at(10);
      expect(requests).toEqual(['1', '2']);
      for (const id of ['a', 'b', 'c', 'd', 'e', 'f', 'g', 'h']) {
        engine.enqueue(tracks(id), true);
        active(engine).at(11);
      }
      settle();
      active(engine).at(12);
      expect(requests).toEqual(['1', '2', 'a', 'h']); // at once for the first, then for where it ended
      const queued = [...engine.queued];
      for (let i = 1; i < 8; i++) engine.move(queued[i], 0);
      engine.move(queued[0], 0);
      settle();
      expect(requests).toHaveLength(6);
      const extra = tracks('x');
      engine.enqueue(extra);
      engine.dequeue(extra[0]);
      settle();
      expect(requests).toHaveLength(6);
    });

    it('waits for the song to play on, however much is queued before that', () => {
      const { engine, requests } = counting();
      engine.load(tracks('1', '2', '3'), 0, true, list());
      for (const id of ['a', 'b', 'c']) engine.enqueue(tracks(id), true);
      settle();
      expect(requests).toEqual(['1']);
      active(engine).at(4);
      expect(requests).toEqual(['1', 'c']);
    });
  });

  describe('shuffle', () => {
    const many = (n: number, from = 0) => tracks(...Array.from({ length: n }, (_, i) => `s${i + from}`));

    it('mixes what is still to come, and off goes on in the order of the list', () => {
      const { engine } = setup();
      const songs = many(50);
      engine.load(songs, 10, true, list());
      engine.shuffle(true);
      expect(engine.shuffled).toBe(true);
      expect(engine.current).toBe(songs[10]);
      expect(ids(engine.upcoming)).not.toEqual(ids(songs.slice(11)));
      expect(ids(engine.upcoming).sort()).toEqual(ids(songs.slice(11)).sort());
      engine.previous();
      expect(engine.current).toBe(songs[9]); // what was heard before stays before
      engine.next();
      for (let i = 0; i < 5; i++) engine.next();
      const at = songs.indexOf(engine.current!);
      engine.shuffle(false);
      expect(engine.shuffled).toBe(false);
      expect(engine.current).toBe(songs[at]);
      expect(ids(engine.upcoming)).toEqual(ids(songs.slice(at + 1)));
    });

    it('takes the whole list when it starts that way, and knows the order it came in', () => {
      const { engine } = setup();
      const songs = many(50);
      engine.load(songs, 0, true, { more: false, shuffled: true });
      expect(engine.shuffled).toBe(true);
      const heard = played(engine, 51);
      expect(heard).not.toEqual(ids(songs));
      expect([...heard].sort()).toEqual(ids(songs).sort());
      const first = engine.current!;
      expect(first.id).toBe(heard[0]); // ready to start again
      engine.shuffle(false);
      expect(ids(engine.upcoming)).toEqual(ids(songs.slice(songs.indexOf(first) + 1)));
    });

    it('leaves queued songs in front and as they are, on and off', () => {
      const { engine } = setup();
      const songs = many(30);
      engine.load(songs, 0, true, list());
      engine.enqueue(tracks('q', 'r', 's'));
      engine.shuffle(true);
      expect(ids(engine.upcoming).slice(0, 3)).toEqual(['q', 'r', 's']);
      engine.next();
      expect(engine.current?.id).toBe('q');
      engine.shuffle(false);
      expect(ids(engine.upcoming)).toEqual(['r', 's', ...ids(songs.slice(1))]);
    });

    it('mixes in the pages that come later, and forgets none of them when it is off again', () => {
      const { engine } = setup();
      const songs = many(20);
      engine.load(songs, 0, true, list(true));
      engine.shuffle(true);
      const rest = many(200, 20);
      const before = ids(engine.upcoming);
      engine.add(rest, false);
      const after = ids(engine.upcoming);
      expect(after.filter((id) => before.includes(id))).toEqual(before); // the songs that were there keep their order
      expect(after.slice(0, 100).some((id) => ids(rest).includes(id))).toBe(true);
      expect(after.slice(100).some((id) => before.includes(id))).toBe(true);
      expect([...after].sort()).toEqual(ids([...songs.slice(1), ...rest]).sort());
      engine.shuffle(false);
      expect(ids(engine.upcoming)).toEqual(ids([...songs.slice(1), ...rest]));
    });

    it('adds a late page in order when it was switched off meanwhile', () => {
      const { engine } = setup();
      engine.load(many(5), 0, true, list(true));
      engine.shuffle(true);
      engine.shuffle(false);
      engine.add(many(5, 5), false);
      expect(ids(engine.upcoming)).toEqual(ids(many(9, 1)));
    });

    it('is not there for a station, and off for the next list', () => {
      const { engine } = setup();
      engine.load(many(30));
      engine.shuffle(true);
      expect(engine.shuffled).toBe(false);
      expect(ids(engine.upcoming)).toEqual(ids(many(29, 1)));
      engine.load(many(30), 0, true, list());
      engine.shuffle(true);
      engine.load(many(30), 0, true, list());
      expect(engine.shuffled).toBe(false);
    });

    it('does not bring a banned song back when it is switched off', () => {
      const { engine } = setup();
      engine.load(many(10), 0, true, list());
      engine.shuffle(true);
      engine.remove('s5');
      engine.shuffle(false);
      expect(ids(engine.upcoming)).toEqual(ids(many(9, 1)).filter((id) => id !== 's5'));
    });
  });

  describe('repeat', () => {
    it('off ends a list, all starts it again from the first song', () => {
      const { engine, events } = setup();
      engine.load(tracks('1', '2', '3'), 1, true, list());
      engine.setRepeat('all');
      expect(ids(engine.upcoming)).toEqual(['3', '1', '2']);
      expect(played(engine, 7)).toEqual(['2', '3', '1', '2', '3', '1', '2']);
      engine.setRepeat('off');
      expect(played(engine)).toEqual(['3']);
      expect(engine.current?.id).toBe('1');
      expect(events.onNeedMore).not.toHaveBeenCalled();
    });

    it('all does not bring back queued songs', () => {
      const { engine } = setup();
      engine.load(tracks('1', '2'), 0, true, list());
      engine.setRepeat('all');
      engine.enqueue(tracks('q'));
      expect(played(engine, 6)).toEqual(['1', 'q', '2', '1', '2', '1']);
      engine.load(tracks('1', '2'), 1, true, list());
      engine.enqueue(tracks('q'));
      expect(played(engine, 4)).toEqual(['2', 'q', '1', '2']);
    });

    it('all plays every song once a round when shuffled, in a new order', () => {
      const { engine } = setup();
      const songs = tracks(...Array.from({ length: 30 }, (_, i) => `${i}`));
      engine.load(songs, 0, true, { more: false, shuffled: true });
      engine.setRepeat('all');
      const heard = played(engine, 90);
      const rounds = [0, 30, 60].map((n) => heard.slice(n, n + 30));
      for (const r of rounds) expect(new Set(r).size).toBe(30);
      expect(rounds[1]).not.toEqual(rounds[0]);
      heard.forEach((id, i) => expect(heard[i + 1]).not.toBe(id));
    });

    it('all waits for the pages of a list that are still to come, also when one fails', () => {
      const { engine } = setup();
      engine.load(tracks('1', '2'), 1, true, list(true));
      engine.setRepeat('all');
      engine.next();
      expect(engine.waiting).toBe(true);
      engine.add([], true); // failed
      expect(engine.playing).toBe(false);
      engine.play();
      engine.add(tracks('3'), true);
      expect(engine.current?.id).toBe('3');
      engine.next();
      engine.add([], false); // that was all
      expect(engine.current?.id).toBe('1');
      expect(engine.playing).toBe(true);
    });

    it('all is nothing to a station, and counts again for the next list', () => {
      const { engine, events } = setup();
      engine.setRepeat('all');
      engine.load(tracks('1', '2'));
      expect(ids(engine.upcoming)).toEqual(['2']);
      engine.next();
      engine.next();
      expect(engine.current).toBeNull();
      expect(events.onNeedMore).toHaveBeenCalled();
      engine.load(tracks('1'), 0, true, list());
      expect(played(engine, 3)).toEqual(['1', '1', '1']);
    });

    it.each(['a station', 'a list'])('one plays the same song again on %s, without loading it again', (what) => {
      const { engine, requests } = counting();
      engine.load(tracks('1', '2', '3', '4'), 0, true, what === 'a list' ? list() : null);
      engine.setRepeat('one');
      vi.advanceTimersByTime(5000);
      expect(played(engine, 4)).toEqual(['1', '1', '1', '1']);
      expect(engine.position).toBe(0);
      expect(active(engine).paused).toBe(false);
      expect(requests).toEqual(['1', '2']);
      engine.next(); // the user goes on, and that one repeats
      expect(played(engine, 3)).toEqual(['2', '2', '2']);
    });

    it('one repeats a queued song and the only song of a list', () => {
      const { engine } = setup();
      engine.setRepeat('one');
      engine.load(tracks('1'), 0, true, list());
      expect(played(engine, 3)).toEqual(['1', '1', '1']);
      engine.enqueue(tracks('q'));
      engine.next();
      expect(played(engine, 3)).toEqual(['q', 'q', 'q']);
      engine.setRepeat('off');
      expect(played(engine)).toEqual(['q']);
    });

    it('one does not fade: the song plays to its end', () => {
      const { engine } = setup();
      engine.setCrossfade(4);
      engine.load(tracks('1', '2'), 0, true, list());
      engine.setRepeat('one');
      const el = active(engine);
      el.at(199);
      expect(engine.current?.id).toBe('1');
      expect(active(engine)).toBe(el);
      el.emit('ended');
      expect(engine.current?.id).toBe('1');
      expect(el.currentTime).toBe(0);
      expect(el.volume).toBe(1);
    });

    it('all fades from the last song into the first', () => {
      const { engine } = setup();
      engine.setCrossfade(4);
      engine.load(tracks('1', '2', '3'), 2, true, list());
      engine.setRepeat('all');
      active(engine).at(197);
      expect(engine.current?.id).toBe('1');
      loadedRight(engine);
    });

    it('is a new listen each time', () => {
      const { engine, heard, hear, active: element } = listening();
      engine.load(tracks('1', '2'), 0, true, list());
      engine.setRepeat('one');
      for (const seconds of [200, 100]) {
        hear(seconds);
        element().emit('ended');
      }
      hear(7);
      engine.next();
      expect(heard).toEqual([
        ['1', 200, 'finished'],
        ['1', 100, 'finished'],
        ['1', 7, 'next'],
      ]);
    });

    it.each(['one', 'all'] as const)('%s does not try a song that cannot be played forever', (mode) => {
      for (const songs of [tracks('1'), tracks('1', '2')]) {
        const onGiveUp = vi.fn();
        const { engine, requests } = counting({ onGiveUp });
        engine.load(songs, 0, true, list());
        engine.setRepeat(mode);
        for (let i = 0; i < 20; i++) active(engine).emit('error');
        expect(engine.playing).toBe(false);
        expect(requests.length).toBeLessThanOrEqual(3);
        expect(onGiveUp).toHaveBeenCalledTimes(1);
      }
    });
  });

  describe('giving up', () => {
    function failing() {
      const onGiveUp = vi.fn();
      const { engine } = counting({ onGiveUp });
      return { engine, onGiveUp, fail: (n = 1) => { for (let i = 0; i < n; i++) active(engine).emit('error'); } };
    }

    it('says so when a list stops after three songs in a row, and not for one that is passed over', () => {
      const { engine, onGiveUp, fail } = failing();
      engine.load(tracks('1', '2', '3', '4', '5', '6', '7'), 0, true, list());
      fail(2);
      active(engine).at(5);
      expect(onGiveUp).not.toHaveBeenCalled();
      engine.next();
      fail(3);
      expect(onGiveUp).toHaveBeenCalledTimes(1);
      expect(engine.playing).toBe(false);
    });

    it('says so for a single song that cannot be played', () => {
      const { engine, onGiveUp, fail } = failing();
      engine.load(tracks('1'), 0, true, list());
      fail(2);
      expect(onGiveUp).toHaveBeenCalledTimes(1);
      expect(engine.playing).toBe(false);
    });

    it('says so for queued songs in an otherwise empty player', () => {
      const { engine, onGiveUp, fail } = failing();
      engine.enqueue(tracks('q'));
      engine.play();
      fail();
      expect(onGiveUp).toHaveBeenCalledTimes(1);
      expect(engine.current).toBeNull();
    });

    it('is quiet when a list has simply ended', () => {
      const { engine, onGiveUp, fail } = failing();
      engine.load(tracks('1', '2'), 1, true, list());
      active(engine).at(5);
      active(engine).emit('ended');
      fail(); // its first song has gone meanwhile, but nobody wants to hear it now
      expect(onGiveUp).not.toHaveBeenCalled();
    });

    it('passes over queued songs that cannot be played on a station', () => {
      const { engine, fail } = failing();
      engine.load(tracks('1', '2', '3', '4'));
      engine.enqueue(tracks('q', 'r', 's'));
      engine.next();
      fail(3);
      expect(engine.current?.id).toBe('2');
      expect(engine.playing).toBe(true);
    });
  });

  describe('a restored queue', () => {
    const saved = (extra: object = {}) => ({ source: tracks('1', '2', '3', '4', '5'), order: null, at: 1, detour: null, queued: tracks('q'), position: 75, list: list(), ...extra });

    it('shows the song at its position, and asks the server for nothing until play', () => {
      const onTime = vi.fn();
      const onTrack = vi.fn();
      const onNeedMore = vi.fn();
      const { engine, requests } = counting({ onTime, onTrack, onNeedMore });
      engine.restore(saved({ list: list(true), at: 4 }));
      expect(engine.current?.id).toBe('5');
      expect(engine.position).toBe(75);
      expect(engine.playing).toBe(false);
      expect(onTrack).toHaveBeenCalledTimes(1);
      expect(onTime).toHaveBeenLastCalledWith(75, 200);
      vi.advanceTimersByTime(10_000);
      expect(requests).toEqual([]);
      expect(onNeedMore).not.toHaveBeenCalled();
      engine.play();
      expect(requests).toEqual(['5', 'q']);
      expect(onTrack).toHaveBeenCalledTimes(1);
      expect(onNeedMore).toHaveBeenCalledTimes(1);
    });

    it('seeks before the song makes a sound', () => {
      const { engine } = setup();
      engine.restore(saved());
      const el = active(engine);
      let at = -1;
      el.play.mockImplementationOnce(async () => {
        at = el.currentTime;
        el.paused = false;
      });
      engine.play();
      expect(at).toBe(75);
      // A browser that forgets a position set before it knows the song.
      el.currentTime = 0;
      el.emit('loadedmetadata');
      expect(el.currentTime).toBe(75);
      el.currentTime = 0; // the user goes back
      el.emit('loadedmetadata');
      expect(el.currentTime).toBe(0);
    });

    it('can be moved in, left and changed before it plays', () => {
      const { engine } = setup();
      engine.restore(saved());
      engine.seek(120);
      expect(engine.position).toBe(120);
      engine.enqueue(tracks('r'));
      expect(ids(engine.upcoming)).toEqual(['q', 'r', '3', '4', '5']);
      engine.play();
      expect(active(engine).currentTime).toBe(120);
      expect(played(engine)).toEqual(['2', 'q', 'r', '3', '4', '5']);
    });

    it('goes on with the next song when this one is gone', () => {
      const { engine } = setup();
      engine.restore(saved());
      engine.play();
      active(engine).emit('error');
      expect(engine.current?.id).toBe('q');
      expect(engine.playing).toBe(true);
      loadedRight(engine);
    });

    it('stays paused and silent when the song is taken out', () => {
      const { engine, requests } = counting();
      engine.restore(saved({ queued: [] }));
      engine.remove('2');
      expect(engine.current?.id).toBe('3');
      expect(engine.position).toBe(0);
      expect(engine.playing).toBe(false);
      expect(requests).toEqual([]);
      engine.play();
      expect(requests).toEqual(['3']);
    });

    it('has its queued song and the order of a shuffled list', () => {
      const { engine } = setup();
      const [a, b, c, d] = tracks('a', 'b', 'c', 'd');
      engine.restore(saved({ source: [c, a, d, b], order: [a, b, c, d], at: 0, detour: tracks('q')[0], queued: [] }));
      expect(engine.current?.id).toBe('q');
      expect(engine.shuffled).toBe(true);
      expect(ids(engine.upcoming)).toEqual(['a', 'd', 'b']);
      engine.shuffle(false);
      expect(ids(engine.upcoming)).toEqual(['d']);
    });

    it('is no listen until it really plays', () => {
      const { engine, heard, hear } = listening();
      engine.restore(saved());
      engine.load(tracks('9'), 0, true, list());
      expect(heard).toEqual([]);
      engine.restore(saved());
      engine.play();
      hear(3);
      engine.next();
      expect(heard).toEqual([['2', 3, 'next']]);
    });
  });
});
