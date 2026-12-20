import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { LOOKAHEAD, PlayerEngine, type AudioLike } from './engine';

class FakeAudio implements AudioLike {
  src = '';
  currentTime = 0;
  duration = NaN;
  paused = true;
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
});
