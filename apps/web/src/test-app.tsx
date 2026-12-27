import { vi } from 'vitest';
import { render } from '@testing-library/react';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { MemoryRouter } from 'react-router-dom';
import { AuthProvider } from '@/lib/auth';
import type { Playlist, Station } from '@/api/types';
import { AppRoutes } from './App';

/** The whole app on a fake server, for tests of its pages. */

export type Handler = (body: unknown, url: URL) => unknown;

/** A fake OwnWave API: "METHOD /path" -> handler (status 401 via a thrown number). */
export function fakeApi(routes: Record<string, Handler>) {
  const calls: { method: string; path: string; search: string; body: unknown }[] = [];
  vi.stubGlobal(
    'fetch',
    vi.fn(async (input: Request | string, init?: RequestInit) => {
      const req = input instanceof Request ? input : new Request(new URL(input, 'http://localhost'), init);
      const url = new URL(req.url);
      const text = req.method === 'GET' ? '' : await req.text();
      const body = text ? JSON.parse(text) : undefined;
      calls.push({ method: req.method, path: url.pathname, search: url.search, body });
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

export function renderAt(path: string) {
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

export const admin = { id: 'u1', username: 'felix', is_admin: true };
export const playlist: Playlist = { id: 'p1', spotify_id: 'sp1', name: 'Techno Bunker', track_count: 100, matched_count: 40, hidden_count: 0, pick_count: 12, has_cover: false };
export const station: Station = {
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
export const genreStation: Station = { ...station, id: 'g1', name: 'Techno', kind: 'genre', all_playlists: false, playlist_ids: [], track_count: 30 };
export const genres = {
  scored_tracks: 40,
  warnings: [],
  genres: [
    { genre: 'techno', name: 'Techno', primary_tracks: 30, tracks: 35, station: true },
    { genre: 'house', name: 'House', primary_tracks: 10, tracks: 12, station: true },
  ],
};

export const signedIn = (extra: Record<string, Handler> = {}) =>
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

/** An audio element whose sound the tests turn on. */
export class TestAudio extends EventTarget {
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
