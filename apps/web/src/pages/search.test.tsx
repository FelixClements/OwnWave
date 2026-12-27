import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import type { ArtistPage, Listen, ReleaseHit, ReleasePage, SearchHit, Track } from '@/api/types';
import { TestAudio, admin, at, bar, finish, main, now, oxia, playing, renderAt, settle, signedIn, song, songs, type Handler } from '@/test-app';

const drawn = vi.hoisted(() => ({ songs: 0 }));
// Counts how often song rows are drawn: each has the credit of its song.
vi.mock('@/components/media', async (original) => {
  const real = await original<typeof import('@/components/media')>();
  return { ...real, ArtistLinks: (props: Parameters<typeof real.ArtistLinks>[0]) => (drawn.songs++, real.ArtistLinks(props)) };
});

const hit = (id: string, title: string, reason: SearchHit['reason'] = 'station'): SearchHit => ({ id: `station:${id}`, station_id: id, title, subtitle: '30 tracks · Techno', reason, browsable: false, playable: true, track_count: 30 });
const releaseHit = (id: string, title: string, match_rank: number, extra: Partial<ReleaseHit> = {}): ReleaseHit => ({ id, title, song_count: 3, match_rank, album_artist: 'Oxia', ...extra });
const release: ReleasePage = { id: 'r1', title: 'Deep Album', album_artist: 'Oxia', is_compilation: false, song_count: 3, duration_seconds: 963, songs: songs('x', 3) };
const artistPage: ArtistPage = { ...oxia, song_count: 4, similar_count: 0, main_genres: [], releases: [{ id: 'r9', title: 'First', songs: songs('o', 2) }, { songs: songs('p', 2) }] };

type Answer = { tracks?: Track[]; artists?: { id: string; name: string; song_count?: number; match_rank?: number }[]; releases?: ReleaseHit[]; stations?: SearchHit[] };
/** Something of each kind. The station is the best. */
const all: Answer = {
  tracks: Array.from({ length: 9 }, (_, i) => song(`s${i}`, { match_rank: 1, album: 'Deep Album', release_id: 'r1' })),
  artists: [{ ...oxia, song_count: 4, match_rank: 2 }],
  releases: [releaseHit('r1', 'Deep Album', 1)],
  stations: [hit('st1', 'Deep'), hit('st2', 'Bunker', 'genre')],
};

/** An answer that comes when the test says so. */
function later() {
  const waiting: (() => void)[] = [];
  return {
    handler: (answer: () => unknown): Handler => () => new Promise((resolve, reject) => waiting.push(() => {
      try {
        resolve(answer());
      } catch (e) {
        reject(e);
      }
    })),
    answer: async () => {
      await waitFor(() => expect(waiting.length).toBeGreaterThan(0));
      await act(async () => waiting.splice(0).forEach((w) => w()));
      await settle();
    },
  };
}

