import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, createEvent, fireEvent, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import type { ArtistPage, HistoryEntry, Listen, PlaylistItem } from '@/api/types';
import { formatDuration } from '@/lib/format';
import { TestAudio, admin, at, bar, finish, main, now, oxia, paged, playing, playlist, renderAt, settle, signedIn, song, songs, station, type Handler } from '@/test-app';
import { showMessage } from '@/lib/message';
import type { SavedQueue } from './saved';

// Counts how often rows are drawn: each shows its song's length.
vi.mock('@/lib/format', async (original) => {
  const real = await original<typeof import('@/lib/format')>();
  return { ...real, formatDuration: vi.fn(real.formatDuration) };
});

/** jsdom has no pointer events. */
class TestPointer extends MouseEvent {
  readonly pointerType: string;
  readonly pointerId: number;
  constructor(type: string, init: PointerEventInit = {}) {
    super(type, init);
    this.pointerType = init.pointerType ?? 'mouse';
    this.pointerId = init.pointerId ?? 1;
  }
}

const akraa = { id: 'a2', name: 'Akraa' };
const artistPage: ArtistPage = { ...oxia, song_count: 5, similar_count: 0, main_genres: [], releases: [{ id: 'r1', title: 'First', songs: songs('r', 5) }] };
const item = (id: string, track?: string, extra: Partial<PlaylistItem> = {}): PlaylistItem => ({
  spotify_track_id: id,
  title: `Spotify ${id}`,
  artists: ['Oxia'],
  first_seen_at: '2026-11-03T12:00:00Z',
  last_seen_at: '2026-11-03T12:00:00Z',
  manual: false,
  hidden: false,
  ...(track && { track_id: track, local_title: `Title ${track}`, local_artist: 'Oxia', local_artists: [oxia] }),
  ...extra,
});
const items = [item('i1', 'p1'), item('i2'), item('i3', 'p3'), item('i4', 'p4', { hidden: true })];
const queueOf = (prefix: string, n: number) => ({ queue: songs(prefix, n).map((s, position) => ({ ...s, position })) });

const NONE = '-';
const KEY = 'ownwave.queue.u1';
const stored = () => JSON.parse(localStorage.getItem(KEY) ?? 'null') as (SavedQueue & { v: number }) | null;

