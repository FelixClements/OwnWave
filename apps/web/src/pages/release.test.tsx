import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { cleanup, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import type { ArtistPage, Listen, ReleasePage, Track } from '@/api/types';
import { formatDuration } from '@/lib/format';
import { TestAudio, at, bar, finish, main, now, oxia, paged, playing, playlist, renderAt, settle, signedIn, song, songs, station, type Handler } from '@/test-app';

// Counts how often rows are drawn: each shows its song's length.
vi.mock('@/lib/format', async (original) => {
  const real = await original<typeof import('@/lib/format')>();
  return { ...real, formatDuration: vi.fn(real.formatDuration) };
});

const akraa = { id: 'a2', name: 'Akraa' };
const onDisc = (id: string, disc_number: number | undefined, track_number: number | undefined, extra: Partial<Track> = {}) =>
  song(id, { disc_number, track_number, album: 'First', release_id: 'r1', ...extra });
const release = (all: Track[], extra: Partial<ReleasePage> = {}): ReleasePage => ({
  id: 'r1',
  title: 'First',
  album_artist: 'Oxia',
  is_compilation: false,
  song_count: all.length,
  duration_seconds: all.length * 321,
  songs: all,
  ...extra,
});
const twoDiscs = release([onDisc('x1', 1, 1), onDisc('x2', 1, 2), onDisc('y1', 2, 1), onDisc('y2', 2, 2), onDisc('y3', 2, 3)]);

describe('releases', () => {
  let user: ReturnType<typeof userEvent.setup>;
  beforeEach(() => {
    localStorage.clear();
    TestAudio.all = [];
    vi.stubGlobal('Audio', TestAudio);
    vi.stubGlobal('IntersectionObserver', class { observe() {} disconnect() {} });
    user = userEvent.setup();
  });
  afterEach(() => {
    cleanup();
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
  });

  function server(page: ReleasePage | Handler, extra: Record<string, Handler> = {}) {
    const calls = signedIn({
      'GET /api/releases/{id}': typeof page === 'function' ? page : () => page,
      'GET /api/tracks': paged('tracks', () => [onDisc('t0', 1, 1), song('t1', { album: 'Loose' })]),
      'GET /api/tracks/{id}': (_b, url) => ({ id: url.pathname.split('/')[3], title: 'x' }),
      'GET /api/feedback': () => ({ tracks: [], total: 0 }),
      'GET /api/stations/{id}': () => station,
      'GET /api/stations/{id}/queue': () => ({ queue: [{ ...onDisc('b0', 1, 1), position: 0 }, { ...song('b1', { album: 'Loose' }), position: 1 }] }),
      'GET /api/stations/{id}/hidden-tracks': () => ({ tracks: [] }),
      'POST /api/listens': () => undefined,
      'POST /api/tracks/{id}/played': () => undefined,
      'POST /api/tracks/{id}/feedback': () => undefined,
      'DELETE /api/tracks/{id}/feedback': () => undefined,
      ...extra,
    });
    return { calls, listens: () => calls.filter((c) => c.path === '/api/listens').flatMap((c) => (c.body as { listens: Listen[] }).listens) };
  }
  const page = async () => within(await screen.findByRole('main'));
  const play = async (title: string) => user.click(await (await page()).findByRole('button', { name: `Play ${title} by Oxia` }));
  const press = async (name: string | RegExp) => user.click((await screen.findAllByRole('button', { name }))[0]);
  const hear = () => {
    const heard: (string | undefined)[] = [];
    while (playing() && heard.length < 200) {
      heard.push(now());
      at(40);
      finish();
    }
    return heard;
  };
  /** The rows, as "number title". */
  const rows = (root: ParentNode = main()) => [...root.querySelectorAll('li')].map((li) => `${li.querySelector('.tabular-nums')!.textContent} ${/Title [a-z]\d/.exec(li.textContent!)![0]}`);

  describe('the page', () => {
    it('shows a release with two discs, and plays it in that order', async () => {
      const { listens } = server(twoDiscs);
      renderAt('/release/r1');
      expect(await screen.findByRole('heading', { level: 1, name: 'First' })).toBeInTheDocument();
      const head = main().querySelector('header')!;
      expect(head).toHaveTextContent('Oxia');
      expect(head).toHaveTextContent('5 songs');
      expect(head).toHaveTextContent('26:45');
      expect(head.querySelector('img')).toHaveAttribute('src', '/api/releases/r1/cover');
      const discs = ['Disc 1', 'Disc 2'].map((name) => screen.getByRole('region', { name }));
      expect(within(discs[0]).getByRole('heading', { name: 'Disc 1' })).toBeInTheDocument();
      expect(discs.map((d) => rows(d))).toEqual([['1 Title x1', '2 Title x2'], ['1 Title y1', '2 Title y2', '3 Title y3']]);
      await press('Play First');
      expect(within(bar()).getAllByRole('link', { name: 'First' }).at(-1)).toHaveAttribute('href', '/release/r1');
      expect(hear()).toEqual(['x1', 'x2', 'y1', 'y2', 'y3']);
      await waitFor(() => expect(listens()).toHaveLength(5));
      for (const l of listens()) expect([l.from_type, l.from_id]).toEqual(['release', 'r1']);
    });

    it('goes on over the end of a disc from the song that was clicked', async () => {
      server(twoDiscs);
      renderAt('/release/r1');
      await play('Title x2');
      expect(hear()).toEqual(['x2', 'y1', 'y2', 'y3']);
    });

    it('shuffles all discs', async () => {
      server(twoDiscs);
      renderAt('/release/r1');
      await press('Shuffle First');
      expect(hear().sort()).toEqual(['x1', 'x2', 'y1', 'y2', 'y3']);
    });

    it.each([
      ['no disc numbers', [onDisc('x1', undefined, 1), onDisc('x2', undefined, 2)], ['1 Title x1', '2 Title x2'], ['x1', 'x2'], []],
      ['one disc, which is not the first', [onDisc('x1', 2, 1), onDisc('x2', 2, 2)], ['1 Title x1', '2 Title x2'], ['x1', 'x2'], []],
      // As shown, so also in that order.
      ['disc numbers for some songs', [onDisc('x1', 1, 1), onDisc('y1', 2, 1), onDisc('x3', undefined, 3)], ['1 Title x1', '3 Title x3', '1 Title y1'], ['x1', 'x3', 'y1'], ['Disc 1', 'Disc 2']],
      ['no track numbers', [onDisc('x1', undefined, undefined), onDisc('x2', undefined, undefined)], ['1 Title x1', '2 Title x2'], ['x1', 'x2'], []],
    ])('is right with %s', async (_what, all, shown, order, discs) => {
      server(release(all));
      renderAt('/release/r1');
      await screen.findByRole('button', { name: 'Play First' });
      expect(rows()).toEqual(shown);
      await press('Play First');
      expect(screen.queryAllByRole('heading', { name: /^Disc/ }).map((h) => h.textContent)).toEqual(discs);
      expect(hear()).toEqual(order);
    });

    it('shows the artist of each song of a compilation', async () => {
      server(release([onDisc('x1', 1, 1), onDisc('x2', 1, 2, { artist: 'Akraa', artists: [akraa] })], { is_compilation: true, album_artist: undefined }));
      renderAt('/release/r1');
      const heading = await screen.findByRole('heading', { level: 1 });
      expect(heading.closest('header')).toHaveTextContent(/Compilation.*Various artists/);
      const [one, two] = main().querySelectorAll('li');
      expect(within(one as HTMLElement).getByRole('link', { name: 'Oxia' })).toHaveAttribute('href', '/artist/a1');
      expect(within(two as HTMLElement).getByRole('link', { name: 'Akraa' })).toHaveAttribute('href', '/artist/a2');
    });

    it('links the album artist when a song credits them, and does without one', async () => {
      server(release([onDisc('x1', 1, 1)]));
      renderAt('/release/r1');
      const head = (await screen.findByRole('heading', { level: 1 })).closest('header')!;
      expect(within(head).getByRole('link', { name: 'Oxia' })).toHaveAttribute('href', '/artist/a1');
      expect(head).toHaveTextContent('1 song');
      cleanup();
      server(release([onDisc('x1', 1, 1)], { album_artist: undefined, duration_seconds: 0 }));
      renderAt('/release/r1');
      const bare = (await screen.findByRole('heading', { level: 1 })).closest('header')!;
      expect(within(bare).queryByRole('link')).not.toBeInTheDocument();
      expect(bare).toHaveTextContent(/^\D*Release\s*First\s*1 song$/); // no stray dots, no 0:00
    });

    it('leaves out a banned song, marks it, and plays it when it is clicked', async () => {
      server(release([onDisc('x1', 1, 1), onDisc('x2', 1, 2, { banned: true }), onDisc('x3', 1, 3)]));
      renderAt('/release/r1');
      await press('Play First');
      const row = (title: string) => within(main()).getByText(title).closest('li')!;
      expect(row('Title x2')).toHaveTextContent('Never plays');
      expect(row('Title x3')).not.toHaveTextContent('Never plays');
      expect(hear()).toEqual(['x1', 'x3']);
      await play('Title x2');
      expect(hear()).toEqual(['x2', 'x3']);
      // At once, from the menu.
      await press('More for Title x3');
      await user.click(screen.getByRole('menuitem', { name: 'Never play' }));
      expect(row('Title x3')).toHaveTextContent('Never plays');
      await press('More for Title x2');
      await user.click(screen.getByRole('menuitem', { name: 'Allow again' }));
      expect(row('Title x2')).not.toHaveTextContent('Never plays');
    });

    it('marks the song that plays, also from another list', async () => {
      server(release([onDisc('t0', 1, 1), onDisc('x2', 1, 2)]));
      renderAt('/library?tab=tracks');
      await play('Title t0');
      await user.click(within(main()).getByRole('link', { name: 'First' }));
      await screen.findByRole('heading', { level: 1, name: 'First' });
      expect([...main().querySelectorAll('[aria-current="true"]')].map((el) => el.textContent)).toEqual([expect.stringContaining('Title t0')]);
      await play('Title t0');
      expect(within(bar()).getAllByRole('link', { name: 'First' }).at(-1)).toHaveAttribute('href', '/release/r1');
    });

    it.each([400, 404])('says so when there is no such release (%i)', async (status) => {
      server(() => {
        throw status;
      });
      renderAt('/release/gone');
      expect(await screen.findByText('Release not found')).toBeInTheDocument();
      expect((await page()).queryByRole('button', { name: /^(Play|Shuffle)/ })).not.toBeInTheDocument();
    });

    it('says so when the release is gone by the time the user comes back to it', async () => {
      let gone = false;
      server(() => {
        if (gone) throw 404;
        return twoDiscs;
      });
      renderAt('/release/r1');
      await play('Title x1');
      await user.click(screen.getAllByRole('link', { name: 'Library' })[0]);
      gone = true;
      await user.click(within(bar()).getAllByRole('link', { name: 'First' })[0]);
      expect(await screen.findByText('Release not found')).toBeInTheDocument();
      expect(now()).toBe('x1'); // it plays on
    });

    it('can be asked for again when the server fails', async () => {
      let down = true;
      server(() => {
        if (down) throw 500;
        return twoDiscs;
      });
      renderAt('/release/r1');
      expect(await screen.findByText('Could not load this release')).toBeInTheDocument();
      down = false;
      await press('Try again');
      expect(await screen.findByRole('heading', { level: 1, name: 'First' })).toBeInTheDocument();
    });

    it('says so when no song is left', async () => {
      server(release([]));
      renderAt('/release/r1');
      expect(await screen.findByText('No songs right now')).toBeInTheDocument();
      expect((await page()).queryByRole('button', { name: /^(Play|Shuffle)/ })).not.toBeInTheDocument();
    });

    it('asks for one thing, and does not draw its rows again while a song plays or is queued', async () => {
      const many = release(songs('x', 100).map((s, i) => ({ ...s, track_number: i + 1 })));
      const { calls } = server(many);
      renderAt('/release/r1');
      await play('Title x1');
      await settle();
      expect(calls.filter((c) => c.path.startsWith('/api/releases')).map((c) => c.path)).toEqual(['/api/releases/r1']);
      expect(calls.filter((c) => /^\/api\/(tracks|artists)/.test(c.path) && !c.path.endsWith('/played'))).toEqual([]);
      const drawn = () => vi.mocked(formatDuration).mock.calls.filter(([seconds]) => seconds === 321).length;
      expect(drawn()).toBeGreaterThanOrEqual(100);
      at(1);
      const before = drawn();
      for (let s = 2; s < 12; s++) at(s);
      await press('More for Title x5');
      await user.click(screen.getByRole('menuitem', { name: 'Add to queue' }));
      expect(drawn() - before).toBeLessThan(40);
    });

    it('is there again after a reload, with its name and page', async () => {
      server(twoDiscs);
      renderAt('/release/r1');
      await play('Title x2');
      at(20);
      window.dispatchEvent(new Event('pagehide'));
      cleanup();
      TestAudio.all = [];
      renderAt('/playlists');
      await waitFor(() => expect(within(bar()).getByText('Title x2')).toBeInTheDocument());
      expect(within(bar()).getAllByRole('link', { name: 'First' }).at(-1)).toHaveAttribute('href', '/release/r1');
      await user.click(within(bar()).getByRole('button', { name: 'Play' }));
      expect(hear()).toEqual(['x2', 'y1', 'y2', 'y3']);
    });
  });

  describe('links to it', () => {
    const artistPage: ArtistPage = { ...oxia, song_count: 2, similar_count: 0, main_genres: [], releases: [{ id: 'r1', title: 'First', songs: [onDisc('x1', 1, 1)] }, { songs: [song('loose')] }] };

    it('are in the song menu, for songs that are on one', async () => {
      server(twoDiscs);
      renderAt('/library?tab=tracks');
      await press('More for Title t1');
      expect(screen.queryByRole('menuitem', { name: 'Go to release' })).not.toBeInTheDocument();
      await user.keyboard('{Escape}');
      await press('More for Title t0');
      expect(within(screen.getByRole('menu')).getAllByRole('menuitem').map((m) => m.textContent)).toEqual(['Play next', 'Add to queue', 'Add to playlist', 'Start station', 'Go to artist', 'Go to release', 'Like', 'Never play']);
      await user.click(screen.getByRole('menuitem', { name: 'Go to release' }));
      expect(await screen.findByRole('heading', { level: 1, name: 'First' })).toBeInTheDocument();
    });

    it.each(['/library?tab=tracks', '/station/s1', '/search?q=title'])('are on the release name in %s, and plain text without a release', async (path) => {
      server(twoDiscs, {
        'GET /api/search': () => ({ tracks: [onDisc('t0', 1, 1), song('t1', { album: 'Loose' })], artists: [], releases: [] }),
        'GET /api/search/stations': () => ({ results: [] }),
      });
      renderAt(path);
      const link = await (await page()).findByRole('link', { name: 'First' });
      expect(link).toHaveAttribute('href', '/release/r1');
      expect(link.parentElement!.closest('a, button')).toBeNull(); // a link of its own
      expect(within(main()).getByText(/Loose/).closest('a')).toBeNull();
      await user.click(link);
      expect(await screen.findByRole('heading', { level: 1, name: 'First' })).toBeInTheDocument();
      expect(playing()).toBeUndefined(); // and not the row's press
    });

    it('open with the keyboard, next to the row that plays', async () => {
      server(twoDiscs);
      renderAt('/library?tab=tracks');
      (await screen.findByRole('button', { name: 'Play Title t0 by Oxia' })).focus();
      await user.tab();
      await user.tab();
      expect(document.activeElement).toBe(within(main()).getByRole('link', { name: 'First' }));
      await user.keyboard('{Enter}');
      expect(await screen.findByRole('heading', { level: 1, name: 'First' })).toBeInTheDocument();
      expect(playing()).toBeUndefined();
    });

    it('are on the artist page', async () => {
      server(twoDiscs, { 'GET /api/artists/{id}': () => artistPage });
      renderAt('/artist/a1');
      const first = await screen.findByRole('region', { name: 'First' });
      expect(within(first).getByRole('link', { name: 'First' })).toHaveAttribute('href', '/release/r1');
      expect(within(screen.getByRole('region', { name: 'Songs without a release' })).getByRole('heading')).toHaveTextContent('Songs without a release');
      expect(within(screen.getByRole('region', { name: 'Songs without a release' })).queryByRole('link', { name: /release/ })).not.toBeInTheDocument();
    });

    it('are in the full player, which they close', async () => {
      server(twoDiscs);
      renderAt('/library?tab=tracks');
      await play('Title t0');
      await press('Open now playing');
      const full = screen.getByRole('dialog', { name: 'Now playing' });
      await user.click(within(full).getByRole('link', { name: 'First' }));
      expect(screen.queryByRole('dialog', { name: 'Now playing' })).not.toBeInTheDocument();
      expect(await screen.findByRole('heading', { level: 1, name: 'First' })).toBeInTheDocument();
      await press('Play First');
      await press('Open now playing');
      expect(screen.getByRole('dialog', { name: 'Now playing' })).toHaveTextContent('Playing from release');
    });

    it('are in the menu of a playlist song', async () => {
      server(twoDiscs, {
        'GET /api/playlists/{id}': () => ({
          playlist,
          items: [{ spotify_track_id: 'i1', title: 'Spotify i1', artists: ['Oxia'], first_seen_at: '', last_seen_at: '', manual: false, hidden: false, track_id: 'p1', local_title: 'Title p1', local_artist: 'Oxia', local_artists: [oxia], release_id: 'r1' }],
        }),
      });
      renderAt('/playlist/p1');
      await press('More for Spotify i1');
      expect(screen.getByRole('menuitem', { name: 'Go to release' })).toBeInTheDocument();
    });
  });
});
