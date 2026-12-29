import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { hideMessage, showMessage } from '@/lib/message';
import { TestAudio, admin, at, bar, paged, playing, renderAt, settle, signedIn, songs, type Handler } from '@/test-app';

const sam = { id: 'u2', username: 'sam', is_admin: false };
const never = () => new Promise<never>(() => {});

/** A server with a session: /api/me and what needs a user go by the cookie, as the real one does. */
function server(extra: Record<string, Handler> = {}) {
  const session = { user: admin as typeof admin | null };
  const calls = signedIn({
    'GET /api/me': () => {
      if (!session.user) throw 401;
      return session.user;
    },
    'POST /api/login': (body) => {
      session.user = (body as { username: string }).username === 'sam' ? sam : admin;
      return { user: session.user };
    },
    'POST /api/logout': () => {
      session.user = null;
      return { status: 'ok' };
    },
    'GET /api/tracks': paged('tracks', () => songs('t', 6)),
    'GET /api/tracks/{id}': (_b, url) => ({ id: url.pathname.split('/')[3], title: 'x' }),
    'GET /api/feedback': paged('tracks', () => []),
    'GET /api/history': paged('history', () => []),
    'GET /api/search': () => ({ tracks: songs('s', 3), albums: [], artists: [], releases: [] }),
    'GET /api/search/stations': () => ({ results: [] }),
    'GET /api/stations/{id}/queue': () => ({ queue: songs('b', 12) }),
    'POST /api/listens': () => undefined,
    'POST /api/tracks/{id}/played': () => undefined,
    ...extra,
  });
  return { calls, session, paths: () => calls.map((c) => `${c.method} ${c.path}`) };
}

