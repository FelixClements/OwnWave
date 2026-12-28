import { afterEach, describe, expect, it, vi } from 'vitest';
import { saveQueue, savedQueue, type SavedQueue, type SavedSong } from './saved';
import type { Source } from './source';

const LIBRARY: Source = { type: 'library', name: 'All tracks', href: '/library?tab=tracks' };
const uuid = (i: number) => `00000000-0000-4000-8000-${String(i).padStart(12, '0')}`;
const song = (i: number): SavedSong => ({
  id: uuid(i),
  key: uuid(i),
  title: `A title of a usual length ${i}`,
  artist: 'Some Artist',
  artists: [{ id: uuid(7), name: 'Some Artist' }],
  album: 'The Name of an Album',
  duration_seconds: 321.5,
  liked: false,
  banned: false,
});
const songs = (n: number) => Array.from({ length: n }, (_, i) => song(i));
const queue = (over: Partial<SavedQueue> = {}): SavedQueue => ({ source: LIBRARY, list: true, songs: songs(5), at: 2, detour: null, queued: [], position: 10, counted: false, repeat: 'off', ...over });
const ids = (q: SavedQueue | null) => q?.songs.map((s) => s.id);

describe('a stored queue', () => {
  afterEach(() => {
    vi.restoreAllMocks();
    localStorage.clear();
  });

  it('comes back as it was, for its user', () => {
    const q = queue({ queued: [{ ...song(9), from: LIBRARY }], rest: { offset: 100, key: ['tracks', ''] } });
    saveQueue('a', q);
    expect(savedQueue('a')).toMatchObject(q);
    expect(savedQueue('b')).toBeNull();
    saveQueue('a', null);
    expect(savedQueue('a')).toBeNull();
  });

  it('comes back from a release', () => {
    const release: Source = { type: 'release', id: uuid(3), name: 'First', href: `/release/${uuid(3)}` };
    saveQueue('a', queue({ source: release, queued: [{ ...song(9), from: release }] }));
    expect(savedQueue('a')).toMatchObject({ source: release, queued: [{ from: release }] });
  });

  it('comes back when the version before releases had a page stored it', () => {
    const before =
      '{"v":1,"source":{"type":"artist","id":"a1","name":"Oxia","href":"/artist/a1"},"list":true,"songs":[{"id":"x1","title":"One","artist":"Oxia","artists":[{"id":"a1","name":"Oxia"}],"album":"First","duration_seconds":321,"release_id":"r1","liked":false,"banned":false,"key":"x1"},{"id":"x2","title":"Two","key":"x2"}],"at":1,"detour":null,"queued":[{"id":"x3","title":"Three","from":{"type":"liked","name":"Liked songs","href":"/library?tab=liked"}}],"position":12.5,"counted":true,"repeat":"all"}';
    localStorage.setItem('ownwave.queue.a', before);
    expect(savedQueue('a')).toEqual(JSON.parse(before));
  });

  it('links to the right tab of the library when the version before the tabs changed stored it', () => {
    const all = (href: string, name = 'All tracks') => ({ type: 'library' as const, name, href });
    const stored = (source: Source, from: Source, detour: Source) => {
      localStorage.setItem('ownwave.queue.a', JSON.stringify({ v: 1, ...queue({ source, queued: [{ ...song(9), from }], detour: { ...song(8), from: detour } }) }));
      const q = savedQueue('a')!;
      return [q.source, q.queued[0].from, q.detour!.from].map((s) => s!.href);
    };
    // "All tracks" was the page without a tab, also with a text to filter by.
    expect(stored(all('/library'), all('/library?q=deep+tide', 'All tracks: deep tide'), all('/library'))).toEqual(['/library?tab=tracks', '/library?tab=tracks&q=deep+tide', '/library?tab=tracks']);
    // The others had one, and the new ones have.
    const others = ['/library?tab=liked', '/library?tab=history', '/library?tab=tracks&q=x'];
    expect(stored(...(others.map((href) => all(href)) as [Source, Source, Source]))).toEqual(others);
    expect(stored({ type: 'artist', id: 'a1', name: 'Oxia', href: '/artist/a1' }, all('/library'), all('/library?tab=banned'))).toEqual(['/artist/a1', '/library?tab=tracks', '/library?tab=banned']);
  });

  it('comes back from a personal playlist, with two entries of one song', () => {
    const mine: Source = { type: 'personal_playlist', id: uuid(4), name: 'Mix', href: `/personal-playlist/${uuid(4)}` };
    const twice = [{ ...song(1), key: 'e1' }, { ...song(1), key: 'e2' }];
    const q = queue({ source: mine, songs: twice, at: 1, queued: [{ ...song(9), from: mine }], rest: { offset: 200, key: ['personalPlaylist', uuid(4)] } });
    saveQueue('a', q);
    expect(savedQueue('a')).toMatchObject(q);
    // From a version after this one, with a source that is not known here.
    localStorage.setItem('ownwave.queue.a', localStorage.getItem('ownwave.queue.a')!.replaceAll('personal_playlist', 'podcast'));
    expect(savedQueue('a')).toBeNull();
  });

  it('comes back when the version before personal playlists stored it', () => {
    const before =
      '{"v":1,"source":{"type":"playlist","id":"p1","name":"Techno Bunker","href":"/playlist/p1"},"list":true,"songs":[{"id":"x1","title":"One","artist":"Oxia","artists":[{"id":"a1","name":"Oxia"}],"duration_seconds":321,"release_id":"r1","liked":false,"banned":false,"key":"sp1"}],"at":0,"detour":null,"queued":[{"id":"x3","title":"Three","from":{"type":"release","id":"r1","name":"First","href":"/release/r1"}}],"position":12.5,"counted":true,"repeat":"off"}';
    localStorage.setItem('ownwave.queue.a', before);
    expect(savedQueue('a')).toEqual(JSON.parse(before));
  });

  it('keeps 2000 songs of a longer list, and reads the rest again', () => {
    saveQueue('a', queue({ songs: songs(5000), at: 1000, rest: { offset: 5000, key: ['tracks', ''] } }), (s) => ({ offset: songs(5000).findIndex((x) => x.id === s.id) + 1, key: ['tracks', ''] }));
    const kept = savedQueue('a')!;
    expect(ids(kept)).toEqual(ids(queue({ songs: songs(5000).slice(900, 2900) })));
    expect(kept.songs[kept.at].id).toBe(uuid(1000));
    expect(kept.rest).toEqual({ offset: 2900, key: ['tracks', ''] });
    expect(localStorage.getItem('ownwave.queue.a')!.length).toBeLessThan(800_000);
  });

  it('keeps the order of a shuffled list that is cut', () => {
    const order = songs(3000).map((_, i) => 2999 - i);
    saveQueue('a', queue({ songs: songs(3000), order, at: 0 }));
    const kept = savedQueue('a')!;
    expect(kept.songs).toHaveLength(2000);
    expect(kept.order).toEqual(order.slice(0, 2000));
  });

  it('keeps fewer songs when there is no room, and at least not an old queue', () => {
    saveQueue('a', queue());
    const real = Storage.prototype.setItem;
    let room = 100_000;
    vi.spyOn(Storage.prototype, 'setItem').mockImplementation(function (this: Storage, key: string, value: string) {
      if (value.length > room) throw new DOMException('full', 'QuotaExceededError');
      real.call(this, key, value);
    });
    saveQueue('a', queue({ songs: songs(1000), at: 500 }));
    const kept = savedQueue('a')!;
    expect(kept.songs).toHaveLength(200);
    expect(kept.songs[kept.at].id).toBe(uuid(500));
    room = 10;
    saveQueue('a', queue());
    expect(savedQueue('a')).toBeNull();
  });

  describe('with similar songs after the list', () => {
    const similar = { songs: songs(4), at: 1, position: 50, counted: true };

    it('comes back with them, and with the songs they go by', () => {
      const q = queue({ at: 4, position: 0, similar, heard: [uuid(4), uuid(9)] });
      saveQueue('a', q);
      expect(savedQueue('a')).toMatchObject(q);
      const before = queue({ at: 4, similar: { ...similar, at: -1 } });
      saveQueue('a', before);
      expect(savedQueue('a')).toMatchObject(before);
    });

    it('comes back when every song of the list is gone', () => {
      const q = queue({ songs: [], at: -1, similar });
      saveQueue('a', q);
      expect(savedQueue('a')).toMatchObject(q);
    });

    it('comes back with a queued similar song', () => {
      const q = queue({ queued: [{ ...song(9), from: { type: 'similar', name: 'Similar to First', href: '/release/r1' } }] });
      saveQueue('a', q);
      expect(savedQueue('a')).toMatchObject(q);
    });

    it('keeps the last hundred that played', () => {
      saveQueue('a', queue({ at: 4, similar: { ...similar, songs: songs(500), at: 497 } }));
      const kept = savedQueue('a')!.similar!;
      expect(kept.songs.map((s) => s.id)).toEqual(songs(500).slice(397).map((s) => s.id));
      expect(kept.songs[kept.at].id).toBe(uuid(497));
    });

    it('drops them when the end of the list is cut off, which they follow', () => {
      saveQueue('a', queue({ songs: songs(5000), at: 0, similar: { ...similar, at: -1 } }));
      expect(savedQueue('a')!.similar).toBeUndefined();
      saveQueue('a', queue({ songs: songs(5000), at: 4999, similar }));
      expect(savedQueue('a')!.similar).toEqual(similar);
    });
  });

  it.each<[string, object]>([
    ['similar songs after a station', { list: false, source: { type: 'station', id: 's', name: 'x', href: '/station/s' }, similar: { songs: songs(1), at: 0, position: 0, counted: false } }],
    ['a place outside its similar songs', { similar: { songs: songs(1), at: 1, position: 0, counted: false } }],
    ['similar songs without a position', { similar: { songs: songs(1), at: 0 } }],
    ['heard songs that are none', { heard: [7] }],
    ['a song without an id', { songs: [{ title: 'x' }] }],
    ['artists that are none', { songs: [{ ...song(1), artists: [null] }], at: 0 }],
    ['a queued song from nowhere', { queued: [song(1)] }],
    ['a place outside its songs', { at: 5 }],
    ['no current song', { at: -1 }],
    ['an order of another length', { order: [1, 2] }],
    ['a position that is no number', { position: '10' }],
    ['a station without an id', { source: { type: 'station', name: 'x', href: '/station/x' } }],
    ['songs of no source', { source: null }],
    ['an unknown repeat', { repeat: 'twice' }],
    ['a rest that says nothing', { rest: 100 }],
  ])('is left alone with %s', (_what, over) => {
    localStorage.setItem('ownwave.queue.a', JSON.stringify({ v: 1, ...queue(), ...over }));
    expect(savedQueue('a')).toBeNull();
  });
});
