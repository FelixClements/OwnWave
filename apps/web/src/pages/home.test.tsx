import { act, cleanup, fireEvent, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { Home, HomeItem, Listen, PlaylistItem, Station, StationSuggestion } from '@/api/types';
import { hideMessage } from '@/lib/message';
import { TestAudio, admin, at, bar, finish, genreStation, main, now, oxia, playing, playlist, renderAt, settle, signedIn, song, songs, station, type Handler } from '@/test-app';
import { FakePlaylists } from '@/test-playlist';

const listener = { ...admin, id: 'u2', username: 'lena', is_admin: false };
const own: Station = { ...station, id: 'o1', name: 'Evening', shared: false, genres: [], track_count: 25 };
const other: Station = { ...own, id: 'o2', name: 'Morning', track_count: 12 };
const daily = (id: string, name: string, type: string, genres: string[] = []): Station => ({ ...own, id, name, genres, enhance: true, track_count: 50, made_for_you: { type, date: '2026-12-29' } });
const mix = daily('d1', 'Techno daily mix', 'daily_mix', ['techno']);
const rediscover = daily('d2', 'Rediscover', 'rediscover');
const artistStation: Station = { ...own, id: 'as1', name: 'Virtua', artist: { id: 'v1', name: 'Virtua' }, similar_songs: true, track_count: 40 };

const st = (s: Station, extra: Partial<HomeItem> = {}): HomeItem => ({ type: 'station', id: s.id, title: s.name, station: s, ...extra });
const techno: HomeItem = st(genreStation, { genre: { id: 'techno', name: 'Techno' } });
const release: HomeItem = { type: 'release', id: 'r1', title: 'Deep EP', album_artist: 'Oxia', song_count: 3 };
const spotify: HomeItem = { type: 'playlist', id: 'p1', title: 'Techno Bunker', song_count: 2, has_cover: false };
const mine: HomeItem = { type: 'personal_playlist', id: 'm1', title: 'Mix', song_count: 2, version: '0-2' };
const artist: HomeItem = { type: 'artist', id: 'a1', title: 'Oxia', song_count: 8 };
const virtua: HomeItem = { type: 'try_artist_station', id: 'v1', title: 'Virtua', song_count: 9 };
const mixItem = st(mix, { genre: { id: 'techno', name: 'Techno' }, artists: [oxia, { id: 'a2', name: 'Kabes' }] });

const TITLES: Record<string, string> = {
  jump_back_in: 'Jump back in',
  made_for_you: 'Made for you',
  your_stations: 'Your stations',
  stations_to_try: 'Stations to try',
  new_in_library: 'New in your library',
  genre_stations: 'Genre stations',
};
const home = (sections: Record<string, HomeItem[]>, new_user = false): Home => ({
  new_user,
  sections: Object.entries(sections).map(([type, items]) => ({ type, title: TITLES[type] ?? type, items })),
});
const full = () =>
  home({
    jump_back_in: [st(own), release, spotify, mine, artist],
    made_for_you: [mixItem, st(rediscover, { artists: [oxia] })],
    your_stations: [st(own), st(station)],
    stations_to_try: [virtua],
    new_in_library: [{ ...release, id: 'r2', title: 'Fresh LP' }],
    genre_stations: [techno],
  });

const item = (id: string, extra: Partial<PlaylistItem> = {}): PlaylistItem => ({
  spotify_track_id: `sp-${id}`,
  title: `Title ${id}`,
  artists: ['Oxia'],
  track_id: id,
  hidden: false,
  manual: false,
  first_seen_at: '2026-01-01T00:00:00Z',
  last_seen_at: '2026-12-01T00:00:00Z',
  ...extra,
});
const missing = (text: string) => () => {
  throw { status: 404, text };
};
/** An answer that comes when the test says so. */
function later<T>(make: () => T) {
  const waiting: (() => void)[] = [];
  return {
    handler: () => new Promise<T>((resolve) => waiting.push(() => resolve(make()))),
    count: () => waiting.length,
    come: () => act(async () => waiting.splice(0).forEach((f) => f())),
  };
}

describe('Home', () => {
  let user: ReturnType<typeof userEvent.setup>;
  /** What the server says now. */
  let answer: Home;
  let stations: Station[];
  let playlists: FakePlaylists;
  beforeEach(() => {
    localStorage.clear();
    TestAudio.all = [];
    answer = full();
    stations = [own, other, station, genreStation, mix, rediscover];
    playlists = new FakePlaylists().make('m1', 'Mix', ['m-a', 'm-b']);
    vi.stubGlobal('Audio', TestAudio);
    vi.stubGlobal('IntersectionObserver', class { observe() {} disconnect() {} });
    act(hideMessage);
    user = userEvent.setup();
  });
  afterEach(() => {
    cleanup();
    vi.useRealTimers();
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
  });

  function server(extra: Record<string, Handler> = {}) {
    const idOf = (url: URL) => url.pathname.split('/')[3];
    return signedIn({
      ...playlists.routes(),
      'GET /api/me': () => listener,
      'GET /api/home': () => answer,
      'GET /api/stations': () => ({ stations }),
      'POST /api/stations': () => {
        if (!stations.some((s) => s.id === 'as1')) stations = [...stations, artistStation];
        return artistStation;
      },
      'GET /api/stations/{id}': (_b, url) => stations.find((s) => s.id === idOf(url)) ?? missing('station not found')(),
      'DELETE /api/stations/{id}': (_b, url) => void (stations = stations.filter((s) => s.id !== idOf(url))),
      'GET /api/stations/{id}/queue': (_b, url) =>
        stations.some((s) => s.id === idOf(url)) ? { queue: songs(`${idOf(url)}-`, 3).map((s, position) => ({ ...s, position })) } : missing('station not found')(),
      'GET /api/stations/{id}/hidden-tracks': () => ({ tracks: [] }),
      'GET /api/releases/{id}': (_b, url) => ({ id: idOf(url), title: 'Deep EP', album_artist: 'Oxia', is_compilation: false, song_count: 3, duration_seconds: 963, songs: songs(`${idOf(url)}-`, 3) }),
      'GET /api/artists/{id}': (_b, url) => ({
        ...(idOf(url) === 'v1' ? { id: 'v1', name: 'Virtua' } : oxia),
        song_count: 2,
        main_genres: [],
        releases: [{ id: 'r1', title: 'Deep EP', songs: songs(`${idOf(url)}-`, 2) }],
        station: idOf(url) === 'v1' ? stations.find((s) => s.id === 'as1') : undefined,
      }),
      'GET /api/playlists/{id}': (_b, url) => {
        const all = [item('p-0'), item('p-x', { track_id: undefined }), item('p-1')];
        return { playlist, items: url.searchParams.get('items') === 'matched' ? all.filter((i) => i.track_id) : all };
      },
      'GET /api/feedback': () => ({ tracks: [], total: 0 }),
      'POST /api/listens': () => undefined,
      'POST /api/tracks/{id}/played': () => undefined,
      ...extra,
    });
  }
  type Calls = ReturnType<typeof server>;
  const asked = (calls: Calls, path: string, method = 'GET') => calls.filter((c) => c.method === method && c.path === path).length;

  const section = async (name: string) => within(await screen.findByRole('main')).findByRole('region', { name });
  const inSection = async (name: string) => within(await section(name));
  const card = async (where: string, name: string) => (await inSection(where)).getByRole('link', { name }).closest<HTMLElement>('.group')!;
  const press = async (where: string, name: string | RegExp) => user.click((await inSection(where)).getByRole('button', { name }));
  const headings = (level: number) => within(main()).queryAllByRole('heading', { level }).map((h) => h.textContent);
  /** The names of the cards of a section, in the order of the page. */
  const cards = async (name: string) => [...(await section(name)).querySelectorAll('.group a:first-of-type')].map((a) => a.textContent);
  const nav = (name: string) => user.click(within(screen.getByRole('complementary', { name: 'Sidebar' })).getByRole('link', { name }));

  describe('shows what the server says', () => {
    it('sections and items in its order, with its titles, from one request', async () => {
      const calls = server();
      renderAt('/', 30_000);
      await section('Genre stations');
      expect(headings(1)).toEqual([expect.stringMatching(/^Good /)]);
      expect(headings(2)).toEqual(['Jump back in', 'Made for you', 'Your stations', 'Stations to try', 'New in your library', 'Genre stations']);
      expect(await cards('Jump back in')).toEqual(['Evening', 'Deep EP', 'Techno Bunker', 'Mix', 'Oxia']);
      expect(await cards('Your stations')).toEqual(['Evening', 'Bunker Techno']);
      await settle();
      const shell = ['/api/setup/status', '/api/me', '/api/stations', '/api/playlists']; // also asked on every other page
      expect(calls.map((c) => c.path).filter((p) => !shell.includes(p))).toEqual(['/api/home']);
    });

    it('titles that it changes, and an order that it changes', async () => {
      answer = { new_user: false, sections: [{ type: 'genre_stations', title: 'Genres', items: [techno] }, { type: 'jump_back_in', title: 'Go on', items: [release] }] };
      server();
      renderAt('/');
      await section('Genres');
      expect(headings(2)).toEqual(['Genres', 'Go on']);
    });

    it('without sections and items it does not know, or that miss what they need', async () => {
      answer = home({
        podcasts: [st(own)],
        your_stations: [{ type: 'moon', id: 'x', title: 'Moon' }, { type: 'station', id: 'x', title: 'No station' }, st(own), { type: 'release', title: 'No id' }],
        new_in_library: [{ type: 'moon', title: 'Only this' }],
        genre_stations: [techno],
      });
      server();
      renderAt('/');
      expect(await cards('Your stations')).toEqual(['Evening']);
      expect(headings(2)).toEqual(['Your stations', 'Genre stations']);
      expect(main()).not.toHaveTextContent(/Moon|No station|No id|Only this|podcasts/);
      expect(screen.queryByRole('alert')).not.toBeInTheDocument();
    });

    it('cards that say what each thing is, and open its page', async () => {
      server();
      renderAt('/');
      const about = async (where: string, name: string) => {
        const c = await card(where, name);
        return [within(c).getByRole('link', { name }).getAttribute('href'), c.querySelector('[data-about]')!.textContent];
      };
      expect(await about('Jump back in', 'Evening')).toEqual(['/station/o1', 'Your station · 25 tracks']);
      expect(await about('Jump back in', 'Deep EP')).toEqual(['/release/r1', 'Oxia · 3 songs']);
      expect(await about('Jump back in', 'Techno Bunker')).toEqual(['/playlist/p1', 'Spotify playlist · 2 songs']);
      expect(await about('Jump back in', 'Mix')).toEqual(['/personal-playlist/m1', 'Your playlist · 2 songs']);
      expect(await about('Jump back in', 'Oxia')).toEqual(['/artist/a1', '8 songs']);
      expect(await about('Your stations', 'Bunker Techno')).toEqual(['/station/s1', 'Station · 40 tracks']);
      expect(await about('Genre stations', 'Techno')).toEqual(['/station/g1', 'Genre station · 30 tracks']);
    });

    it('the genre of a genre station that an admin gave another name', async () => {
      answer = home({ genre_stations: [st({ ...genreStation, name: 'Warehouse' }, { genre: { id: 'techno', name: 'Techno' } })] });
      server();
      renderAt('/');
      expect(await card('Genre stations', 'Warehouse')).toHaveTextContent('Techno · 30 tracks');
    });

    it('a link to all genre stations, which shows those', async () => {
      server();
      renderAt('/');
      await user.click((await inSection('Genre stations')).getByRole('link', { name: 'Show all genre stations' }));
      expect(await screen.findByRole('heading', { level: 1, name: 'Stations' })).toBeInTheDocument();
      expect(screen.getByRole('tab', { name: /Genres/ })).toHaveAttribute('aria-selected', 'true');
      expect(within(main()).getByRole('link', { name: 'Techno' })).toBeInTheDocument();
      expect(within(main()).queryByRole('link', { name: 'Evening' })).not.toBeInTheDocument();
      await user.click(screen.getByRole('tab', { name: /All/ }));
      expect(within(main()).getByRole('link', { name: 'Evening' })).toBeInTheDocument();
    });

    it('and a link to all stations', async () => {
      server();
      renderAt('/');
      expect((await inSection('Your stations')).getByRole('link', { name: 'Show all stations' })).toHaveAttribute('href', '/stations');
    });
  });

  describe('daily stations', () => {
    const art = async (name: string) => (await card('Made for you', name)).querySelector('[data-daily]');

    it('show their genre and artists, and Rediscover what it is', async () => {
      server();
      renderAt('/');
      expect(await art('Techno daily mix')).toHaveTextContent('Daily mixTechno');
      expect(await card('Made for you', 'Techno daily mix')).toHaveTextContent('Oxia, Kabes');
      expect(await art('Rediscover')).toHaveAttribute('data-daily', 'rediscover');
      expect(await card('Made for you', 'Rediscover')).toHaveTextContent('Songs you liked and have not heard for a while');
      // Other stations look like stations.
      expect((await card('Your stations', 'Evening')).querySelector('[data-daily]')).toBeNull();
    });

    it('can miss their artists or genre, and be of a type that is new', async () => {
      const later = daily('d3', 'Discover', 'discover_weekly');
      stations.push(later);
      answer = home({ made_for_you: [st(mix), st(later)] });
      server();
      renderAt('/');
      expect(await art('Techno daily mix')).toHaveTextContent('Daily mixTechno daily mix');
      expect(await card('Made for you', 'Techno daily mix')).toHaveTextContent('50 tracks, new every day');
      expect(await art('Discover')).toHaveTextContent('Discover');
      await press('Made for you', 'Play Discover');
      await waitFor(() => expect(now()).toBe('d3-0'));
    });

    it('have a page that offers no change, which the server would refuse', async () => {
      server();
      renderAt('/station/d1');
      const page = within(await screen.findByRole('main'));
      expect(await page.findByRole('heading', { level: 1, name: 'Techno daily mix' })).toBeInTheDocument();
      expect(page.getByText('Made for you')).toBeInTheDocument();
      expect(page.getByText('New every day')).toBeInTheDocument();
      expect(page.getByRole('button', { name: 'Play Techno daily mix' })).toBeInTheDocument();
      for (const name of [/edit station/i, /delete station/i, /enhance/i]) expect(page.queryByRole('button', { name })).toBeNull();
    });
  });

  describe('plays from a card', () => {
    /** What the listen of the playing song says it is from. */
    const from = async (calls: Calls) => {
      at(40);
      finish();
      await settle();
      const [listen] = (calls.filter((c) => c.path === '/api/listens').at(-1)!.body as { listens: Listen[] }).listens;
      return [listen.from_type, listen.from_id];
    };

    it.each([
      ['a station', 'Evening', 'Play Evening', 'o1-0', ['station', 'o1'], '/station/o1'],
      ['a release', 'Deep EP', 'Play Deep EP', 'r1-0', ['release', 'r1'], '/release/r1'],
      ['a Spotify playlist', 'Techno Bunker', 'Play Techno Bunker', 'p-0', ['playlist', 'p1'], '/playlist/p1'],
      ['a playlist of the user', 'Mix', 'Play Mix', 'm-a', ['personal_playlist', 'm1'], '/personal-playlist/m1'],
      ['an artist', 'Oxia', 'Play songs by Oxia', 'a1-0', ['artist', 'a1'], '/artist/a1'],
    ])('%s, and pauses it', async (_, name, label, first, reported, href) => {
      const calls = server();
      renderAt('/');
      await press('Jump back in', label);
      await waitFor(() => expect(now()).toBe(first));
      const pause = label.replace('Play', 'Pause');
      expect((await inSection('Jump back in')).getByRole('link', { name })).toHaveClass('text-accent');
      expect(within(bar()).getAllByRole('link', { name })[0]).toHaveAttribute('href', href);
      await press('Jump back in', pause);
      expect(playing()).toBeUndefined();
      await press('Jump back in', label);
      expect(now()).toBe(first);
      expect(await from(calls)).toEqual(reported);
    });

    it('only the songs of a Spotify playlist that are there, in one request', async () => {
      const calls = server();
      renderAt('/');
      await press('Jump back in', 'Play Techno Bunker');
      await waitFor(() => expect(now()).toBe('p-0'));
      expect(calls.filter((c) => c.path === '/api/playlists/p1').map((c) => c.search)).toEqual(['?items=matched']);
      finish();
      expect(now()).toBe('p-1');
    });

    it('the first part of a long playlist', async () => {
      playlists.make('m1', 'Mix', Array.from({ length: 900 }, (_, i) => `m${i}`));
      const calls = server();
      renderAt('/');
      await press('Jump back in', 'Play Mix');
      await waitFor(() => expect(now()).toBe('m0'));
      expect(asked(calls, '/api/personal-playlists/m1')).toBe(1);
    });

    it('and the same station shows as playing wherever it is', async () => {
      server();
      renderAt('/');
      await press('Jump back in', 'Play Evening');
      await waitFor(() => expect(now()).toBe('o1-0'));
      expect(within(main()).getAllByRole('button', { name: 'Pause Evening' })).toHaveLength(2);
    });

    it.each([
      ['a station that was deleted', 'Your stations', 'Play Evening', { 'GET /api/stations/{id}/queue': missing('station not found') }, 'station not found'],
      ['a station with all songs banned', 'Your stations', 'Play Evening', { 'GET /api/stations/{id}/queue': () => ({ queue: [] }) }, 'This station has no songs right now'],
      ['a release that is gone', 'New in your library', 'Play Fresh LP', { 'GET /api/releases/{id}': missing('release not found') }, 'release not found'],
      ['a release with all songs banned', 'New in your library', 'Play Fresh LP', { 'GET /api/releases/{id}': () => ({ id: 'r2', title: 'Fresh LP', songs: [song('b1', { banned: true })] }) }, 'There is nothing to play here.'],
      ['a Spotify playlist that was deleted', 'Jump back in', 'Play Techno Bunker', { 'GET /api/playlists/{id}': missing('playlist not found') }, 'playlist not found'],
      ['an artist without songs', 'Jump back in', 'Play songs by Oxia', { 'GET /api/artists/{id}': () => ({ ...oxia, song_count: 0, main_genres: [], releases: [] }) }, 'There is nothing to play here.'],
    ] as [string, string, string, Record<string, Handler>, string][])('says what is wrong with %s', async (_, where, label, routes, text) => {
      server(routes);
      renderAt('/');
      await press(where, label);
      expect(await (await inSection(where)).findByRole('alert')).toHaveTextContent(text);
      expect(playing()).toBeUndefined();
    });

    it('says so when a playlist of the user was deleted on another device, or is empty', async () => {
      playlists.drop('m1');
      server();
      renderAt('/');
      await press('Jump back in', 'Play Mix');
      expect(await (await inSection('Jump back in')).findByRole('alert')).toHaveTextContent('playlist not found');
      playlists.make('m1', 'Mix');
      await press('Jump back in', 'Play Mix');
      await waitFor(() => expect(within(main()).getByRole('alert')).toHaveTextContent('There is nothing to play here.'));
    });
  });

  describe('stations to try', () => {
    const START = 'Start a station of Virtua';

    it('are made and played with one press, however often it is pressed', async () => {
      const slow = later(() => ((stations = [...stations, artistStation]), artistStation));
      const calls = server({ 'POST /api/stations': slow.handler });
      renderAt('/');
      expect(await card('Stations to try', 'Virtua')).toHaveTextContent('New station · 9 songs and similar ones');
      await press('Stations to try', START);
      await press('Stations to try', START);
      expect(await card('Stations to try', 'Virtua')).toHaveTextContent('Starting…');
      await slow.come();
      await waitFor(() => expect(now()).toBe('as1-0'));
      expect(calls.filter((c) => c.method === 'POST' && c.path === '/api/stations').map((c) => c.body)).toEqual([{ artist_id: 'v1' }]);
    });

    it('keep their card, with the focus, and it is the station then', async () => {
      const calls = server({
        'POST /api/stations': () => {
          stations = [...stations, artistStation];
          answer = { ...full(), sections: full().sections.filter((s) => s.type !== 'stations_to_try') };
          return artistStation;
        },
      });
      renderAt('/');
      const button = (await inSection('Stations to try')).getByRole('button', { name: START });
      button.focus();
      await user.keyboard('{Enter}');
      await waitFor(() => expect(now()).toBe('as1-0'));
      await waitFor(() => expect(asked(calls, '/api/home')).toBeGreaterThan(1));
      await settle();
      expect(button).toHaveFocus();
      expect(button).toHaveAccessibleName('Pause Virtua');
      const c = within(await card('Stations to try', 'Virtua'));
      expect(c.getByRole('link', { name: 'Go to your artist station' })).toHaveAttribute('href', '/station/as1');
      expect(c.getByRole('link', { name: 'Virtua' })).toHaveAttribute('href', '/artist/v1');
      await user.keyboard('{Enter}');
      expect(playing()).toBeUndefined();
      expect(asked(calls, '/api/stations', 'POST')).toBe(1);

      // The next visit has it no more.
      await nav('Playlists');
      await nav('Home');
      await section('Your stations');
      expect(within(main()).queryByRole('region', { name: 'Stations to try' })).not.toBeInTheDocument();
    });

    it('lead to the artist', async () => {
      server();
      renderAt('/');
      await user.click((await inSection('Stations to try')).getByRole('link', { name: 'Virtua' }));
      expect(await screen.findByRole('heading', { level: 1, name: 'Virtua' })).toBeInTheDocument();
    });

    it('say on the card why it did not work, and can be tried again', async () => {
      let fails = true;
      server({
        'POST /api/stations': () => {
          if (fails) throw { status: 400, text: 'no song in the library credits this artist' };
          stations = [...stations, artistStation];
          return artistStation;
        },
      });
      renderAt('/');
      await press('Stations to try', START);
      const c = within(await card('Stations to try', 'Virtua'));
      expect(await c.findByRole('alert')).toHaveTextContent('no song in the library credits this artist');
      fails = false;
      await press('Stations to try', START);
      await waitFor(() => expect(now()).toBe('as1-0'));
      expect(c.queryByRole('alert')).not.toBeInTheDocument();
    });

    it('give way to what was started meanwhile', async () => {
      const slow = later(() => ((stations = [...stations, artistStation]), artistStation));
      server({ 'POST /api/stations': slow.handler });
      renderAt('/');
      await press('Stations to try', START);
      await press('Your stations', 'Play Evening');
      await waitFor(() => expect(now()).toBe('o1-0'));
      await slow.come();
      await settle();
      expect(now()).toBe('o1-0');
      expect((await inSection('Stations to try')).getByRole('button', { name: 'Play Virtua' })).toBeInTheDocument();
    });

    it('play too when the user has left Home by then', async () => {
      const slow = later(() => ((stations = [...stations, artistStation]), artistStation));
      server({ 'POST /api/stations': slow.handler });
      renderAt('/');
      await press('Stations to try', START);
      await nav('Playlists');
      await slow.come();
      await waitFor(() => expect(now()).toBe('as1-0'));
    });
  });

  describe('when there is little', () => {
    const start = () => section('How to start');

    it('a new user can play a genre station, or find songs to like', async () => {
      answer = home({ your_stations: [st(station)], genre_stations: [techno] }, true);
      server();
      renderAt('/');
      const panel = within(await start());
      expect(panel.getByRole('heading', { level: 2, name: 'Start with a station' })).toBeInTheDocument();
      expect(panel.getByRole('link', { name: 'Find songs to like' })).toHaveAttribute('href', '/library?tab=tracks');
      // Before the sections, which are all there.
      expect(headings(2)).toEqual(['Start with a station', 'Your stations', 'Genre stations']);
      await user.click(panel.getByRole('button', { name: 'Play Techno' }));
      await waitFor(() => expect(now()).toBe('g1-0'));
      expect(panel.getByRole('button', { name: 'Pause Techno' })).toBeInTheDocument();
    });

    it('a new user without genre stations can play another one', async () => {
      answer = home({ your_stations: [st(station)] }, true);
      server();
      renderAt('/');
      const panel = await start();
      expect(within(panel).getByRole('button', { name: 'Play Bunker Techno' })).toBeInTheDocument();
      expect(panel).not.toHaveTextContent(/genre station/i);
    });

    it('a new user without any station gets to the library and to a new station, and hears who adds music', async () => {
      answer = home({}, true);
      stations = [];
      server();
      renderAt('/');
      const panel = within(await start());
      expect(panel.getByRole('heading', { name: 'No stations to show' })).toBeInTheDocument();
      expect(panel.getByRole('link', { name: 'Look through the library' })).toHaveAttribute('href', '/library?tab=tracks');
      expect(panel.queryByRole('link', { name: 'Scan your music' })).not.toBeInTheDocument();
      expect(panel.getByText(/an admin adds the music/)).toBeInTheDocument();
      await user.click(panel.getByRole('button', { name: 'Create a station' }));
      expect(await screen.findByRole('dialog', { name: 'New station' })).toBeInTheDocument();
    });

    it('an admin of an empty library gets to the scan', async () => {
      answer = home({}, true);
      stations = [];
      server({ 'GET /api/me': () => admin });
      renderAt('/');
      const panel = within(await start());
      expect(panel.getByRole('link', { name: 'Scan your music' })).toHaveAttribute('href', '/settings/library');
      expect(panel.queryByText(/an admin adds the music/)).not.toBeInTheDocument();
    });

    it('a user without stations who is not new keeps what they have first', async () => {
      answer = home({ jump_back_in: [release] });
      server();
      renderAt('/');
      const panel = within(await start());
      expect(headings(2)).toEqual(['Jump back in', 'No stations to show']);
      expect(panel.getByRole('button', { name: 'Create a station' })).toBeInTheDocument();
    });

    it('a user who is not new and has no sections is not told that they have nothing, and can try again', async () => {
      answer = home({});
      const calls = server();
      renderAt('/');
      const panel = within(await start());
      expect(panel.getByRole('heading', { name: 'Nothing to show right now' })).toBeInTheDocument();
      const before = asked(calls, '/api/home');
      answer = full();
      await user.click(panel.getByRole('button', { name: 'Try again' }));
      expect(asked(calls, '/api/home')).toBe(before + 1);
      expect(await section('Your stations')).toBeInTheDocument();
      expect(within(main()).queryByRole('region', { name: 'How to start' })).not.toBeInTheDocument();
    });

    it('a user with stations sees none of this', async () => {
      server();
      renderAt('/');
      await section('Your stations');
      expect(within(main()).queryByRole('region', { name: 'How to start' })).not.toBeInTheDocument();
    });
  });

  describe('suggested stations', () => {
    let suggested: StationSuggestion[];
    const routes = (): Record<string, Handler> => ({
      'GET /api/me': () => admin,
      'GET /api/admin/station-suggestions': () => ({ suggestions: suggested, min_tracks: 25 }),
      'POST /api/admin/station-suggestions/dismiss': (body) => {
        suggested = suggested.filter((s) => s.playlist_ids[0] !== (body as { playlist_ids: string[] }).playlist_ids[0]);
      },
    });
    beforeEach(() => {
      suggested = ['Peak Hour', 'Slow Hours'].map((name, i) => ({ name, playlist_ids: [`p${i}`], playlist_names: [name], track_count: 40 }));
    });

    it('are below the rest for an admin, who makes a station of one', async () => {
      const calls = server({ ...routes(), 'POST /api/stations': () => own });
      renderAt('/');
      await section('Suggested stations');
      expect(headings(2).at(-1)).toBe('Suggested stations');
      await press('Suggested stations', 'Create station Peak Hour');
      expect(await screen.findByRole('heading', { level: 1, name: 'Evening' })).toBeInTheDocument();
      expect(calls.find((c) => c.method === 'POST' && c.path === '/api/stations')!.body).toEqual({ name: 'Peak Hour', playlist_ids: ['p0'], genres: [] });
    });

    it('can be dismissed, and the focus goes on to the next', async () => {
      server(routes());
      renderAt('/');
      await press('Suggested stations', 'Dismiss Peak Hour');
      await waitFor(() => expect(within(main()).queryByText('Peak Hour')).not.toBeInTheDocument());
      expect(await (await inSection('Suggested stations')).findByRole('button', { name: 'Dismiss Slow Hours' })).toHaveFocus();
    });

    it('wait for the rest, so that they do not move', async () => {
      const slow = later(() => answer);
      server({ ...routes(), 'GET /api/home': slow.handler });
      renderAt('/');
      await screen.findByRole('main');
      await settle();
      expect(within(main()).queryByRole('region', { name: 'Suggested stations' })).not.toBeInTheDocument();
      await slow.come();
      expect(await section('Suggested stations')).toBeInTheDocument();
    });

    it('are no matter for other users', async () => {
      const calls = server({ ...routes(), 'GET /api/me': () => listener });
      renderAt('/');
      await section('Your stations');
      await settle();
      expect(within(main()).queryByRole('region', { name: 'Suggested stations' })).not.toBeInTheDocument();
      expect(calls.some((c) => c.path.startsWith('/api/admin'))).toBe(false);
    });
  });

  describe('stays fresh, and still', () => {
    /** The server is slow from now on: what shows is what the page knew. */
    const visit = async () => {
      await nav('Playlists');
      await nav('Home');
    };

    it('without a station that was deleted, before the server has answered', async () => {
      vi.stubGlobal('confirm', () => true);
      let slow: ReturnType<typeof later<Home>> | null = null;
      server({ 'GET /api/home': () => slow?.handler() ?? answer });
      renderAt('/', 30_000);
      await user.click((await inSection('Your stations')).getByRole('link', { name: 'Evening' }));
      slow = later(() => answer);
      await user.click(await screen.findByRole('button', { name: 'Delete station' }));
      await screen.findByRole('heading', { level: 1, name: 'Stations' });
      await nav('Home');
      expect(await cards('Your stations')).toEqual(['Bunker Techno']);
      expect(await cards('Jump back in')).not.toContain('Evening');
      expect(slow.count()).toBe(1); // asked when it was deleted
    });

    it('without a playlist of the user that was deleted, and its station', async () => {
      const of: Station = { ...own, id: 'o3', name: 'Mix station', personal_playlist: { id: 'm1', name: 'Mix' } };
      stations.push(of);
      answer = home({ jump_back_in: [mine, release], your_stations: [st(of), st(own)] });
      let slow: ReturnType<typeof later<Home>> | null = null;
      server({ 'GET /api/home': () => slow?.handler() ?? answer });
      renderAt('/', 30_000);
      await user.click((await inSection('Jump back in')).getByRole('link', { name: 'Mix' }));
      slow = later(() => answer);
      await user.click(await screen.findByRole('button', { name: 'Delete Mix' }));
      await user.click(await screen.findByRole('button', { name: 'Delete playlist' }));
      await screen.findByRole('heading', { level: 1, name: 'Playlists' });
      await nav('Home');
      expect(await cards('Jump back in')).toEqual(['Deep EP']);
      expect(await cards('Your stations')).toEqual(['Evening']);
    });

    it('without a Spotify playlist that an admin deleted', async () => {
      vi.stubGlobal('confirm', () => true);
      let slow: ReturnType<typeof later<Home>> | null = null;
      server({ 'GET /api/me': () => admin, 'DELETE /api/admin/playlists/{id}': () => undefined, 'GET /api/home': () => slow?.handler() ?? answer });
      renderAt('/', 30_000);
      await user.click((await inSection('Jump back in')).getByRole('link', { name: 'Techno Bunker' }));
      slow = later(() => answer);
      await user.click(await screen.findByRole('button', { name: 'Delete playlist' }));
      await screen.findByRole('heading', { level: 1, name: 'Playlists' });
      await nav('Home');
      expect(await cards('Jump back in')).not.toContain('Techno Bunker');
    });

    it('asks again when a song that counts was played, so that it is right when the user comes back', async () => {
      const calls = server();
      renderAt('/', 30_000);
      await press('Your stations', 'Play Bunker Techno');
      await waitFor(() => expect(now()).toBe('s1-0'));
      await nav('Playlists');
      answer = home({ jump_back_in: [st(station), st(own)] });
      const before = asked(calls, '/api/home');
      at(10);
      finish(); // it was skipped through: that is no play
      await settle();
      at(40);
      finish();
      await waitFor(() => expect(asked(calls, '/api/home')).toBe(before + 1));
      await nav('Home');
      expect(await cards('Jump back in')).toEqual(['Bunker Techno', 'Evening']);
      await settle();
      expect(asked(calls, '/api/home')).toBe(before + 1);
    });

    it('does not ask for Home before the user was there', async () => {
      const calls = server();
      renderAt('/station/o1', 30_000);
      await user.click(await screen.findByRole('button', { name: 'Play Evening' }));
      await waitFor(() => expect(now()).toBe('o1-0'));
      at(40);
      finish();
      await settle();
      expect(asked(calls, '/api/home')).toBe(0);
    });

    it('shows the last answer at once, and another order when it comes', async () => {
      const slow = later(() => home({ your_stations: [st(other), st(own)] }));
      let wait = false;
      server({ 'GET /api/home': () => (wait ? slow.handler() : answer) });
      renderAt('/');
      await section('Your stations');
      wait = true;
      await visit();
      expect(await cards('Your stations')).toEqual(['Evening', 'Bunker Techno']);
      expect(screen.queryByRole('status', { name: /Loading/ })).not.toBeInTheDocument();
      await slow.come();
      await waitFor(async () => expect(await cards('Your stations')).toEqual(['Morning', 'Evening']));
    });

    it('keeps every card in its place while the pointer is over the page, with what is new about them', async () => {
      const renamed = { ...own, name: 'Night' };
      const slow = later(() => home({ your_stations: [st(other), st(renamed)], genre_stations: [techno] }));
      let wait = false;
      server({ 'GET /api/home': () => (wait ? slow.handler() : answer) });
      renderAt('/');
      await section('Your stations');
      wait = true;
      await visit();
      await user.hover(await card('Your stations', 'Evening'));
      await slow.come();
      await waitFor(async () => expect(await cards('Your stations')).toEqual(['Night', 'Bunker Techno']));
      expect(await section('Jump back in')).toBeInTheDocument();
      wait = false;
      answer = home({ your_stations: [st(other), st(renamed)] });
      await visit();
      expect(await cards('Your stations')).toEqual(['Morning', 'Night']);
    });

    it('keeps a card that has the focus', async () => {
      const slow = later(() => home({ genre_stations: [techno] }));
      let wait = false;
      server({ 'GET /api/home': () => (wait ? slow.handler() : answer) });
      renderAt('/');
      await section('Your stations');
      wait = true;
      await visit();
      const link = (await inSection('Your stations')).getByRole('link', { name: 'Evening' });
      act(() => link.focus());
      await slow.come();
      await settle();
      expect(link).toHaveFocus();
      expect(link).toBeInTheDocument();
    });

    it('brings the new order once the user has left the page alone for a while', async () => {
      const slow = later(() => home({ your_stations: [st(other)] }));
      let wait = false;
      server({ 'GET /api/home': () => (wait ? slow.handler() : answer) });
      renderAt('/');
      await section('Your stations');
      wait = true;
      await visit();
      const over = await card('Your stations', 'Evening');
      vi.useFakeTimers({ shouldAdvanceTime: true });
      fireEvent.pointerDown(over, { pointerType: 'touch' });
      await slow.come();
      await act(() => vi.advanceTimersByTimeAsync(20_000));
      expect(await cards('Your stations')).toEqual(['Evening', 'Bunker Techno']);
      await act(() => vi.advanceTimersByTimeAsync(60_000));
      expect(await cards('Your stations')).toEqual(['Morning']);
    });

    it('asks again when the user comes back to the window', async () => {
      const calls = server();
      renderAt('/');
      await section('Your stations');
      await user.hover(await card('Your stations', 'Evening'));
      answer = home({ your_stations: [st(other)] });
      const before = asked(calls, '/api/home');
      act(() => void document.dispatchEvent(new Event('visibilitychange', { bubbles: true })));
      await waitFor(() => expect(asked(calls, '/api/home')).toBe(before + 1));
      await waitFor(async () => expect(await cards('Your stations')).toEqual(['Morning']));
    });
  });

  describe('when the request fails', () => {
    const down = () => {
      throw { status: 503, text: 'the server cannot reach its database right now; try again' };
    };

    it('says why and lets the user try again, while the rest of the app goes on', async () => {
      let up = false;
      server({ 'GET /api/home': () => (up ? answer : down()) });
      renderAt('/');
      const panel = within(await section('Could not load Home'));
      expect(panel.getByRole('alert')).toHaveTextContent('the server cannot reach its database right now; try again');
      expect(within(screen.getByRole('complementary', { name: 'Sidebar' })).getByRole('link', { name: /Evening/ })).toBeInTheDocument();
      await user.click(panel.getByRole('button', { name: 'Try again' }));
      await settle();
      expect(await section('Could not load Home')).toBeInTheDocument();
      expect(panel.getByRole('button', { name: 'Try again' })).toHaveFocus();
      up = true;
      await user.click(panel.getByRole('button', { name: 'Try again' }));
      expect(await section('Your stations')).toBeInTheDocument();
      expect(within(main()).queryByRole('alert')).not.toBeInTheDocument();
      expect(headings(2)).not.toContain('Could not load Home');
    });

    it('goes on with what it had, and says that it is not up to date', async () => {
      let up = true;
      server({ 'GET /api/home': () => (up ? answer : down()) });
      renderAt('/');
      await section('Your stations');
      up = false;
      await nav('Playlists');
      await nav('Home');
      expect(await within(main()).findByText('Not up to date')).toBeInTheDocument();
      expect(await cards('Your stations')).toEqual(['Evening', 'Bunker Techno']);
      await press('Your stations', 'Play Evening');
      await waitFor(() => expect(now()).toBe('o1-0'));
      up = true;
      await user.click(within(main()).getByRole('button', { name: 'Try again' }));
      await waitFor(() => expect(within(main()).queryByText('Not up to date')).not.toBeInTheDocument());
    });

    it('says that the server cannot be reached when nothing answers', async () => {
      server({
        'GET /api/home': () => {
          throw new Error('gone');
        },
      });
      const { fetch } = globalThis;
      vi.stubGlobal('fetch', (req: Request) => (req.url.endsWith('/api/home') ? Promise.reject(new TypeError('Failed to fetch')) : fetch(req)));
      renderAt('/');
      expect(await (await inSection('Could not load Home')).findByRole('alert')).toHaveTextContent('The server cannot be reached.');
    });

    it('says the same on a card that cannot play', async () => {
      server();
      renderAt('/');
      await section('Your stations');
      vi.stubGlobal('fetch', () => Promise.reject(new TypeError('Failed to fetch')));
      await press('Your stations', 'Play Evening');
      expect(await (await inSection('Your stations')).findByRole('alert')).toHaveTextContent('The server cannot be reached.');
      await press('Stations to try', 'Start a station of Virtua');
      expect(await (await inSection('Stations to try')).findByRole('alert')).toHaveTextContent('The server cannot be reached.');
    });
  });

  it('shows where things will be while it loads', async () => {
    const slow = later(() => answer);
    server({ 'GET /api/home': slow.handler });
    renderAt('/');
    expect(await screen.findByRole('status', { name: 'Loading Home' })).toBeInTheDocument();
    expect(headings(1)).toEqual([expect.stringMatching(/^Good /)]);
    expect(main().querySelectorAll('[data-placeholder]').length).toBeGreaterThan(6);
    await slow.come();
    await section('Your stations');
    expect(main().querySelector('[data-placeholder]')).toBeNull();
    expect(screen.queryByRole('status', { name: 'Loading Home' })).not.toBeInTheDocument();
  });

  it('has a name on every button and link, and reaches all of them with the keyboard', async () => {
    server();
    renderAt('/');
    await section('Genre stations');
    const buttons = within(main()).getAllByRole('button').map((b) => b.getAttribute('aria-label') ?? b.textContent);
    expect(buttons.filter((name) => !name || /^(Play|Pause|Start|Create station)$/.test(name))).toEqual([]);
    for (const el of main().querySelectorAll<HTMLElement>('section a, section button')) expect(el.tabIndex).toBe(0);
  });

  it('keeps nothing of one user for the next', async () => {
    let me: typeof admin | null = listener;
    server({
      'GET /api/me': () => {
        if (!me) throw 401;
        return me;
      },
      'POST /api/logout': () => void (me = null),
      'POST /api/login': () => {
        me = { ...listener, id: 'u3', username: 'max' };
        answer = home({ genre_stations: [techno] }, true);
        return { user: me };
      },
    });
    renderAt('/', 30_000);
    await section('Your stations');
    await user.click(screen.getByRole('button', { name: 'Account: lena' }));
    await user.click(screen.getByRole('menuitem', { name: 'Log out' }));
    await user.type(await screen.findByLabelText('Username'), 'max');
    await user.type(screen.getByLabelText('Password'), 'secret-password');
    await user.click(screen.getByRole('button', { name: 'Log in' }));
    expect(await section('How to start')).toBeInTheDocument();
    expect(within(main()).queryByRole('link', { name: 'Evening' })).not.toBeInTheDocument();
  });
});
