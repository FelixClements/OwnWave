import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { PersonalPlaylist } from '@/api/types';
import { fakeApi, song } from '@/test-app';
import { FakePlaylists } from '@/test-playlist';
import { ChangeError, PlaylistChanges } from './playlist-changes';
import { playlistRequests } from './queries';

const many = (n: number, from = 0) => Array.from({ length: n }, (_, i) => `t${i + from}`);

describe('changes to a personal playlist', () => {
  let server: FakePlaylists;
  let calls: ReturnType<typeof fakeApi>;
  let told: (PersonalPlaylist | null)[];
  beforeEach(() => {
    server = new FakePlaylists();
    calls = fakeApi(server.routes());
    told = [];
  });
  afterEach(() => void vi.unstubAllGlobals());

  const changesOf = (id = 'm1') => new PlaylistChanges(playlistRequests(id), (p) => told.push(p));
  const opened = async (id = 'm1') => {
    const list = changesOf(id);
    list.open();
    await vi.waitFor(() => expect(list.view.playlist ?? list.view.gone).toBeTruthy());
    return list;
  };
  const shown = (list: PlaylistChanges) => list.view.songs.map((s) => s.id);
  const sent = () => calls.filter((c) => c.method !== 'GET');
  const reads = () => calls.filter((c) => c.method === 'GET').map((c) => c.search);
  /** Holds back answers until the test lets them go, one by one. */
  const holdBack = (what: 'change' | 'read' = 'change') => {
    const held: (() => void)[] = [];
    server.before = (kind) => (kind === what ? new Promise<void>((r) => held.push(r)) : undefined);
    return {
      let: async () => {
        await vi.waitFor(() => expect(held.length).toBeGreaterThan(0));
        held.shift()!();
        await new Promise((r) => setTimeout(r, 5));
      },
      stop: () => {
        server.before = () => {};
        held.splice(0).forEach((go) => go());
      },
      held,
    };
  };
  const failure = (p: Promise<unknown>) => p.then(() => expect.unreachable(), (e: ChangeError) => e);

  describe('moves', () => {
    it('show at once, wait for each other, and end in the order the server has', async () => {
      server.make('m1', 'Mix', ['a', 'b', 'c', 'd']);
      const list = await opened();
      const answers = holdBack();
      const orders: string[] = [];
      list.subscribe(() => orders.push(shown(list).join('')));
      const first = list.move('e1', { after: 'e3' });
      expect(shown(list)).toEqual(['b', 'c', 'a', 'd']);
      const second = list.move('e4', { first: true });
      const third = list.move('e2', { after: 'e1' });
      expect(shown(list)).toEqual(['d', 'c', 'a', 'b']);
      await vi.waitFor(() => expect(sent()).toHaveLength(1));
      await answers.let();
      await answers.let();
      expect(shown(list)).toEqual(['d', 'c', 'a', 'b']);
      await answers.let();
      await Promise.all([first, second, third]);
      expect(server.tracks('m1')).toEqual(['d', 'c', 'a', 'b']);
      expect(shown(list)).toEqual(['d', 'c', 'a', 'b']);
      // Never a step back on the way.
      expect([...new Set(orders)]).toEqual(['bcad', 'dbca', 'dcab']);
    });

    it('of one entry that wait are sent as one', async () => {
      server.make('m1', 'Mix', ['a', 'b', 'c', 'd', 'e']);
      const list = await opened();
      const answers = holdBack();
      const moves = [list.move('e1', { after: 'e2' })];
      await vi.waitFor(() => expect(sent()).toHaveLength(1));
      moves.push(list.move('e1', { after: 'e3' }), list.move('e1', { after: 'e4' }), list.move('e1', { after: 'e5' }));
      answers.stop();
      await Promise.all(moves);
      expect(sent().map((c) => c.body)).toEqual([{ after: 'e2' }, { after: 'e5' }]);
      expect(server.tracks('m1')).toEqual(['b', 'c', 'd', 'e', 'a']);
      expect(shown(list)).toEqual(['b', 'c', 'd', 'e', 'a']);
    });

    it('during an addition do not jump back, and the new song stays', async () => {
      server.make('m1', 'Mix', ['a', 'b', 'c']);
      const list = await opened();
      const answers = holdBack();
      const added = list.add([song('x')]);
      const moved = list.move('e1', { after: 'e3' });
      expect(shown(list)).toEqual(['b', 'c', 'a']);
      await answers.let();
      expect(shown(list)).toEqual(['b', 'c', 'a', 'x']);
      await answers.let();
      await Promise.all([added, moved]);
      expect(shown(list)).toEqual(server.tracks('m1'));
      expect(server.tracks('m1')).toEqual(['b', 'c', 'a', 'x']);
    });

    it.each([
      [404, 'c is gone', (l: { id: string }[]) => l.filter((e) => e.id !== 'e1')],
      [409, 'the one before is gone', (l: { id: string }[]) => l.filter((e) => e.id !== 'e3')],
    ])('that another device made impossible (%i) read the playlist again', async (_status, _why, change) => {
      server.make('m1', 'Mix', ['a', 'b', 'c', 'd']);
      const list = await opened();
      const answers = holdBack();
      const moved = failure(list.move('e1', { after: 'e3' }));
      const next = list.move('e4', { first: true });
      await vi.waitFor(() => expect(answers.held).toHaveLength(1));
      server.edit('m1', change as never);
      answers.stop();
      expect((await moved).again).toBe(false);
      await next; // still means something
      expect(shown(list)).toEqual(server.tracks('m1'));
      expect(shown(list)[0]).toBe('d');
    });

    it('that a scan refuses (503) go back, with those that wait, and can be tried again', async () => {
      server.make('m1', 'Mix', ['a', 'b', 'c']);
      const list = await opened();
      server.refuse = 503;
      const refused = [failure(list.move('e1', { after: 'e3' })), failure(list.move('e2', { after: 'e1' }))];
      expect(shown(list)).toEqual(['c', 'a', 'b']);
      expect((await Promise.all(refused)).map((e) => e.again)).toEqual([true, true]);
      expect(sent()).toHaveLength(1);
      expect(shown(list)).toEqual(['a', 'b', 'c']);
      expect(server.tracks('m1')).toEqual(['a', 'b', 'c']);
      await list.move('e1', { after: 'e3' });
      expect(shown(list)).toEqual(['b', 'c', 'a']);
    });

    it('whose answer is lost show what the server has', async () => {
      server.make('m1', 'Mix', ['a', 'b', 'c']);
      const list = await opened();
      server.lose = true;
      expect((await failure(list.move('e1', { after: 'e3' }))).again).toBe(false);
      expect(shown(list)).toEqual(['b', 'c', 'a']);
      expect(server.tracks('m1')).toEqual(['b', 'c', 'a']);
      server.refuse = 500; // and here it did nothing
      expect((await failure(list.move('e1', { first: true }))).again).toBe(true);
      expect(shown(list)).toEqual(['b', 'c', 'a']);
    });

    it('are made on top of what another device did since', async () => {
      server.make('m1', 'Mix', ['a', 'b', 'c']);
      const list = await opened();
      server.edit('m1', ([a, b, c]) => [c, a, { id: 'other', track: 'x' }, b]);
      await list.move('e1', { after: 'e2' });
      expect(server.tracks('m1')).toEqual(['c', 'x', 'b', 'a']);
      expect(shown(list)).toEqual(['c', 'x', 'b', 'a']);
    });
  });

  describe('removing and adding', () => {
    it('remove the entry and not the song, and count at once', async () => {
      server.make('m1', 'Mix', ['a', 'b', 'a']);
      const list = await opened();
      const removed = list.remove(['e3']);
      expect(shown(list)).toEqual(['a', 'b']);
      expect(list.view.playlist).toMatchObject({ song_count: 2, duration_seconds: 642 });
      expect(await removed).toEqual([{ track_ids: ['a'], after: 'e2' }]);
      expect(server.entries('m1')).toEqual(['e1', 'e2']);
    });

    it('put songs back in their place at once, as entries that can be moved behind', async () => {
      server.make('m1', 'Mix', ['a', 'b', 'c', 'd']);
      const list = await opened();
      const [run] = await list.remove(['e2']);
      const answers = holdBack();
      const back = list.add([song('b')], { place: run, again: true });
      expect(shown(list)).toEqual(['a', 'b', 'c', 'd']);
      expect(list.view.songs[1].pending).toBe(true);
      const moved = list.move('e4', { after: list.view.songs[1].key });
      expect(shown(list)).toEqual(['a', 'b', 'd', 'c']);
      answers.stop();
      await Promise.all([back, moved]);
      expect(server.tracks('m1')).toEqual(['a', 'b', 'd', 'c']);
      expect(list.view.songs.map((s) => s.key)).toEqual(server.entries('m1'));
      expect(list.view.songs.some((s) => s.pending)).toBe(false);
    });

    it('take a song that was shown early out again when it is refused', async () => {
      server.make('m1', 'Mix', ['a', 'b']);
      const list = await opened();
      server.refuse = 503;
      const back = failure(list.add([song('x')], { place: { first: true }, again: true }));
      expect(shown(list)).toEqual(['x', 'a', 'b']);
      await back;
      expect(shown(list)).toEqual(['a', 'b']);
      expect(list.view.playlist?.song_count).toBe(2);
    });

    it('say what was added, was there and is missing', async () => {
      server.make('m1', 'Mix', ['a']);
      const answer = await changesOf().add([song('a'), song('b'), song('gone1'), song('b')]);
      expect(answer).toEqual({ added: [{ id: 'e2', track_id: 'b' }], already_there: ['a', 'b'], missing: ['gone1'] });
      expect(reads()).toEqual([]); // nobody looks at this playlist
    });

    it('send more than 1000 songs in parts, in order', async () => {
      server.make('m1', 'Mix', ['a', 'z']);
      const list = await opened();
      const answer = await list.add(many(2300).map((id) => song(id)), { place: { after: 'e1' }, again: true });
      expect(sent().map((c) => (c.body as { track_ids: string[] }).track_ids.length)).toEqual([1000, 1000, 300]);
      expect(server.tracks('m1')).toEqual(['a', ...many(2300), 'z']);
      expect(shown(list)).toEqual(server.tracks('m1'));
      await list.remove(answer.added.map((a) => a.id));
      expect(server.tracks('m1')).toEqual(['a', 'z']);
      expect(shown(list)).toEqual(['a', 'z']);
    });

    it('keep what was added when a later part is refused', async () => {
      server.make('m1', 'Mix');
      let n = 0;
      server.before = (kind) => void (kind === 'change' && ++n === 2 && (server.refuse = 503));
      const answer = await changesOf().add(many(1500).map((id) => song(id)));
      expect(answer.added).toHaveLength(1000);
      expect(answer.stopped?.again).toBe(true);
    });

    it('tell what the list of playlists needs to know', async () => {
      server.make('m1', 'Mix', ['a']);
      await changesOf().add([song('b')]);
      expect(told).toEqual([expect.objectContaining({ id: 'm1', song_count: 2, version: '1-2' })]);
    });
  });

  describe('what another device does between the check and the answer', () => {
    /** Runs once, just before the server makes the change with this number. */
    const justBefore = (n: number, other: () => void) => {
      let count = 0;
      server.before = (kind) => void (kind === 'change' && ++count === n && other());
    };
    const upToDate = (list: PlaylistChanges) =>
      vi.waitFor(() => {
        expect(list.view.songs.map((s) => s.key)).toEqual(server.entries('m1'));
        expect(list.view.playlist?.song_count).toBe(server.entries('m1').length);
      });
    const inFront = () => server.edit('m1', (l) => [{ id: 'other', track: 'x' }, ...l]);

    it.each([
      ['a song in front', inFront],
      ['another order of the same songs', () => server.edit('m1', (l) => [l[2], l[0], l[1], l[3]])],
      ['a file that was deleted', () => server.forget('c')],
    ])('shows after a move: %s', async (_what, other) => {
      server.make('m1', 'Mix', ['a', 'b', 'c', 'd']);
      const list = await opened();
      justBefore(1, other);
      await list.move('e1', { after: 'e4' });
      await upToDate(list);
      expect(server.tracks('m1').at(-1)).toBe('a');
    });

    it('shows after an addition, a removal and a new name', async () => {
      server.make('m1', 'Mix', ['a', 'b', 'c']);
      const list = await opened();
      for (const change of [() => list.add([song('y')]), () => list.remove(['e2']), () => list.rename('Other')]) {
        justBefore(1, () => server.edit('m1', (l) => [...l.slice(1), l[0]]));
        await change();
        await upToDate(list);
      }
    });

    it.each([1, 2, 3])('is read before the next of three moves is sent (%i)', async (n) => {
      server.make('m1', 'Mix', ['a', 'b', 'c', 'd', 'e']);
      const list = await opened();
      const orders: string[] = [];
      list.subscribe(() => orders.push(shown(list).join('')));
      justBefore(n, inFront);
      await Promise.all([list.move('e1', { after: 'e2' }), list.move('e4', { first: true }), list.move('e3', { after: 'e5' })]);
      await upToDate(list);
      // The third move is the last of all: the other song is in front of "d" only when it came after it.
      expect(server.tracks('m1')).toEqual(n === 3 ? ['x', 'd', 'b', 'a', 'e', 'c'] : ['d', 'x', 'b', 'a', 'e', 'c']);
      // What the user did stays in place while that is read.
      expect([...new Set(orders)].map((o) => o.replace('x', '')).filter((o, i, all) => o !== all[i - 1])).toEqual(['bacde', 'dbace', 'dbaec']);
      const order = calls.map((c) => (c.method === 'GET' ? c.search : c.method));
      const nth = order.flatMap((c, i) => (c === 'PUT' ? [i] : []))[n - 1];
      expect(order[nth + 1]).toBe('?limit=200&offset=0');
    });

    it('is read once, and not at all when there was nothing', async () => {
      server.make('m1', 'Mix', ['a', 'b', 'c']);
      const list = await opened();
      await Promise.all([list.move('e1', { after: 'e2' }), list.add([song('y'), song('a')]), list.remove(['e2']), list.add([song('y')]), list.remove(['e2']), list.rename('Other'), list.add(many(1500).map((id) => song(id)))]);
      expect(reads()).toEqual(['?limit=200&offset=0', '?limit=1&offset=0']);
      justBefore(1, inFront);
      await list.move('e3', { first: true });
      await upToDate(list);
      expect(reads().slice(2, 4)).toEqual(['?limit=1&offset=0', '?limit=200&offset=0']);
      expect(reads().filter((r) => r.endsWith('&offset=0'))).toHaveLength(4);
    });

    it('shows after an addition of more than 1000 songs, between two parts', async () => {
      server.make('m1', 'Mix', ['a', 'z']);
      const list = await opened();
      justBefore(2, () => server.edit('m1', (l) => [{ id: 'other', track: 'x' }, ...l]));
      await list.add(many(1500).map((id) => song(id)));
      await upToDate(list);
      expect(shown(list)[0]).toBe('x');
    });

    it('shows after an undo, which puts the song back at once', async () => {
      server.make('m1', 'Mix', ['a', 'b', 'c']);
      const list = await opened();
      const [run] = await list.remove(['e2']);
      const orders: string[] = [];
      list.subscribe(() => orders.push(shown(list).join('')));
      justBefore(1, inFront);
      await list.add([song('b')], { place: run, again: true });
      await upToDate(list);
      expect(shown(list)).toEqual(['x', 'a', 'b', 'c']);
      expect([...new Set(orders)]).toEqual(['abc', 'xabc']);
    });

    it('never makes a page bring a song twice', async () => {
      server.make('m1', 'Mix', many(450));
      const list = await opened();
      justBefore(1, inFront);
      await list.move('e1', { after: 'e3' });
      list.loadMore();
      await vi.waitFor(() => expect(shown(list).length).toBeGreaterThanOrEqual(400));
      expect(shown(list)).toEqual(server.tracks('m1').slice(0, shown(list).length));
    });

    it('is found out later when it cannot be read now', async () => {
      server.make('m1', 'Mix', many(450));
      const list = await opened();
      server.before = (kind) => {
        if (kind === 'read' && sent().length) throw 500;
        if (kind === 'change' && sent().length === 1) inFront();
      };
      await list.move('e1', { after: 'e3' });
      await new Promise((r) => setTimeout(r, 5));
      expect(shown(list).slice(0, 3)).toEqual(['t1', 't2', 't0']); // what the user did stays
      await list.move('e1', { after: 'e2' }); // this one follows on the last, but the song in front is still missing
      server.before = () => {};
      list.loadMore();
      await vi.waitFor(() => expect(shown(list)[0]).toBe('x'));
      expect(shown(list)).toEqual(server.tracks('m1').slice(0, shown(list).length));
    });

    it('is nothing to read for when the server does not say what was before', async () => {
      server.old = true;
      server.make('m1', 'Mix', ['a', 'b', 'c']);
      const list = await opened();
      await list.move('e1', { after: 'e3' });
      expect(shown(list)).toEqual(['b', 'c', 'a']);
      expect(reads()).toEqual(['?limit=200&offset=0', '?limit=1&offset=0']);
    });
  });

  describe('a long playlist', () => {
    it('is read by the page, and changes on the way keep the pages in step', async () => {
      server.make('m1', 'Mix', many(450));
      const list = await opened();
      expect(list.view).toMatchObject({ more: true, reading: false });
      expect(shown(list)).toHaveLength(200);
      await list.remove(['e10', 'e20']);
      await list.move('e1', { after: 'e200' });
      list.loadMore();
      await vi.waitFor(() => expect(shown(list)).toHaveLength(398));
      list.loadMore();
      await vi.waitFor(() => expect(list.view.more).toBe(false));
      expect(shown(list)).toEqual(server.tracks('m1'));
      expect(new Set(list.view.songs.map((s) => s.key)).size).toBe(448);
    });

    it('is read again from its start when it changed between two pages', async () => {
      server.make('m1', 'Mix', many(450));
      const list = await opened();
      server.edit('m1', (l) => [...l.slice(1), l[0]]);
      list.loadMore();
      await vi.waitFor(() => expect(shown(list).length).toBeGreaterThan(200));
      expect(shown(list)).toEqual(server.tracks('m1').slice(0, 400));
      expect(reads().at(-2)).toBe('?limit=200&offset=0');
    });

    it('does not read for ever when it changes all the time', async () => {
      server.make('m1', 'Mix', many(450));
      const list = await opened();
      server.before = (kind) => void (kind === 'read' && server.edit('m1', (l) => [...l.slice(1), l[0]]));
      list.loadMore();
      await vi.waitFor(() => expect(list.view.reading).toBe(false));
      expect(reads().length).toBeLessThan(10);
      expect(new Set(list.view.songs.map((s) => s.key)).size).toBe(list.view.songs.length);
    });

    it('says when a page fails, and asks again when told to', async () => {
      server.make('m1', 'Mix', many(250));
      const list = await opened();
      server.before = (kind) => kind === 'read' && Promise.reject(500);
      list.loadMore();
      await vi.waitFor(() => expect(list.view.readFailed).toBe(true));
      server.before = () => {};
      list.loadMore();
      await vi.waitFor(() => expect(shown(list)).toHaveLength(250));
      expect(list.view.readFailed).toBe(false);
    });

    it('does not show a song added behind the part that is loaded, but counts it', async () => {
      server.make('m1', 'Mix', many(250));
      const list = await opened();
      await list.add([song('x')]);
      expect(shown(list)).toHaveLength(200);
      expect(list.view).toMatchObject({ more: true, playlist: { song_count: 251 } });
    });
  });

  describe('opening', () => {
    it('again asks only whether it changed', async () => {
      server.make('m1', 'Mix', many(30));
      const list = await opened();
      const { songs } = list.view;
      list.open();
      await vi.waitFor(() => expect(reads()).toEqual(['?limit=200&offset=0', '?limit=1&offset=0']));
      await new Promise((r) => setTimeout(r, 5));
      expect(list.view.songs).toBe(songs);
      server.edit('m1', (l) => l.slice(1));
      list.open();
      await vi.waitFor(() => expect(shown(list)).toHaveLength(29));
    });

    it('says that it is gone, also when a change finds that out', async () => {
      const none = await opened();
      expect(none.view.gone).toBe(true);
      expect(told).toEqual([null]);
      server.make('m2', 'Mix', ['a', 'b']);
      const list = await opened('m2');
      server.drop('m2');
      const errors = await Promise.all([failure(list.move('e1', { after: 'e2' })), failure(list.remove(['e1']))]);
      expect(errors.map((e) => e.again)).toEqual([false, false]);
      expect(list.view).toMatchObject({ gone: true, songs: [] });
      expect(await failure(list.add([song('x')]))).toBeInstanceOf(ChangeError);
    });

    it('says that it failed, and tries again', async () => {
      server.make('m1', 'Mix', ['a']);
      server.before = () => Promise.reject(500);
      const list = changesOf();
      list.open();
      await vi.waitFor(() => expect(list.view.error).toBeTruthy());
      server.before = () => {};
      list.open();
      await vi.waitFor(() => expect(shown(list)).toEqual(['a']));
      expect(list.view.error).toBeNull();
    });
  });

  it('is renamed at once, and gets its old name back when that is refused', async () => {
    server.make('m1', 'Mix');
    const list = await opened();
    const done = list.rename('Night');
    expect(list.view.playlist?.name).toBe('Night');
    await done;
    const refused = failure(list.rename('x'.repeat(101)));
    expect(list.view.playlist?.name).toHaveLength(101);
    await refused;
    expect(list.view.playlist?.name).toBe('Night');
  });

  it('is deleted, also when another device was first', async () => {
    server.make('m1', 'Mix').make('m2', 'Other');
    await changesOf('m1').delete();
    expect(server.has('m1')).toBe(false);
    server.drop('m2');
    const list = changesOf('m2');
    await list.delete();
    expect(list.view.gone).toBe(true);
    expect(told).toEqual([null, null]);
  });

  it('tells nobody anything once the user is gone', async () => {
    server.make('m1', 'Mix', ['a', 'b']);
    const list = await opened();
    told = [];
    const answers = holdBack();
    let ended = false;
    void list.move('e1', { after: 'e2' }).finally(() => (ended = true));
    void list.remove(['e2']).finally(() => (ended = true));
    await vi.waitFor(() => expect(sent()).toHaveLength(1));
    list.dispose();
    answers.stop();
    await new Promise((r) => setTimeout(r, 20));
    expect([ended, told, sent().length]).toEqual([false, [], 1]);
  });
});
