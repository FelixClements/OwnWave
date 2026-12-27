import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { LOOKAHEAD, PlayerEngine, type AudioLike } from './engine';
import { ListenTracker } from './listens';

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
});