describe('Logging out', () => {
  let user: ReturnType<typeof userEvent.setup>;
  beforeEach(() => {
    user = userEvent.setup();
    localStorage.clear();
    TestAudio.all = [];
    vi.stubGlobal('Audio', TestAudio);
  });
  afterEach(() => {
    cleanup();
    hideMessage();
    vi.unstubAllGlobals();
  });

  const logOut = async (name = 'felix') => {
    await user.click(await screen.findByRole('button', { name: `Account: ${name}` }));
    await user.click(screen.getByRole('menuitem', { name: 'Log out' }));
  };
  const logIn = async (name: string) => {
    await user.type(await screen.findByLabelText('Username'), name);
    await user.type(screen.getByLabelText('Password'), 'password123');
    await user.click(screen.getByRole('button', { name: 'Log in' }));
  };
  const loginPage = () => screen.findByRole('button', { name: 'Log in' }, { timeout: 500 });

  it.each(['/', '/stations', '/library?tab=tracks', '/search?q=deep', '/playlists', '/nothing-here'])(
    'shows the login page at once and asks nothing more (%s)',
    async (path) => {
      const { calls, paths } = server({ 'POST /api/logout': never }); // the server does not answer
      renderAt(path);
      await screen.findByRole('main');
      await settle();
      const before = calls.length;
      await logOut();
      expect(await loginPage()).toBeInTheDocument();
      expect(screen.queryByRole('main')).not.toBeInTheDocument();
      await settle();
      expect(paths().slice(before)).toEqual(['POST /api/logout']);
    },
  );

  it('works from the settings too', async () => {
    server();
    renderAt('/settings/playback');
    await user.click(await screen.findByRole('button', { name: 'Log out' }));
    expect(await loginPage()).toBeInTheDocument();
  });

  it('works when the server is away', async () => {
    server({
      'POST /api/logout': () => {
        throw { status: 502, text: 'bad gateway' };
      },
    });
    renderAt('/');
    await logOut();
    expect(await loginPage()).toBeInTheDocument();
  });

  it('does not let the last request for the user hold up the log out', async () => {
    const { paths } = server({ 'POST /api/listens': never });
    renderAt('/library?tab=tracks');
    await user.click(await screen.findByRole('button', { name: 'Play Title t1 by Oxia' }));
    at(20);
    await logOut();
    expect(await loginPage()).toBeInTheDocument();
    await waitFor(() => expect(paths()).toContain('POST /api/logout'), { timeout: 4000 });
  });

  it('stops the music, and leaves nothing of it in the player, the title and the keys of the keyboard', async () => {
    const actions = new Map<string, unknown>();
    const mediaSession = { metadata: null as unknown, playbackState: 'none', setActionHandler: (name: string, fn: unknown) => actions.set(name, fn) };
    vi.stubGlobal('MediaMetadata', class {});
    Object.defineProperty(navigator, 'mediaSession', { value: mediaSession, configurable: true });
    try {
      server();
      renderAt('/library?tab=tracks');
      await user.click(await screen.findByRole('button', { name: 'Play Title t1 by Oxia' }));
      at(20);
      expect(document.title).toContain('Title t1');
      expect(mediaSession.metadata).not.toBeNull();
      await logOut();
      await loginPage();
      expect(playing()).toBeUndefined();
      expect(TestAudio.all.map((a) => a.src)).toEqual(['', '']); // nothing loads on
      expect(document.title).toBe('OwnWave');
      expect(mediaSession).toMatchObject({ metadata: null, playbackState: 'none' });
      expect([...actions.values()].filter(Boolean)).toEqual([]);

      await logIn('sam');
      expect(await within(bar()).findByText('Pick a station or a song to start listening')).toBeInTheDocument();
      expect(bar()).not.toHaveTextContent('0:20');
      expect(bar()).not.toHaveTextContent('5:21');
    } finally {
      Reflect.deleteProperty(navigator, 'mediaSession');
    }
  });

  it('shows the next user only what is theirs, from the start page on', async () => {
    const { session } = server({
      'GET /api/stations': () => ({ stations: [{ id: 's', name: session.user === sam ? 'Of Sam' : 'Of Felix', shared: false, kind: 'custom', all_playlists: true, playlist_ids: [], genres: [], main_genres: [], enhance: false, track_count: 1, updated_at: '' }] }),
    });
    renderAt('/library?tab=tracks', 30_000);
    const sidebar = async () => within(await screen.findByRole('complementary', { name: 'Sidebar' }));
    expect(await (await sidebar()).findByText('Of Felix')).toBeInTheDocument();
    await logOut();
    await logIn('sam');
    expect(await (await sidebar()).findByText('Of Sam')).toBeInTheDocument();
    expect(screen.queryByText('Of Felix')).not.toBeInTheDocument();
    // Not on the page that the first user left.
    expect(within(screen.getByRole('complementary', { name: 'Sidebar' })).getByRole('link', { name: 'Home' })).toHaveAttribute('aria-current', 'page');
  });

  it('forgets answers that were still on their way, good ones and refusals', async () => {
    const late: ((answer: 'songs' | 401) => void)[] = [];
    server({
      'GET /api/tracks': () => new Promise((resolve, reject) => late.push((a) => (a === 401 ? reject(401) : resolve({ tracks: songs('t', 6), total: 6 })))),
      // Changing the name asks who is signed in again.
      'GET /api/stations/{id}/queue': never,
    });
    renderAt('/library?tab=tracks');
    await waitFor(() => expect(late.length).toBeGreaterThan(0));
    await logOut();
    await logIn('sam');
    expect(await screen.findByRole('button', { name: 'Account: sam' })).toBeInTheDocument();
    // The session of the first user is over, not that of the second.
    late.forEach((answer) => answer(401));
    await settle();
    expect(screen.getByRole('button', { name: 'Account: sam' })).toBeInTheDocument();
  });

  it('takes a message to the first user away', async () => {
    server();
    renderAt('/');
    await screen.findByRole('main');
    showMessage('Could not add the song to “Secret plans”');
    await logOut();
    await logIn('sam');
    await screen.findByRole('button', { name: 'Account: sam' });
    expect(screen.queryByText(/Secret plans/)).not.toBeInTheDocument();
  });

  it('signs the next user in after the log out, which would end their session too', async () => {
    let answer: () => void = () => {};
    const { calls, paths, session } = server({
      'POST /api/logout': () =>
        new Promise((resolve) => {
          answer = () => {
            session.user = null;
            resolve({ status: 'ok' });
          };
        }),
    });
    renderAt('/');
    await logOut();
    await logIn('sam');
    await settle();
    expect(paths()).not.toContain('POST /api/login');
    answer();
    expect(await screen.findByRole('button', { name: 'Account: sam' })).toBeInTheDocument();
    expect(calls.filter((c) => c.path === '/api/login')).toHaveLength(1);
  });

  it('is made good at the next start when the server did not hear of it', async () => {
    let away = true;
    const { paths, session, calls } = server({
      'POST /api/logout': () => {
        if (away) throw { status: 502, text: 'bad gateway' };
        session.user = null;
        return { status: 'ok' };
      },
    });
    renderAt('/');
    await logOut();
    await loginPage();
    await settle();
    cleanup(); // the page is loaded again, and the cookie is still there
    away = false;
    const before = calls.length;
    renderAt('/');
    expect(await loginPage()).toBeInTheDocument();
    expect(screen.queryByRole('main')).not.toBeInTheDocument();
    expect(paths().slice(before).filter((p) => /me|logout/.test(p))).toEqual(['POST /api/logout', 'GET /api/me']);

    await logIn('felix');
    await screen.findByRole('button', { name: 'Account: felix' });
    cleanup();
    renderAt('/'); // that was once
    expect(await screen.findByRole('button', { name: 'Account: felix' })).toBeInTheDocument();
  });

  describe('with a second tab open', () => {
    /** What another tab stored, as the browser tells this one. */
    const elsewhere = (key: string, value: string | null) => {
      if (value === null) localStorage.removeItem(key);
      else localStorage.setItem(key, value);
      act(() => void window.dispatchEvent(new StorageEvent('storage', { key, newValue: value, storageArea: localStorage })));
    };

    it('shows the login page there too, and stops the music', async () => {
      const { paths } = server();
      renderAt('/library?tab=tracks');
      await user.click(await screen.findByRole('button', { name: 'Play Title t1 by Oxia' }));
      at(20);
      await waitFor(() => expect(localStorage.getItem('ownwave.user')).toBe(admin.id));
      elsewhere('ownwave.user', null);
      elsewhere('ownwave.logout', '1');
      expect(await loginPage()).toBeInTheDocument();
      expect(playing()).toBeUndefined();
      expect(localStorage.getItem(`ownwave.queue.${admin.id}`)).toBeNull();
      await settle();
      expect(paths()).not.toContain('POST /api/logout'); // the other tab does that
    });

    it('shows the next user there, from the start page on, and nothing of the first', async () => {
      const { session, paths } = server();
      renderAt('/library?tab=tracks');
      await screen.findByRole('button', { name: 'Account: felix' });
      elsewhere('ownwave.user', null);
      elsewhere('ownwave.logout', '1');
      await loginPage();
      session.user = sam;
      elsewhere('ownwave.logout', null);
      elsewhere('ownwave.user', sam.id);
      expect(await screen.findByRole('button', { name: 'Account: sam' })).toBeInTheDocument();
      expect(within(screen.getByRole('complementary', { name: 'Sidebar' })).getByRole('link', { name: 'Home' })).toHaveAttribute('aria-current', 'page');
      expect(paths()).not.toContain('POST /api/login');
    });

    it('follows another user also without a log out, and after it slept', async () => {
      const { session } = server();
      renderAt('/library?tab=tracks');
      await screen.findByRole('button', { name: 'Account: felix' });
      session.user = sam;
      localStorage.setItem('ownwave.user', sam.id); // nobody told this tab
      act(() => void document.dispatchEvent(new Event('visibilitychange')));
      expect(await screen.findByRole('button', { name: 'Account: sam' })).toBeInTheDocument();
      expect(screen.queryByRole('button', { name: 'Account: felix' })).not.toBeInTheDocument();
    });

    it('stays as it is while the same user is signed in', async () => {
      const { calls } = server();
      renderAt('/library?tab=tracks');
      await screen.findByRole('button', { name: 'Account: felix' });
      await settle();
      const before = calls.length;
      elsewhere('ownwave.user', admin.id);
      act(() => void document.dispatchEvent(new Event('visibilitychange')));
      await settle();
      expect(calls).toHaveLength(before);
      expect(screen.getByRole('button', { name: 'Account: felix' })).toBeInTheDocument();
    });
  });
});
