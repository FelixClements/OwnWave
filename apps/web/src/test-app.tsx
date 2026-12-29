import { vi } from 'vitest';
import { act, render, screen } from '@testing-library/react';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { MemoryRouter } from 'react-router-dom';
import { AuthProvider } from '@/lib/auth';
import type { Playlist, Station, Track } from '@/api/types';
import { AppRoutes } from './App';

/** The whole app on a fake server, for tests of its pages. */

export type Handler = (body: unknown, url: URL) => unknown;

/** A fake OwnWave API: "METHOD /path" -> handler (status 401 via a thrown number, or a status with what the server says). */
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
      } catch (e) {
        const { status, text } = typeof e === 'number' ? { status: e, text: 'unauthorized' } : (e as { status: number; text: string });
        return new Response(text, { status });
      }
    }),
  );
  return calls;
}

/** `staleTime`: how long answers count as fresh. The app has 30 seconds. */
export function renderAt(path: string, staleTime = 0) {
  const qc = new QueryClient({ defaultOptions: { queries: { retry: false, staleTime } } });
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

export const signedIn = (extra: Record<string, Handler> = {}) => {
  const listed = extra['GET /api/stations'] ?? (() => ({ stations: [station] }));
  return fakeApi({
    'GET /api/setup/status': () => ({ setup_completed: true, has_users: true }),
    'GET /api/me': () => admin,
    // All stations are on Home, unless a test says what is.
    'GET /api/home': async (body, url) => {
      const { stations } = (await listed(body, url)) as { stations: Station[] };
      return { new_user: false, sections: [{ type: 'your_stations', title: 'Your stations', items: stations.map((s) => ({ type: 'station', id: s.id, title: s.name, station: s })) }] };
    },
    'GET /api/stations': listed,
    'GET /api/playlists': () => ({ playlists: [playlist] }),
    'GET /api/personal-playlists': () => ({ playlists: [] }),
    'GET /api/genres': () => genres,
    'GET /api/browse': () => ({ id: 'recent', title: 'Recently played', items: [] }),
    'GET /api/admin/station-suggestions': () => ({ suggestions: [], min_tracks: 25 }),
    ...extra,
  });
};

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

/** Songs, and a server that has them in lists. */
export const oxia = { id: 'a1', name: 'Oxia' };
export const song = (id: string, extra: Partial<Track> = {}): Track => ({ id, title: `Title ${id}`, artist: 'Oxia', artists: [oxia], duration_seconds: 321, liked: false, banned: false, ...extra });
export const songs = (prefix: string, n: number, from = 0) => Array.from({ length: n }, (_, i) => song(`${prefix}${i + from}`));

/** Answers a list in pages, as the server does. */
export const paged = <T,>(name: string, rows: () => T[], defaultLimit = 100): Handler => (_body, url) => {
  const limit = Math.min(200, Number(url.searchParams.get('limit') ?? defaultLimit));
  const offset = Number(url.searchParams.get('offset') ?? 0);
  return { [name]: rows().slice(offset, offset + limit), total: rows().length };
};

export const playing = () => TestAudio.all.find((a) => !a.paused);
/** The song that plays, by the audio element. */
export const now = () => /stream\/([^?]+)/.exec(playing()?.src ?? '')?.[1];
/** The playing song plays to its end. */
export const finish = () => act(() => void playing()!.dispatchEvent(new Event('ended')));
export const at = (seconds: number) =>
  act(() => {
    const audio = playing()!;
    audio.duration = 321;
    audio.currentTime = seconds;
    audio.dispatchEvent(new Event('playing'));
    audio.dispatchEvent(new Event('timeupdate'));
  });
export const main = () => screen.getByRole('main');
export const bar = () => document.querySelector<HTMLElement>('[aria-label="Player"]')!;
export const settle = () => act(() => new Promise((r) => setTimeout(r, 30)));