describe('search', () => {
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

  function server(answers: Record<string, Answer> | Answer = all, extra: Record<string, Handler> = {}) {
    const one = ['tracks', 'artists', 'releases', 'stations'].some((k) => k in answers);
    const of = (url: URL): Answer => (one ? (answers as Answer) : ((answers as Record<string, Answer>)[url.searchParams.get('q')!] ?? {}));
    const calls = signedIn({
      'GET /api/search': (_b, url) => ({ tracks: of(url).tracks ?? [], albums: [], artists: of(url).artists ?? [], releases: of(url).releases ?? [] }),
      'GET /api/search/stations': (_b, url) => ({ query: url.searchParams.get('q'), results: of(url).stations ?? [] }),
      'GET /api/browse': (_b, url) => (url.searchParams.get('node') === 'genres' ? { id: 'genres', title: 'Genres', items: [{ id: 'genre:techno', title: 'Techno', browsable: true, playable: false }] } : { id: 'recent', title: 'Recently played', items: [] }),
      'GET /api/stations/{id}/queue': () => ({ queue: songs('b', 3).map((s, position) => ({ ...s, position })) }),
      'GET /api/releases/{id}': () => release,
      'GET /api/artists/{id}': () => artistPage,
      'GET /api/tracks/{id}': (_b, url) => ({ id: url.pathname.split('/')[3], title: 'x' }),
      'GET /api/feedback': () => ({ tracks: [], total: 0 }),
      'POST /api/listens': () => undefined,
      'POST /api/tracks/{id}/played': () => undefined,
      'POST /api/tracks/{id}/feedback': () => undefined,
      'POST /api/logout': () => undefined,
      ...extra,
    });
    return {
      calls,
      asked: (path: string) => calls.filter((c) => c.path === path).map((c) => new URLSearchParams(c.search).get('q')),
      listens: () => calls.filter((c) => c.path === '/api/listens').flatMap((c) => (c.body as { listens: Listen[] }).listens).map((l) => [l.track_id, l.from_type, l.from_id]),
    };
  }
  const box = () => screen.getByRole('textbox', { name: 'Search' });
  const type = async (text: string) => {
    await user.clear(box());
    await user.type(box(), text);
  };
  const headings = () => within(main()).getAllByRole('heading', { level: 2 }).map((h) => h.textContent);
  const section = (name: string) => within(within(main()).getByRole('heading', { level: 2, name }).closest('section')!);
  const filter = (name: string) => within(screen.getByRole('group', { name: 'Filter results' })).getByRole('button', { name });
  const back = () => user.click(screen.getByRole('button', { name: 'Back' }));
  const results = () => screen.findByRole('heading', { level: 2, name: 'Songs' });
  /** Both requests have been answered. */
  const loaded = async () => {
    await screen.findByRole('group', { name: 'Filter results' });
    await waitFor(() => expect(main().querySelector('.animate-pulse')).toBeNull());
  };

  describe('results', () => {
    it('show the top result, then stations, songs, artists and releases', async () => {
      server();
      renderAt('/search?q=deep');
      await loaded();
      await waitFor(() => expect(headings()).toEqual(['Top result', 'Stations', 'Songs', 'Artists', 'Releases']));
      expect(section('Top result').getByRole('link', { name: 'Deep' })).toHaveAttribute('href', '/station/st1');
      expect(section('Stations').getAllByRole('link').map((a) => a.textContent)).toEqual(['Deep', 'Bunker']);
      expect(section('Artists').getByRole('link', { name: 'Oxia' })).toHaveAttribute('href', '/artist/a1');
      expect(section('Releases').getByRole('link', { name: 'Deep Album' })).toHaveAttribute('href', '/release/r1');
    });

    it('have the same places when no station matches', async () => {
      server({ ...all, stations: [] });
      renderAt('/search?q=deep');
      await loaded();
      await waitFor(() => expect(headings()).toEqual(['Top result', 'Stations', 'Songs', 'Artists', 'Releases']));
      expect(section('Stations').getByText('No stations match.')).toBeInTheDocument();
      expect(section('Songs').getAllByRole('listitem')[0]).toHaveTextContent('Title s0');
      // The best of the rest: an artist, release or song with the best rank.
      expect(section('Top result').getByRole('link', { name: 'Deep Album' })).toHaveAttribute('href', '/release/r1');
    });

    it('say so when nothing matches', async () => {
      server({ stations: [] });
      renderAt('/search?q=nothing');
      expect(await screen.findByText('No results for “nothing”')).toBeInTheDocument();
      expect(screen.queryByRole('heading', { name: 'Top result' })).not.toBeInTheDocument();
    });

    it('never have a banned song on top, and mark it in the list', async () => {
      server({ tracks: [song('s0', { match_rank: 0, banned: true }), song('s1', { match_rank: 1 })] });
      renderAt('/search?q=title');
      await loaded();
      await waitFor(() => expect(section('Top result').getByText('Title s1')).toBeInTheDocument());
      const [first, second] = section('Songs').getAllByRole('listitem');
      expect(first).toHaveTextContent('Never plays');
      // Banned from the menu, it goes from the top.
      await user.click(within(second).getByRole('button', { name: 'More for Title s1' }));
      await user.click(screen.getByRole('menuitem', { name: 'Never play' }));
      expect(section('Top result').getByText('No top result.')).toBeInTheDocument();
    });

    it('are announced once they stand still, not at every letter', async () => {
      server();
      renderAt('/search');
      await screen.findByRole('heading', { name: 'Browse genres' });
      const said: string[] = [];
      const listen = () => {
        const text = main().querySelector('p[role="status"]')?.textContent;
        if (text && text !== said.at(-1)) said.push(text);
      };
      new MutationObserver(listen).observe(main(), { childList: true, characterData: true, subtree: true });
      await user.type(box(), 'dee');
      await act(() => new Promise((r) => setTimeout(r, 350))); // a pause while typing
      await user.type(box(), 'p');
      await waitFor(() => expect(said).toEqual(['2 stations, 9 songs, 1 artist, 1 release for “deep”']), { timeout: 3000 });
      await user.click(filter('Artists'));
      await waitFor(() => expect(said.at(-1)).toBe('1 artist for “deep”'), { timeout: 3000 });
    });
  });

  describe('two requests', () => {
    it('songs show in their place while the stations are slow, and the top result waits', async () => {
      const slow = later();
      server(all, { 'GET /api/search/stations': slow.handler(() => ({ query: 'deep', results: all.stations })) });
      renderAt('/search?q=deep');
      await results();
      await waitFor(() => expect(section('Songs').getAllByRole('listitem')).toHaveLength(6));
      expect(headings()).toEqual(['Top result', 'Stations', 'Songs', 'Artists', 'Releases']);
      expect(section('Top result').queryByRole('link')).not.toBeInTheDocument();
      const songsBefore = section('Songs').getAllByRole('listitem');
      await slow.answer();
      expect(section('Top result').getByRole('link', { name: 'Deep' })).toBeInTheDocument();
      expect(section('Songs').getAllByRole('listitem')).toEqual(songsBefore);
      expect(headings()).toEqual(['Top result', 'Stations', 'Songs', 'Artists', 'Releases']);
    });

    it('stations show while the library is slow, and the top result waits', async () => {
      const slow = later();
      const tracks = [song('s0', { title: 'Deeper', match_rank: 0 })];
      server({ stations: [hit('st1', 'So Deep')] }, { 'GET /api/search': slow.handler(() => ({ tracks, artists: [], releases: [] })) });
      renderAt('/search?q=deep');
      expect(await screen.findByRole('link', { name: 'So Deep' })).toBeInTheDocument();
      expect(section('Top result').queryByRole('link')).not.toBeInTheDocument();
      await slow.answer();
      expect(section('Top result').getByRole('button', { name: 'Play Deeper by Oxia' })).toBeInTheDocument();
    });

    it('nothing of an old text shows for a new one', async () => {
      const slow = later();
      server({}, {
        'GET /api/search': (b, url) => (url.searchParams.get('q') === 'one' ? { tracks: [song('s1', { title: 'One', match_rank: 0 })] } : slow.handler(() => ({ tracks: [song('s2', { title: 'Two', match_rank: 0 })] }))(b, url)),
        'GET /api/search/stations': () => ({ results: [] }),
      });
      renderAt('/search?q=one');
      await waitFor(() => expect(section('Top result').getByText('One')).toBeInTheDocument());
      await type('two');
      await waitFor(() => expect(within(main()).queryByText('One')).not.toBeInTheDocument());
      expect(headings()).toEqual(['Top result', 'Stations', 'Songs']); // the places stay
      await slow.answer();
      expect(section('Top result').getByText('Two')).toBeInTheDocument();
    });

    it('an answer for an old text that comes late stays out', async () => {
      const first = later();
      server({}, {
        'GET /api/search': (b, url) => (url.searchParams.get('q') === 'one' ? first.handler(() => ({ tracks: [song('s1', { title: 'One', match_rank: 0 })] }))(b, url) : { tracks: [song('s2', { title: 'Two', match_rank: 0 })] }),
      });
      renderAt('/search?q=one');
      await screen.findByRole('group', { name: 'Filter results' });
      await type('two');
      await waitFor(() => expect(section('Top result').getByText('Two')).toBeInTheDocument());
      await first.answer();
      expect(within(main()).queryByText('One')).not.toBeInTheDocument();
      expect(section('Top result').getByText('Two')).toBeInTheDocument();
    });

    it('one that fails leaves what the other found, and can be asked again', async () => {
      let down = true;
      server(all, {
        'GET /api/search/stations': () => {
          if (down) throw 500;
          return { results: all.stations };
        },
      });
      renderAt('/search?q=deep');
      await loaded();
      expect(await section('Stations').findByText('Could not load stations')).toBeInTheDocument();
      expect(section('Songs').getAllByRole('listitem')).toHaveLength(6);
      expect(section('Top result').getByRole('link', { name: 'Deep Album' })).toBeInTheDocument();
      down = false;
      await user.click(section('Stations').getByRole('button', { name: 'Try again' }));
      await waitFor(() => expect(section('Top result').getByRole('link', { name: 'Deep' })).toBeInTheDocument());
    });

    it('stations show when the library fails, also when none matches', async () => {
      server(all, {
        'GET /api/search': () => {
          throw 500;
        },
      });
      renderAt('/search?q=deep');
      await loaded();
      expect(await section('Songs').findByText('Could not load songs, artists and releases')).toBeInTheDocument();
      expect(section('Top result').getByRole('link', { name: 'Deep' })).toBeInTheDocument();
      expect(screen.queryByText(/^No results/)).not.toBeInTheDocument();
      await user.click(filter('Artists'));
      expect(screen.getByText('Could not load songs, artists and releases')).toBeInTheDocument();
      expect(screen.queryByText(/^No artists/)).not.toBeInTheDocument();
    });
  });

  describe('playing from the results', () => {
    const play = async (name: string, where: string) => user.click(await section(where).findByRole('button', { name }));
    const hear = () => {
      const heard: (string | undefined)[] = [];
      while (playing() && heard.length < 20) {
        heard.push(now());
        at(40);
        finish();
      }
      return heard;
    };

    it.each([
      ['Releases', 'Play Deep Album', ['x0', 'x1', 'x2'], ['release', 'r1'], '/api/releases/r1'],
      ['Artists', 'Play songs by Oxia', ['o0', 'o1', 'p0', 'p1'], ['artist', 'a1'], '/api/artists/a1'],
    ])('%s: the songs are read when the user presses play', async (where, button, ids, from, path) => {
      const { calls, listens } = server();
      renderAt('/search?q=deep');
      await loaded();
      await settle();
      expect(calls.filter((c) => /^\/api\/(releases|artists)\//.test(c.path))).toEqual([]);
      await play(button, where);
      await waitFor(() => expect(now()).toBe(ids[0]));
      expect(calls.filter((c) => /^\/api\/(releases|artists)\//.test(c.path)).map((c) => c.path)).toEqual([path]);
      await play(button.replace('Play', 'Pause'), where);
      expect(playing()).toBeUndefined();
      await play(button, where);
      expect(hear()).toEqual(ids);
      await waitFor(() => expect(listens()).toHaveLength(ids.length));
      for (const l of listens()) expect(l.slice(1)).toEqual(from);
    });

    it('a station and a song, by itself', async () => {
      const { listens } = server();
      renderAt('/search?q=deep');
      await loaded();
      await play('Play Deep', 'Stations');
      await waitFor(() => expect(now()).toBe('b0'));
      at(5);
      await play('Play Title s1 by Oxia', 'Songs');
      expect(hear()).toEqual(['s1']);
      await waitFor(() => expect(listens()).toEqual([['b0', 'station', 'st1'], ['s1', 'search', undefined]]));
    });

    it.each<[string, Answer, string, string, string]>([
      ['station', { stations: [hit('st1', 'Deep')] }, 'Play Deep', 'b0', '/station/st1'],
      ['artist', { artists: [{ ...oxia, match_rank: 0 }] }, 'Play songs by Oxia', 'o0', '/artist/a1'],
      ['release', { releases: [releaseHit('r1', 'Deep Album', 0)] }, 'Play Deep Album', 'x0', '/release/r1'],
      ['song', { tracks: [song('s0', { match_rank: 0, release_id: 'r1', album: 'Deep Album' })] }, 'Play Title s0 by Oxia', 's0', '/release/r1'],
    ])('a %s as the top result can be played and opened', async (_kind, answer, button, id, href) => {
      server(answer);
      renderAt('/search?q=deep');
      await loaded();
      await play(button, 'Top result');
      await waitFor(() => expect(now()).toBe(id));
      expect(section('Top result').getAllByRole('link').map((a) => a.getAttribute('href'))).toContain(href);
      expect(main().querySelector('a a, a button, button a, button button')).toBeNull();
    });

    it('the keyboard reaches play, open and menu of each result by itself', async () => {
      server();
      renderAt('/search?q=deep');
      await loaded();
      await waitFor(() => expect(headings()).toHaveLength(5));
      const stops: string[] = [];
      (await section('Top result').findByRole('link', { name: 'Deep' })).focus();
      for (let i = 0; i < 60 && main().contains(document.activeElement); i++) {
        const el = document.activeElement!;
        stops.push(`${el.tagName} ${el.getAttribute('aria-label') ?? el.textContent}`);
        await user.tab();
      }
      expect(stops.slice(0, 6)).toEqual(['A Deep', 'BUTTON Play Deep', 'A Deep', 'BUTTON Play Deep', 'A Bunker', 'BUTTON Play Bunker']);
      expect(stops.slice(6, 10)).toEqual(['BUTTON Play Title s0 by Oxia', 'A Oxia', 'A Deep Album', 'BUTTON More for Title s0']);
      expect(stops.slice(-4)).toEqual(['A Oxia', 'BUTTON Play songs by Oxia', 'A Deep Album', 'BUTTON Play Deep Album']);
      section('Releases').getByRole('button', { name: 'Play Deep Album' }).focus();
      await user.keyboard('{Enter}');
      await waitFor(() => expect(now()).toBe('x0'));
      expect(screen.getByRole('heading', { name: 'Top result' })).toBeInTheDocument(); // still here
      section('Releases').getByRole('link', { name: 'Deep Album' }).focus();
      await user.keyboard('{Enter}');
      expect(await screen.findByRole('heading', { level: 1, name: 'Deep Album' })).toBeInTheDocument();
    });

    it('songs that come late do not replace what was started meanwhile', async () => {
      const slow = later();
      server(all, { 'GET /api/releases/{id}': slow.handler(() => release), 'GET /api/artists/{id}': slow.handler(() => artistPage) });
      renderAt('/search?q=deep');
      await loaded();
      await play('Play Deep Album', 'Releases');
      await play('Play songs by Oxia', 'Artists');
      await play('Play Title s1 by Oxia', 'Songs');
      expect(now()).toBe('s1');
      await slow.answer();
      expect(now()).toBe('s1');
      expect(within(bar()).getByRole('link', { name: 'Search: deep' })).toBeInTheDocument();
    });

    it('says so when a release is gone, and what plays goes on', async () => {
      server(all, {
        'GET /api/releases/{id}': () => {
          throw 404;
        },
      });
      renderAt('/search?q=deep');
      await loaded();
      await play('Play Title s1 by Oxia', 'Songs');
      await play('Play Deep Album', 'Releases');
      expect(await within(main()).findByRole('alert')).toBeInTheDocument();
      expect(now()).toBe('s1');
    });

    it('leaves out banned songs of an artist', async () => {
      server(all, { 'GET /api/artists/{id}': () => ({ ...artistPage, releases: [{ id: 'r9', title: 'First', songs: [song('o0', { banned: true }), song('o1')] }] }) });
      renderAt('/search?q=deep');
      await loaded();
      await play('Play songs by Oxia', 'Artists');
      await waitFor(() => expect(now()).toBe('o1'));
    });

    it('does not draw the songs again while one plays on or is queued', async () => {
      server({ tracks: songs('s', 20).map((s) => ({ ...s, match_rank: 1 })) });
      renderAt('/search?q=title&type=songs');
      await waitFor(() => expect(within(main()).getAllByRole('listitem')).toHaveLength(20));
      await user.click(within(main()).getByRole('button', { name: 'Play Title s1 by Oxia' }));
      at(1);
      const before = drawn.songs;
      for (let s = 2; s < 12; s++) at(s);
      await user.click(within(main()).getByRole('button', { name: 'More for Title s5' }));
      await user.click(screen.getByRole('menuitem', { name: 'Add to queue' }));
      expect(drawn.songs - before).toBeLessThan(20); // the player's own
    });
  });

  describe('filters', () => {
    const many: Answer = {
      tracks: songs('s', 20).map((s) => ({ ...s, match_rank: 1 })),
      artists: Array.from({ length: 20 }, (_, i) => ({ id: `ar${i}`, name: `Artist ${i}`, song_count: 2, match_rank: 1 })),
      releases: Array.from({ length: 20 }, (_, i) => releaseHit(`re${i}`, `Release ${i}`, 1)),
      stations: Array.from({ length: 10 }, (_, i) => hit(`st${i}`, `Station ${i}`)),
    };

    it('are toggle buttons for every kind, and show all of it', async () => {
      server(many);
      renderAt('/search?q=title');
      await loaded();
      await waitFor(() => expect(headings()).toHaveLength(5));
      const buttons = within(screen.getByRole('group', { name: 'Filter results' })).getAllByRole('button');
      expect(buttons.map((b) => [b.textContent, b.getAttribute('aria-pressed')])).toEqual([['All', 'true'], ['Stations', 'false'], ['Songs', 'false'], ['Your playlists', 'false'], ['Artists', 'false'], ['Releases', 'false']]);
      for (const [kind, name, n] of [['Stations', /^Station \d/, 10], ['Artists', /^Artist \d/, 20], ['Releases', /^Release \d/, 20]] as const) {
        await user.click(filter(kind));
        expect(headings()).toEqual([kind]);
        expect(filter(kind)).toHaveAttribute('aria-pressed', 'true');
        expect(filter('All')).toHaveAttribute('aria-pressed', 'false');
        expect(within(main()).getAllByRole('link', { name })).toHaveLength(n);
      }
      await user.click(filter('Songs'));
      expect(within(main()).getAllByRole('listitem')).toHaveLength(20);
      await user.click(filter('Songs')); // pressed again: off
      expect(filter('All')).toHaveAttribute('aria-pressed', 'true');
      expect(headings()).toHaveLength(5);
    });

    it('are in the address: back and forward go through them', async () => {
      server(many);
      renderAt('/search?q=title');
      await loaded();
      await user.click(filter('Artists'));
      await user.click(filter('Releases'));
      await back();
      expect(filter('Artists')).toHaveAttribute('aria-pressed', 'true');
      await back();
      expect(filter('All')).toHaveAttribute('aria-pressed', 'true');
      await user.click(screen.getByRole('button', { name: 'Forward' }));
      expect(headings()).toEqual(['Artists']);
      expect(box()).toHaveValue('title');
    });

    it('ignore one that does not exist', async () => {
      server(many);
      renderAt('/search?q=title&type=genres');
      await loaded();
      expect(filter('All')).toHaveAttribute('aria-pressed', 'true');
    });

    it('stay for another text, say when it has none of that kind, and go when the text is cleared', async () => {
      server({ deep: all, dee: { ...all, artists: [] } });
      renderAt('/search?q=deep');
      await loaded();
      await user.click(filter('Artists'));
      await user.type(box(), '{Backspace}');
      expect(await screen.findByText('No artists match “dee”')).toBeInTheDocument();
      expect(filter('Artists')).toHaveAttribute('aria-pressed', 'true');
      await user.click(screen.getByRole('button', { name: 'Clear search' }));
      expect(box()).toHaveFocus();
      await screen.findByRole('heading', { name: 'Browse genres' });
      await user.type(box(), 'deep');
      await loaded();
      expect(filter('All')).toHaveAttribute('aria-pressed', 'true');
    });

    it('are still there after going to a release and back, with the text and the scroll position', async () => {
      const { asked } = server(many);
      renderAt('/search?q=title');
      await loaded();
      await user.click(filter('Releases'));
      main().scrollTop = 640;
      fireEvent.scroll(main());
      await user.click(within(main()).getByRole('link', { name: 'Release 7' }));
      await screen.findByRole('heading', { level: 1, name: 'Deep Album' });
      expect(main().scrollTop).toBe(0);
      await back();
      expect(headings()).toEqual(['Releases']);
      expect(box()).toHaveValue('title');
      expect(box()).not.toHaveFocus(); // it would open the keyboard of a phone
      expect(main().scrollTop).toBe(640);
      expect(new Set(asked('/api/search'))).toEqual(new Set(['title']));
      // Forward is where it was too, and a link starts at the top.
      await user.click(screen.getByRole('button', { name: 'Forward' }));
      await screen.findByRole('heading', { level: 1 });
      expect(main().scrollTop).toBe(0);
    });
  });

  describe('recent searches', () => {
    const KEY = 'ownwave.searches.u1';
    const stored = () => JSON.parse(localStorage.getItem(KEY) ?? '[]') as string[];
    const recent = () => section('Recent searches').queryAllByRole('link').map((a) => a.textContent);
    const search = () => user.click(screen.getAllByRole('link', { name: 'Search' })[0]);

    it('are what the user pressed Enter or a result for, not every pause', async () => {
      const { asked } = server();
      renderAt('/search');
      await screen.findByRole('heading', { name: 'Browse genres' });
      expect(screen.queryByRole('heading', { name: 'Recent searches' })).not.toBeInTheDocument();
      await user.type(box(), 'daft');
      await loaded();
      await user.type(box(), ' punk');
      await waitFor(() => expect(asked('/api/search')).toEqual(['daft', 'daft punk']));
      expect(stored()).toEqual([]);
      await user.click(await section('Songs').findByRole('button', { name: 'Play Title s1 by Oxia' }));
      expect(stored()).toEqual(['daft punk']);
      await user.click(filter('Artists')); // that is no result
      await type('oxia');
      await user.type(box(), '{Enter}');
      expect(stored()).toEqual(['oxia', 'daft punk']);
      await type('Daft  PUNK');
      await user.type(box(), '{Enter}');
      expect(stored()).toEqual(['Daft PUNK', 'oxia']);
      await type('x');
      await user.type(box(), '{Enter}'); // too short to search for
      await search();
      expect(recent()).toEqual(['Daft PUNK', 'oxia']);
    });

    it('count when a result is opened', async () => {
      server();
      renderAt('/search?q=deep');
      await loaded();
      await user.click(await section('Releases').findByRole('link', { name: 'Deep Album' }));
      await screen.findByRole('heading', { level: 1, name: 'Deep Album' });
      expect(stored()).toEqual(['deep']);
    });

    it('search again, and back is the empty page', async () => {
      localStorage.setItem(KEY, JSON.stringify(['oxia', 'deep & dark']));
      server();
      renderAt('/search');
      await user.click(await screen.findByRole('link', { name: 'deep & dark' }));
      await loaded();
      expect(box()).toHaveValue('deep & dark');
      expect(stored()).toEqual(['deep & dark', 'oxia']);
      await back();
      expect(await screen.findByRole('heading', { name: 'Recent searches' })).toBeInTheDocument();
      expect(box()).toHaveValue('');
      expect(recent()).toEqual(['deep & dark', 'oxia']);
    });

    it('can be removed one by one with the keyboard, or all', async () => {
      localStorage.setItem(KEY, JSON.stringify(['one', 'two', 'three']));
      server();
      renderAt('/search');
      const remove = (text: string) => screen.getByRole('button', { name: `Remove “${text}” from recent searches` });
      await screen.findByRole('heading', { name: 'Recent searches' });
      remove('two').focus();
      await user.keyboard('{Enter}');
      expect(stored()).toEqual(['one', 'three']);
      expect(remove('three')).toHaveFocus();
      await user.keyboard('{Enter}');
      expect(remove('one')).toHaveFocus();
      await user.keyboard('{Enter}');
      expect(screen.queryByRole('heading', { name: 'Recent searches' })).not.toBeInTheDocument();
      expect(box()).toHaveFocus();
      expect(localStorage.getItem(KEY)).toBeNull();
      cleanup();
      localStorage.setItem(KEY, JSON.stringify(['one', 'two']));
      renderAt('/search');
      await user.click(await screen.findByRole('button', { name: 'Clear all recent searches' }));
      expect(localStorage.getItem(KEY)).toBeNull();
      expect(box()).toHaveFocus();
    });

    it('are for one user, and gone after signing out', async () => {
      localStorage.setItem(KEY, JSON.stringify(['mine']));
      localStorage.setItem('ownwave.searches.u2', JSON.stringify(['theirs']));
      let me = admin;
      const { calls } = server(all, { 'GET /api/me': () => me });
      renderAt('/search?q=deep');
      await loaded();
      await user.click(screen.getByRole('button', { name: 'Account: felix' }));
      await user.click(screen.getByRole('menuitem', { name: 'Log out' }));
      await waitFor(() => expect(calls.some((c) => c.path === '/api/logout')).toBe(true));
      await settle();
      expect(localStorage.getItem(KEY)).toBeNull();
      // The page can still be there. What is pressed now is not kept.
      const row = screen.queryAllByRole('button', { name: 'Play Title s1 by Oxia' })[0];
      if (row) await user.click(row);
      expect(localStorage.getItem(KEY)).toBeNull();
      cleanup();
      me = { ...admin, id: 'u2', username: 'sam' };
      renderAt('/search');
      await screen.findByRole('heading', { name: 'Recent searches' });
      expect(recent()).toEqual(['theirs']);
    });

    it('do without storage', async () => {
      vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
        throw new DOMException('no', 'SecurityError');
      });
      vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
        throw new DOMException('no', 'SecurityError');
      });
      server();
      renderAt('/search?q=deep');
      await loaded();
      await user.type(box(), '{Enter}');
      await user.click(await section('Songs').findByRole('button', { name: 'Play Title s1 by Oxia' }));
      expect(now()).toBe('s1');
    });
  });
});
