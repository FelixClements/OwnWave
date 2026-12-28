import { describe, expect, it, vi } from 'vitest';
import { ListReader, leftOut, playingRow, sameSource, shuffled, similarSource, type ListSong, type SongList, type Source } from './source';

const LIBRARY: Source = { type: 'library', name: 'All tracks', href: '/library' };
const song = (id: string, extra: Partial<ListSong> = {}): ListSong => ({ id, key: id, title: `Title ${id}`, ...extra });
const songs = (from: number, to: number) => Array.from({ length: to - from }, (_, i) => song(`t${from + i}`));
const ids = (list: { id: string }[]) => list.map((s) => s.id);
const nothingBanned = () => false;

/** A list the server gives in pages; `pages` are the answers, in order. */
function paged(first: ListSong[], ...pages: ({ rows: ListSong[]; more: boolean } | Error)[]) {
  const load = vi.fn(async (_offset: number, _limit: number) => {
    const page = pages.shift();
    if (!page) throw new Error('asked too often');
    if (page instanceof Error) throw page;
    return page;
  });
  return { load, list: { source: LIBRARY, songs: first, rest: { offset: first.length, load } } satisfies SongList };
}

describe('ListReader', () => {
  it('starts at a song, with those before it still there to go back to', () => {
    const reader = new ListReader({ source: LIBRARY, songs: songs(0, 5) }, nothingBanned, 't3');
    expect(ids(reader.songs)).toEqual(['t0', 't1', 't2', 't3', 't4']);
    expect(reader.index).toBe(3);
    expect(reader.more).toBe(false);
  });

  it('leaves banned songs out, unless one of them is where it starts', () => {
    const list = { source: LIBRARY, songs: [song('a'), song('b'), song('c'), song('d')] };
    const banned = (s: ListSong) => s.id === 'b' || s.id === 'c';
    expect(ids(new ListReader(list, banned).songs)).toEqual(['a', 'd']);
    const reader = new ListReader(list, banned, 'c');
    expect(ids(reader.songs)).toEqual(['a', 'c', 'd']);
    expect(reader.index).toBe(1);
  });

  it('reads page after page, each from where the last one ended', async () => {
    const { list, load } = paged(songs(0, 100), { rows: songs(100, 300), more: true }, { rows: songs(300, 310), more: false });
    const reader = new ListReader(list, nothingBanned);
    expect(ids(await reader.next())).toEqual(ids(songs(100, 300)));
    expect(reader.more).toBe(true);
    expect(ids(await reader.next())).toEqual(ids(songs(300, 310)));
    expect(reader.more).toBe(false);
    expect(await reader.next()).toEqual([]);
    expect(load.mock.calls).toEqual([
      [100, 200],
      [300, 200],
    ]);
  });

  it('holds no song twice when the library changed between two pages', async () => {
    // Two songs were added before the first page, so the second one repeats its end.
    const { list, load } = paged(songs(0, 100), { rows: songs(98, 298), more: true }, { rows: [], more: false });
    const reader = new ListReader(list, nothingBanned);
    expect(ids(await reader.next())).toEqual(ids(songs(100, 298)));
    await reader.next();
    expect(load).toHaveBeenLastCalledWith(300, 200);
    expect(reader.more).toBe(false);
  });

  it('is over when a page brings nothing new, whatever the server says', async () => {
    const { list, load } = paged(songs(0, 100), { rows: songs(0, 100), more: true });
    const reader = new ListReader(list, nothingBanned);
    expect(await reader.next()).toEqual([]);
    expect(reader.more).toBe(false);
    expect(load).toHaveBeenCalledTimes(1);
  });

  it('reads on over a page of banned songs only', async () => {
    const { list } = paged(songs(0, 2), { rows: songs(2, 4), more: true }, { rows: songs(4, 6), more: false });
    const reader = new ListReader(list, (s) => s.id === 't2' || s.id === 't3');
    expect(ids(await reader.next())).toEqual(['t4', 't5']);
  });

  it('asks for the same page again after it failed', async () => {
    const { list, load } = paged(songs(0, 2), new Error('offline'), { rows: songs(2, 4), more: false });
    const reader = new ListReader(list, nothingBanned);
    await expect(reader.next()).rejects.toThrow('offline');
    expect(reader.more).toBe(true);
    expect(ids(await reader.next())).toEqual(['t2', 't3']);
    expect(load.mock.calls.map(([offset]) => offset)).toEqual([2, 2]);
  });

  describe('of plays, which can hold a song several times', () => {
    const play = (id: string, at: number) => song(id, { key: `${id} ${at}` });
    const history = [play('a', 9), play('b', 8), play('c', 7), play('a', 6), play('b', 5), play('d', 4)];

    it('plays each song once, those after the start first', () => {
      const reader = new ListReader({ source: LIBRARY, songs: history, once: true }, nothingBanned, 'c 7');
      expect(reader.songs.map((s) => s.key)).toEqual(['c 7', 'a 6', 'b 5', 'd 4']);
      expect(reader.index).toBe(0);
      const top = new ListReader({ source: LIBRARY, songs: history, once: true }, nothingBanned, 'a 9');
      expect(top.songs.map((s) => s.key)).toEqual(['a 9', 'b 8', 'c 7', 'd 4']);
    });

    it('starts at the row that was clicked, also when the song is there twice', () => {
      const reader = new ListReader({ source: LIBRARY, songs: history, once: true }, nothingBanned, 'a 6');
      expect(reader.songs.map((s) => s.key)).toEqual(['c 7', 'a 6', 'b 5', 'd 4']);
      expect(reader.index).toBe(1);
    });

    it('reads on when a page has only songs it knows', async () => {
      const { list } = paged(history, { rows: [play('a', 3), play('b', 2)], more: true }, { rows: [play('e', 1)], more: false });
      const reader = new ListReader({ ...list, once: true }, nothingBanned);
      expect(ids(await reader.next())).toEqual(['e']);
    });
  });
});