describe('the queue', () => {
  let user: ReturnType<typeof userEvent.setup>;
  beforeEach(() => {
    localStorage.clear();
    TestAudio.all = [];
    vi.stubGlobal('Audio', TestAudio);
    vi.stubGlobal('PointerEvent', TestPointer);
    act(() => showMessage(NONE)); // the last test's may still show
    vi.stubGlobal('IntersectionObserver', class { observe() {} disconnect() {} });
    user = userEvent.setup();
  });
  afterEach(() => {
    cleanup(); // the queue is stored when the player goes, so before storage works again
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
  });

  function server(extra: Record<string, Handler> = {}) {
    const calls = signedIn({
      'GET /api/tracks': paged('tracks', () => songs('t', 6)),
      'GET /api/tracks/{id}': (_b, url) => ({ id: url.pathname.split('/')[3], title: 'x' }),
      'GET /api/feedback': (body, url) => paged('tracks', () => (url.searchParams.get('feedback') === 'like' ? songs('l', 4).map((s) => ({ ...s, liked: true })) : []))(body, url),
      'GET /api/history': paged('history', () => [{ track_id: 'h1', title: 'Title h1', artist: 'Oxia', artists: [oxia], played_at: '2026-12-27T10:00:00Z' }] as HistoryEntry[]),
      'GET /api/artists/{id}': () => artistPage,
      'GET /api/playlists/{id}': () => ({ playlist, items }),
      'GET /api/playlists/{id}/picks': () => ({ picks: [{ track_id: 'x1', title: 'Title x1', artist: 'Oxia', hits: 1, similarity: 1 }] }),
      'GET /api/search': () => ({ tracks: songs('s', 3), albums: [], artists: [], releases: [] }),
      'GET /api/search/stations': () => ({ results: [] }),
      'GET /api/stations/{id}': () => station,
      'GET /api/stations/{id}/queue': () => queueOf('b', 12),
      'GET /api/stations/{id}/hidden-tracks': () => ({ tracks: [{ track_id: 'gone', title: 'Title gone', artist: 'Oxia' }] }),
      'POST /api/stations/{id}/hidden-tracks': () => undefined,
      'POST /api/listens': () => undefined,
      'POST /api/tracks/{id}/played': () => undefined,
      'POST /api/tracks/{id}/feedback': () => undefined,
      'DELETE /api/tracks/{id}/feedback': () => undefined,
      'POST /api/logout': () => undefined,
      ...extra,
    });
    return {
      calls,
      listens: () => calls.filter((c) => c.path === '/api/listens').flatMap((c) => (c.body as { listens: Listen[] }).listens).map((l) => [l.track_id, l.from_type, l.from_id, l.end_reason]),
      played: () => calls.filter((c) => c.path.endsWith('/played')).map((c) => [c.path.split('/')[3], (c.body as { station_id: string }).station_id]),
      asked: (path: string) => calls.filter((c) => c.method === 'GET' && c.path === path).map((c) => Object.fromEntries(new URLSearchParams(c.search))),
    };
  }
  const play = async (title: string) => user.click(await within(await screen.findByRole('main')).findByRole('button', { name: `Play ${title} by Oxia` }));
  const press = async (name: string | RegExp) => user.click((await screen.findAllByRole('button', { name }))[0]);
  const go = async (name: string | RegExp) => user.click(await within(await screen.findByRole('complementary', { name: 'Sidebar' })).findByRole('link', { name }));
  const more = async (title: string) => user.click((await within(await screen.findByRole('main')).findAllByRole('button', { name: `More for ${title}` }))[0]);
  const choose = async (label: string) => user.click(within(await screen.findByRole('menu')).getByRole('menuitem', { name: label }));
  const add = async (title: string) => (await more(title), await choose('Add to queue'));
  const entries = () => within(screen.getByRole('menu')).getAllByRole('menuitem').map((m) => m.textContent);
  const message = () => document.querySelector('[data-message]')?.textContent;
  const full = async () => {
    if (!screen.queryByRole('dialog', { name: 'Now playing' })) await press('Open now playing');
    return screen.getByRole('dialog', { name: 'Now playing' });
  };
  const titles = (root: HTMLElement) => within(root).queryAllByRole('listitem').map((li) => /Title ([a-z]+\d+)/.exec(li.textContent ?? '')?.[1]);
  /** What plays next: the queued songs, and the rest. */
  const upNext = async () => {
    const dialog = await full();
    const queued = within(dialog).queryByRole('region', { name: 'Queued songs' });
    const mine = queued ? titles(queued) : [];
    return { queued: mine, then: titles(dialog).slice(mine.length) };
  };
  const hear = (limit = 30) => {
    const heard: (string | undefined)[] = [];
    while (playing() && heard.length < limit) {
      heard.push(now());
      at(40);
      finish();
    }
    return heard;
  };
  const inBar = (name: string) => within(bar()).getByRole('button', { name });

  describe('the song menu', () => {
    it('opens with the button, a right click and a long press, and is the same each time', async () => {
      server();
      renderAt('/library?tab=tracks');
      await more('Title t1');
      const all = ['Play next', 'Add to queue', 'Add to playlist', 'Start station', 'Go to artist', 'Like', 'Never play'];
      expect(entries()).toEqual(all); // no "Go to release" until there is a page for it: #182
      await user.keyboard('{Escape}');
      expect(screen.queryByRole('menu')).not.toBeInTheDocument();

      const row = screen.getByText('Title t2').closest<HTMLElement>('.group')!;
      expect(fireEvent.contextMenu(row, { clientX: 100, clientY: 100 })).toBe(false); // not the browser's menu
      expect(screen.getByRole('menu', { name: 'Title t2' })).toBeInTheDocument();
      expect(entries()).toEqual(all);
      await user.keyboard('{Escape}');

      vi.useFakeTimers();
      const button = within(row).getByRole('button', { name: 'Play Title t2 by Oxia' });
      fireEvent.pointerDown(button, { pointerType: 'touch', clientX: 50, clientY: 50 });
      act(() => void vi.advanceTimersByTime(600));
      expect(screen.getByRole('menu', { name: 'Title t2' })).toBeInTheDocument();
      fireEvent.pointerUp(button, { pointerType: 'touch' });
      fireEvent.click(button); // the finger is lifted
      vi.useRealTimers();
      expect(playing()).toBeUndefined();
      expect(screen.getAllByRole('menu')).toHaveLength(1);
      expect(entries()).toEqual(all);
      // The next tap is an ordinary one.
      await user.keyboard('{Escape}');
      await user.click(button);
      expect(now()).toBe('t2');
    });

    it('ignores the finger that is lifted after a long press, wherever it is by then', async () => {
      const { calls } = server();
      renderAt('/library?tab=tracks');
      const button = await screen.findByRole('button', { name: 'Play Title t2 by Oxia' });
      vi.useFakeTimers();
      fireEvent.pointerDown(button, { pointerType: 'touch', clientX: 50, clientY: 50 });
      act(() => void vi.advanceTimersByTime(600));
      vi.useRealTimers();
      const ban = screen.getByRole('menuitem', { name: 'Never play' });
      // The browser clicks what is under the finger now: an entry, or what is behind the menu.
      fireEvent.pointerUp(button, { pointerType: 'touch' });
      expect(fireEvent.mouseDown(ban)).toBe(false); // the focus stays where it is
      fireEvent.contextMenu(ban);
      fireEvent.click(ban);
      expect(screen.getByRole('menu')).toBeInTheDocument();
      expect(calls.filter((c) => c.method !== 'GET')).toEqual([]);
      await user.click(ban);
      expect(calls.filter((c) => c.method !== 'GET')).toHaveLength(1);
    });

    it('does not open for a tap or a scroll, and leaves links to the browser', async () => {
      server();
      renderAt('/library?tab=tracks');
      const button = await screen.findByRole('button', { name: 'Play Title t2 by Oxia' });
      vi.useFakeTimers();
      fireEvent.pointerDown(button, { pointerType: 'touch', clientX: 50, clientY: 50 });
      fireEvent.pointerMove(button, { pointerType: 'touch', clientX: 50, clientY: 80 });
      act(() => void vi.advanceTimersByTime(600));
      fireEvent.pointerDown(button, { pointerType: 'touch', clientX: 50, clientY: 50 });
      act(() => void vi.advanceTimersByTime(100));
      fireEvent.pointerUp(button, { pointerType: 'touch' });
      act(() => void vi.advanceTimersByTime(600));
      const link = within(main()).getAllByRole('link', { name: 'Oxia' })[0];
      fireEvent.pointerDown(link, { pointerType: 'touch' });
      act(() => void vi.advanceTimersByTime(600));
      vi.useRealTimers();
      expect(fireEvent.contextMenu(link)).toBe(true);
      expect(screen.queryByRole('menu')).not.toBeInTheDocument();
    });

    it('works with the keyboard, and gives the focus back', async () => {
      server();
      renderAt('/library?tab=tracks');
      const button = await screen.findByRole('button', { name: 'More for Title t0' });
      expect(button).toHaveAttribute('aria-haspopup', 'menu');
      button.focus();
      await user.keyboard('{Enter}');
      const focused = () => document.activeElement?.textContent;
      expect(focused()).toBe('Play next');
      await user.keyboard('{ArrowDown}{ArrowDown}{ArrowDown}{ArrowDown}');
      expect(focused()).toBe('Go to artist');
      await user.keyboard('{End}{ArrowDown}');
      expect(focused()).toBe('Play next');
      await user.keyboard('{ArrowUp}');
      expect(focused()).toBe('Never play');
      await user.keyboard('{Home}{Escape}');
      expect(button).toHaveFocus();
      await user.keyboard('{Enter}{Tab}');
      expect(screen.queryByRole('menu')).not.toBeInTheDocument();
      expect(button).toHaveFocus();
      await user.keyboard('{Enter}{ArrowDown}{Enter}');
      expect(message()).toBe('Added to queue');
      expect(button).toHaveFocus();
    });

    it('stays on the screen near its edges', async () => {
      server();
      renderAt('/library?tab=tracks');
      const row = (await screen.findByText('Title t2')).closest<HTMLElement>('.group')!;
      vi.spyOn(HTMLElement.prototype, 'getBoundingClientRect').mockImplementation(function (this: HTMLElement) {
        return this.getAttribute('role') === 'menu' ? new DOMRect(0, 0, 240, 300) : new DOMRect(0, 0, 0, 0);
      });
      vi.stubGlobal('innerWidth', 360);
      vi.stubGlobal('innerHeight', 640);
      const place = (clientX: number, clientY: number) => {
        fireEvent.contextMenu(row, { clientX, clientY });
        const { left, top } = screen.getByRole('menu').style;
        return [left, top];
      };
      expect(place(20, 100)).toEqual(['20px', '100px']);
      expect(place(350, 630)).toEqual(['112px', '330px']);
      vi.stubGlobal('innerHeight', 320); // hardly room for it
      expect(place(2, 200)).toEqual(['8px', '8px']);
    });

    it('goes to each artist of a song, also out of the full player, and closes only itself with Escape', async () => {
      server({ 'GET /api/tracks': () => ({ tracks: [song('t0', { artists: [oxia, akraa] }), song('t1', { artists: undefined })] }) });
      renderAt('/library?tab=tracks');
      await more('Title t1');
      expect(entries()).toEqual(['Play next', 'Add to queue', 'Add to playlist', 'Start station', 'Like', 'Never play']);
      await user.keyboard('{Escape}');
      await play('Title t0');
      const dialog = await full();
      await user.click(within(dialog).getByRole('button', { name: 'More for Title t0' }));
      expect(within(dialog).getByRole('menu')).toBeInTheDocument(); // inside, for a screen reader
      await user.keyboard('{Escape}');
      expect(screen.getByRole('dialog', { name: 'Now playing' })).toBeInTheDocument();
      await user.click(within(dialog).getByRole('button', { name: 'More for Title t0' }));
      expect(entries()).toEqual(['Play next', 'Add to queue', 'Add to playlist', 'Start station', 'Go to Oxia', 'Go to Akraa', 'Like', 'Never play']);
      await choose('Go to Akraa');
      expect(screen.queryByRole('dialog', { name: 'Now playing' })).not.toBeInTheDocument();
      expect(await screen.findByRole('button', { name: 'Start station' })).toBeInTheDocument();
    });

    it('likes and bans', async () => {
      const { calls } = server();
      renderAt('/library?tab=tracks');
      await more('Title t1');
      await choose('Like');
      expect(calls.at(-1)).toMatchObject({ method: 'POST', path: '/api/tracks/t1/feedback', body: { feedback: 'like' } });
      await more('Title t1');
      expect(entries()).toContain('Unlike');
      await choose('Never play');
      expect(calls.filter((c) => c.path === '/api/tracks/t1/feedback').at(-1)).toMatchObject({ method: 'POST', body: { feedback: 'ban' } });
      await more('Title t1');
      await choose('Allow again');
      expect(calls.filter((c) => c.path === '/api/tracks/t1/feedback').at(-1)).toMatchObject({ method: 'DELETE', body: { feedback: 'ban' } });
    });

    it.each([
      ['/library?tab=tracks', 'Title t0', ['library', undefined]],
      ['/library?tab=liked', 'Title l0', ['liked', undefined]],
      ['/library?tab=history', 'Title h1', ['library', undefined]],
      ['/artist/a1', 'Title r0', ['artist', 'a1']],
      ['/playlist/p1', 'Spotify i1', ['playlist', 'p1']],
      ['/search?q=title', 'Title s0', ['search', undefined]],
      ['/station/s1', 'Title b0', ['station', 's1']],
    ])('is on every song of %s, and its queued song says where it is from', async (path, title, from) => {
      const { listens } = server();
      renderAt(path);
      await screen.findAllByRole('button', { name: `More for ${title}` });
      const rows = within(main()).getAllByRole('button', { name: /^More for/ });
      expect(rows.length).toBe(within(main()).queryAllByRole('button', { name: /^(Play|Pause) (Title|Spotify) .* by / }).length || 13); // a station's 12, and a hidden one
      await user.click(rows[0]);
      await choose('Add to queue');
      await user.click(inBar('Play'));
      at(5);
      finish();
      await waitFor(() => expect(listens().map((l) => l.slice(1, 3))).toEqual([from]));
    });

    it('is on the picks and banned songs too', async () => {
      server({ 'GET /api/feedback': () => ({ tracks: [song('n1', { banned: true })], total: 1 }) });
      renderAt('/playlist/p1');
      await user.click(await screen.findByRole('tab', { name: /From your library/ }));
      await add('Title x1');
      cleanup();
      renderAt('/library?tab=banned');
      await more('Title n1');
      expect(entries()).toContain('Allow again');
    });
  });

  describe('songs the user queues', () => {
    it('play next on a station that refills meanwhile, once, and are reported as what they are', async () => {
      let answer: (v: unknown) => void = () => {};
      let fetches = 0;
      const { listens, played } = server({ 'GET /api/stations/s1/queue': () => (fetches++ ? new Promise((r) => (answer = r)) : queueOf('b', 3)) });
      renderAt('/library?tab=tracks');
      await go(/Bunker Techno/);
      await press('Play Bunker Techno');
      await waitFor(() => expect(fetches).toBe(2));
      await go('Library');
      await user.click(await screen.findByRole('tab', { name: 'All tracks' }));
      await add('Title t4');
      expect(message()).toBe('Added to queue');
      answer({ queue: [...songs('t', 5), ...songs('c', 2)].map((s, position) => ({ ...s, position })) });
      await settle();
      const { queued, then } = await upNext();
      expect(queued).toEqual(['t4']);
      expect(then).toEqual(['b1', 'b2', 't0', 't1', 't2', 't3', 'c0', 'c1']);
      expect(hear(4)).toEqual(['b0', 't4', 'b1', 'b2']);
      await waitFor(() => expect(listens()).toHaveLength(4));
      expect(listens().slice(0, 3)).toEqual([
        ['b0', 'station', 's1', 'finished'],
        ['t4', 'library', undefined, 'finished'],
        ['b1', 'station', 's1', 'finished'],
      ]);
      // It was not heard on the station.
      expect(played().slice(0, 3)).toEqual([['b0', 's1'], ['t4', ''], ['b1', 's1']]);
    });

    it('a station song in a list still belongs to its station', async () => {
      const { played, calls } = server();
      renderAt('/station/s1');
      await add('Title b3');
      await add('Title b4');
      await go('Library');
      await user.click(await screen.findByRole('tab', { name: 'All tracks' }));
      await play('Title t0');
      finish();
      expect(now()).toBe('b3');
      at(40);
      await waitFor(() => expect(played()).toEqual([['b3', 's1']]));
      const dialog = await full();
      expect(dialog).toHaveTextContent('You queued this from');
      expect(within(dialog).getByRole('link', { name: 'Bunker Techno' })).toHaveAttribute('href', '/station/s1');
      await user.click(within(dialog).getByRole('button', { name: 'Not in this station: Title b3' }));
      expect(calls.find((c) => c.method === 'POST' && c.path === '/api/stations/s1/hidden-tracks')?.body).toEqual({ track_id: 'b3' });
      expect(now()).toBe('b4');
      finish();
      expect(now()).toBe('t1');
      expect(within(await full()).queryByRole('button', { name: /Not in this station/ })).not.toBeInTheDocument();
    });

    it('cannot be hidden from the station they only play in', async () => {
      server();
      renderAt('/library?tab=tracks');
      await add('Title t1');
      await go(/Bunker Techno/);
      await press('Play Bunker Techno');
      await waitFor(() => expect(now()).toBe('b0'));
      const rows = within(main()).getAllByRole('row').slice(1);
      expect(rows[1]).toHaveTextContent('Title t1');
      expect(within(rows[0]).getByRole('button', { name: /Not in this station/ })).toBeInTheDocument();
      expect(within(rows[1]).queryByRole('button', { name: /Not in this station/ })).not.toBeInTheDocument();
      await user.click(within(rows[1]).getByRole('button', { name: 'More for Title t1' }));
      expect(entries()).not.toContain('Not in this station');
    });

    it('stay when the same song is taken off the station', async () => {
      server({ 'GET /api/tracks': () => ({ tracks: songs('b', 4) }) });
      renderAt('/library?tab=tracks');
      await add('Title b2');
      await go(/Bunker Techno/);
      await press('Play Bunker Techno');
      await waitFor(() => expect(now()).toBe('b0'));
      await user.click(within(main()).getByRole('button', { name: 'Not in this station: Title b2' }));
      const { queued, then } = await upNext();
      expect(queued).toEqual(['b2']);
      expect(then.slice(0, 2)).toEqual(['b1', 'b3']);
    });

    it('stay when something else starts, while it loads and when it cannot be loaded', async () => {
      let mode: 'wait' | 'fail' = 'fail';
      let answer: (v: unknown) => void = () => {};
      server({
        'GET /api/stations/s1/queue': () => {
          if (mode === 'fail') throw 500;
          return new Promise((r) => (answer = r));
        },
      });
      renderAt('/library?tab=tracks');
      await play('Title t0');
      await add('Title t4');
      await go(/Bunker Techno/);
      await press('Play Bunker Techno');
      expect(await within(main()).findByRole('alert')).toBeInTheDocument();
      expect((await upNext()).queued).toEqual(['t4']);
      await press('Close now playing');
      mode = 'wait';
      await press('Play Bunker Techno');
      await go('Library');
      await user.click(await screen.findByRole('tab', { name: 'All tracks' }));
      await add('Title t5');
      act(() => answer(queueOf('b', 5)));
      await waitFor(() => expect(now()).toBe('b0'));
      expect((await upNext()).queued).toEqual(['t4', 't5']);
      await press('Close now playing');
      await play('Title t2');
      expect(hear()).toEqual(['t2', 't4', 't5', 't3', 't4', 't5']);
    });

    it('wait in an empty player for play, and are kept when a list is started instead', async () => {
      server();
      renderAt('/library?tab=tracks');
      await add('Title t3');
      expect(playing()).toBeUndefined();
      expect(within(bar()).getByText('Title t3')).toBeInTheDocument();
      await more('Title t4');
      await choose('Play next');
      expect(message()).toBe('Plays next');
      await user.click(inBar('Play'));
      expect(hear()).toEqual(['t3', 't4']);
      expect(within(bar()).getByText('Pick a station or a song to start listening')).toBeInTheDocument();
      await add('Title t5');
      await play('Title t0');
      expect((await upNext()).queued).toEqual(['t5']);
      expect(hear(3)).toEqual(['t0', 't5', 't1']);
    });

    it('a list starts from its row and its button while one of its songs plays from the queue', async () => {
      server();
      renderAt('/library?tab=liked');
      await add('Title l2');
      await user.click(inBar('Play'));
      expect(now()).toBe('l2');
      expect(screen.getByRole('button', { name: 'Play liked songs' })).toBeInTheDocument();
      await play('Title l2');
      expect(hear()).toEqual(['l2', 'l3']);
      await press('Play liked songs');
      await add('Title l3');
      finish();
      expect(now()).toBe('l3');
      await press('Pause liked songs'); // the list is what is on
      expect(playing()).toBeUndefined();
    });

    it('can be taken out, moved with the keyboard and cleared, without a listen or feedback', async () => {
      const { calls, listens } = server();
      renderAt('/library?tab=tracks');
      await play('Title t0');
      for (const t of ['Title t3', 'Title t4', 'Title t5', 'Title t2']) await add(t);
      const dialog = await full();
      expect((await upNext()).queued).toEqual(['t3', 't4', 't5', 't2']);
      within(dialog).getByRole('button', { name: 'Move Title t5' }).focus();
      await user.keyboard('{ArrowUp}{ArrowUp}{ArrowUp}');
      expect((await upNext()).queued).toEqual(['t5', 't3', 't4', 't2']);
      expect(within(dialog).getByRole('button', { name: 'Move Title t5' })).toHaveFocus();
      expect(within(dialog).getByText('Title t5: 1 of 4')).toBeInTheDocument();
      await user.keyboard('{ArrowDown}');
      expect((await upNext()).queued).toEqual(['t3', 't5', 't4', 't2']);
      await user.click(within(dialog).getByRole('button', { name: 'Remove Title t5 from the queue' }));
      expect((await upNext()).queued).toEqual(['t3', 't4', 't2']);
      expect(within(dialog).getByRole('button', { name: 'Remove Title t4 from the queue' })).toHaveFocus();
      await user.click(within(dialog).getByRole('button', { name: 'Clear queued songs' }));
      expect(await upNext()).toEqual({ queued: [], then: ['t1', 't2', 't3', 't4', 't5'] });
      expect(within(dialog).getByRole('heading', { name: 'Up next' })).toHaveFocus();
      expect(now()).toBe('t0');
      expect(listens()).toEqual([]);
      expect(calls.filter((c) => c.method !== 'GET')).toEqual([]);
    });

    it('can be dragged', async () => {
      server();
      renderAt('/library?tab=tracks');
      await play('Title t0');
      for (const t of ['Title t3', 'Title t4', 'Title t5']) await add(t);
      const dialog = await full();
      const region = () => within(dialog).getByRole('region', { name: 'Queued songs' });
      vi.spyOn(HTMLElement.prototype, 'offsetHeight', 'get').mockReturnValue(150);
      vi.spyOn(HTMLElement.prototype, 'getBoundingClientRect').mockImplementation(function (this: HTMLElement) {
        const row = [...region().querySelectorAll('li')].indexOf(this as HTMLLIElement);
        return new DOMRect(0, 200 + Math.max(0, row) * 50, 300, 50);
      });
      const drag = (title: string, from: number, to: number, end: 'pointerUp' | 'pointerCancel' = 'pointerUp') => {
        const handle = within(dialog).getByRole('button', { name: `Move ${title}` });
        fireEvent.pointerDown(handle, { pointerId: 1, button: 0, clientY: from });
        fireEvent.pointerMove(handle, { pointerId: 1, clientY: (from + to) / 2 });
        fireEvent.pointerMove(handle, { pointerId: 1, clientY: to });
        fireEvent[end](handle, { pointerId: 1, clientY: to });
      };
      drag('Title t3', 220, 330);
      expect(titles(region())).toEqual(['t4', 't5', 't3']);
      drag('Title t3', 320, 0);
      expect(titles(region())).toEqual(['t3', 't4', 't5']);
      drag('Title t3', 220, 330, 'pointerCancel');
      expect(titles(region())).toEqual(['t3', 't4', 't5']);
      // The song starts to play while it is held.
      const handle = within(dialog).getByRole('button', { name: 'Move Title t3' });
      fireEvent.pointerDown(handle, { pointerId: 1, button: 0, clientY: 220 });
      finish();
      expect(now()).toBe('t3');
      expect(titles(region())).toEqual(['t4', 't5']);
    });

    it('do not make the rows of the page draw again', async () => {
      server({ 'GET /api/tracks': paged('tracks', () => songs('t', 90)) });
      renderAt('/library?tab=tracks');
      await play('Title t1');
      const drawn = () => vi.mocked(formatDuration).mock.calls.filter(([seconds]) => seconds === 321).length;
      const before = drawn();
      expect(before).toBeGreaterThanOrEqual(90);
      await add('Title t5');
      await user.click(inBar('Shuffle'));
      await user.click(inBar('Repeat off'));
      expect(drawn() - before).toBeLessThan(25);
    });
  });

  describe('shuffle', () => {
    const liked = songs('l', 450);
    const list = (n = 450) => paged('tracks', () => liked.slice(0, n));

    it('takes in the whole list by pages when it is switched on, without touching what plays', async () => {
      const { asked } = server({ 'GET /api/feedback': list() });
      renderAt('/library?tab=liked');
      await play('Title l10');
      at(20);
      const [src] = TestAudio.all.filter((a) => !a.paused).map((a) => a.src);
      expect(inBar('Shuffle')).toHaveAttribute('aria-pressed', 'false');
      await user.click(inBar('Shuffle'));
      await waitFor(() => expect(asked('/api/feedback').map((q) => [q.offset, q.limit])).toEqual([['0', '100'], ['100', '200'], ['300', '200']]));
      await settle();
      expect(inBar('Shuffle')).toHaveAttribute('aria-pressed', 'true');
      expect(playing()?.src).toBe(src);
      expect(playing()?.currentTime).toBe(20);
      const heard = hear(440);
      expect(heard).toHaveLength(440);
      expect([...heard].sort()).toEqual(liked.slice(10).map((s) => s.id).sort());
      expect(heard.slice(1, 50).some((id) => Number(id!.slice(1)) >= 100)).toBe(true);
    }, 20_000);

    it('off goes on in the order of the list, also after the Shuffle button of the page', async () => {
      server({ 'GET /api/feedback': list() });
      renderAt('/library?tab=liked');
      await press('Shuffle liked songs');
      await waitFor(() => expect(playing()).toBeDefined());
      expect(inBar('Shuffle')).toHaveAttribute('aria-pressed', 'true');
      hear(3);
      const n = Number(now()!.slice(1));
      await user.click(inBar('Shuffle'));
      expect(inBar('Shuffle')).toHaveAttribute('aria-pressed', 'false');
      expect((await upNext()).then.slice(0, 5)).toEqual(liked.slice(n + 1, n + 6).map((s) => s.id));
      await press('Close now playing');
      // Playing from a row or the Play button is in order.
      await user.click(inBar('Shuffle'));
      await play('Title l3');
      expect(inBar('Shuffle')).toHaveAttribute('aria-pressed', 'false');
    });

    it('a late answer does not undo what the user did meanwhile', async () => {
      const waiting: (() => void)[] = [];
      server({ 'GET /api/feedback': (b, url) => (url.searchParams.get('offset') === '0' ? list()(b, url) : new Promise((r) => waiting.push(() => r(list()(b, url))))) });
      renderAt('/library?tab=liked');
      await play('Title l0');
      await user.click(inBar('Shuffle'));
      await add('Title l50');
      await user.click(inBar('Next'));
      expect(now()).toBe('l50');
      await user.click(inBar('Shuffle')); // off again
      expect(waiting).toHaveLength(1);
      await act(async () => waiting[0]());
      await settle();
      expect(now()).toBe('l50');
      expect(inBar('Shuffle')).toHaveAttribute('aria-pressed', 'false');
      expect((await upNext()).then.slice(0, 3)).toEqual(['l1', 'l2', 'l3']);
      expect(waiting).toHaveLength(1); // no need to read on
    });

    it('says so when the rest of the list cannot be loaded, and mixes what it has', async () => {
      server({
        'GET /api/feedback': (b, url) => {
          if (url.searchParams.get('offset') !== '0') throw 500;
          return list()(b, url);
        },
      });
      renderAt('/library?tab=liked');
      await play('Title l0');
      await user.click(inBar('Shuffle'));
      await waitFor(() => expect(message()).toMatch(/Could not load all of Liked songs/));
      expect(now()).toBe('l0');
      expect(inBar('Shuffle')).toHaveAttribute('aria-pressed', 'true');
    });

    it('is not offered for a station', async () => {
      server();
      renderAt('/station/s1');
      await press('Play Bunker Techno');
      await waitFor(() => expect(now()).toBe('b0'));
      expect(within(await full()).queryByRole('button', { name: 'Shuffle' })).not.toBeInTheDocument();
      expect(within(bar()).queryByRole('button', { name: 'Shuffle' })).not.toBeInTheDocument();
    });
  });

  describe('repeat', () => {
    it('goes from off to all to one for a list', async () => {
      const { played, listens } = server();
      renderAt('/library?tab=liked');
      await play('Title l2');
      await user.click(inBar('Repeat off'));
      expect(hear(6)).toEqual(['l2', 'l3', 'l0', 'l1', 'l2', 'l3']);
      await user.click(inBar('Repeat all'));
      expect(hear(3)).toEqual(['l0', 'l0', 'l0']);
      // Each time is a play of its own.
      await waitFor(() => expect(played().slice(-3).map(([id]) => id)).toEqual(['l0', 'l0', 'l0']));
      expect(listens().slice(-3).map((l) => [l[0], l[3]])).toEqual([['l0', 'finished'], ['l0', 'finished'], ['l0', 'finished']]);
      await user.click(inBar('Repeat one'));
      expect(inBar('Repeat off')).toBeInTheDocument();
      expect(hear()).toEqual(['l0', 'l1', 'l2', 'l3']);
    });

    it('all reads the pages that are missing first', async () => {
      server({ 'GET /api/feedback': paged('tracks', () => songs('l', 103)) });
      renderAt('/library?tab=liked');
      await play('Title l98');
      await user.click(inBar('Repeat off'));
      await settle();
      expect(hear(7)).toEqual(['l98', 'l99', 'l100', 'l101', 'l102', 'l0', 'l1']);
    });

    it('a station has only one, and "all" is there again for the next list', async () => {
      server();
      renderAt('/library?tab=tracks');
      await play('Title t0');
      await user.click(inBar('Repeat off'));
      await go(/Bunker Techno/);
      await press('Play Bunker Techno');
      await waitFor(() => expect(now()).toBe('b0'));
      expect(inBar('Repeat off')).toBeInTheDocument();
      expect(hear(2)).toEqual(['b0', 'b1']);
      await go('Library');
      await user.click(await screen.findByRole('tab', { name: 'All tracks' }));
      await play('Title t0');
      expect(inBar('Repeat all')).toBeInTheDocument();
      await go(/Bunker Techno/);
      await press('Play Bunker Techno');
      await waitFor(() => expect(now()).toBe('b0'));
      await user.click(inBar('Repeat off'));
      expect(hear(2)).toEqual(['b0', 'b0']);
      await user.click(inBar('Repeat one'));
      expect(inBar('Repeat off')).toBeInTheDocument();
    });
  });

  describe('a list that gives up says so, on any page', () => {
    it('when three songs in a row cannot be played', async () => {
      server();
      renderAt('/library?tab=tracks');
      await play('Title t0');
      await go('Playlists');
      for (const next of ['t1', 't2']) {
        act(() => void playing()!.dispatchEvent(new Event('error')));
        await waitFor(() => expect(now()).toBe(next)); // the server was asked, and does not have it
      }
      expect(message()).toBe(NONE);
      act(() => void playing()!.dispatchEvent(new Event('error')));
      await waitFor(() => expect(playing()).toBeUndefined());
      expect(message()).toBe('Playback stopped: these songs could not be played');
    });

    it.each([
      ['has no answer', () => Promise.reject(new TypeError('Failed to fetch'))],
      ['is behind a proxy that says so', () => Promise.resolve(new Response('bad gateway', { status: 502 }))],
      ['is behind a Wi-Fi that wants a login', () => Promise.resolve(new Response('<html>', { headers: { 'Content-Type': 'text/html' } }))],
      ['got too many requests', () => Promise.resolve(new Response('Too Many Requests', { status: 429 }))],
    ])('when the server %s, and Play goes on with the same song at its place', async (_what, answer) => {
      server();
      const fake = globalThis.fetch;
      let away = true;
      const asked: string[] = [];
      vi.stubGlobal('fetch', (req: Request) => {
        if (!req.url.includes('/api/stream/')) return fake(req);
        asked.push(req.url);
        return away ? answer() : Promise.resolve(new Response('', { headers: { 'Content-Type': 'audio/mpeg' } }));
      });
      renderAt('/library?tab=tracks');
      await play('Title t0');
      at(100);
      act(() => void playing()!.dispatchEvent(new Event('error')));
      await waitFor(() => expect(message()).toBe('Playback stopped: OwnWave does not answer. Press Play to try again.'));
      expect(playing()).toBeUndefined();
      expect(within(bar()).getByText('Title t0')).toBeInTheDocument();
      expect(within(bar()).getByText('1:40')).toBeInTheDocument();
      expect(asked).toHaveLength(1);
      away = false;
      await user.click(inBar('Play')); // one press
      expect(now()).toBe('t0');
      expect(playing()!.currentTime).toBe(100);
      expect(inBar('Pause')).toBeInTheDocument();
    });

    it('when the session is over: that is the login page', async () => {
      server({
        'GET /api/stream/{id}': () => {
          throw 401;
        },
      });
      renderAt('/library?tab=tracks');
      await play('Title t0');
      act(() => void playing()!.dispatchEvent(new Event('error')));
      expect(await screen.findByRole('button', { name: 'Log in' })).toBeInTheDocument();
      expect(playing()).toBeUndefined();
    });

    it('when its next page cannot be loaded and it has run out', async () => {
      let down = false;
      server({
        'GET /api/tracks': (b, url) => {
          if (down) throw 500;
          return paged('tracks', () => songs('t', 130))(b, url);
        },
      });
      renderAt('/library?tab=tracks');
      await screen.findByText('Title t99');
      down = true;
      await play('Title t99');
      await settle();
      expect(message()).toBe(NONE); // there is still a song to play
      await go('Playlists');
      finish();
      await waitFor(() => expect(message()).toBe('Playback stopped: could not load more songs of All tracks'));
      expect(playing()).toBeUndefined();
      down = false;
      await user.click(inBar('Play'));
      await waitFor(() => expect(now()).toBe('t100'));
    });
  });

  describe('after a reload', () => {
    /** The tab closes, and the app opens again. */
    const reload = async (path = '/playlists') => {
      window.dispatchEvent(new Event('pagehide'));
      cleanup();
      TestAudio.all = [];
      renderAt(path);
      await screen.findByRole('complementary', { name: 'Sidebar' });
      await settle();
    };
    const requested = () => TestAudio.all.filter((a) => a.src).length;

    it('shows the same song, position and queue, paused and without a sound', async () => {
      const { calls, listens, played, asked } = server({ 'GET /api/tracks': paged('tracks', () => songs('t', 130)) });
      renderAt('/library?tab=tracks');
      await play('Title t97');
      await settle();
      await add('Title t3');
      await add('Title t3');
      await user.click(inBar('Repeat off'));
      at(100);
      await waitFor(() => expect(played()).toHaveLength(1));
      const pages = asked('/api/tracks').length;
      await reload();
      expect(listens()).toEqual([['t97', 'library', undefined, 'stopped']]);
      expect(within(bar()).getByText('Title t97')).toBeInTheDocument();
      expect(within(bar()).getByText('1:40')).toBeInTheDocument();
      expect(inBar('Repeat all')).toBeInTheDocument();
      expect(playing()).toBeUndefined();
      expect(requested()).toBe(0);
      const { queued, then } = await upNext();
      expect(queued).toEqual(['t3', 't3']);
      expect(then.slice(0, 2)).toEqual(['t98', 't99']);
      expect(asked('/api/tracks')).toHaveLength(pages);
      expect(calls.filter((c) => c.method === 'POST').map((c) => c.path)).toEqual(['/api/tracks/t97/played', '/api/listens']);
      await press('Close now playing');

      await user.click(inBar('Play'));
      expect(now()).toBe('t97');
      expect(playing()?.currentTime).toBe(100);
      at(101);
      await settle();
      expect(played()).toHaveLength(1); // it is in the history already
      finish();
      await waitFor(() => expect(listens()).toHaveLength(2));
      expect(listens()[1]).toEqual(['t97', 'library', undefined, 'finished']);
      // The list still knows its next pages.
      expect(hear(6)).toEqual(['t3', 't3', 't98', 't99', 't100', 't101']);
    });

    it('goes on with a page that was not loaded before', async () => {
      const { asked } = server({ 'GET /api/tracks': paged('tracks', () => songs('t', 330)) });
      renderAt('/library?tab=tracks');
      await play('Title t50');
      await reload();
      await user.click(inBar('Play'));
      const heard: (string | undefined)[] = [];
      while (heard.length < 60) {
        heard.push(...hear(1));
        await act(async () => {});
      }
      expect(heard).toEqual(songs('t', 60, 50).map((s) => s.id));
      expect(asked('/api/tracks').at(-1)).toEqual({ offset: '100', limit: '200' });
    });

    it('keeps a shuffled list, its order and the queued song that played', async () => {
      server({ 'GET /api/feedback': (b, url) => paged('tracks', () => (url.searchParams.get('feedback') === 'like' ? songs('l', 30) : []))(b, url) });
      renderAt('/library?tab=liked');
      await press('Shuffle liked songs');
      await waitFor(() => expect(playing()).toBeDefined());
      const first = Number(now()!.slice(1));
      await add('Title l5');
      finish();
      const { then } = await upNext();
      await reload('/library?tab=liked');
      expect(within(bar()).getByText('Title l5')).toBeInTheDocument();
      expect(inBar('Shuffle')).toHaveAttribute('aria-pressed', 'true');
      expect((await upNext()).then).toEqual(then);
      await press('Close now playing');
      await user.click(inBar('Shuffle'));
      expect((await upNext()).then).toEqual(songs('l', 29 - first, first + 1).map((s) => s.id));
    });

    it('goes on with a station, which refills', async () => {
      let n = 0;
      server({ 'GET /api/stations/s1/queue': () => queueOf(`p${'abcdef'[n++]}`, 3) });
      renderAt('/station/s1');
      await press('Play Bunker Techno');
      await waitFor(() => expect(now()).toBe('pa0'));
      await settle();
      await reload();
      expect(within(bar()).getByRole('link', { name: 'Bunker Techno' })).toHaveAttribute('href', '/station/s1');
      await user.click(inBar('Play'));
      expect(hear(5)).toEqual(['pa0', 'pa1', 'pa2', 'pb0', 'pb1']);
      await settle();
      expect(hear(2)).toEqual(['pb2', 'pc0']);
    });

    it('goes on with the next song when the stored one no longer exists', async () => {
      const gone = new Set<string>();
      const { listens } = server({
        'GET /api/tracks/{id}': (_b, url) => {
          const id = url.pathname.split('/')[3];
          if (gone.has(id)) throw 404;
          return { id, title: 'x' };
        },
      });
      renderAt('/library?tab=tracks');
      await play('Title t1');
      at(60);
      gone.add('t1');
      await reload();
      await waitFor(() => expect(within(bar()).getByText('Title t2')).toBeInTheDocument());
      expect(within(bar()).getByText('0:00')).toBeInTheDocument();
      expect(playing()).toBeUndefined();
      expect(requested()).toBe(0);
      expect(listens()).toHaveLength(1);
      await user.click(inBar('Play'));
      expect(hear()).toEqual(['t2', 't3', 't4', 't5', 't0'].slice(0, 4));
    });

    it('passes over a stored song that is gone when play is quicker than the check', async () => {
      server({ 'GET /api/tracks/{id}': () => new Promise(() => {}) });
      renderAt('/library?tab=tracks');
      await play('Title t1');
      await reload();
      await user.click(inBar('Play'));
      act(() => void playing()!.dispatchEvent(new Event('error')));
      await waitFor(() => expect(now()).toBe('t2'));
    });

    it('leaves out songs that were banned since, but not one that was picked in spite of a ban', async () => {
      let banned: string[] = [];
      server({
        'GET /api/tracks': () => ({ tracks: songs('t', 6).map((s) => ({ ...s, banned: s.id === 't0' })) }),
        'GET /api/feedback': (b, url) => paged('tracks', () => (url.searchParams.get('feedback') === 'ban' ? banned.map((id) => song(id, { banned: true })) : []))(b, url),
      });
      renderAt('/library?tab=tracks');
      await play('Title t0');
      await add('Title t4');
      banned = ['t0', 't2', 't4'];
      await reload();
      await waitFor(async () => expect(await upNext()).toEqual({ queued: [], then: ['t1', 't3', 't5'] }));
      expect(within(bar()).getByText('Title t0')).toBeInTheDocument();
    });

    it('says so when the station is gone and its last song has played', async () => {
      let gone = false;
      server({
        'GET /api/stations/s1/queue': () => {
          if (gone) throw 404;
          return queueOf('b', 5);
        },
      });
      renderAt('/station/s1');
      await press('Play Bunker Techno');
      await waitFor(() => expect(now()).toBe('b0'));
      gone = true;
      await reload();
      await user.click(inBar('Play'));
      expect(hear(5)).toEqual(['b0', 'b1', 'b2', 'b3', 'b4']);
      await waitFor(() => expect(message()).toBe('Playback stopped: could not load more songs of Bunker Techno'));
      expect(inBar('Play')).toBeInTheDocument();
    });

    it('is for the same user only, and gone after signing out', async () => {
      let me = admin;
      const { calls } = server({ 'GET /api/me': () => me });
      renderAt('/library?tab=tracks');
      await play('Title t1');
      at(20);
      window.dispatchEvent(new Event('pagehide'));
      expect(stored()?.songs).toHaveLength(6);
      me = { ...admin, id: 'u2', username: 'sam' };
      await reload();
      expect(within(bar()).getByText('Pick a station or a song to start listening')).toBeInTheDocument();
      me = admin;
      await reload();
      expect(within(bar()).getByText('Title t1')).toBeInTheDocument();
      await user.click(inBar('Play'));
      await user.click(screen.getByRole('button', { name: 'Account: felix' }));
      await user.click(await screen.findByRole('menuitem', { name: 'Log out' }));
      await waitFor(() => expect(calls.some((c) => c.path === '/api/logout')).toBe(true));
      await waitFor(() => expect(playing()).toBeUndefined());
      window.dispatchEvent(new Event('pagehide'));
      cleanup();
      expect(Object.keys(localStorage).filter((k) => k.startsWith('ownwave.queue'))).toEqual([]);
    });

    it('is not brought back by another tab after signing out', async () => {
      server();
      renderAt('/library?tab=tracks');
      await play('Title t1');
      window.dispatchEvent(new Event('pagehide'));
      localStorage.removeItem(KEY); // the other tab
      window.dispatchEvent(new StorageEvent('storage', { key: KEY, newValue: null, storageArea: localStorage }));
      at(50);
      finish();
      window.dispatchEvent(new Event('pagehide'));
      cleanup();
      expect(localStorage.getItem(KEY)).toBeNull();
    });

    it('keeps what the tab stored that played last, not the one that was only open', async () => {
      server();
      renderAt('/library?tab=tracks');
      await play('Title t1');
      await reload(); // a tab that shows it, and does nothing
      const other = { ...stored()!, at: 4, position: 12 };
      localStorage.setItem(KEY, JSON.stringify(other));
      window.dispatchEvent(new Event('pagehide'));
      cleanup();
      expect(stored()).toEqual(other);
    });

    it('stores when the queue changes and when the page goes, not while a song plays on', async () => {
      server();
      renderAt('/library?tab=tracks');
      const write = vi.spyOn(Storage.prototype, 'setItem');
      const writes = () => write.mock.calls.filter(([key]) => key === KEY).length;
      await play('Title t1');
      await waitFor(() => expect(writes()).toBe(1), { timeout: 2000 });
      for (let s = 1; s < 60; s++) at(s);
      await act(() => new Promise((r) => setTimeout(r, 1200)));
      expect(writes()).toBe(1);
      Object.defineProperty(document, 'visibilityState', { configurable: true, value: 'hidden' });
      document.dispatchEvent(new Event('visibilitychange'));
      Reflect.deleteProperty(document, 'visibilityState');
      expect(writes()).toBe(2);
      expect(stored()?.position).toBe(59);
    });

    it.each([
      ['damaged', () => '{"v":1,"songs":[{'],
      ['of another version', () => JSON.stringify({ ...stored(), v: 0 })],
      ['without its songs', () => JSON.stringify({ ...stored(), songs: undefined })],
      ['with a place that does not exist', () => JSON.stringify({ ...stored(), at: 99 })],
      ['with a source the server does not know', () => JSON.stringify({ ...stored(), source: { type: 'radio', name: 'x', href: '/' } })],
    ])('starts empty when what is stored is %s', async (_what, make) => {
      server();
      renderAt('/library?tab=tracks');
      await play('Title t1');
      window.dispatchEvent(new Event('pagehide'));
      const bad = make();
      cleanup();
      localStorage.setItem(KEY, bad);
      renderAt('/library?tab=tracks');
      await play('Title t2'); // and works
      expect(now()).toBe('t2');
      cleanup();
      localStorage.setItem(KEY, bad);
      renderAt('/playlists');
      expect(await screen.findByText('Pick a station or a song to start listening')).toBeInTheDocument();
    });

    it('plays without storage, and does not leave an old queue when there is no room', async () => {
      server();
      renderAt('/library?tab=tracks');
      await play('Title t1');
      await reload('/library?tab=tracks');
      vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
        throw new DOMException('full', 'QuotaExceededError');
      });
      await play('Title t2');
      window.dispatchEvent(new Event('pagehide'));
      expect(now()).toBe('t2');
      expect(localStorage.getItem(KEY)).toBeNull();
      vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
        throw new DOMException('no', 'SecurityError');
      });
      cleanup();
      TestAudio.all = [];
      renderAt('/library?tab=tracks');
      await play('Title t3');
      expect(now()).toBe('t3');
    });
  });

  describe('keyboard shortcuts', () => {
    const settings = () => JSON.parse(localStorage.getItem('ownwave.settings') ?? '{}') as { volume: number };
    const start = async (extra: Record<string, Handler> = {}) => {
      const api = server(extra);
      renderAt('/library?tab=liked');
      await play('Title l1');
      at(50);
      (document.activeElement as HTMLElement).blur();
      return api;
    };

    it('do what they say', async () => {
      const { calls } = await start();
      await user.keyboard(' ');
      expect(playing()).toBeUndefined();
      await user.keyboard(' ');
      expect(now()).toBe('l1');
      await user.keyboard('{ArrowRight}{ArrowRight}');
      expect(playing()!.currentTime).toBe(70);
      await user.keyboard('{ArrowLeft}');
      expect(playing()!.currentTime).toBe(60);
      const { volume } = settings();
      await user.keyboard('{ArrowDown}{ArrowDown}');
      expect(settings().volume).toBeCloseTo((volume ?? 0.8) - 0.1);
      await user.keyboard('{ArrowUp}{ArrowUp}');
      await user.keyboard('n');
      expect(now()).toBe('l2');
      await user.keyboard('p');
      expect(now()).toBe('l1');
      await user.keyboard('s');
      expect(message()).toBe('Shuffle on');
      expect(inBar('Shuffle')).toHaveAttribute('aria-pressed', 'true');
      await user.keyboard('s');
      expect(message()).toBe('Shuffle off');
      await user.keyboard('r');
      expect(message()).toBe('Repeat all');
      await user.keyboard('rr');
      expect(message()).toBe('Repeat off');
      await user.keyboard('l');
      expect(calls.filter((c) => c.path === '/api/tracks/l1/feedback')).toMatchObject([{ method: 'DELETE', body: { feedback: 'like' } }]);
      expect(message()).toBe('Removed from liked songs');
    });

    it('are for the page only: not while typing, in a menu or a dialog, or with another key held', async () => {
      await start();
      const nothing = async (keys: string) => {
        await user.keyboard(keys);
        expect([now(), playing()?.currentTime, inBar('Repeat off') !== null]).toEqual(['l1', 50, true]);
      };
      for (const key of ['Control', 'Alt', 'Meta', 'Shift']) await nothing(`{${key}>}n{ArrowRight}r{/${key}}`);
      await user.click(screen.getByRole('tab', { name: 'All tracks' }));
      const filter = await screen.findByRole('textbox', { name: 'Filter tracks' });
      await user.click(filter);
      await nothing('n r{ArrowRight}');
      expect(filter).toHaveValue('n r');
      await more('Title t0').catch(() => {});
      if (!screen.queryByRole('menu')) await user.click(screen.getAllByRole('button', { name: /^More for/ })[0]);
      await nothing('nr{ArrowRight}');
      await user.keyboard('{Escape}');
      (document.activeElement as HTMLElement).blur();
      await user.keyboard('?');
      expect(screen.getByRole('dialog', { name: 'Keyboard shortcuts' })).toBeInTheDocument();
      (document.activeElement as HTMLElement).blur();
      await nothing('nr{ArrowRight} ');
    });

    it('leave a control the keys it uses itself', async () => {
      await start();
      const seek = within(bar()).getByRole('slider', { name: 'Seek' });
      seek.focus();
      expect(fireEvent.keyDown(seek, { key: 'ArrowRight' })).toBe(true); // the bar's own step
      expect(playing()!.currentTime).toBe(50);
      const next = inBar('Next');
      next.focus();
      await user.keyboard(' '); // presses the button, once
      expect(now()).toBe('l2');
      expect(playing()).toBeDefined();
      const tab = screen.getByRole('tab', { name: 'Liked songs' });
      expect(fireEvent.keyDown(tab, { key: 'ArrowDown' })).toBe(true);
      // A letter means nothing to them.
      tab.focus();
      await user.keyboard('n');
      expect(now()).toBe('l3');
    });

    it('do not repeat while a key is held, except to seek and for the volume', async () => {
      await start();
      fireEvent.keyDown(document.body, { key: 'n', repeat: true });
      expect(now()).toBe('l1');
      fireEvent.keyDown(document.body, { key: 'ArrowRight', repeat: true });
      expect(playing()!.currentTime).toBe(60);
      const e = createEvent.keyDown(document.body, { key: ' ' });
      fireEvent(document.body, e);
      expect(e.defaultPrevented).toBe(true); // the page does not scroll
    });

    it('work in the full player, where they move a queued song and not the volume', async () => {
      await start();
      await add('Title l3');
      await add('Title l0');
      const dialog = await full();
      (document.activeElement as HTMLElement).blur();
      await user.keyboard('n');
      expect(now()).toBe('l3');
      const before = settings().volume;
      within(dialog).getByRole('button', { name: 'Move Title l0' }).focus();
      await user.keyboard('{ArrowUp}{ArrowDown}');
      expect(settings().volume).toBe(before);
    });

    it('are listed in a window that the account menu opens', async () => {
      server();
      renderAt('/');
      await user.click(await screen.findByRole('button', { name: 'Account: felix' }));
      await user.click(screen.getByRole('menuitem', { name: 'Keyboard shortcuts' }));
      expect(screen.getByRole('dialog', { name: 'Keyboard shortcuts' })).toHaveTextContent('Play or pause');
    });

    it('do nothing without a song', async () => {
      server();
      renderAt('/');
      await screen.findByRole('button', { name: 'Account: felix' });
      await user.keyboard(' nplr{ArrowRight}');
      expect(playing()).toBeUndefined();
      await user.keyboard('s');
      expect(message()).toBe('Nothing to shuffle');
    });
  });

  describe('a playlist for an admin', () => {
    it('has its buttons in the menu, also for songs without a file', async () => {
      const { calls } = server({
        'PUT /api/admin/playlists/{id}/items/{spotifyTrackId}/match': () => undefined,
        'PUT /api/admin/playlists/{id}/items/{spotifyTrackId}/hidden': () => {
          throw 500;
        },
      });
      renderAt('/playlist/p1');
      await more('Spotify i1');
      expect(entries()).toEqual(['Play next', 'Add to queue', 'Add to playlist', 'Start station', 'Go to artist', 'Like', 'Never play', 'Change the file', 'Wrong match: not in your library', "Hide from this playlist's stations"]);
      await choose('Wrong match: not in your library');
      await waitFor(() => expect(calls.find((c) => c.method === 'PUT')).toMatchObject({ path: '/api/admin/playlists/p1/items/i1/match', body: { track_id: null } }));
      await more('Spotify i3');
      await choose("Hide from this playlist's stations");
      await waitFor(() => expect(message()).toMatch(/unauthorized/)); // what the server said

      await user.click(screen.getByRole('tab', { name: /Missing/ }));
      await more('Spotify i2');
      expect(entries()).toEqual(['Pick the file', "Hide from this playlist's stations"]);
      await choose('Pick the file');
      expect(await screen.findByRole('dialog', { name: 'Pick the local file' })).toHaveTextContent('Spotify i2');
      await press('Close');
      await user.click(screen.getByRole('tab', { name: /Hidden/ }));
      await more('Spotify i4');
      expect(entries()).toContain('Show in this playlist again');
    });

    it('offers a listener nothing for a song without a file', async () => {
      server({ 'GET /api/me': () => ({ ...admin, is_admin: false }) });
      renderAt('/playlist/p1');
      await more('Spotify i1');
      expect(entries()).toEqual(['Play next', 'Add to queue', 'Add to playlist', 'Start station', 'Go to artist', 'Like', 'Never play']);
      await user.keyboard('{Escape}');
      await user.click(screen.getByRole('tab', { name: /Missing/ }));
      await screen.findByText('Spotify i2');
      expect(within(main()).queryByRole('button', { name: /More for/ })).not.toBeInTheDocument();
    });
  });
});
