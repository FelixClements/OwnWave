import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { act, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import type { ArtistPage, HistoryEntry, Listen, PlaylistItem, Station, Track } from '@/api/types';
import { formatDuration } from '@/lib/format';
import { TestAudio, playlist, renderAt, signedIn, station, type Handler } from '@/test-app';

// Counts how often rows are drawn: each shows its song's length.
vi.mock('@/lib/format', async (original) => {
  const real = await original<typeof import('@/lib/format')>();
  return { ...real, formatDuration: vi.fn(real.formatDuration) };
});

const oxia = { id: 'a1', name: 'Oxia' };
const song = (id: string, extra: Partial<Track> = {}): Track => ({ id, title: `Title ${id}`, artist: 'Oxia', artists: [oxia], duration_seconds: 321, liked: false, banned: false, ...extra });
const songs = (prefix: string, n: number, from = 0) => Array.from({ length: n }, (_, i) => song(`${prefix}${i + from}`));

/** Answers a list in pages, as the server does. */
const paged = <T,>(name: string, rows: () => T[], defaultLimit = 100): Handler => (_body, url) => {
  const limit = Math.min(200, Number(url.searchParams.get('limit') ?? defaultLimit));
  const offset = Number(url.searchParams.get('offset') ?? 0);
  return { [name]: rows().slice(offset, offset + limit), total: rows().length };
};

/** Reports only elements in view, which a test decides. */
class TestObserver {
  static all = new Set<TestObserver>();
  constructor(private readonly tell: (entries: { isIntersecting: boolean }[]) => void) {}
  observe() {
    TestObserver.all.add(this);
  }
  disconnect() {
    TestObserver.all.delete(this);
  }
  static reachEnd() {
    act(() => [...TestObserver.all].forEach((o) => o.tell([{ isIntersecting: true }])));
  }
}

const playing = () => TestAudio.all.find((a) => !a.paused);
/** The song that plays, by the audio element. */
const now = () => /stream\/([^?]+)/.exec(playing()?.src ?? '')?.[1];
/** The playing song plays to its end. */
const finish = () => act(() => void playing()!.dispatchEvent(new Event('ended')));
const at = (seconds: number) =>
  act(() => {
    const audio = playing()!;
    audio.duration = 321;
    audio.currentTime = seconds;
    audio.dispatchEvent(new Event('playing'));
    audio.dispatchEvent(new Event('timeupdate'));
  });
const main = () => screen.getByRole('main');
const bar = () => document.querySelector<HTMLElement>('[aria-label="Player"]')!;
/** The rows marked as playing, as their text. */
const marked = () => [...main().querySelectorAll('[aria-current="true"]')].map((el) => el.textContent);
const settle = () => act(() => new Promise((r) => setTimeout(r, 30)));

describe('playing lists', () => {
  let user: ReturnType<typeof userEvent.setup>;
  beforeEach(() => {
    localStorage.clear();
    TestAudio.all = [];
    TestObserver.all.clear();
    vi.stubGlobal('Audio', TestAudio);
    vi.stubGlobal('IntersectionObserver', TestObserver);
    user = userEvent.setup();
  });
  afterEach(() => {
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
  });

  const artistPage: ArtistPage = {
    ...oxia,
    song_count: 8,
    similar_count: 0,
    main_genres: [],
    releases: [
      { id: 'r1', title: 'First', songs: songs('r', 5) },
      { id: 'r2', title: 'Second', songs: songs('q', 2) },
      { songs: [song('loose')] },
    ],
  };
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
  const items = [item('i1', 'p1'), item('i2'), item('i3', 'p3'), item('i4', 'p4', { hidden: true }), item('i5', 'p5')];

  /** A server with a few songs in every list. */
  function server(extra: Record<string, Handler> = {}) {
    const calls = signedIn({
      'GET /api/tracks': paged('tracks', () => songs('t', 6)),
      'GET /api/feedback': (body, url) => paged('tracks', () => (url.searchParams.get('feedback') === 'like' ? songs('l', 4).map((s) => ({ ...s, liked: true })) : []))(body, url),
      'GET /api/history': paged('history', () => [] as HistoryEntry[]),
      'GET /api/artists/{id}': () => artistPage,
      'GET /api/playlists/{id}': () => ({ playlist, items }),
      'GET /api/search': () => ({ tracks: songs('s', 3), albums: [], artists: [], releases: [] }),
      'GET /api/search/stations': () => ({ results: [] }),
      'GET /api/stations/{id}': () => station,
      'GET /api/stations/{id}/queue': () => ({ queue: songs('b', 12).map((s, position) => ({ ...s, position })) }),
      'GET /api/stations/{id}/hidden-tracks': () => ({ tracks: [] }),
      'POST /api/listens': () => undefined,
      'POST /api/tracks/{id}/played': () => undefined,
      'POST /api/tracks/{id}/feedback': () => undefined,
      'DELETE /api/tracks/{id}/feedback': () => undefined,
      ...extra,
    });
    return {
      calls,
      listens: () => calls.filter((c) => c.path === '/api/listens').flatMap((c) => (c.body as { listens: Listen[] }).listens),
      played: () => calls.filter((c) => c.path.endsWith('/played')).map((c) => [c.path.split('/')[3], c.body]),
      asked: (path: string) => calls.filter((c) => c.method === 'GET' && c.path === path).map((c) => Object.fromEntries(new URLSearchParams(c.search))),
    };
  }
  const play = async (title: string) => user.click(await within(await screen.findByRole('main')).findByRole('button', { name: `Play ${title} by Oxia` }));
  const press = async (name: string | RegExp) => user.click((await screen.findAllByRole('button', { name }))[0]);

  /** Follows a link of the sidebar. */
  const go = async (name: string | RegExp) => user.click(await within(await screen.findByRole('complementary', { name: 'Sidebar' })).findByRole('link', { name }));

  it('plays one liked song and the rest of the list after it, then stops', async () => {
    const { listens, played } = server();
    renderAt('/library?tab=liked');
    await play('Title l1');
    expect(now()).toBe('l1');
    at(40);
    await waitFor(() => expect(played()).toEqual([['l1', { station_id: '' }]]));
    finish();
    expect(now()).toBe('l2');
    finish();
    expect(now()).toBe('l3');
    at(200);
    finish();
    // Over: it waits at the first song, and play starts the list again.
    expect(playing()).toBeUndefined();
    expect(within(bar()).getByText('Title l0')).toBeInTheDocument();
    expect(within(bar()).getByRole('button', { name: 'Play' })).toBeEnabled();
    await waitFor(() => expect(listens().map((l) => [l.track_id, l.from_type, l.from_id, l.end_reason])).toEqual([
      ['l1', 'liked', undefined, 'finished'],
      ['l3', 'liked', undefined, 'finished'],
    ]));
    await user.click(within(bar()).getByRole('button', { name: 'Play' }));
    expect(now()).toBe('l0');
  });

  it.each([
    { what: 'all tracks', path: '/library', first: 'Title t2', then: ['t2', 't3', 't4', 't5'], from: ['library', undefined], name: 'All tracks', href: '/library' },
    { what: 'liked songs', path: '/library?tab=liked', first: 'Title l2', then: ['l2', 'l3'], from: ['liked', undefined], name: 'Liked songs', href: '/library?tab=liked' },
    // Songs behind "Show more" are part of the list.
    { what: 'an artist', path: '/artist/a1', first: 'Title r2', then: ['r2', 'r3', 'r4', 'q0', 'q1', 'loose'], from: ['artist', 'a1'], name: 'Oxia', href: '/artist/a1' },
    // Without the song that is missing and the hidden one.
    { what: 'a playlist', path: '/playlist/p1', first: 'Spotify i1', then: ['p1', 'p3', 'p5'], from: ['playlist', 'p1'], name: 'Techno Bunker', href: '/playlist/p1' },
    { what: 'a search', path: '/search?q=title', first: 'Title s1', then: ['s1'], from: ['search', undefined], name: 'Search: title', href: '/search?q=title' },
  ])('plays $what from the song that was clicked, and says where from', async ({ path, first, then, from, name, href }) => {
    const { listens, played } = server();
    renderAt(path);
    await play(first);
    // The artist is linked twice: next to the song, and as what plays.
    expect(within(bar()).getAllByRole('link', { name }).at(-1)).toHaveAttribute('href', href);
    const heard: (string | undefined)[] = [];
    while (playing() && heard.length < 20) {
      heard.push(now());
      at(40);
      finish();
    }
    expect(heard).toEqual(then);
    await waitFor(() => expect(listens()).toHaveLength(then.length));
    for (const l of listens()) expect([l.from_type, l.from_id]).toEqual(from);
    // Each counts as heard, for no station.
    expect(played()).toEqual(then.map((id) => [id, { station_id: '' }]));
  });

  it('opens the page of what plays from the full view', async () => {
    server();
    renderAt('/library?tab=liked');
    await play('Title l0');
    await user.click(screen.getByRole('tab', { name: 'All tracks' }));
    await screen.findByText('Title t0');
    await press('Open now playing');
    const full = await screen.findByRole('dialog', { name: 'Now playing' });
    expect(full).toHaveTextContent('Playing from your library');
    await user.click(within(full).getByRole('link', { name: 'Liked songs' }));
    expect(screen.queryByRole('dialog', { name: 'Now playing' })).not.toBeInTheDocument();
    expect(await screen.findByRole('tab', { name: 'Liked' })).toHaveAttribute('aria-selected', 'true');
    expect(await within(main()).findByText('Title l0')).toBeInTheDocument();
  });

  describe('Play and Shuffle', () => {
    it.each([
      ['/library?tab=liked', 'liked songs', ['l0', 'l1', 'l2', 'l3']],
      ['/artist/a1', 'songs by Oxia', ['r0', 'r1', 'r2', 'r3', 'r4', 'q0', 'q1', 'loose']],
      ['/playlist/p1', 'Techno Bunker', ['p1', 'p3', 'p5']],
    ])('are on %s', async (path, what, ids) => {
      server();
      renderAt(path);
      await press(`Play ${what}`);
      expect(now()).toBe(ids[0]);
      await press(`Pause ${what}`);
      expect(playing()).toBeUndefined();
      await press(`Play ${what}`);
      expect(now()).toBe(ids[0]);
      await press(`Shuffle ${what}`);
      const heard: string[] = [];
      while (playing() && heard.length < 20) {
        heard.push(now()!);
        finish();
      }
      expect([...heard].sort()).toEqual([...ids].sort());
    });

    it('leave "Start station" the main button of an artist', async () => {
      server();
      renderAt('/artist/a1');
      const start = await screen.findByRole('button', { name: 'Start station' });
      const play = screen.getByRole('button', { name: 'Play songs by Oxia' });
      expect(start.compareDocumentPosition(play) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
      expect(start.className).toContain('bg-accent');
      expect(play.className).not.toContain('bg-accent');
    });

    it('shuffles all liked songs, not only those on the page', async () => {
      const liked = songs('l', 450);
      const { asked, calls } = server({ 'GET /api/feedback': paged('tracks', () => liked) });
      renderAt('/library?tab=liked');
      await press('Shuffle liked songs');
      await waitFor(() => expect(playing()).toBeDefined());
      expect(asked('/api/feedback').map((q) => [q.offset, q.limit])).toEqual([['0', '100'], ['100', '200'], ['300', '200']]);
      const heard = new Set<string>();
      while (playing() && heard.size < 451) {
        heard.add(now()!);
        finish();
      }
      expect(heard.size).toBe(450);
      expect(calls.filter((c) => /^\/api\/tracks\/[^/]+$/.test(c.path))).toHaveLength(0);
    });

    it('say so when the rest of the list cannot be loaded, and leave what plays alone', async () => {
      const liked = songs('l', 250);
      let down = false;
      server({
        'GET /api/feedback': (body, url) => {
          if (down) throw 500;
          return paged('tracks', () => liked)(body, url);
        },
      });
      renderAt('/library?tab=liked');
      await play('Title l5');
      down = true;
      await press('Shuffle liked songs');
      expect(await within(main()).findByRole('alert')).toBeInTheDocument();
      expect(now()).toBe('l5');
      down = false;
      await press('Shuffle liked songs');
      await waitFor(() => expect(within(main()).queryByRole('alert')).not.toBeInTheDocument());
    });
  });

  describe('long lists', () => {
    const library = songs('t', 430);

    it('load the next page near the end of the queue, and hold no song twice', async () => {
      let all = library;
      const { asked } = server({ 'GET /api/tracks': paged('tracks', () => all) });
      renderAt('/library');
      await play('Title t96');
      await settle();
      expect(asked('/api/tracks')).toHaveLength(1);
      all = [song('new1'), song('new2'), ...library]; // a scan adds songs meanwhile
      const heard = [now()];
      const next = async () => {
        finish();
        await settle();
        heard.push(now());
      };
      await next(); // t97: two are left
      expect(asked('/api/tracks').slice(1)).toEqual([{ offset: '100', limit: '200' }]);
      while (heard.length < 340 && playing()) {
        if (heard.length % 100 > 95) await next();
        else {
          finish();
          heard.push(now());
        }
      }
      expect(heard.filter(Boolean)).toEqual(library.slice(96).map((s) => s.id));
      expect(asked('/api/tracks').map((q) => q.offset)).toEqual(['0', '100', '300']);
    }, 20_000);

    it('keep to the text that filters them', async () => {
      const { asked } = server({ 'GET /api/tracks': (b, url) => paged('tracks', () => (url.searchParams.get('q') === 'title t' ? library.slice(0, 120) : library))(b, url) });
      renderAt('/library');
      await user.type(await screen.findByRole('textbox', { name: 'Filter tracks' }), 'title t');
      await waitFor(() => expect(asked('/api/tracks').at(-1)).toMatchObject({ q: 'title t' }));
      await play('Title t98');
      await waitFor(() => expect(asked('/api/tracks').at(-1)).toEqual({ offset: '100', limit: '200', q: 'title t' }));
      expect(within(bar()).getByRole('link', { name: 'All tracks: title t' })).toHaveAttribute('href', '/library?q=title+t');
    });

    it('end when a page cannot be loaded, and play tries again', async () => {
      let down = false;
      const { asked } = server({
        'GET /api/tracks': (b, url) => {
          if (down) throw 500;
          return paged('tracks', () => library)(b, url);
        },
      });
      renderAt('/library');
      await screen.findByText('Title t99');
      down = true;
      await play('Title t98');
      await settle();
      finish();
      await settle();
      finish();
      await settle();
      expect(playing()).toBeUndefined();
      expect(asked('/api/tracks')).toHaveLength(4); // the page, and one try at each of the last two songs and at the end
      expect(within(bar()).getByText('Title t99')).toBeInTheDocument();
      down = false;
      await user.click(within(bar()).getByRole('button', { name: 'Play' }));
      await waitFor(() => expect(now()).toBe('t100'));
    });

    it('show every page of liked and recently played', async () => {
      const plays = Array.from({ length: 150 }, (_, i): HistoryEntry => ({ track_id: `h${i}`, title: `Title h${i}`, played_at: new Date(Date.UTC(2026, 11, 27) - i * 60_000).toISOString() }));
      const { asked } = server({ 'GET /api/feedback': paged('tracks', () => songs('l', 130)), 'GET /api/history': paged('history', () => plays, 50) });
      renderAt('/library?tab=liked');
      await screen.findByText('Title l99');
      expect(screen.queryByText('Title l129')).not.toBeInTheDocument();
      TestObserver.reachEnd();
      expect(await screen.findByText('Title l129')).toBeInTheDocument();
      TestObserver.reachEnd();
      await settle();
      expect(asked('/api/feedback')).toHaveLength(2);
      await user.click(screen.getByRole('tab', { name: 'Recently played' }));
      await screen.findByText('Title h99');
      TestObserver.reachEnd();
      expect(await screen.findByText('Title h149')).toBeInTheDocument();
      TestObserver.reachEnd();
      await settle();
      expect(asked('/api/history')).toHaveLength(2);
    });

    it('stop asking for a page of the list on screen that fails, until told to', async () => {
      let down = false;
      const { asked } = server({
        'GET /api/tracks': (b, url) => {
          if (down) throw 500;
          return paged('tracks', () => library)(b, url);
        },
      });
      renderAt('/library');
      await screen.findByText('Title t99');
      down = true;
      TestObserver.reachEnd();
      const again = await screen.findByRole('button', { name: 'Try again' });
      TestObserver.reachEnd();
      await settle();
      expect(asked('/api/tracks')).toHaveLength(2);
      down = false;
      await user.click(again);
      expect(await screen.findByText('Title t199')).toBeInTheDocument();
    });
  });

  describe('switching', () => {
    /** Requests of a path that wait until the test answers them. */
    function held() {
      const waiting: ((v: unknown) => void)[] = [];
      return { waiting, handler: () => new Promise((resolve) => waiting.push(resolve)) };
    }
    const queue = (prefix: string, n = 12) => ({ queue: songs(prefix, n).map((s, position) => ({ ...s, position })) });
    const upcoming = async () => {
      if (!screen.queryByRole('dialog', { name: 'Now playing' })) await press('Open now playing');
      return within(screen.getByRole('dialog', { name: 'Now playing' })).queryAllByRole('listitem').map((li) => /Title ([a-z]+\d+)/.exec(li.textContent ?? '')?.[1]);
    };

    it('from a station to a list: a late page of the station stays out, and nothing refills', async () => {
      const late = held();
      let first = true;
      const { calls } = server({ 'GET /api/stations/s1/queue': () => (first ? ((first = false), queue('b', 2)) : late.handler()) });
      renderAt('/library?tab=liked');
      await go(/Bunker Techno/);
      await press('Play Bunker Techno');
      await waitFor(() => expect(late.waiting).toHaveLength(1));
      await go('Library');
      await user.click(await screen.findByRole('tab', { name: 'Liked' }));
      await play('Title l2');
      late.waiting[0](queue('late'));
      await settle();
      expect(await upcoming()).toEqual(['l3']);
      finish();
      finish();
      await settle();
      expect(playing()).toBeUndefined();
      expect(calls.filter((c) => c.path === '/api/stations/s1/queue')).toHaveLength(2);
    });

    it('from a station that is still loading to a list: the list goes on', async () => {
      const late = held();
      server({ 'GET /api/stations/s1/queue': late.handler });
      renderAt('/station/s1');
      await press('Play Bunker Techno');
      await go('Library');
      await play('Title t1');
      late.waiting.forEach((answer) => answer(queue('late')));
      await settle();
      expect(now()).toBe('t1');
      expect(within(bar()).getByRole('link', { name: 'All tracks' })).toBeInTheDocument();
    });

    it('from a list to a station: a late page of the list stays out, and the station refills', async () => {
      const late = held();
      let asks = 0;
      const { played } = server({
        'GET /api/tracks': (b, url) => (url.searchParams.get('offset') === '0' ? paged('tracks', () => songs('t', 200))(b, url) : late.handler()),
        'GET /api/stations/s1/queue': () => (asks++ ? queue('c', 3) : queue('b', 3)),
      });
      renderAt('/library');
      await play('Title t99');
      await waitFor(() => expect(late.waiting).toHaveLength(1));
      await go(/Bunker Techno/);
      await press('Play Bunker Techno');
      await waitFor(() => expect(now()).toBe('b0'));
      late.waiting[0]({ tracks: songs('t', 100, 100) });
      await settle();
      expect(await upcoming()).toEqual(['b1', 'b2', 'c0', 'c1', 'c2']);
      at(40);
      await waitFor(() => expect(played()).toEqual([['b0', { station_id: 's1' }]]));
    });

    it('from a list to another, and to the same one again: late pages stay out', async () => {
      const late = held();
      server({ 'GET /api/tracks': (b, url) => (url.searchParams.get('offset') === '0' ? paged('tracks', () => songs('t', 200))(b, url) : late.handler()) });
      renderAt('/library');
      await play('Title t99');
      await waitFor(() => expect(late.waiting).toHaveLength(1));
      await play('Title t98');
      await waitFor(() => expect(late.waiting).toHaveLength(2)); // its own page
      late.waiting[0]({ tracks: songs('old', 100) });
      await settle();
      expect(await upcoming()).toEqual(['t99']);
      late.waiting[1]({ tracks: songs('t', 3, 100) });
      await settle();
      expect(await upcoming()).toEqual(['t99', 't100', 't101', 't102']);
      await press('Close now playing');

      await play('Title t99');
      await waitFor(() => expect(late.waiting).toHaveLength(3));
      await user.click(screen.getByRole('tab', { name: 'Liked' }));
      await play('Title l0');
      late.waiting[2]({ tracks: songs('old', 100) });
      await settle();
      expect(await upcoming()).toEqual(['l1', 'l2', 'l3']);
    });

    it('while a shuffle is still loading: the song clicked meanwhile goes on', async () => {
      const late = held();
      server({ 'GET /api/feedback': (b, url) => (url.searchParams.get('offset') === '0' ? paged('tracks', () => songs('l', 350))(b, url) : late.handler()) });
      renderAt('/library?tab=liked');
      await press('Shuffle liked songs');
      await play('Title l3');
      late.waiting[0]({ tracks: songs('l', 200, 100), total: 350 });
      await settle();
      expect(now()).toBe('l3');
      expect(late.waiting).toHaveLength(1); // the shuffle does not read on
    });

    it('to a station that cannot be loaded: the list goes on, and is what the player shows', async () => {
      const { played } = server({
        'GET /api/stations/s1/queue': () => {
          throw 500;
        },
      });
      renderAt('/library');
      await play('Title t1');
      await go(/Bunker Techno/);
      await press('Play Bunker Techno');
      expect(await within(main()).findByRole('alert')).toBeInTheDocument();
      expect(now()).toBe('t1');
      expect(within(bar()).getByRole('link', { name: 'All tracks' })).toBeInTheDocument();
      at(40);
      await waitFor(() => expect(played()).toEqual([['t1', { station_id: '' }]]));
    });
  });

  describe('banned songs', () => {
    it('are left out, unless the user clicks exactly that one', async () => {
      const tracks = songs('t', 5).map((s) => ({ ...s, banned: ['t1', 't3'].includes(s.id) }));
      server({ 'GET /api/tracks': () => ({ tracks }) });
      renderAt('/library');
      await play('Title t0');
      finish();
      expect(now()).toBe('t2');
      await play('Title t1');
      expect(now()).toBe('t1');
      finish();
      expect(now()).toBe('t2');
      finish();
      expect(now()).toBe('t4');
    });

    it('banning the playing song goes on with the next one, and it stays away', async () => {
      const { calls, listens } = server();
      renderAt('/library?tab=liked');
      await play('Title l1');
      at(5);
      await press('Open now playing');
      const full = await screen.findByRole('dialog', { name: 'Now playing' });
      await user.click(within(full).getByRole('button', { name: 'Never play Title l1' }));
      expect(now()).toBe('l2');
      expect(calls.find((c) => c.path === '/api/tracks/l1/feedback')?.body).toEqual({ feedback: 'ban' });
      await waitFor(() => expect(listens()).toMatchObject([{ track_id: 'l1', end_reason: 'removed', from_type: 'liked' }]));
      await press('Close now playing');
      // The list on the page was loaded before the ban.
      await press('Pause liked songs');
      await play('Title l0');
      finish();
      expect(now()).toBe('l2');
    });

    it('can be hidden from a station only while one plays', async () => {
      server();
      renderAt('/library');
      await play('Title t0');
      await press('Open now playing');
      const full = await screen.findByRole('dialog', { name: 'Now playing' });
      expect(within(full).queryByRole('button', { name: /Not in this station/ })).not.toBeInTheDocument();
      expect(within(full).getByRole('button', { name: 'Never play Title t0' })).toBeInTheDocument();
      await press('Close now playing');
      await go(/Bunker Techno/);
      await press('Play Bunker Techno');
      await waitFor(() => expect(now()).toBe('b0'));
      await press('Open now playing');
      const station = await screen.findByRole('dialog', { name: 'Now playing' });
      expect(within(station).getByRole('button', { name: 'Not in this station: Title b0' })).toBeInTheDocument();
      expect(station).toHaveTextContent('Playing from station');
    });

    it('leaves an empty player when the only song is banned', async () => {
      server();
      renderAt('/search?q=title');
      await play('Title s0');
      await press('Open now playing');
      await press('Never play Title s0');
      expect(playing()).toBeUndefined();
      expect(within(bar()).getByText('Pick a station or a song to start listening')).toBeInTheDocument();
      expect(within(bar()).queryByRole('link')).not.toBeInTheDocument();
    });
  });

  it('plays each song of recently played once, from the row that was clicked', async () => {
    const play = (id: string, minute: number): HistoryEntry => ({ track_id: id, title: `Title ${id}`, artist: 'Oxia', artists: [oxia], played_at: `2026-12-27T10:${minute}:00Z` });
    const { listens } = server({ 'GET /api/history': paged('history', () => [play('h1', 50), play('h2', 40), play('h1', 30), play('h3', 20), play('h2', 10)]) });
    renderAt('/library?tab=history');
    const rows = await screen.findAllByRole('button', { name: 'Play Title h1 by Oxia' });
    await user.click(rows[1]);
    expect(now()).toBe('h1');
    // The row that was clicked is marked, and only that one.
    expect(main().querySelectorAll('[aria-current="true"]')).toHaveLength(1);
    expect(screen.getByRole('button', { name: 'Pause Title h1 by Oxia' })).toBe(rows[1]);
    at(5);
    finish();
    expect(now()).toBe('h3');
    finish();
    expect(now()).toBe('h2');
    finish();
    expect(playing()).toBeUndefined();
    await waitFor(() => expect(listens()).toMatchObject([{ track_id: 'h1', from_type: 'library' }]));
    expect(within(bar()).getByRole('link', { name: 'Recently played' })).toHaveAttribute('href', '/library?tab=history');
  });

  it('marks the playing song in every list it is in', async () => {
    const shared = song('x', { title: 'Everywhere' });
    server({
      'GET /api/tracks': () => ({ tracks: [song('t0'), shared] }),
      'GET /api/feedback': () => ({ tracks: [shared, song('l1')], total: 2 }),
      'GET /api/history': () => ({ history: [{ track_id: 'x', title: 'Everywhere', played_at: '2026-12-27T10:00:00Z' }], total: 1 }),
      'GET /api/artists/{id}': () => ({ ...artistPage, releases: [{ id: 'r1', title: 'First', songs: [shared] }] }),
      'GET /api/playlists/{id}': () => ({ playlist, items: [item('i0', 'p0'), item('i1', 'x', { title: 'Everywhere' })] }),
      'GET /api/playlists/{id}/picks': () => ({ picks: [{ track_id: 'x', title: 'Everywhere', hits: 1, similarity: 1 }] }),
      'GET /api/search': () => ({ tracks: [shared], albums: [], artists: [oxia], releases: [] }),
      'GET /api/stations/{id}/queue': () => ({ queue: [{ ...song('b0'), position: 0 }, { ...shared, position: 1 }] }),
    });
    renderAt('/library');
    await play('Everywhere');
    const only = () => waitFor(() => expect(marked()).toEqual([expect.stringContaining('Everywhere')]));
    await only();
    await user.click(screen.getByRole('tab', { name: 'Liked' }));
    await screen.findByText('Title l1');
    await only();
    // It plays from another list, so this row starts the liked songs.
    await play('Everywhere');
    expect(within(bar()).getByRole('link', { name: 'Liked songs' })).toBeInTheDocument();
    await user.click(screen.getByRole('tab', { name: 'Banned' }));
    await only();
    await user.click(screen.getByRole('tab', { name: 'Recently played' }));
    await only();
    await go('Search');
    await user.type(screen.getByRole('textbox', { name: 'Search' }), 'every');
    await screen.findByText('Everywhere', { selector: 'main *' });
    await only();
    await user.click(within(main()).getAllByRole('link', { name: 'Oxia' })[0]);
    await screen.findByRole('button', { name: 'Start station' });
    await only();
    await go('Playlists');
    await user.click(await within(main()).findByRole('link', { name: /Techno Bunker/ }));
    await screen.findByText('Spotify i0');
    await only();
    await user.click(screen.getByRole('tab', { name: /From your library/ }));
    await only();
    await go(/Bunker Techno/);
    await screen.findByText('Title b0');
    await only();
  });

  it('pauses and resumes the playing song from its row', async () => {
    server();
    renderAt('/library');
    await play('Title t1');
    await press('Pause Title t1 by Oxia');
    expect(playing()).toBeUndefined();
    const loaded = TestAudio.all.map((a) => a.src);
    await play('Title t1');
    expect(now()).toBe('t1');
    expect(TestAudio.all.map((a) => a.src)).toEqual(loaded);
  });

  it('can be used with the keyboard alone, each part of a row by itself', async () => {
    server({ 'GET /api/feedback': () => ({ tracks: [song('l0', { liked: true, artists: [oxia, { id: 'a2', name: 'Akraa' }] }), song('l1', { liked: true })], total: 2 }) });
    renderAt('/library?tab=liked');
    const button = await screen.findByRole('button', { name: 'Play Title l0 by Oxia' });
    button.focus();
    await user.keyboard('{Enter}');
    expect(now()).toBe('l0');
    const stops: string[] = [];
    for (let i = 0; i < 4; i++) {
      await user.tab();
      stops.push(document.activeElement!.getAttribute('aria-label') ?? document.activeElement!.textContent!);
    }
    expect(stops).toEqual(['Oxia', 'Akraa', 'Unlike Title l0', 'Play Title l1 by Oxia']);
    await user.keyboard(' ');
    expect(now()).toBe('l1');
    // No control sits inside another.
    expect(main().querySelector('button a, button button, a button, a a')).toBeNull();
  });

  it('offers no play for a playlist song that is not in the library', async () => {
    server();
    renderAt('/playlist/p1');
    await user.click(await screen.findByRole('tab', { name: /Missing/ }));
    expect(await screen.findByText('Spotify i2')).toBeInTheDocument();
    expect(within(main()).queryByRole('button', { name: /(Play|Pause) (Title|Spotify)/ })).not.toBeInTheDocument();
  });

  it('does not draw the rows again while a song plays on', async () => {
    server({ 'GET /api/tracks': paged('tracks', () => songs('t', 90)) });
    renderAt('/library');
    await play('Title t1');
    const drawn = () => vi.mocked(formatDuration).mock.calls.filter(([seconds]) => seconds === 321).length;
    at(1);
    const before = drawn();
    expect(before).toBeGreaterThanOrEqual(90);
    // The player itself shows the length too: only its few calls may come on top.
    for (let s = 2; s < 12; s++) at(s);
    expect(drawn() - before).toBeLessThan(25);
    const now = drawn();
    finish();
    expect(drawn() - now).toBeLessThan(25); // the two rows that changed
  });

  it('asks for one stream per song that is clicked', async () => {
    const urls: string[] = [];
    const load = Object.getOwnPropertyDescriptor(TestAudio.prototype, 'load');
    expect(load).toBeDefined();
    vi.stubGlobal(
      'Audio',
      class extends TestAudio {
        constructor() {
          super();
          let src = '';
          Object.defineProperty(this, 'src', { get: () => src, set: (v: string) => ((src = v), v && urls.push(v)) });
        }
      },
    );
    server();
    renderAt('/library');
    for (const i of [0, 3, 1, 5]) await play(`Title t${i}`);
    expect(urls).toHaveLength(4);
  });

  it('keeps the heart of the player in step with the liked list', async () => {
    const { calls } = server();
    renderAt('/library?tab=liked');
    await play('Title l0');
    expect(within(bar()).getByRole('button', { name: 'Unlike' })).toBeInTheDocument();
    await press('Unlike Title l0');
    expect(calls.find((c) => c.method === 'DELETE')?.path).toBe('/api/tracks/l0/feedback');
    expect(within(bar()).getByRole('button', { name: 'Like' })).toBeInTheDocument();
  });

  it('starts a station again after a list, as before', async () => {
    const other: Station = { ...station, id: 's2', name: 'Other' };
    server({ 'GET /api/stations': () => ({ stations: [station, other] }) });
    renderAt('/');
    await press('Play Bunker Techno');
    await waitFor(() => expect(now()).toBe('b0'));
    await go('Library');
    await play('Title t0');
    await go('Home');
    await press('Play Bunker Techno');
    await waitFor(() => expect(now()).toBe('b0'));
    expect(within(bar()).getByRole('link', { name: 'Bunker Techno' })).toHaveAttribute('href', '/station/s1');
  });
});