describe('similar songs after a list', () => {
  it('are called after the list, or after the song when it was found by search', () => {
    const release: Source = { type: 'release', id: 'r1', name: 'First', href: '/release/r1' };
    expect(similarSource({ source: release, songs: songs(0, 3) })).toEqual({ type: 'similar', name: 'Similar to First', href: '/release/r1' });
    const search: Source = { type: 'search', name: 'Search: deep', href: '/search?q=deep' };
    expect(similarSource({ source: search, songs: songs(4, 5) }).name).toBe('Similar to Title t4');
    expect(similarSource({ source: LIBRARY, songs: songs(0, 1) }).name).toBe('Similar to All tracks');
  });

  it('link to the page of the list, but are not the list', () => {
    const similar = similarSource({ source: LIBRARY, songs: [] });
    expect(sameSource(LIBRARY, { ...LIBRARY, name: 'Renamed' })).toBe(true);
    expect(sameSource(similar, LIBRARY)).toBe(false);
    expect(sameSource(similar, similar)).toBe(true);
    expect(sameSource(null, LIBRARY)).toBe(false);
  });

  it('leave out every song of the list, also banned ones and those of pages that came later', async () => {
    const { list } = paged(songs(0, 3), { rows: songs(3, 5), more: false });
    const reader = new ListReader(list, (s) => s.id === 't1' || s.id === 't4', 't1');
    await reader.next();
    expect([...reader.ids].sort()).toEqual(['t0', 't1', 't2', 't3', 't4']);
    expect(leftOut([song('q')], [song('t2'), song('t3'), song('z')], reader.ids)).toEqual(['q', 'z', 't3', 't2', 't1', 't0', 't4']);
  });

  it('leave out 11,000 songs of a longer list: those that are to come and played last', () => {
    const list = songs(0, 12_000);
    const out = leftOut([song('q')], [...list, song('z')], ids(list));
    expect(out).toHaveLength(11_000);
    expect(out.slice(0, 3)).toEqual(['q', 'z', 't11999']);
    expect(out.at(-1)).toBe('t1002');
  });
});

describe('shuffled', () => {
  it('keeps every song once and leaves the list alone', () => {
    const list = ids(songs(0, 50));
    const before = [...list];
    const mixed = shuffled(list);
    expect(list).toEqual(before);
    expect(mixed).not.toEqual(before);
    expect([...mixed].sort()).toEqual([...before].sort());
  });

  it('can put any song first', () => {
    const first = new Set(Array.from({ length: 200 }, () => shuffled(['a', 'b', 'c'])[0]));
    expect(first).toEqual(new Set(['a', 'b', 'c']));
  });
});

describe('playingRow', () => {
  const rows = [song('a', { key: 'a 2' }), song('b'), song('a', { key: 'a 1' })];

  it('is the row that plays when this list plays', () => {
    expect(playingRow(rows, LIBRARY.href, { id: 'a', key: 'a 1', from: LIBRARY })).toBe('a 1');
  });

  it('is the first row with the song when something else plays, or the row is gone', () => {
    expect(playingRow(rows, '/playlist/p1', { id: 'a', key: 'a 1', from: LIBRARY })).toBe('a 2');
    expect(playingRow(rows, LIBRARY.href, { id: 'a', key: 'a 0', from: LIBRARY })).toBe('a 2');
    expect(playingRow(rows, LIBRARY.href, { id: 'a', from: LIBRARY })).toBe('a 2');
  });

  it('is none when the song is not in the list, or nothing plays', () => {
    expect(playingRow(rows, LIBRARY.href, { id: 'x', key: 'x', from: LIBRARY })).toBeUndefined();
    expect(playingRow(rows, LIBRARY.href, null)).toBeUndefined();
  });
});
