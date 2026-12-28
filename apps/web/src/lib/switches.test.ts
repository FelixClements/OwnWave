import { describe, expect, it, vi } from 'vitest';
import { Switches, applied } from './switches';

type Item = { id: string; name: string };
const a: Item = { id: 'a', name: 'A' };
const b: Item = { id: 'b', name: 'B' };

/** A server that answers when the test says so. */
function server() {
  const asked: { id: string; on: boolean; yes: () => void; no: (e?: unknown) => void }[] = [];
  const on = new Set<string>();
  const log: string[] = [];
  const switches = new Switches<Item>({
    send: ({ id }, want) =>
      new Promise((resolve, reject) =>
        asked.push({
          id,
          on: want,
          yes: () => {
            if (want) on.add(id);
            else on.delete(id);
            resolve(undefined);
          },
          no: (e = new Error('no')) => reject(e),
        }),
      ),
    done: async ({ id }, want) => void log.push(`${id} ${want ? 'on' : 'off'}`),
    failed: ({ id }, want, e) => void log.push(`${id} not ${want ? 'on' : 'off'}: ${(e as Error).message}`),
  });
  return { asked, on, log, switches, end: switches.open(), shows: (id: string, was: boolean) => switches.waiting.get(id)?.on ?? was };
}
const settle = () => new Promise((r) => setTimeout(r));

describe('switches', () => {
  it('show at once, ask once, and are done when the server has answered', async () => {
    const { switches, asked, log, shows } = server();
    const drawn = vi.fn();
    switches.subscribe(drawn);
    switches.set(a, true);
    expect(shows('a', false)).toBe(true);
    expect(drawn).toHaveBeenCalledTimes(1);
    expect(asked).toHaveLength(1);
    asked[0].yes();
    await settle();
    expect(log).toEqual(['a on']);
    expect(switches.waiting.size).toBe(0);
  });

  it('go back when the server refuses, and say so once', async () => {
    const { switches, asked, log, shows } = server();
    switches.set(a, true);
    asked[0].no();
    await settle();
    expect(shows('a', false)).toBe(false);
    expect(log).toEqual(['a not on: no']);
    // It can be tried again.
    switches.set(a, true);
    asked[1].yes();
    await settle();
    expect(log.at(-1)).toBe('a on');
  });

  it.each([
    ['on and off', [true, false], [true, false], false],
    ['on, off and on', [true, false, true], [true], true],
    ['six times', [true, false, true, false, true, false], [true, false], false],
  ])('end where the user left them after %s, with one request at a time', async (_what, presses, sent, end) => {
    const { switches, asked, on, shows } = server();
    for (const p of presses) switches.set(a, p);
    expect(shows('a', false)).toBe(end);
    expect(asked).toHaveLength(1);
    for (let i = 0; i < sent.length; i++) {
      asked[i].yes();
      await settle();
    }
    expect(asked.map((r) => r.on)).toEqual(sent);
    expect(on.has('a')).toBe(end);
    expect(switches.waiting.size).toBe(0);
  });

  it('ask for what the user wants now when the first request fails', async () => {
    const { switches, asked, log } = server();
    switches.set(a, true);
    switches.set(a, false);
    // Without an answer the server may have done it.
    asked[0].no();
    await settle();
    expect(asked.map((r) => r.on)).toEqual([true, false]);
    asked[1].yes();
    await settle();
    expect(log).toEqual(['a off']);
  });

  it('do not wait for each other', async () => {
    const { switches, asked, log } = server();
    switches.set(a, true);
    switches.set(b, true);
    expect(asked.map((r) => r.id)).toEqual(['a', 'b']);
    asked[1].yes();
    await settle();
    expect(log).toEqual(['b on']);
    expect([...switches.waiting.keys()]).toEqual(['a']);
  });

  it('send nothing more and say nothing once the user has gone', async () => {
    const { switches, asked, log, end } = server();
    switches.set(a, true);
    switches.set(a, false);
    switches.set(b, true);
    end();
    asked[0].yes();
    asked[1].no();
    await settle();
    switches.set(b, false);
    expect(asked).toHaveLength(2);
    expect(log).toEqual([]);
    expect(switches.waiting.size).toBe(0);
  });
});

describe('a list with what waits', () => {
  it('has new ones first, once, and not what was taken off', () => {
    const c = { id: 'c', name: 'C' };
    expect(applied([a, b], [])).toEqual([a, b]);
    expect(applied([a, b], [{ item: c, on: true }, { item: a, on: false }])).toEqual([c, b]);
    expect(applied([a, b], [{ item: { ...b, name: 'new' }, on: true }])).toEqual([a, b]);
    expect(applied([a], [{ item: c, on: true }, { item: b, on: true }]).map((x) => x.id)).toEqual(['b', 'c', 'a']);
  });
});
