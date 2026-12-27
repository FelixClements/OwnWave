import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { cleanup, render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { MemoryRouter } from 'react-router-dom';
import { AuthProvider } from '@/lib/auth';
import { AppRoutes } from './App';
import type { ArtistPage, Listen, Playlist, QueueTrack, Station, Track } from '@/api/types';

type Handler = (body: unknown, url: URL) => unknown;

/** A fake OwnWave API: "METHOD /path" -> handler (status 401 via a thrown number). */
function fakeApi(routes: Record<string, Handler>) {
  const calls: { method: string; path: string; body: unknown }[] = [];
  vi.stubGlobal(
    'fetch',
    vi.fn(async (input: Request | string, init?: RequestInit) => {
      const req = input instanceof Request ? input : new Request(new URL(input, 'http://localhost'), init);
      const url = new URL(req.url);
      const text = req.method === 'GET' ? '' : await req.text();
      const body = text ? JSON.parse(text) : undefined;
      calls.push({ method: req.method, path: url.pathname, body });
      const key = `${req.method} ${url.pathname}`;
      const handler = routes[key] ?? Object.entries(routes).find(([k]) => new RegExp(`^${k.replace(/\{[^}]+\}/g, '[^/]+')}$`).test(key))?.[1];
      if (!handler) return new Response('not found', { status: 404 });
      try {
        const data = await handler(body, url);
        return data === undefined ? new Response(null, { status: 204 }) : Response.json(data);
      } catch (status) {
        return new Response('unauthorized', { status: status as number });
      }
    }),
  );
  return calls;
}

function renderAt(path: string) {
  const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  return render(
    <QueryClientProvider client={qc}>
      <AuthProvider>
        <MemoryRouter initialEntries={[path]}>
          <AppRoutes />
        </MemoryRouter>
      </AuthProvider>
    </QueryClientProvider>,
  );
}

const admin = { id: 'u1', username: 'felix', is_admin: true };
const playlist: Playlist = { id: 'p1', spotify_id: 'sp1', name: 'Techno Bunker', track_count: 100, matched_count: 40, hidden_count: 0, pick_count: 12, has_cover: false };
const station: Station = {
  id: 's1',
  name: 'Bunker Techno',
  shared: true,
  kind: 'custom',
  all_playlists: false,
  playlist_ids: ['p1'],
  genres: ['techno'],
  main_genres: [],
  enhance: false,
  track_count: 40,
  updated_at: '2026-11-03T12:00:00Z',
};
const genreStation: Station = { ...station, id: 'g1', name: 'Techno', kind: 'genre', all_playlists: false, playlist_ids: [], track_count: 30 };
const genres = {
  scored_tracks: 40,
  warnings: [],
  genres: [
    { genre: 'techno', name: 'Techno', primary_tracks: 30, tracks: 35, station: true },
    { genre: 'house', name: 'House', primary_tracks: 10, tracks: 12, station: true },
  ],
};

const signedIn = (extra: Record<string, Handler> = {}) =>
  fakeApi({
    'GET /api/setup/status': () => ({ setup_completed: true, has_users: true }),
    'GET /api/me': () => admin,
    'GET /api/stations': () => ({ stations: [station] }),
    'GET /api/playlists': () => ({ playlists: [playlist] }),
    'GET /api/genres': () => genres,
    'GET /api/browse': () => ({ id: 'recent', title: 'Recently played', items: [] }),
    'GET /api/admin/station-suggestions': () => ({ suggestions: [], min_tracks: 25 }),
    ...extra,
  });

describe('App', () => {
  beforeEach(() => {
    localStorage.clear();
  });
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it('sends a fresh install to setup', async () => {
    fakeApi({
      'GET /api/setup/status': () => ({ setup_completed: false, has_users: false }),
      'GET /api/me': () => {
        throw 401;
      },
    });
    renderAt('/');
    expect(await screen.findByRole('heading', { name: 'Set up OwnWave' })).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Create admin account' })).toBeInTheDocument();
  });

  it('sends the setup token with the first account', async () => {
    let signed = false;
    const calls = fakeApi({
      'GET /api/setup/status': () => ({ setup_completed: false, has_users: signed, setup_token_required: !signed }),
      'GET /api/me': () => {
        if (!signed) throw 401;
        return admin;
      },
      'POST /api/register': () => {
        signed = true;
        return { user: admin };
      },
      'GET /api/admin/scans': () => ({ jobs: [] }),
    });
    renderAt('/setup');
    const user = userEvent.setup();
    await user.type(await screen.findByLabelText(/^Setup token/), ' tok-from-log ');
    await user.type(screen.getByLabelText('Username'), 'felix');
    await user.type(screen.getByLabelText(/^Password/), 'password123');
    await user.click(screen.getByRole('button', { name: 'Create admin account' }));
    await waitFor(() => expect(calls.some((c) => c.path === '/api/register')).toBe(true));
    expect(calls.find((c) => c.path === '/api/register')?.body).toEqual({
      username: 'felix',
      password: 'password123',
      invite_token: '',
      setup_token: 'tok-from-log',
    });
  });

  it('sends a signed-out visitor to login and logs in', async () => {
    let signed = false;
    const calls = fakeApi({
      'GET /api/setup/status': () => ({ setup_completed: true, has_users: true }),
      'GET /api/me': () => {
        if (!signed) throw 401;
        return admin;
      },
      'POST /api/login': () => {
        signed = true;
        return { user: admin };
      },
      'GET /api/stations': () => ({ stations: [] }),
      'GET /api/browse': () => ({ id: 'recent', title: '', items: [] }),
      'GET /api/admin/station-suggestions': () => ({ suggestions: [], min_tracks: 25 }),
      'GET /api/playlists': () => ({ playlists: [] }),
      'GET /api/genres': () => genres,
    });
    renderAt('/');
    const user = userEvent.setup();
    await user.type(await screen.findByLabelText('Username'), 'felix');
    await user.type(screen.getByLabelText('Password'), 'secret-password');
    await user.click(screen.getByRole('button', { name: 'Log in' }));
    expect(await screen.findByText('No stations yet')).toBeInTheDocument();
    expect(calls.find((c) => c.path === '/api/login')?.body).toEqual({ username: 'felix', password: 'secret-password' });
  });

  it('shows stations on home and in the sidebar', async () => {
    signedIn();
    renderAt('/');
    const sidebar = await screen.findByRole('complementary', { name: 'Sidebar' });
    expect(await within(sidebar).findByText('Bunker Techno')).toBeInTheDocument();
    expect(screen.getAllByRole('button', { name: 'Play Bunker Techno' }).length).toBeGreaterThan(0);
  });

  it('creates a station from playlists and genre chips', async () => {
    let created: unknown;
    signedIn({
      'GET /api/stations/genres': () => ({ tracks: 40, genres: [{ id: 'techno', name: 'Techno', tracks: 30 }, { id: 'house', name: 'House', tracks: 10 }] }),
      'POST /api/stations': (body) => {
        created = body;
        return { ...station, id: 's2', name: 'Late Techno' };
      },
      'GET /api/stations/{id}': () => ({ ...station, id: 's2', name: 'Late Techno' }),
      'GET /api/stations/{id}/queue': () => ({ queue: [] }),
    });
    renderAt('/stations');
    const user = userEvent.setup();
    const main = await screen.findByRole('main');
    await user.click(await within(main).findByRole('button', { name: /New station/ }));
    const dialog = await screen.findByRole('dialog', { name: 'New station' });
    await user.type(within(dialog).getByLabelText('Name'), 'Late Techno');
    await user.click(within(dialog).getByRole('checkbox', { name: /Techno Bunker/ }));
    await user.click(await within(dialog).findByRole('button', { name: /Techno 30/ }));
    expect(within(dialog).getByText(/Plays up to 30 tracks of 40 tracks/)).toBeInTheDocument();
    await user.click(within(dialog).getByRole('button', { name: 'Create station' }));
    await waitFor(() => expect(created).toEqual({ name: 'Late Techno', all_playlists: false, playlist_ids: ['p1'], genres: ['techno'], enhance: false }));
  });

  it('creates a station from every playlist, including later ones', async () => {
    let created: unknown;
    const counted: string[] = [];
    signedIn({
      'GET /api/stations/genres': (_b, url) => {
        counted.push(url.search);
        return { tracks: 90, genres: [{ id: 'house', name: 'House', tracks: 50 }] };
      },
      'POST /api/stations': (body) => {
        created = body;
        return { ...station, id: 's2', name: 'All House', all_playlists: true };
      },
    });
    renderAt('/stations');
    const user = userEvent.setup();
    await user.click(await within(await screen.findByRole('main')).findByRole('button', { name: /New station/ }));
    const dialog = await screen.findByRole('dialog', { name: 'New station' });
    await user.type(within(dialog).getByLabelText('Name'), 'All House');
    await user.click(within(dialog).getByRole('checkbox', { name: /All playlists/ }));
    expect(within(dialog).queryByRole('checkbox', { name: /Techno Bunker/ })).not.toBeInTheDocument();
    await user.click(await within(dialog).findByRole('button', { name: /House 50/ }));
    expect(counted).toContain('?all_playlists=true');
    await user.click(within(dialog).getByRole('button', { name: 'Create station' }));
    await waitFor(() => expect(created).toEqual({ name: 'All House', all_playlists: true, playlist_ids: [], genres: ['house'], enhance: false }));
  });

  it('shows a genre station that can be renamed but not deleted', async () => {
    let renamed: unknown;
    signedIn({
      'GET /api/stations': () => ({ stations: [station, genreStation] }),
      'GET /api/stations/{id}': () => genreStation,
      'GET /api/stations/{id}/queue': () => ({ queue: [] }),
      'PUT /api/stations/{id}': (body) => {
        renamed = body;
        return { ...genreStation, name: 'Peak Techno' };
      },
    });
    renderAt('/station/g1');
    const user = userEvent.setup();
    expect(await screen.findByText('Genre station')).toBeInTheDocument();
    expect(screen.getByText('from your whole library')).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Delete station' })).not.toBeInTheDocument();
    expect(screen.queryByRole('button', { name: /Enhance/ })).not.toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: 'Rename station' }));
    const dialog = await screen.findByRole('dialog', { name: 'Edit station' });
    expect(within(dialog).queryByRole('checkbox')).not.toBeInTheDocument();
    const name = within(dialog).getByLabelText('Name');
    await user.clear(name);
    await user.type(name, 'Peak Techno');
    await user.click(within(dialog).getByRole('button', { name: 'Save' }));
    await waitFor(() => expect(renamed).toEqual({ name: 'Peak Techno' }));
  });

  it('turns Enhance on for a playlist station', async () => {
    let sent: unknown;
    let current = station;
    signedIn({
      'GET /api/playlists': () => ({ playlists: [playlist] }),
      'GET /api/stations/{id}': () => current,
      'GET /api/stations/{id}/queue': () => ({ queue: [] }),
      'PUT /api/stations/{id}': (body) => {
        sent = body;
        current = { ...station, enhance: true, track_count: 52 };
        return current;
      },
    });
    renderAt('/station/s1');
    const user = userEvent.setup();
    await user.click(await screen.findByRole('button', { name: /^Enhance$/ }));
    await waitFor(() => expect(sent).toEqual({ enhance: true }));
    expect(await screen.findByRole('button', { name: /Enhanced/ })).toHaveAttribute('aria-pressed', 'true');
  });

  it('lists genre stations by kind', async () => {
    signedIn({ 'GET /api/stations': () => ({ stations: [station, genreStation] }) });
    renderAt('/stations');
    const user = userEvent.setup();
    await user.click(await screen.findByRole('tab', { name: /Genres/ }));
    const main = screen.getByRole('main');
    expect(within(main).getByText('Techno')).toBeInTheDocument();
    expect(within(main).queryByText('Bunker Techno')).not.toBeInTheDocument();
  });

  it('shows style stations under their genre', async () => {
    const house: Station = { ...genreStation, id: 'g2', name: 'House', genres: ['house'] };
    const deep: Station = { ...genreStation, id: 'g3', name: 'Deep House', genres: ['deep_house'], parent_genre: 'house' };
    const party: Station = { ...station, id: 's2', name: 'Remix Party', genres: [], main_genres: ['house'] };
    signedIn({
      'GET /api/stations': () => ({ stations: [station, genreStation, house, deep, party] }),
      'GET /api/browse': (_body, url) =>
        url.searchParams.get('node') === 'genre:house'
          ? {
              id: 'genre:house',
              title: 'House',
              items: [house, party, deep].map((s) => ({ id: `station:${s.id}`, title: s.name, browsable: false, playable: true, station_id: s.id })),
            }
          : { id: 'recent', title: 'Recently played', items: [] },
    });
    renderAt('/genre/house');
    const styles = await screen.findByRole('heading', { name: 'Styles' });
    const section = styles.closest('section')!;
    expect(within(section).getByText('Deep House')).toBeInTheDocument();
    expect(within(section).queryByText('House')).not.toBeInTheDocument();
    // A playlist station with House as a main genre sits with the genre's own station.
    expect(within(section).queryByText('Remix Party')).not.toBeInTheDocument();
    const page = screen.getByRole('main');
    expect(within(page).getByText('Remix Party')).toBeInTheDocument();
    expect(within(page).getByText('From a playlist')).toBeInTheDocument();
    expect(within(page).getAllByText('House').length).toBeGreaterThan(0);
    expect(within(page).queryByText('Techno')).not.toBeInTheDocument();

    // The Stations page keeps genres and styles apart.
    cleanup();
    renderAt('/stations');
    const user = userEvent.setup();
    await user.click(await screen.findByRole('tab', { name: /Styles/ }));
    const main = screen.getByRole('main');
    expect(within(main).getByText('Deep House')).toBeInTheDocument();
    expect(within(main).queryByText('Techno')).not.toBeInTheDocument();
    await user.click(screen.getByRole('tab', { name: /Genres/ }));
    expect(within(main).queryByText('Deep House')).not.toBeInTheDocument();
  });

  it('runs the genre stations and the pipeline from admin', async () => {
    let settings = {
      enabled: true,
      show_at: 25,
      hide_below: 20,
      genres: [
        { genre: 'techno', genre_name: 'Techno', station_id: 'g1', name: 'Techno', name_is_custom: false, tracks: 30, state: 'active' },
        { genre: 'house', genre_name: 'House', name: 'House', name_is_custom: false, tracks: 12, state: 'below_threshold' },
      ],
    };
    const calls = signedIn({
      'GET /api/admin/health': () => ({ database: 'ok' }),
      'GET /api/admin/scans': () => ({ jobs: [] }),
      'GET /api/admin/users': () => ({ users: [admin] }),
      'GET /api/admin/genre-stations': () => settings,
      'PUT /api/admin/genre-stations': (body) => {
        settings = { ...settings, ...(body as object), genres: settings.genres.map((g) => ({ ...g, state: 'off' })) };
        return settings;
      },
      'PUT /api/admin/genre-stations/{genre}': (body) => {
        settings = { ...settings, genres: settings.genres.map((g) => (g.genre === 'techno' && (body as { excluded?: boolean }).excluded ? { ...g, state: 'excluded' } : g)) };
        return settings;
      },
      'GET /api/admin/pipeline': () => ({
        last_scan: { id: 'scan1', status: 'completed', created_at: '2026-11-03T10:00:00Z', finished_at: '2026-11-03T11:00:00Z' },
        genres_scored: { at: '2026-11-03T11:05:00Z', tracks: 600, scored: 580 },
        runs: [{ id: 2, trigger: 'genres_scored', started_at: '2026-11-03T11:05:00Z', finished_at: '2026-11-03T11:05:01Z', matched: 3, changes: [{ genre: 'techno', name: 'Techno', change: 'created' }] }],
      }),
      'POST /api/admin/pipeline/refresh': () => ({ id: 3, trigger: 'admin', started_at: '2026-11-03T12:00:00Z', changes: [] }),
    });
    renderAt('/admin');
    const user = userEvent.setup();
    // /admin now opens the admin pages of settings
    await user.click(await screen.findByRole('link', { name: 'Genre stations' }));
    expect(await screen.findByText('Needs 13 more tracks')).toBeInTheDocument();
    expect(screen.getByRole('link', { name: 'Techno' })).toHaveAttribute('href', '/station/g1');

    await user.click(screen.getByRole('button', { name: 'Hide Techno' }));
    expect(await screen.findByText('Hidden by you')).toBeInTheDocument();
    expect(calls.find((c) => c.method === 'PUT' && c.path === '/api/admin/genre-stations/techno')?.body).toEqual({ excluded: true });

    await user.click(screen.getByRole('switch', { name: 'A station for every main genre' }));
    await waitFor(() => expect(calls.find((c) => c.method === 'PUT' && c.path === '/api/admin/genre-stations')?.body).toEqual({ enabled: false }));
    expect(await screen.findAllByText('Off')).toHaveLength(2);

    await user.click(screen.getByRole('link', { name: 'Station refresh' }));
    expect(await screen.findByText('3 tracks matched · Techno created')).toBeInTheDocument();
    expect(screen.getByText('Genres scored', { selector: 'span' })).toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: /Refresh now/ }));
    await waitFor(() => expect(calls.some((c) => c.method === 'POST' && c.path === '/api/admin/pipeline/refresh')).toBe(true));
  });

  it('saves and tests outside source keys without ever showing them', async () => {
    const match = (covered: number, found: number) => ({ covered, looked_up: found + 1, found, not_found: 1, due: covered - found - 1 });
    const noYield = { found_rows: 0, with_genres: 0, values: 0, translated_values: 0, untranslated_values: 0, top: [], untranslated: [] };
    const source = (id: string, name: string, extra: object) => ({
      source: id,
      name,
      state: 'on',
      enabled: true,
      enabled_from: 'env',
      env_switch: `${id.toUpperCase()}_ENABLED`,
      key: null,
      running: false,
      queued: false,
      requests_per_run: 100,
      last_run: null,
      last_refresh: null,
      songs: match(10, 5),
      releases: match(4, 2),
      genre_yield: noYield,
      ...extra,
    });
    let discogsKey: object = { set: false, source: null, last4: null, unreadable: false, env_var: 'DISCOGS_TOKEN' };
    const status = () => ({
      library: { songs: 20, releases: 5 },
      max_age_days: 180,
      sources: [
        source('musicbrainz', 'MusicBrainz', {
          genre_yield: { ...noYield, found_rows: 4, with_genres: 3, values: 2, translated_values: 1, untranslated_values: 1,
            top: [{ name: 'techno', kind: 'genre', rows: 3, translated_to: 'Techno' }],
            untranslated: [{ name: 'zzz', kind: 'genre', rows: 1, translated_to: null }] },
        }),
        source('discogs', 'Discogs', { state: (discogsKey as { set: boolean }).set ? 'on' : 'missing_key', key: discogsKey }),
        source('lastfm', 'Last.fm', {
          state: 'refused_key',
          key: { set: true, source: 'env', last4: 'abcd', unreadable: false, env_var: 'LASTFM_API_KEY' },
          last_run: { status: 'refused_key', requests: 3, retries: 2, stored: 0, failures: 0, more: false, at: '2026-11-03T10:00:00Z' },
        }),
      ],
    });
    const calls = signedIn({
      'GET /api/admin/outside-sources': status,
      'POST /api/admin/outside-sources/settings': (body) => {
        if ((body as { key?: string }).key) discogsKey = { set: true, source: 'page', last4: 'wxyz', unreadable: false, env_var: 'DISCOGS_TOKEN' };
        return { status: 'saved' };
      },
      'POST /api/admin/outside-sources/test': () => ({ ok: true, message: 'Discogs accepted the token.' }),
      'POST /api/admin/outside-genres/refetch': () => ({ status: 'queued' }),
    });
    renderAt('/settings/outside-sources');
    const user = userEvent.setup();
    expect(await screen.findByText('Missing key')).toBeInTheDocument();
    expect(screen.getByText('Key refused')).toBeInTheDocument();
    expect(screen.getByText('From the environment (LASTFM_API_KEY), ends in abcd.')).toBeInTheDocument();
    expect(screen.getByText(/→ Techno/)).toBeInTheDocument();
    expect(screen.getByText(/2 requests retried because the service was busy/)).toBeInTheDocument();

    const input = screen.getByLabelText('New Discogs personal access token');
    expect(input).toHaveAttribute('type', 'password');
    await user.type(input, 'fake-token-0000wxyz');
    await user.click(screen.getByRole('button', { name: 'Test this Discogs key' }));
    expect(await screen.findByText(/Discogs accepted the token/)).toBeInTheDocument();
    expect(calls.find((c) => c.path === '/api/admin/outside-sources/test')?.body).toEqual({ source: 'discogs', key: 'fake-token-0000wxyz' });

    await user.click(screen.getByRole('button', { name: 'Save the Discogs key' }));
    expect(await screen.findByText('Saved on this page, ends in wxyz.')).toBeInTheDocument();
    expect(calls.find((c) => c.path === '/api/admin/outside-sources/settings')?.body).toEqual({ source: 'discogs', key: 'fake-token-0000wxyz' });
    expect(input).toHaveValue('');
    expect(document.body.textContent).not.toContain('fake-token-0000wxyz');

    await user.click(screen.getByRole('switch', { name: 'MusicBrainz on' }));
    await waitFor(() =>
      expect(calls.filter((c) => c.path === '/api/admin/outside-sources/settings').at(-1)?.body).toEqual({ source: 'musicbrainz', enabled: false }),
    );
    await user.click(screen.getByRole('button', { name: /Fetch again/ }));
    await waitFor(() => expect(calls.some((c) => c.path === '/api/admin/outside-genres/refetch')).toBe(true));
  });

  it('plays the queue the station page shows instead of a fresh shuffle', async () => {
    // Enough songs that the player doesn't top up the queue straight away.
    const songs = Array.from({ length: 40 }, (_, i) => ({ id: `t${i}`, title: i ? `Song ${i}` : 'Domino', artist: 'Oxia', liked: false }));
    let fetches = 0;
    const calls = signedIn({
      'GET /api/stations/{id}': () => station,
      'GET /api/stations/{id}/hidden-tracks': () => ({ tracks: [] }),
      // The server reshuffles on every request.
      'GET /api/stations/{id}/queue': () => ({ queue: fetches++ % 2 ? [...songs].reverse() : songs }),
    });
    renderAt('/station/s1');
    const user = userEvent.setup();
    await screen.findByText('Domino');
    await user.click(screen.getByRole('button', { name: 'Play Bunker Techno' }));
    await screen.findByText('Now playing and up next');
    expect(calls.filter((c) => c.path === '/api/stations/s1/queue')).toHaveLength(1);
  });

  it('keeps a late answer for one station out of the next one', async () => {
    const other: Station = { ...station, id: 's2', name: 'Other' };
    const song = (id: string) => ({ id, title: `Title ${id}`, position: 0, liked: false });
    let answer: (v: unknown) => void = () => {};
    let fetches = 0;
    signedIn({
      'GET /api/stations': () => ({ stations: [station, other] }),
      // The second page of the first station takes its time.
      'GET /api/stations/s1/queue': () => (fetches++ ? new Promise((resolve) => (answer = resolve)) : { queue: [song('a1'), song('a2')] }),
      'GET /api/stations/s2/queue': () => ({ queue: [song('b1'), song('b2')] }),
    });
    renderAt('/');
    const user = userEvent.setup();
    await user.click((await screen.findAllByRole('button', { name: 'Play Bunker Techno' }))[0]);
    await waitFor(() => expect(fetches).toBe(2));
    await user.click(screen.getAllByRole('button', { name: 'Play Other' })[0]);
    await user.click((await screen.findAllByRole('button', { name: 'Open now playing' }))[0]);
    const full = await screen.findByRole('dialog', { name: 'Now playing' });
    // The second station got its own next round while the first one's was still out.
    await waitFor(() => expect(within(full).getAllByRole('listitem').map((li) => li.textContent)).toHaveLength(3));
    answer({ queue: [song('a1'), song('a2'), song('a3')] });
    await new Promise((r) => setTimeout(r, 50));
    expect(within(full).queryByText(/Title a/)).not.toBeInTheDocument();
  });

  it('hides a song on a station and brings it back', async () => {
    let hidden: { track_id: string; title: string; artist?: string }[] = [];
    const song = { id: 't1', title: 'Domino', artist: 'Oxia', liked: false };
    const calls = signedIn({
      'GET /api/stations/{id}': () => genreStation,
      'GET /api/stations/{id}/queue': () => ({ queue: hidden.length ? [] : [song] }),
      'GET /api/stations/{id}/hidden-tracks': () => ({ tracks: hidden }),
      'POST /api/stations/{id}/hidden-tracks': () => {
        hidden = [{ track_id: 't1', title: 'Domino', artist: 'Oxia' }];
        return undefined;
      },
      'DELETE /api/stations/{id}/hidden-tracks/{trackId}': () => {
        hidden = [];
        return undefined;
      },
    });
    renderAt('/station/g1');
    const user = userEvent.setup();
    await user.click(await screen.findByRole('button', { name: 'Not in this station: Domino' }));
    await waitFor(() => expect(calls.find((c) => c.method === 'POST' && c.path === '/api/stations/g1/hidden-tracks')?.body).toEqual({ track_id: 't1' }));
    await user.click(await screen.findByText('Hidden on this station (1)'));
    await user.click(screen.getByRole('button', { name: 'Bring back' }));
    await waitFor(() => expect(calls.some((c) => c.method === 'DELETE' && c.path === '/api/stations/g1/hidden-tracks/t1')).toBe(true));
    await waitFor(() => expect(screen.queryByText('Hidden on this station (1)')).not.toBeInTheDocument());
  });

  it('shows a playlist picks and lets an admin remove one', async () => {
    let picks = [{ track_id: 't9', title: 'Sounds Alike', artist: 'Someone', hits: 3, similarity: 0.9 }];
    const calls = signedIn({
      'GET /api/playlists/{id}': () => ({ playlist, items: [] }),
      'GET /api/playlists/{id}/picks': () => ({ picks }),
      'DELETE /api/admin/playlists/{id}/picks/{trackId}': () => {
        picks = [];
        return undefined;
      },
    });
    renderAt('/playlist/p1');
    const user = userEvent.setup();
    await user.click(await screen.findByRole('tab', { name: /From your library/ }));
    expect(await screen.findByText('Sounds Alike')).toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: /Remove Sounds Alike/ }));
    await waitFor(() => expect(calls.some((c) => c.method === 'DELETE' && c.path === '/api/admin/playlists/p1/picks/t9')).toBe(true));
    expect(await screen.findByText('No picks yet')).toBeInTheDocument();
  });

  it('lets an admin fix a playlist match and hide a song', async () => {
    const base = { artists: ['Oxia'], first_seen_at: '2026-01-01T00:00:00Z', last_seen_at: '2099-01-01T00:00:00Z', manual: false, hidden: false };
    let items = [
      { ...base, spotify_track_id: 'sp1', title: 'Domino', track_id: 't1', local_title: 'Domino (Wrong Mix)', local_artist: 'Oxia', match_method: 'fuzzy' },
      { ...base, spotify_track_id: 'sp2', title: 'Obsidian', artists: ['Kevin de Vries'] },
    ];
    const calls = signedIn({
      'GET /api/playlists/{id}': () => ({
        playlist: { ...playlist, track_count: items.filter((i) => !i.hidden).length, hidden_count: items.filter((i) => i.hidden).length },
        items,
      }),
      'GET /api/playlists/{id}/picks': () => ({ picks: [] }),
      'GET /api/tracks': () => ({ tracks: [{ id: 't7', title: 'Obsidian (Extended Mix)', artist: 'Kevin de Vries' }] }),
      'PUT /api/admin/playlists/{id}/items/{spotifyTrackId}/match': (body, url) => {
        const sp = url.pathname.split('/')[6];
        const trackId = (body as { track_id: string | null }).track_id;
        items = items.map((i) =>
          i.spotify_track_id === sp
            ? { ...i, manual: true, track_id: trackId ?? undefined, local_title: trackId ? 'Obsidian (Extended Mix)' : undefined, match_method: trackId ? 'manual' : undefined }
            : i,
        );
        return undefined;
      },
      'PUT /api/admin/playlists/{id}/items/{spotifyTrackId}/hidden': (body, url) => {
        const sp = url.pathname.split('/')[6];
        items = items.map((i) => (i.spotify_track_id === sp ? { ...i, hidden: (body as { hidden: boolean }).hidden } : i));
        return undefined;
      },
    });
    renderAt('/playlist/p1');
    const user = userEvent.setup();

    // A wrong match is marked as not in the library.
    await user.click(await screen.findByRole('button', { name: /Wrong match: mark Domino/ }));
    await waitFor(() =>
      expect(calls.find((c) => c.method === 'PUT' && c.path === '/api/admin/playlists/p1/items/sp1/match')?.body).toEqual({ track_id: null }),
    );

    // A missing song gets its file picked by hand.
    await user.click(screen.getByRole('tab', { name: /Missing/ }));
    expect(await screen.findByText('Marked missing')).toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: 'Pick the file for Obsidian' }));
    const dialog = await screen.findByRole('dialog', { name: 'Pick the local file' });
    await user.click(await within(dialog).findByText('Obsidian (Extended Mix)'));
    await waitFor(() =>
      expect(calls.find((c) => c.method === 'PUT' && c.path === '/api/admin/playlists/p1/items/sp2/match')?.body).toEqual({ track_id: 't7' }),
    );
    expect(calls.some((c) => c.path === '/api/tracks')).toBe(true);

    // Hide it, then bring it back from the Hidden tab.
    await user.click(screen.getByRole('tab', { name: /In your library/ }));
    await user.click(await screen.findByRole('button', { name: /Hide Obsidian/ }));
    await waitFor(() =>
      expect(calls.find((c) => c.method === 'PUT' && c.path === '/api/admin/playlists/p1/items/sp2/hidden')?.body).toEqual({ hidden: true }),
    );
    await user.click(screen.getByRole('tab', { name: /Hidden/ }));
    await user.click(await screen.findByRole('button', { name: 'Show Obsidian again' }));
    await waitFor(() => expect(calls.filter((c) => c.path === '/api/admin/playlists/p1/items/sp2/hidden').at(-1)?.body).toEqual({ hidden: false }));
  });

  it('reviews and corrects genres from admin', async () => {
    let corrections: Record<string, unknown>[] = [];
    const song = { track_id: 't1', title: 'Domino', artist: 'Oxia', genre: null, source: 'unsure', unsure_reason: 'classifier_unsure', suggestion: 'house', hidden_by: 2, priority: 1 };
    const calls = signedIn({
      'GET /api/admin/health': () => ({ database: 'ok' }),
      'GET /api/admin/scans': () => ({ jobs: [] }),
      'GET /api/admin/users': () => ({ users: [admin] }),
      'GET /api/admin/genre-stations': () => ({ enabled: true, show_at: 25, hide_below: 20, genres: [] }),
      'GET /api/admin/pipeline': () => ({ runs: [] }),
      'GET /api/admin/genre-overview': () => ({
        songs: 40,
        decided: 39,
        unsure: 1,
        flagged: 0,
        to_review: 1,
        genres: [
          { id: 'techno', name: 'Techno', station: true, songs: 30, styles: [{ id: 'acid', name: 'Acid', station: true, songs: 4 }] },
          { id: 'house', name: 'House & Disco', station: true, songs: 9, styles: [] },
        ],
        test_score: { labels: 12, accuracy: 0.75, decides_at: 0.6, decides: 0.5, accuracy_when_deciding: 0.9 },
      }),
      'GET /api/admin/genre-review': () => ({
        total: 1,
        songs: 1,
        offset: 0,
        limit: 20,
        groups: [{ release_id: 'r1', release_title: 'Domino EP', release_artist: 'Oxia', compilation: false, priority: 1, songs: [song] }],
      }),
      'GET /api/admin/genre-corrections': () => ({ corrections }),
      'POST /api/admin/genre-corrections': (body) => {
        const b = body as { release_id?: string; genre: string; style?: string };
        corrections = [{ id: 'c1', scope: 'release', release_id: b.release_id, release_title: 'Domino EP', release_artist: 'Oxia', genre: b.genre, style: b.style, created_at: '2026-11-05T00:00:00Z' }];
        return { corrections, saved_id: 'c1' };
      },
      'DELETE /api/admin/genre-corrections/{id}': () => {
        corrections = [];
        return { corrections };
      },
      'POST /api/admin/releases/{id}/outside-genres/refetch': () => ({ status: 'queued' }),
    });
    // The old review address opens the Review tab.
    renderAt('/settings/genre-review');
    const user = userEvent.setup();
    expect(await screen.findByText('Hidden by 2 listeners')).toBeInTheDocument();
    expect(screen.getByText('Domino EP')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Accept House & Disco' })).toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: /Refetch outside sources/ }));
    await waitFor(() => expect(calls.some((c) => c.method === 'POST' && c.path === '/api/admin/releases/r1/outside-genres/refetch')).toBe(true));

    // Correct the whole release to a style of techno.
    await user.selectOptions(screen.getByRole('combobox', { name: 'Genre of Domino' }), 'techno');
    await user.selectOptions(screen.getByRole('combobox', { name: 'Style of Domino' }), 'acid');
    await user.selectOptions(screen.getByRole('combobox', { name: 'Correct for' }), 'release');
    await user.click(screen.getByRole('button', { name: 'Save' }));
    await waitFor(() =>
      expect(calls.find((c) => c.method === 'POST' && c.path === '/api/admin/genre-corrections')?.body).toEqual({ release_id: 'r1', genre: 'techno', style: 'acid' }),
    );
    expect(await screen.findByText(/Saved Acid for its release/)).toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: 'Undo' }));
    await waitFor(() => expect(calls.some((c) => c.method === 'DELETE' && c.path === '/api/admin/genre-corrections/c1')).toBe(true));

    // The Overview shows the test score; Corrections lists and undoes them.
    await user.click(screen.getByRole('tab', { name: /Overview/ }));
    expect(await screen.findByText('Test score')).toBeInTheDocument();
    expect(screen.getByText('90%')).toBeInTheDocument();
    corrections = [{ id: 'c2', scope: 'artist', artist: 'Oxia', genre: 'techno', created_at: '2026-11-05T00:00:00Z' }];
    await user.click(screen.getByRole('tab', { name: /Corrections/ }));
    expect(await screen.findByText('Everything by Oxia')).toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: 'Undo the correction of Everything by Oxia' }));
    await waitFor(() => expect(calls.some((c) => c.method === 'DELETE' && c.path === '/api/admin/genre-corrections/c2')).toBe(true));
  });

  it('lists the missing songs of a playlist', async () => {
    signedIn({
      'GET /api/playlists/{id}': () => ({
        playlist,
        items: [
          { spotify_track_id: 'a', title: 'Hymn', artists: ['Charlotte de Witte'], first_seen_at: '2026-10-01T00:00:00Z', last_seen_at: '2026-11-03T00:00:00Z', track_id: 't1', local_title: 'Hymn', local_artist: 'Charlotte de Witte', match_method: 'exact' },
          { spotify_track_id: 'b', title: 'drift away', artists: ['Amelie Lens'], first_seen_at: '2026-10-01T00:00:00Z', last_seen_at: '2026-11-03T00:00:00Z' },
        ],
      }),
    });
    renderAt('/playlist/p1');
    expect(await screen.findByRole('heading', { name: 'Techno Bunker' })).toBeInTheDocument();
    expect(screen.getAllByText('Hymn')).toHaveLength(2); // Spotify title and the local file
    expect(screen.queryByText('drift away')).not.toBeInTheDocument();
    await userEvent.setup().click(screen.getByRole('tab', { name: /Missing/ }));
    expect(screen.getByText('drift away')).toBeInTheDocument();
    expect(screen.getByText('Not in your library')).toBeInTheDocument();
    expect(screen.queryAllByText('Hymn')).toHaveLength(0);
  });

  it('shows a playlist Spotify cover once it is downloaded', async () => {
    signedIn({ 'GET /api/playlists': () => ({ playlists: [playlist, { ...playlist, id: 'p2', name: 'Deep House', has_cover: true }] }) });
    const { container } = renderAt('/playlists');
    expect(await screen.findByText('Deep House')).toBeInTheDocument();
    const covers = [...container.querySelectorAll('img')].map((img) => img.getAttribute('src'));
    expect(covers).toContain('/api/playlists/p2/cover');
    expect(covers).not.toContain('/api/playlists/p1/cover');
  });

  it('says how much of a station the preview shows', async () => {
    const queue = Array.from({ length: 120 }, (_, i) => ({ id: `t${i}`, title: `Song ${i}`, position: i, liked: false }));
    signedIn({
      'GET /api/stations/{id}': () => ({ ...station, track_count: 257 }),
      'GET /api/stations/{id}/queue': () => ({ queue }),
    });
    renderAt('/station/s1');
    expect(await screen.findByText(/showing 100 of 257 tracks/)).toBeInTheDocument();
    expect(screen.getByText('Song 99')).toBeInTheDocument();
    expect(screen.queryByText('Song 100')).not.toBeInTheDocument();
  });

  it('follows a running scan on the setup page instead of starting another', async () => {
    const running = {
      id: 'scan1', path: '/music', status: 'running', folders: { total: 10, done: 4, failed: 0 },
      stats: { total_files: 0, imported: 600, scanned: 0, features: 0, model_success: 0, model_failed: 0, failed_files: 0, failed_paths: [] },
    };
    const calls = fakeApi({
      'GET /api/setup/status': () => ({ setup_completed: false, has_users: true, track_count: 600 }),
      'GET /api/me': () => admin,
      'GET /api/admin/scans': () => ({ jobs: [running] }),
      'GET /api/admin/scan/{id}': () => running,
    });
    renderAt('/');
    expect(await screen.findByText('Importing folders: 4 of 10')).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: /Scan my library|Scan for changes/ })).not.toBeInTheDocument();
    expect(calls.some((c) => c.method === 'POST' && c.path === '/api/admin/scan')).toBe(false);
  });

  it('makes someone an admin from settings', async () => {
    let users = [admin, { id: 'u2', username: 'sam', is_admin: false }];
    const calls = signedIn({
      'GET /api/admin/users': () => ({ users }),
      'PUT /api/admin/users/{id}': (body) => {
        users = users.map((u) => (u.id === 'u2' ? { ...u, ...(body as object) } : u));
        return { user: users[1] };
      },
    });
    renderAt('/settings/people');
    const user = userEvent.setup();
    await user.click(await screen.findByRole('button', { name: 'Make admin' }));
    await waitFor(() => expect(calls.find((c) => c.method === 'PUT' && c.path === '/api/admin/users/u2')?.body).toEqual({ is_admin: true }));
    expect(await screen.findByRole('button', { name: 'Remove admin' })).toBeInTheDocument();
  });

  it('shows a listener only their own settings', async () => {
    signedIn({ 'GET /api/me': () => ({ ...admin, is_admin: false }) });
    renderAt('/settings');
    const user = userEvent.setup();
    const loudness = await screen.findByRole('switch', { name: 'Even out loudness' });
    expect(loudness).toHaveAttribute('aria-checked', 'true');
    await user.click(loudness);
    expect(JSON.parse(localStorage.getItem('ownwave.settings') ?? '{}').normalize).toBe(false);
    const nav = screen.getByRole('navigation', { name: 'Settings' });
    expect(within(nav).getByRole('link', { name: 'Password' })).toBeInTheDocument();
    expect(within(nav).queryByRole('link', { name: 'People' })).not.toBeInTheDocument();
  });

  it('opens settings as a popup over the page and closes back to it', async () => {
    signedIn({ 'GET /api/me': () => ({ ...admin, is_admin: false }) });
    renderAt('/');
    const user = userEvent.setup();
    await screen.findByText(/Good (morning|afternoon|evening)/);
    await user.click(screen.getByRole('button', { name: `Account: ${admin.username}` }));
    await user.click(screen.getByRole('menuitem', { name: 'Settings' }));
    const dialog = await screen.findByRole('dialog', { name: 'Settings' });
    expect(within(dialog).getByRole('switch', { name: 'Even out loudness' })).toBeInTheDocument();
    expect(screen.getByText(/Good (morning|afternoon|evening)/)).toBeInTheDocument();
    await user.keyboard('{Escape}');
    await waitFor(() => expect(screen.queryByRole('dialog', { name: 'Settings' })).not.toBeInTheDocument());
    expect(screen.getByText(/Good (morning|afternoon|evening)/)).toBeInTheDocument();
  });

  it('keeps non-admins out of admin', async () => {
    signedIn({ 'GET /api/me': () => ({ ...admin, is_admin: false }) });
    renderAt('/admin');
    expect(await screen.findByText(/Good (morning|afternoon|evening)/)).toBeInTheDocument();
  });

  describe('artists', () => {
    const virtua = { id: 'a1', name: 'Virtua' };
    const akraa = { id: 'a2', name: 'Akraa' };
    const song = (id: string, title: string, extra: Partial<Track> = {}): Track => ({ id, title, artist: 'Virtua', artists: [virtua], ...extra });
    const joint = song('j1', 'Stargaze', { artist: 'Virtua; Akraa', artists: [virtua, akraa] });
    const artistStation: Station = {
      ...station,
      id: 'as1',
      name: 'Virtua',
      shared: false,
      playlist_ids: [],
      genres: [],
      enhance: true,
      track_count: 40,
      artist: virtua,
      similar_songs: true,
      artist_track_count: 8,
      similar_track_count: 32,
    };
    const page: ArtistPage = {
      ...virtua,
      song_count: 8,
      similar_count: 32,
      main_genres: ['techno'],
      releases: [
        { id: 'r1', title: 'The Last Descent', songs: [1, 2, 3, 4, 5].map((n) => song(`d${n}`, `Descent ${n}`)) },
        { id: 'r2', title: 'Aether', songs: [joint] },
        { songs: [song('l1', 'Loose'), song('l2', 'Looser')] },
      ],
    };
    const queue: QueueTrack[] = [
      { ...joint, position: 0, liked: false },
      { id: 'q2', title: 'Afterglow', artist: 'Kabes', position: 1, liked: false, similar: true },
    ];
    const hrefs = (root: HTMLElement) => within(root).queryAllByRole('link').map((a) => a.getAttribute('href'));

    /** A server with one artist, whose station is made on request, once. */
    function artistServer(extra: Record<string, Handler> = {}, over: Partial<ArtistPage> = {}) {
      let mine = over.station;
      return signedIn({
        'GET /api/artists/{id}': () => ({ ...page, ...over, station: mine }),
        'GET /api/search': () => ({ tracks: [joint], albums: [], artists: [{ ...virtua, song_count: over.song_count ?? 8 }] }),
        'GET /api/search/stations': () => ({ results: [] }),
        'GET /api/stations': () => ({ stations: [station, ...(mine ? [mine] : [])] }),
        'POST /api/stations': () => (mine ??= artistStation),
        'GET /api/stations/{id}': () => mine ?? artistStation,
        'GET /api/stations/{id}/queue': () => ({ queue }),
        'GET /api/stations/{id}/hidden-tracks': () => ({ tracks: [] }),
        ...extra,
      });
    }
    const creations = (calls: ReturnType<typeof fakeApi>) => calls.filter((c) => c.method === 'POST' && c.path === '/api/stations');

    it('shows an artist with their songs by release and starts their station once', async () => {
      const calls = artistServer();
      renderAt('/artist/a1');
      const user = userEvent.setup();
      const main = await screen.findByRole('main');
      expect(await within(main).findByRole('heading', { name: 'Virtua', level: 1 })).toBeInTheDocument();
      expect(within(main).getByText('8 songs')).toBeInTheDocument();
      expect(within(main).getByText('2 releases')).toBeInTheDocument(); // not the songs without one
      expect(await within(main).findByRole('link', { name: 'Techno' })).toHaveAttribute('href', '/genre/techno');

      const release = within(main).getByRole('region', { name: 'The Last Descent' });
      expect(within(release).getAllByRole('listitem')).toHaveLength(3);
      await user.click(within(release).getByRole('button', { name: /Show 2 more/ }));
      expect(within(release).getAllByRole('listitem')).toHaveLength(5);
      expect(within(main).getByRole('region', { name: 'Songs without a release' })).toBeInTheDocument();
      expect(hrefs(within(main).getByRole('region', { name: 'Aether' }))).toEqual(['/artist/a1', '/artist/a2']);
      // Songs are for viewing only.
      expect(within(main).queryByRole('button', { name: /Like|Never play/ })).not.toBeInTheDocument();

      expect(within(main).getByText('Plays Virtua and songs that sound similar')).toBeInTheDocument();
      await user.click(within(main).getByRole('button', { name: 'Start station' }));
      expect(await within(main).findByRole('button', { name: 'Pause' })).toBeInTheDocument();
      expect(creations(calls).map((c) => c.body)).toEqual([{ artist_id: 'a1' }]);
      expect(calls.some((c) => c.path === '/api/stations/as1/queue')).toBe(true);
      expect(within(main).getByRole('link', { name: 'Go to your artist station' })).toHaveAttribute('href', '/station/as1');
      expect(within(main).queryByRole('button', { name: 'Start station' })).not.toBeInTheDocument();
      // The other places that list stations have it too.
      expect(await within(screen.getByRole('complementary', { name: 'Sidebar' })).findByText('Artist station · 40 tracks')).toBeInTheDocument();
    });

    it('keeps further releases behind a button', async () => {
      const releases = Array.from({ length: 7 }, (_, i) => ({ id: `r${i}`, title: `Album ${i}`, songs: [song(`s${i}`, `Song ${i}`)] }));
      artistServer({}, { releases });
      renderAt('/artist/a1');
      const more = await screen.findByRole('button', { name: 'Show 2 more releases' });
      expect(screen.queryByText('Album 5')).not.toBeInTheDocument();
      await userEvent.setup().click(more);
      expect(screen.getByText('Album 6')).toBeInTheDocument();
    });

    it('tells an unknown artist from a failed request', async () => {
      signedIn({
        'GET /api/artists/gone': () => {
          throw 404;
        },
        'GET /api/artists/down': () => {
          throw 500;
        },
      });
      renderAt('/artist/gone');
      expect(await screen.findByText('Artist not found')).toBeInTheDocument();
      cleanup();
      renderAt('/artist/down');
      expect(await screen.findByText('Could not load this artist')).toBeInTheDocument();
    });

    it('opens the artist page from search, each name of a joint credit on its own', async () => {
      artistServer();
      renderAt('/search?q=virtua');
      const user = userEvent.setup();
      const row = (await screen.findByText('Stargaze')).closest('li')!;
      expect(hrefs(row)).toEqual(['/artist/a1', '/artist/a2']);
      const results = screen.getByRole('heading', { name: 'Artists' }).closest('section')!;
      await user.click(within(results).getByRole('link', { name: 'Virtua' }));
      expect(await screen.findByRole('button', { name: 'Start station' })).toBeInTheDocument();
    });

    it('shows the credit as text while its artists are not known', async () => {
      artistServer({ 'GET /api/tracks': () => ({ tracks: [joint, { id: 'n1', title: 'New File', artist: 'Virtua; Akraa' }, { id: 'n2', title: 'Untagged' }] }) });
      vi.stubGlobal('IntersectionObserver', class { observe() {} disconnect() {} });
      renderAt('/library');
      await screen.findByText('New File');
      expect(screen.getByText('Virtua; Akraa')).toBeInTheDocument();
      expect(screen.getByText('Unknown artist')).toBeInTheDocument();
      expect(hrefs(screen.getByRole('main'))).toEqual(['/artist/a1', '/artist/a2']);
    });

    it('links the artists in the player, which closes the full view', async () => {
      artistServer({}, { station: artistStation });
      renderAt('/station/as1');
      const user = userEvent.setup();
      await user.click(await within(await screen.findByRole('main')).findByRole('button', { name: 'Play Virtua' }));
      await screen.findByText('Now playing and up next');
      // Desktop bar and phone bar: links of their own, not inside the button that opens the full view.
      const links = screen.getAllByRole('link', { name: 'Akraa' }).filter((a) => !screen.getByRole('main').contains(a));
      expect(links).toHaveLength(2);
      links.forEach((a) => expect(a.parentElement!.closest('button, a')).toBeNull());

      await user.click(screen.getAllByRole('button', { name: 'Open now playing' })[0]);
      const full = await screen.findByRole('dialog', { name: 'Now playing' });
      await user.click(within(full).getAllByRole('link', { name: 'Akraa' })[0]);
      await waitFor(() => expect(screen.queryByRole('dialog', { name: 'Now playing' })).not.toBeInTheDocument());
      expect(await screen.findByRole('region', { name: 'Aether' })).toBeInTheDocument();
    });

    it('creates an artist station in the window, and opens it', async () => {
      const calls = artistServer();
      renderAt('/stations');
      const user = userEvent.setup();
      await user.click(await within(await screen.findByRole('main')).findByRole('button', { name: /New station/ }));
      const dialog = await screen.findByRole('dialog', { name: 'New station' });
      expect(within(dialog).getByRole('group', { name: 'Playlists' })).toBeInTheDocument();
      await user.click(within(dialog).getByRole('tab', { name: 'Artist' }));
      expect(within(dialog).queryByRole('group', { name: 'Playlists' })).not.toBeInTheDocument();
      expect(within(dialog).getByRole('button', { name: 'Create station' })).toBeDisabled();

      await user.type(within(dialog).getByLabelText('Artist'), 'virt');
      await user.click(await within(dialog).findByRole('button', { name: /Virtua\s*8 songs/ }));
      const name = await within(dialog).findByLabelText('Name');
      expect(name).toHaveValue('Virtua');
      expect(within(dialog).getByText('Plays 40 tracks: 8 by Virtua and 32 similar.')).toBeInTheDocument();
      expect(within(dialog).queryByText(/repeat quickly/)).not.toBeInTheDocument();

      const similar = within(dialog).getByRole('switch', { name: 'Similar songs' });
      expect(similar).toBeChecked();
      await user.click(similar);
      expect(within(dialog).getByText('Plays 8 tracks by Virtua.')).toBeInTheDocument();
      expect(within(dialog).getByText(/Only 8 songs: this station will repeat quickly/)).toBeInTheDocument();

      await user.clear(name);
      await user.type(name, 'My Virtua');
      await user.click(within(dialog).getByRole('button', { name: 'Create station' }));
      expect(await screen.findByText('Your artist station')).toBeInTheDocument();
      expect(creations(calls).map((c) => c.body)).toEqual([{ artist_id: 'a1', similar_songs: false, name: 'My Virtua' }]);
    });

    it('keeps the name in step with the artist until it is typed, and does not warn from 10 songs', async () => {
      const calls = artistServer(
        {
          'GET /api/search': () => ({ tracks: [], albums: [], artists: [{ ...virtua, song_count: 10 }, { ...akraa, song_count: 10 }] }),
          'GET /api/artists/a2': () => ({ ...page, ...akraa, song_count: 10 }),
        },
        { song_count: 10 },
      );
      renderAt('/stations');
      const user = userEvent.setup();
      await user.click(await within(await screen.findByRole('main')).findByRole('button', { name: /New station/ }));
      const dialog = await screen.findByRole('dialog', { name: 'New station' });
      await user.click(within(dialog).getByRole('tab', { name: 'Artist' }));
      await user.type(within(dialog).getByLabelText('Artist'), 'a');
      await user.type(within(dialog).getByLabelText('Artist'), 'a');
      await user.click(await within(dialog).findByRole('button', { name: /Virtua/ }));
      expect(await within(dialog).findByLabelText('Name')).toHaveValue('Virtua');
      await user.click(within(dialog).getByRole('button', { name: 'Change artist' }));
      await user.type(within(dialog).getByLabelText('Artist'), 'ak');
      await user.click(await within(dialog).findByRole('button', { name: /Akraa/ }));
      expect(await within(dialog).findByLabelText('Name')).toHaveValue('Akraa');
      await user.click(within(dialog).getByRole('switch', { name: 'Similar songs' }));
      expect(within(dialog).queryByText(/repeat quickly/)).not.toBeInTheDocument();
      // An untouched name is the server's to fill in.
      await user.click(within(dialog).getByRole('button', { name: 'Create station' }));
      await waitFor(() => expect(creations(calls).map((c) => c.body)).toEqual([{ artist_id: 'a2', similar_songs: false }]));
    });

    it('opens the station the user already has of the artist', async () => {
      const calls = artistServer({}, { station: { ...artistStation, name: 'Evening Virtua' } });
      renderAt('/stations');
      const user = userEvent.setup();
      await user.click(await within(await screen.findByRole('main')).findByRole('button', { name: /New station/ }));
      const dialog = await screen.findByRole('dialog', { name: 'New station' });
      await user.click(within(dialog).getByRole('tab', { name: 'Artist' }));
      await user.type(within(dialog).getByLabelText('Artist'), 'virt');
      await user.click(await within(dialog).findByRole('button', { name: /Virtua/ }));
      expect(await within(dialog).findByText(/You already have a station of Virtua: “Evening Virtua”/)).toBeInTheDocument();
      expect(within(dialog).queryByLabelText('Name')).not.toBeInTheDocument();
      await user.click(within(dialog).getByRole('button', { name: 'Open station' }));
      expect(await screen.findByRole('heading', { name: 'Evening Virtua', level: 1 })).toBeInTheDocument();
      expect(creations(calls)).toHaveLength(0);
    });

    it('shows an artist station, marks its similar songs and edits only its name and switch', async () => {
      const sent: unknown[] = [];
      let current = artistStation;
      artistServer({
        'GET /api/stations/{id}': () => current,
        'PUT /api/stations/{id}': (body) => {
          sent.push(body);
          const change = body as { name?: string; similar_songs?: boolean };
          return (current = { ...current, ...change, enhance: !!change.similar_songs, ...(change.similar_songs ? {} : { track_count: 8, similar_track_count: 0 }) });
        },
      });
      renderAt('/station/as1');
      const user = userEvent.setup();
      expect(await screen.findByText('Your artist station')).toBeInTheDocument();
      const main = screen.getByRole('main');
      expect(main).toHaveTextContent('Virtua•40 tracks•8 by the artist, 32 similar');
      expect(main).not.toHaveTextContent('All genres');
      const rows = (await within(main).findAllByRole('row')).slice(1);
      expect(hrefs(rows[0])).toEqual(['/artist/a1', '/artist/a2']);
      expect(within(rows[0]).queryByText('Similar')).not.toBeInTheDocument();
      expect(within(rows[1]).getByText('Similar')).toBeInTheDocument();

      const similar = within(main).getByRole('button', { name: 'Similar songs' });
      expect(similar).toHaveAttribute('aria-pressed', 'true');
      expect(within(main).queryByRole('button', { name: /Enhance/ })).not.toBeInTheDocument();
      await user.click(similar);
      await waitFor(() => expect(similar).toHaveAttribute('aria-pressed', 'false'));
      expect(main).toHaveTextContent('8 tracks•8 by the artist');

      await user.click(within(main).getByRole('button', { name: 'Edit station' }));
      const dialog = await screen.findByRole('dialog', { name: 'Edit station' });
      expect(within(dialog).queryByRole('tab')).not.toBeInTheDocument();
      expect(within(dialog).queryByRole('checkbox')).not.toBeInTheDocument();
      await user.type(within(dialog).getByLabelText('Name'), ' Mix');
      await user.click(within(dialog).getByRole('switch', { name: 'Similar songs' }));
      await user.click(within(dialog).getByRole('button', { name: 'Save' }));
      await waitFor(() => expect(sent).toEqual([{ similar_songs: false }, { name: 'Virtua Mix', similar_songs: true }]));
    });

    it('says why an artist station is empty', async () => {
      const empty = { 'GET /api/stations/{id}/queue': () => ({ queue: [] }) };
      artistServer(empty, { song_count: 0, releases: [] });
      renderAt('/station/as1');
      expect(await screen.findByText(/Virtua has no songs in the library right now/)).toBeInTheDocument();
      cleanup();
      artistServer(empty);
      renderAt('/station/as1');
      expect(await screen.findByText('You hid or banned every song of this station.')).toBeInTheDocument();
    });

    it('offers to start the station again after it is deleted', async () => {
      vi.stubGlobal('confirm', () => true);
      let mine: Station | undefined = artistStation;
      artistServer({
        'GET /api/artists/{id}': () => ({ ...page, station: mine }),
        'DELETE /api/stations/{id}': () => {
          mine = undefined;
          return undefined;
        },
      });
      renderAt('/artist/a1');
      const user = userEvent.setup();
      await user.click(await screen.findByRole('link', { name: 'Go to your artist station' }));
      await user.click(await screen.findByRole('button', { name: 'Delete station' }));
      expect(await screen.findByRole('heading', { name: 'Stations' })).toBeInTheDocument();
      await user.click(screen.getByRole('button', { name: 'Back' }));
      await user.click(screen.getByRole('button', { name: 'Back' }));
      expect(await screen.findByRole('button', { name: 'Start station' })).toBeInTheDocument();
    });
  });

  describe('listens', () => {
    const other: Station = { ...station, id: 's2', name: 'Other' };
    const songs = (prefix: string) => Array.from({ length: 10 }, (_, i) => ({ id: `${prefix}${i}`, title: `Title ${prefix}${i}`, liked: false }));

    /** An audio element whose sound the tests turn on. */
    class TestAudio extends EventTarget {
      static all: TestAudio[] = [];
      src = '';
      currentTime = 0;
      duration = NaN;
      paused = true;
      volume = 1;
      preload = '';
      constructor() {
        super();
        TestAudio.all.push(this);
      }
      load() {}
      async play() {
        this.paused = false;
      }
      pause() {
        if (this.paused) return;
        this.paused = true;
        this.dispatchEvent(new Event('pause'));
      }
    }

    let skew: number;
    beforeEach(() => {
      skew = 0;
      TestAudio.all = [];
      vi.stubGlobal('Audio', TestAudio);
      const real = performance.now.bind(performance);
      vi.spyOn(performance, 'now').mockImplementation(() => real() + skew);
    });
    afterEach(() => vi.restoreAllMocks());

    const playingAudio = () => TestAudio.all.find((a) => !a.paused)!;
    const hear = (seconds: number) => {
      playingAudio().dispatchEvent(new Event('playing'));
      skew += seconds * 1000;
    };
    const pageEvent = (type: string, persisted: boolean) => window.dispatchEvent(Object.assign(new Event(type), { persisted }));

    async function playing(extra: Record<string, Handler> = {}) {
      const calls = signedIn({
        'GET /api/stations': () => ({ stations: [station, other] }),
        'GET /api/stations/s1/queue': () => ({ queue: songs('a') }),
        'GET /api/stations/s2/queue': () => ({ queue: songs('b') }),
        'POST /api/listens': () => undefined,
        'POST /api/tracks/{id}/played': () => undefined,
        'POST /api/tracks/{id}/feedback': () => undefined,
        'POST /api/stations/{id}/hidden-tracks': () => undefined,
        'POST /api/logout': () => undefined,
        ...extra,
      });
      renderAt('/');
      const user = userEvent.setup();
      await user.click((await screen.findAllByRole('button', { name: 'Play Bunker Techno' }))[0]);
      await waitFor(() => expect(playingAudio()?.src).toContain('/a0?'));
      const sent = () =>
        calls.filter((c) => c.path === '/api/listens').flatMap((c) => (c.body as { listens: Listen[] }).listens);
      const press = async (name: string) => user.click(screen.getAllByRole('button', { name })[0]);
      return { calls, sent, press };
    }

    it('reports a song the user leaves, with the seconds heard and its station', async () => {
      const { calls, sent, press } = await playing();
      hear(12);
      await press('Next');
      await waitFor(() => expect(sent()).toHaveLength(1));
      const [listen] = sent();
      expect(listen).toMatchObject({ track_id: 'a0', end_reason: 'next', from_type: 'station', from_id: 's1' });
      expect(listen.seconds_heard).toBeGreaterThanOrEqual(12);
      expect(listen.seconds_heard).toBeLessThan(17);
      // It may be the last thing the page sends.
      const request = vi.mocked(fetch).mock.calls.map(([r]) => r as Request).find((r) => r.url.endsWith('/api/listens'));
      expect(request?.keepalive).toBe(true);
      expect(calls.some((c) => c.path.endsWith('/played'))).toBe(false);
    });

    it('a ban of the playing song ends its listen as removed', async () => {
      const { sent, press } = await playing();
      hear(5);
      await press('Open now playing');
      await press('Never play Title a0');
      await waitFor(() => expect(sent()).toMatchObject([{ track_id: 'a0', end_reason: 'removed' }]));
    });

    it('keeps songs of the old station apart from the new one that is still loading', async () => {
      let answer: (v: unknown) => void = () => {};
      const { sent, press } = await playing({ 'GET /api/stations/s2/queue': () => new Promise((resolve) => (answer = resolve)) });
      hear(200);
      await press('Play Other');
      playingAudio().dispatchEvent(new Event('ended'));
      hear(3); // the next song of the old station
      answer({ queue: songs('b') });
      await waitFor(() => expect(playingAudio().src).toContain('/b0?'));
      hear(4);
      await press('Next');
      await waitFor(() => expect(sent()).toHaveLength(3));
      expect(sent()).toMatchObject([
        { track_id: 'a0', end_reason: 'finished', from_id: 's1' },
        { track_id: 'a1', end_reason: 'replaced', from_id: 's1' },
        { track_id: 'b0', end_reason: 'next', from_id: 's2' },
      ]);
    });

    it('reports the song when the page closes, also a paused one', async () => {
      const { sent, press } = await playing();
      hear(20);
      await press('Pause');
      skew += 60_000;
      pageEvent('pagehide', false);
      await waitFor(() => expect(sent()).toMatchObject([{ track_id: 'a0', end_reason: 'stopped' }]));
      expect(sent()[0].seconds_heard).toBeLessThan(25);
      cleanup();
      await new Promise((r) => setTimeout(r, 20));
      expect(sent()).toHaveLength(1);
    });

    it('when the page comes back, only what is heard from then on is a new listen', async () => {
      const { sent, press } = await playing();
      hear(20);
      pageEvent('pagehide', true);
      await waitFor(() => expect(sent()).toHaveLength(1));
      skew += 3_600_000;
      pageEvent('pageshow', true); // the browser kept the song going
      skew += 10_000;
      await press('Next');
      await waitFor(() => expect(sent()).toHaveLength(2));
      expect(sent()[1]).toMatchObject({ track_id: 'a0', end_reason: 'next' });
      expect(sent()[1].id).not.toBe(sent()[0].id);
      expect(sent()[1].seconds_heard).toBeLessThan(15);

      hear(20);
      pageEvent('pagehide', true);
      await waitFor(() => expect(sent()).toHaveLength(3));
      playingAudio().pause(); // this time the browser stopped it
      pageEvent('pageshow', true);
      await press('Next');
      await new Promise((r) => setTimeout(r, 20));
      expect(sent()).toHaveLength(3);
    });

    it('signing out reports the song while the server still knows the user', async () => {
      const { calls, sent } = await playing();
      hear(20);
      const user = userEvent.setup();
      await user.click(screen.getByRole('button', { name: 'Account: felix' }));
      await user.click(await screen.findByRole('menuitem', { name: 'Log out' }));
      await waitFor(() => expect(calls.some((c) => c.path === '/api/logout')).toBe(true));
      expect(sent()).toMatchObject([{ track_id: 'a0', end_reason: 'stopped' }]);
      const paths = calls.map((c) => c.path);
      expect(paths.indexOf('/api/listens')).toBeLessThan(paths.indexOf('/api/logout'));
      cleanup();
      await new Promise((r) => setTimeout(r, 20));
      expect(sent()).toHaveLength(1);
    });

    it('drops a report that failed, and sends none once the session is gone', async () => {
      let refuse: () => void = () => {};
      const { sent, press } = await playing({
        'POST /api/listens': () => new Promise((_, reject) => (refuse = () => reject(401))),
      });
      hear(20);
      await press('Next');
      hear(20); // this one ends when the refusal signs the user out
      await waitFor(() => expect(sent()).toHaveLength(1));
      refuse();
      expect(await screen.findByRole('button', { name: 'Log in' })).toBeInTheDocument();
      await new Promise((r) => setTimeout(r, 50));
      expect(sent()).toMatchObject([{ track_id: 'a0' }]);
    });
  });
});
