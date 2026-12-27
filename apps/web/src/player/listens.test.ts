import { beforeEach, describe, expect, it } from 'vitest';
import { ListenTracker, type PlayedFrom } from './listens';

const from: PlayedFrom = { type: 'station', id: 's1' };
const START = Date.UTC(2026, 11, 27, 10, 0, 0);

describe('ListenTracker', () => {
  let ms: number;
  let listens: ListenTracker;
  const wait = (seconds: number) => (ms += seconds * 1000);

  beforeEach(() => {
    ms = 5_000;
    listens = new ListenTracker(
      () => ms,
      () => START + ms - 5_000,
    );
  });

  it('reports a song heard to its end', () => {
    listens.song('t1', from);
    listens.sound(true);
    wait(200);
    expect(listens.end('finished')).toEqual({
      id: expect.stringMatching(/^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/),
      track_id: 't1',
      started_at: '2026-12-27T10:00:00.000Z',
      seconds_heard: 200,
      end_reason: 'finished',
      from_type: 'station',
      from_id: 's1',
    });
  });

  it('starts when the song first makes a sound, not while it loads', () => {
    listens.song('t1', from);
    wait(7);
    listens.sound(true);
    wait(10);
    expect(listens.end('next')).toMatchObject({ started_at: '2026-12-27T10:00:07.000Z', seconds_heard: 10, end_reason: 'next' });
  });

  it('does not count pauses and stalls', () => {
    listens.song('t1', from);
    listens.sound(true);
    wait(10);
    listens.sound(false);
    listens.sound(false);
    wait(3600);
    listens.sound(true);
    wait(1);
    listens.sound(true); // said twice: still one stretch
    wait(4.5);
    expect(listens.end('previous')?.seconds_heard).toBe(15.5);
  });

  it('leaves the pause out when the song is left while paused', () => {
    listens.song('t1', from);
    listens.sound(true);
    wait(10);
    listens.sound(false);
    wait(60);
    expect(listens.end('stopped')?.seconds_heard).toBe(10);
  });

  it('does not report a song that was never heard', () => {
    expect(listens.end('stopped')).toBeNull();
    listens.song('t1', from);
    wait(5);
    expect(listens.end('next')).toBeNull();
  });

  it('reports a listen once', () => {
    listens.song('t1', from);
    listens.sound(true);
    wait(5);
    expect(listens.end('stopped')).not.toBeNull();
    wait(5);
    expect(listens.end('replaced')).toBeNull();
  });

  it('counts each song by itself, with its own id and source', () => {
    listens.song('t1', from);
    listens.sound(true);
    wait(20);
    const first = listens.end('finished');
    listens.song('t2', { type: 'liked' });
    wait(2); // the next song loads
    listens.sound(true);
    wait(30);
    const second = listens.end('removed');
    expect(first).toMatchObject({ track_id: 't1', seconds_heard: 20 });
    expect(second).toMatchObject({ track_id: 't2', seconds_heard: 30, end_reason: 'removed', from_type: 'liked' });
    expect(second).not.toHaveProperty('from_id');
    expect(second?.id).not.toBe(first?.id);
  });

  it('counts the same song again as a new listen', () => {
    for (let i = 0; i < 2; i++) {
      listens.song('t1', from);
      listens.sound(true);
      wait(20);
      expect(listens.end('finished')?.seconds_heard).toBe(20);
    }
  });

  it('starts a new listen for the rest when the song goes on after its end was reported', () => {
    listens.song('t1', from);
    listens.sound(true);
    wait(20);
    const first = listens.end('stopped');
    wait(600);
    listens.sound(true);
    wait(5);
    const rest = listens.end('finished');
    expect(rest).toMatchObject({ track_id: 't1', seconds_heard: 5, started_at: '2026-12-27T10:10:20.000Z' });
    expect(rest?.id).not.toBe(first?.id);
  });
});
