import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import type { ArtistPage, FollowedArtist, Listen, PersonalPlaylist, ReleasePage, SavedRelease, Station } from '@/api/types';
import { hideMessage } from '@/lib/message';
import { updateSettings } from '@/lib/settings';
import { TestAudio, admin, at, bar, finish, main, now, oxia, paged, playlist, renderAt, settle, signedIn, song, songs, station, type Handler } from '@/test-app';

const day = (n: number) => new Date(Date.UTC(2026, 11, n)).toISOString();
const unknown = (text = 'not found') => ({ status: 404, text });

/** The saves and follows of one user on a fake server, with the rules of the real one. */
class FakeMusic {
  releases = new Map<string, { title: string; album_artist?: string; year?: number; tracks: string[] }>();
  artists = new Map<string, { name: string; tracks: string[]; station?: Station }>();
  saves: { id: string; at: string }[] = [];
  follows: { id: string; at: string }[] = [];
  private clock = 0;
  /** Runs before each request is answered. */
  before: (what: string) => unknown = () => {};

  release(id: string, title: string, extra: Partial<{ album_artist: string; year: number; tracks: string[] }> = {}) {
    this.releases.set(id, { title, album_artist: 'Oxia', tracks: [`${id}-1`, `${id}-2`], ...extra });
    return this;
  }
  artist(id: string, name: string, tracks = [`${id}-1`, `${id}-2`], theirs?: Station) {
    this.artists.set(id, { name, tracks, station: theirs });
    return this;
  }
  save(...ids: string[]) {
    for (const id of ids) this.saves = [{ id, at: this.time() }, ...this.saves.filter((s) => s.id !== id)];
    return this;
  }
  follow(...ids: string[]) {
    for (const id of ids) this.follows = [{ id, at: this.time() }, ...this.follows.filter((s) => s.id !== id)];
    return this;
  }
  /** A scan files the songs of a release under another id. */
  move(from: string, to: string) {
    this.releases.set(to, this.releases.get(from)!);
    this.releases.delete(from);
    this.saves = this.saves.map((s) => (s.id === from ? { ...s, id: to } : s));
    this.moved.set(from, to);
  }
  private moved = new Map<string, string>();
  private time = () => day(++this.clock);

  private visible(id: string) {
    const a = this.artists.get(id);
    if (!a || !(a.tracks.length || a.station || this.follows.some((f) => f.id === id))) throw unknown('artist not found');
    return a;
  }
  releasePage(id: string): ReleasePage {
    const r = this.releases.get(id);
    if (!r) throw unknown('release not found');
    return { id, title: r.title, album_artist: r.album_artist, is_compilation: false, song_count: r.tracks.length, duration_seconds: 321, songs: this.songsOf(id), saved: this.saves.some((s) => s.id === id) };
  }
  private songsOf(id: string) {
    const { title, tracks, album_artist } = this.releases.get(id)!;
    const artists = [...this.artists].filter(([, a]) => a.name === album_artist).map(([id, a]) => ({ id, name: a.name }));
    return tracks.map((t) => song(t, { album: title, release_id: id, artists }));
  }
  artistPage(id: string): ArtistPage {
    const a = this.visible(id);
    const theirs = [...this.releases].filter(([, r]) => r.album_artist === a.name).map(([id, r]) => ({ id, title: r.title, songs: this.songsOf(id) }));
    return { id, name: a.name, song_count: a.tracks.length, main_genres: [], similar_count: 0, releases: a.tracks.length ? [{ title: 'Some', id: 'some', songs: a.tracks.map((t) => song(t)) }, ...theirs] : [], station: a.station, followed: this.follows.some((f) => f.id === id) };
  }
  savedReleases = (): SavedRelease[] => this.saves.map(({ id, at }) => ({ id, title: this.releases.get(id)!.title, album_artist: this.releases.get(id)!.album_artist, year: this.releases.get(id)!.year, song_count: this.releases.get(id)!.tracks.length, saved_at: at }));
  followedArtists = (): FollowedArtist[] => this.follows.map(({ id, at }) => ({ id, name: this.artists.get(id)!.name, song_count: this.artists.get(id)!.tracks.length, followed_at: at }));

  routes(): Record<string, Handler> {
    const on =
      (fn: (id: string) => unknown): Handler =>
      async (_body, url) => {
        await this.before(url.pathname);
        return fn(url.pathname.split('/')[3]);
      };
    const change = (name: string, fn: (id: string) => unknown): Handler => async (_b, url) => {
      await this.before(name);
      return void fn(url.pathname.split('/')[3]);
    };
    return {
      'GET /api/saved-releases': on(() => ({ releases: this.savedReleases() })),
      'GET /api/followed-artists': on(() => ({ artists: this.followedArtists() })),
      'GET /api/releases/{id}': on((id) => this.releasePage(id)),
      'GET /api/artists/{id}': on((id) => this.artistPage(id)),
      'PUT /api/releases/{id}/saved': change('save', (id) => {
        this.releasePage(id);
        if (!this.saves.some((s) => s.id === id)) this.save(id);
      }),
      'DELETE /api/releases/{id}/saved': change('unsave', (id) => {
        this.saves = this.saves.filter((s) => s.id !== id && s.id !== this.moved.get(id));
      }),
      'PUT /api/artists/{id}/followed': change('follow', (id) => {
        this.visible(id);
        if (!this.follows.some((s) => s.id === id)) this.follow(id);
      }),
      'DELETE /api/artists/{id}/followed': change('unfollow', (id) => {
        this.follows = this.follows.filter((s) => s.id !== id);
      }),
      // Without the release: the server leaves it out here.
      'GET /api/tracks/{id}': on((id) => ({ id, title: `Title ${id}` })),
    };
  }
}

/** An answer that waits until the test lets it go. */
function gate() {
  let open = () => {};
  const passed = new Promise<void>((r) => (open = r));
  return { passed, open };
}

describe('the library', () => {
  let user: ReturnType<typeof userEvent.setup>;
  let music: FakeMusic;
  beforeEach(() => {
    localStorage.clear();
    updateSettings({ librarySort: {} });
    hideMessage();
    TestAudio.all = [];
    vi.stubGlobal('Audio', TestAudio);
    vi.stubGlobal('IntersectionObserver', class { observe() {} disconnect() {} });
    user = userEvent.setup();
    music = new FakeMusic().release('r1', 'First').release('r2', 'Second').release('r3', 'Third').artist('a1', 'Oxia').artist('a2', 'Akraa').artist('a3', 'Virtua');
  });
  afterEach(() => {
    cleanup();
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
  });

  function server(extra: Record<string, Handler> = {}) {
    const calls = signedIn({
      'GET /api/tracks': paged('tracks', () => songs('t', 3)),
      'GET /api/feedback': (b, url) => paged('tracks', () => (url.searchParams.get('feedback') === 'like' ? songs('l', 2) : []))(b, url),
      'GET /api/history': paged('history', () => []),
      'GET /api/stations/{id}/queue': () => ({ queue: songs('q', 2).map((s, position) => ({ ...s, position })) }),
      'POST /api/listens': () => undefined,
      'POST /api/tracks/{id}/played': () => undefined,
      'POST /api/logout': () => undefined,
      ...music.routes(),
      ...extra,
    });
    return {
      calls,
      /** The changes the server was asked for. */
      changes: () => calls.filter((c) => /\/(saved|followed)$/.test(c.path)).map((c) => `${c.method} ${c.path.replace('/api/', '')}`),
      asked: (path: string) => calls.filter((c) => c.method === 'GET' && c.path === path).length,
      listens: () => calls.filter((c) => c.path === '/api/listens').flatMap((c) => (c.body as { listens: Listen[] }).listens).map((l) => [l.track_id, l.from_type, l.from_id]),
    };
  }
  const page = async () => within(await screen.findByRole('main'));
  const button = async (name: string | RegExp) => (await page()).findByRole('button', { name });
  const press = async (name: string | RegExp) => user.click(await button(name));
  const open = async (name: string | RegExp) => user.click(await (await page()).findByRole('link', { name }));
  const tab = async (name: string) => user.click(await screen.findByRole('tab', { name }));
  const go = async (name: string) => user.click(await within(await screen.findByRole('complementary', { name: 'Sidebar' })).findByRole('link', { name }));
  const back = async () => user.click(screen.getByRole('button', { name: 'Back' }));
  const message = () => document.querySelector('[data-message]')?.textContent?.replace(/[\u2068\u2069]/g, '');
  const says = (text: string) => waitFor(() => expect(message()).toBe(text));
  const cards = () => [...main().querySelectorAll('li[aria-posinset] a')].map((a) => a.textContent);
  const shows = (...names: string[]) => waitFor(() => expect(cards()).toEqual(names));
  const isOn = async (name: string, on: boolean) => {
    const b = await button(name);
    await waitFor(() => expect(b).toHaveAttribute('aria-pressed', String(on)));
    return b;
  };
  const comeBack = () => act(() => void document.dispatchEvent(new Event('visibilitychange', { bubbles: true })));
  const filterBy = async (text: string) => {
    const field = await (await page()).findByRole('textbox', { name: /^Filter/ });
    await user.clear(field);
    if (text) await user.type(field, text);
  };
  const sortBy = async (name: string) => user.selectOptions(await (await page()).findByRole('combobox', { name: /^Sort/ }), name);

  describe('saving a release', () => {
    it('shows at once, on its page and in the library, and is asked once', async () => {
      music.save('r2');
      const { changes } = server();
      renderAt('/library?tab=releases', 30_000);
      await shows('Second');
      cleanup();
      const waits = gate();
      music.before = (what) => (what === 'save' ? waits.passed : undefined);
      renderAt('/release/r1', 30_000);
      const save = await isOn('Save First', false);
      expect(save).toHaveTextContent('Save');
      await user.click(save);
      expect(save).toHaveAttribute('aria-pressed', 'true');
      expect(save).toHaveTextContent('Saved');
      expect(music.saves.map((s) => s.id)).toEqual(['r2']); // the server has not answered
      await go('Library');
      await tab('Releases');
      await shows('First', 'Second');
      waits.open();
      await settle();
      await shows('First', 'Second');
      expect(changes()).toEqual(['PUT releases/r1/saved']);
      // Opened again from the cache.
      await open('First');
      await user.click(await isOn('Save First', true));
      await isOn('Save First', false);
      await back();
      await shows('Second');
      expect(changes()).toEqual(['PUT releases/r1/saved', 'DELETE releases/r1/saved']);
    });

    it.each([
      [500, 'Internal server error', 'Could not save “First”: Internal server error'],
      [503, 'try again in a minute', 'Could not save “First”: try again in a minute'],
    ])('goes back with a message when the server refuses (%i)', async (status, text, said) => {
      server();
      music.before = (what) => {
        if (what === 'save') throw { status, text };
      };
      renderAt('/release/r1');
      await press('Save First');
      await says(said);
      await isOn('Save First', false);
      expect(await button('Save First')).toHaveFocus();
    });

    it('goes back when a release cannot be taken off, also in the list', async () => {
      music.save('r1');
      server();
      music.before = (what) => {
        if (what === 'unsave') throw { status: 500, text: 'down' };
      };
      renderAt('/release/r1');
      await user.click(await isOn('Save First', true));
      await says('“First” is still saved: down');
      await isOn('Save First', true);
      await go('Library');
      await tab('Releases');
      await shows('First');
    });

    it('says when the server cannot be reached', async () => {
      server();
      renderAt('/release/r1');
      const save = await button('Save First');
      const real = fetch;
      vi.stubGlobal('fetch', (req: Request) => (req.method === 'PUT' ? Promise.reject(new TypeError('Failed to fetch')) : real(req)));
      await user.click(save);
      await says('Could not save “First”: the server cannot be reached');
      await isOn('Save First', false);
    });

    it.each([
      [2, false, ['PUT', 'DELETE']],
      [3, true, ['PUT']],
      [6, false, ['PUT', 'DELETE']],
    ])('ends where the user left it after %i quick presses on a slow server', async (times, on, sent) => {
      const waits = gate();
      let atOnce = 0;
      let most = 0;
      music.before = async (what) => {
        if (!['save', 'unsave'].includes(what)) return;
        most = Math.max(most, ++atOnce);
        await waits.passed;
        atOnce--;
      };
      const { changes } = server();
      renderAt('/release/r1');
      const save = await isOn('Save First', false);
      for (let i = 0; i < times; i++) await user.click(save);
      expect(save).toHaveAttribute('aria-pressed', String(on));
      expect(changes()).toHaveLength(1);
      waits.open();
      await waitFor(() => expect(changes()).toEqual(sent.map((m) => `${m} releases/r1/saved`)));
      await settle();
      expect(music.saves.map((s) => s.id)).toEqual(on ? ['r1'] : []);
      expect(save).toHaveAttribute('aria-pressed', String(on));
      expect(most).toBe(1);
    });

    it('is not undone by an answer from before it', async () => {
      music.save('r2');
      server();
      renderAt('/release/r1');
      const save = await isOn('Save First', false);
      // The page is asked for again, and the answer is old by the time it comes.
      const late = gate();
      const old = music.releasePage('r1');
      const { asked } = server({
        'GET /api/releases/r1': async () => {
          if (asked('/api/releases/r1') > 1) return music.releasePage('r1');
          await late.passed;
          return old;
        },
      });
      comeBack();
      await waitFor(() => expect(asked('/api/releases/r1')).toBe(1));
      await user.click(save);
      await waitFor(() => expect(music.saves[0].id).toBe('r1'));
      late.open();
      await settle();
      expect(save).toHaveAttribute('aria-pressed', 'true');
    });

    it('is not missing from a list that was asked for before it', async () => {
      const late = gate();
      const next = gate();
      const { asked } = server({
        'GET /api/saved-releases': async () => {
          const answer = { releases: music.savedReleases() };
          await (asked('/api/saved-releases') > 1 ? next : late).passed;
          return answer;
        },
      });
      renderAt('/release/r1', 30_000);
      await isOn('Save First', false);
      await go('Library');
      await tab('Releases');
      await waitFor(() => expect(asked('/api/saved-releases')).toBe(1));
      await back();
      await user.click(await isOn('Save First', false));
      await waitFor(() => expect(music.saves.map((s) => s.id)).toEqual(['r1']));
      await settle();
      late.open();
      await settle();
      await go('Library');
      await tab('Releases');
      await settle();
      expect(screen.queryByText('No saved releases yet')).not.toBeInTheDocument();
      next.open();
      await shows('First');
    });

    it('ends with the session: nothing more is sent, and the next user hears nothing of it', async () => {
      let there: typeof admin | null = admin;
      const waits = gate();
      const { changes } = server({
        'GET /api/me': () => {
          if (!there) throw 401;
          return there;
        },
        'POST /api/login': () => (there = { ...admin, id: 'u2', username: 'ada' }),
      });
      music.before = async (what) => {
        if (what === 'save') {
          await waits.passed;
          throw { status: 500, text: 'Internal server error' };
        }
        if (!there) throw 401;
      };
      renderAt('/release/r1');
      const save = await isOn('Save First', false);
      await user.click(save);
      there = null;
      comeBack();
      await user.type(await screen.findByLabelText('Username'), 'ada');
      await user.type(screen.getByLabelText('Password'), 'x');
      await user.keyboard('{Enter}');
      await isOn('Save First', false);
      waits.open();
      await settle();
      expect(changes()).toEqual(['PUT releases/r1/saved']);
      expect(message()).toBeUndefined();
    });

    it('on another device shows when the user opens the list again', async () => {
      server();
      renderAt('/library?tab=releases', 30_000);
      await screen.findByText('No saved releases yet');
      await tab('Artists');
      await screen.findByText('You follow no artists yet');
      music.save('r1').follow('a1');
      await tab('Releases');
      await shows('First');
      await tab('Artists');
      await shows('Oxia');
    });

    it('on another device shows when the user comes back to the window', async () => {
      server();
      renderAt('/release/r1', 30_000);
      await isOn('Save First', false);
      music.save('r1');
      comeBack();
      await isOn('Save First', true);
      await go('Library');
      await tab('Releases');
      await shows('First');
      music.save('r3');
      comeBack();
      await shows('Third', 'First');
    });
  });

  describe('a release that a scan has made again', () => {
    it('is saved from its old page, which becomes the new one', async () => {
      server();
      renderAt('/release/r1');
      const save = await isOn('Save First', false);
      music.move('r1', 'r9');
      await user.click(save);
      await waitFor(() => expect(music.saves.map((s) => s.id)).toEqual(['r9']));
      await isOn('Save First', true);
      expect(message()).toBeUndefined();
      await press('Play First');
      await waitFor(() => expect(now()).toBe('r1-1'));
      expect(within(bar()).getAllByRole('link', { name: 'First' }).at(-1)).toHaveAttribute('href', '/release/r9');
    });

    it('is taken off from its old page', async () => {
      music.save('r1');
      server();
      renderAt('/release/r1');
      const save = await isOn('Save First', true);
      music.move('r1', 'r9');
      await user.click(save);
      await waitFor(() => expect(music.saves).toEqual([]));
      await isOn('Save First', false);
      expect(message()).toBeUndefined();
    });

    it('is found from a list that still has the old one', async () => {
      music.save('r1', 'r2');
      server();
      renderAt('/library?tab=releases', 30_000);
      await shows('Second', 'First');
      music.move('r1', 'r9');
      await open('First');
      expect(await screen.findByRole('heading', { level: 1, name: 'First' })).toBeInTheDocument();
      await press('Play First');
      await waitFor(() => expect(within(bar()).getAllByRole('link', { name: 'First' }).at(-1)).toHaveAttribute('href', '/release/r9'));
      await back();
      await shows('Second', 'First');
    });

    it('is in the list again when it could not be played from there', async () => {
      music.save('r1');
      server();
      renderAt('/library?tab=releases', 30_000);
      await shows('First');
      music.move('r1', 'r9');
      await press('Play First');
      expect(await screen.findByRole('alert')).toHaveTextContent('release not found');
      await waitFor(() => expect(within(main()).getByRole('link', { name: 'First' })).toHaveAttribute('href', '/release/r9'));
      await press('Play First');
      await waitFor(() => expect(now()).toBe('r1-1'));
    });

    it('says so when it is gone, and cannot be saved', async () => {
      server();
      renderAt('/release/r1');
      const save = await isOn('Save First', false);
      music.releases.delete('r1');
      await user.click(save);
      await says('Could not save “First”: it is not in the library any more');
      expect(await screen.findByText('Release not found')).toBeInTheDocument();
    });
  });

  describe('following an artist', () => {
    const theirs: Station = { ...station, id: 'as1', name: 'Virtua', shared: false, artist: { id: 'a3', name: 'Virtua' }, track_count: 2 };

    it('stands next to “Start station”, says what it does, and shows in the library', async () => {
      const { changes } = server();
      renderAt('/artist/a1');
      const start = await button('Start station');
      const follow = await isOn('Follow Oxia', false);
      expect(start.nextElementSibling).toBe(follow);
      expect(start.className).toContain('bg-accent');
      expect(follow.className).not.toContain('bg-accent');
      expect(follow).toHaveAccessibleDescription('Following is for new songs by them in this library. Nothing outside it is looked up.');
      await user.click(follow);
      expect(follow).toHaveTextContent('Following');
      await go('Library');
      await tab('Artists');
      await shows('Oxia');
      await open('Oxia');
      await user.click(await isOn('Follow Oxia', true));
      await back();
      expect(await screen.findByText('You follow no artists yet')).toBeInTheDocument();
      expect(changes()).toEqual(['PUT artists/a1/followed', 'DELETE artists/a1/followed']);
    });

    it('is there for an artist with a station too', async () => {
      music.artist('a3', 'Virtua', ['v1'], theirs);
      server();
      renderAt('/artist/a3');
      const play = await button('Play Virtua');
      expect(play.nextElementSibling).toBe(await button('Follow Virtua'));
      await press('Follow Virtua');
      await waitFor(() => expect(music.follows.map((f) => f.id)).toEqual(['a3']));
    });

    it('goes back with a message when the server refuses', async () => {
      server();
      music.before = (what) => {
        if (what === 'follow') throw unknown();
        if (what === 'unfollow') throw { status: 500, text: 'down' };
      };
      renderAt('/artist/a1');
      await press('Follow Oxia');
      await says('Could not follow “Oxia”: they are not in the library any more');
      await isOn('Follow Oxia', false);
      cleanup();
      music.follow('a2');
      renderAt('/artist/a2');
      await user.click(await isOn('Follow Akraa', true));
      await says('You still follow “Akraa”: down');
      await isOn('Follow Akraa', true);
    });

    it('without songs has nothing to play, and is asked about before it ends', async () => {
      music.artist('a3', 'Virtua', []).follow('a3', 'a1');
      const { changes } = server();
      renderAt('/library?tab=artists');
      await shows('Oxia', 'Virtua');
      expect(main()).toHaveTextContent('No songs right now');
      expect(within(main()).getByRole('button', { name: 'Play songs by Oxia' })).toBeInTheDocument();
      expect(within(main()).queryByRole('button', { name: 'Play songs by Virtua' })).not.toBeInTheDocument();
      await open('Virtua');
      const follow = await isOn('Follow Virtua', true);
      expect(within(main()).queryByRole('button', { name: /^(Play|Shuffle|Start)/ })).not.toBeInTheDocument();
      expect(screen.getByText('No songs right now')).toBeInTheDocument();

      await user.click(follow);
      const dialog = await screen.findByRole('dialog', { name: /^Unfollow .*Virtua/ });
      expect(within(dialog).getByRole('button', { name: 'Cancel' })).toHaveFocus();
      await user.click(within(dialog).getByRole('button', { name: 'Cancel' }));
      expect(changes()).toEqual([]);
      expect(follow).toHaveAttribute('aria-pressed', 'true');

      await user.click(follow);
      await user.click(within(await screen.findByRole('dialog')).getByRole('button', { name: 'Unfollow' }));
      expect(await screen.findByRole('tab', { name: 'Artists' })).toHaveAttribute('aria-selected', 'true');
      await shows('Oxia');
      expect(changes()).toEqual(['DELETE artists/a3/followed']);
      cleanup();
      renderAt('/artist/a3');
      expect(await screen.findByText('Artist not found')).toBeInTheDocument();
    });

    it('is on again in the list when an artist without songs could not be unfollowed', async () => {
      music.artist('a3', 'Virtua', []).follow('a3');
      server();
      music.before = (what) => {
        if (what === 'unfollow') throw { status: 500, text: 'down' };
      };
      renderAt('/artist/a3');
      await press('Follow Virtua');
      await user.click(within(await screen.findByRole('dialog')).getByRole('button', { name: 'Unfollow' }));
      await says('You still follow “Virtua”: down');
      await shows('Virtua');
    });

    it('does not ask when an artist without songs has a station, which keeps their page', async () => {
      music.artist('a3', 'Virtua', [], theirs).follow('a3');
      server();
      renderAt('/artist/a3');
      const follow = await isOn('Follow Virtua', true);
      expect(await button('Play Virtua')).toBeInTheDocument(); // the station
      expect(within(main()).queryByRole('button', { name: /songs by Virtua/ })).not.toBeInTheDocument();
      await user.click(follow);
      expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
      await waitFor(() => expect(music.follows).toEqual([]));
      await user.click(follow);
      await waitFor(() => expect(music.follows).toHaveLength(1));
    });

    it('shows that an artist is gone who was unfollowed elsewhere', async () => {
      music.artist('a3', 'Virtua', []).follow('a3');
      server();
      renderAt('/artist/a3', 30_000);
      await isOn('Follow Virtua', true);
      music.follows = [];
      comeBack();
      expect(await screen.findByText('Artist not found')).toBeInTheDocument();
    });
  });

  describe('the tabs', () => {
    const selected = () => screen.getByRole('tab', { selected: true }).textContent;

    it('are in their order, and the first one opens', async () => {
      server();
      renderAt('/library');
      await screen.findByText('Title l0');
      expect(within(screen.getByRole('tablist', { name: 'Library' })).getAllByRole('tab').map((t) => t.textContent)).toEqual(['Liked songs', 'Playlists', 'Releases', 'Artists', 'All tracks', 'Recently played', 'Banned']);
      expect(selected()).toBe('Liked songs');
    });

    it.each([
      ['/library?tab=nothing', 'Liked songs'],
      ['/library?tab=tracks', 'All tracks'],
      ['/library?q=title', 'All tracks'],
      ['/library?tab=history', 'Recently played'],
    ])('%s opens %s', async (path, name) => {
      server();
      renderAt(path);
      await screen.findByRole('tablist', { name: 'Library' });
      expect(selected()).toBe(name);
    });

    it('stay where they are when an old address with a text is cleared', async () => {
      server();
      renderAt('/library?q=title');
      const field = await screen.findByRole('textbox', { name: 'Filter tracks' });
      expect(field).toHaveValue('title');
      await user.clear(field);
      await act(() => new Promise((r) => setTimeout(r, 400)));
      expect(selected()).toBe('All tracks');
      expect(screen.getByRole('textbox', { name: 'Filter tracks' })).toHaveValue('');
    });

    it('are still open after going back, and one step leaves the library', async () => {
      music.save('r1').follow('a1');
      server();
      renderAt('/playlists');
      await go('Library');
      await tab('Artists');
      await shows('Oxia');
      await tab('Releases');
      await open('First');
      await screen.findByRole('heading', { level: 1, name: 'First' });
      await back();
      await shows('First');
      expect(selected()).toBe('Releases');
      await back();
      expect(await screen.findByRole('heading', { level: 1, name: 'Playlists' })).toBeInTheDocument();
    });

    it('follow a link of a queue that was stored when “All tracks” had none', async () => {
      server();
      localStorage.setItem(
        `ownwave.queue.${admin.id}`,
        JSON.stringify({ v: 1, source: { type: 'library', name: 'All tracks', href: '/library' }, list: true, songs: songs('t', 3).map((s) => ({ ...s, key: s.id })), at: 1, detour: null, queued: [], position: 5, counted: false, repeat: 'off' }),
      );
      renderAt('/');
      await user.click((await screen.findAllByRole('link', { name: 'All tracks' }))[0]);
      await within(main()).findByText('Title t1');
      expect(selected()).toBe('All tracks');
      // It is the same list for the player: this row pauses and goes on.
      await user.click(within(main()).getByRole('button', { name: 'Play Title t1 by Oxia' }));
      expect(now()).toBe('t1');
      expect(TestAudio.all.filter((a) => !a.paused)).toHaveLength(1);
      expect(within(main()).getByRole('button', { name: 'Pause Title t1 by Oxia' })).toBeInTheDocument();
    });
  });

  const mine = (id: string, name: string, song_count = 2): PersonalPlaylist => ({ id, name, song_count, duration_seconds: 1, created_at: day(1), updated_at: day(1), last_used_at: day(1), version: '1-1' });

  describe('sorting and filtering', () => {
    beforeEach(() => {
      music.release('r1', 'The Zebra', { album_artist: 'Oxia' }).release('r2', 'Élan 10', { album_artist: 'Björk' }).release('r3', 'elan 2', { album_artist: undefined }).save('r1', 'r2', 'r3');
      music.artist('a1', 'The Oxia').artist('a2', 'Zoë').artist('a3', 'pat 9').follow('a1', 'a2', 'a3');
    });

    it('goes by the date it was added or by name, for each tab on its own, and is kept', async () => {
      server({ 'GET /api/personal-playlists': () => ({ playlists: [mine('p2', 'Beta'), mine('p1', 'Alpha')] }) });
      renderAt('/library?tab=releases');
      await shows('elan 2', 'Élan 10', 'The Zebra');
      const sort = within(main()).getByRole('combobox', { name: 'Sort your saved releases' });
      expect(within(sort).getAllByRole('option').map((o) => o.textContent)).toEqual(['Recently added', 'Name']);
      await sortBy('Name');
      await shows('elan 2', 'Élan 10', 'The Zebra');
      await tab('Artists');
      await shows('pat 9', 'Zoë', 'The Oxia');
      await sortBy('Name');
      await shows('The Oxia', 'pat 9', 'Zoë');
      await tab('Playlists');
      await shows('Beta', 'Alpha');
      // Not when it was added, but when songs were last added to it.
      expect(within(screen.getByRole('combobox', { name: 'Sort your playlists' })).getAllByRole('option').map((o) => o.textContent)).toEqual(['Last used', 'Name']);
      // After a reload.
      expect(JSON.parse(localStorage.getItem('ownwave.settings')!).librarySort).toEqual({ releases: 'name', artists: 'name' });
      cleanup();
      renderAt('/library?tab=artists');
      await shows('The Oxia', 'pat 9', 'Zoë');
      await sortBy('Recently added');
      await shows('pat 9', 'Zoë', 'The Oxia');
      expect(JSON.parse(localStorage.getItem('ownwave.settings')!).librarySort).toEqual({ releases: 'name' });
    });

    it('finds releases by title and album artist, without accents, and says how many', async () => {
      server();
      renderAt('/library?tab=releases');
      await filterBy('ELAN');
      await shows('elan 2', 'Élan 10');
      const status = () => within(main()).getAllByRole('status').map((s) => s.textContent).join('');
      await waitFor(() => expect(status()).toBe('2 releases for “ELAN”'));
      await filterBy('bjork');
      await shows('Élan 10');
      await waitFor(() => expect(status()).toBe('1 release for “bjork”'));
      await filterBy('zebra ox');
      await shows('The Zebra');
    });

    it('tells a filter without a match from an empty tab, and clears it', async () => {
      server();
      renderAt('/library?tab=releases');
      await filterBy('nothing like it');
      expect(await screen.findByText('No release matches “nothing like it”')).toBeInTheDocument();
      expect(screen.queryByText('No saved releases yet')).not.toBeInTheDocument();
      await press('Clear filter');
      await shows('elan 2', 'Élan 10', 'The Zebra');
      expect(within(main()).getByRole('textbox')).toHaveFocus();
    });

    it('keeps the filter for the way back, but not for another tab or visit', async () => {
      server();
      renderAt('/library?tab=releases');
      await filterBy('zebra');
      await act(() => new Promise((r) => setTimeout(r, 400)));
      await open('The Zebra');
      await screen.findByRole('heading', { level: 1 });
      await back();
      await shows('The Zebra');
      expect(within(main()).getByRole('textbox')).toHaveValue('zebra');
      // Settings open over the page, and close back to it.
      await user.click(screen.getByRole('button', { name: `Account: ${admin.username}` }));
      await user.click(screen.getByRole('menuitem', { name: 'Settings' }));
      await screen.findByRole('dialog', { name: 'Settings' });
      await user.keyboard('{Escape}');
      await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());
      await shows('The Zebra');
      await tab('Artists');
      await shows('pat 9', 'Zoë', 'The Oxia');
      await tab('Releases');
      await shows('elan 2', 'Élan 10', 'The Zebra');
    });

    it('does not show the filter or the lists of one user to the next', async () => {
      let who: typeof admin | null = admin;
      const theirs = new FakeMusic().release('x1', 'Hers').save('x1').routes();
      const his = music.routes();
      const all = (path: string): Handler => (b, url) => (who?.id === 'u2' ? theirs : his)[path](b, url);
      server({
        'GET /api/me': () => {
          if (!who) throw 401;
          return who;
        },
        'POST /api/login': () => (who = { ...admin, id: 'u2', username: 'ada' }),
        'GET /api/saved-releases': (b, url) => {
          if (!who) throw 401;
          return all('GET /api/saved-releases')(b, url);
        },
        'GET /api/releases/{id}': all('GET /api/releases/{id}'),
      });
      renderAt('/library?tab=releases');
      await filterBy('zebra');
      await act(() => new Promise((r) => setTimeout(r, 400)));
      await open('The Zebra');
      await isOn('Save The Zebra', true);
      await go('Library');
      await tab('Releases');
      await shows('elan 2', 'Élan 10', 'The Zebra');
      who = null; // the session has ended
      comeBack();
      await user.type(await screen.findByLabelText('Username'), 'ada');
      await user.type(screen.getByLabelText('Password'), 'x');
      await user.keyboard('{Enter}');
      await screen.findByRole('tablist', { name: 'Library' });
      await tab('Releases');
      await shows('Hers');
      // To the pages of the one before: his release is not saved, and his filter is not there.
      await back();
      await back();
      await shows('Hers');
      expect(within(main()).getByRole('textbox')).toHaveValue('');
    });
  });

  describe('an empty tab', () => {
    it.each([
      ['playlists', 'Make your first playlist', 'Add to playlist'],
      ['releases', 'No saved releases yet', 'Press “Save” on the page of a release'],
      ['artists', 'You follow no artists yet', 'Press “Follow” on the page of an artist'],
    ])('of %s says how to fill it, and has nothing to filter', async (id, title, how) => {
      server();
      renderAt(`/library?tab=${id}`);
      expect((await screen.findByText(title)).parentElement).toHaveTextContent(how);
      expect(within(main()).queryByRole('textbox')).not.toBeInTheDocument();
      expect(within(main()).queryByRole('combobox')).not.toBeInTheDocument();
    });

    it.each([
      ['playlists', 'GET /api/personal-playlists', 'your playlists', { playlists: [mine('p1', 'Mix')] }, 'Mix'],
      ['releases', 'GET /api/saved-releases', 'your saved releases', { releases: [{ id: 'r1', title: 'First', song_count: 1, saved_at: day(1) }] }, 'First'],
      ['artists', 'GET /api/followed-artists', 'the artists you follow', { artists: [{ id: 'a1', name: 'Oxia', song_count: 1, followed_at: day(1) }] }, 'Oxia'],
    ])('of %s is not one that could not be loaded', async (id, route, what, answer, name) => {
      let down = true;
      server({
        [route]: () => {
          if (down) throw 500;
          return answer;
        },
      });
      renderAt(`/library?tab=${id}`);
      expect(await screen.findByText(`Could not load ${what}`)).toBeInTheDocument();
      down = false;
      await press('Try again');
      await shows(name);
    });
  });

  describe('playlists', () => {
    it('are the user’s own, with a new one and those from Spotify one press away', async () => {
      server({ 'GET /api/personal-playlists': () => ({ playlists: [mine('p1', 'Mix')] }) });
      renderAt('/library?tab=playlists');
      await shows('Mix');
      expect(within(main()).getByRole('link', { name: 'Mix' })).toHaveAttribute('href', '/personal-playlist/p1');
      expect(main()).not.toHaveTextContent(playlist.name);
      await press('New playlist');
      expect(await screen.findByRole('dialog', { name: 'New playlist' })).toBeInTheDocument();
      await user.keyboard('{Escape}');
      await user.click(screen.getAllByRole('button', { name: 'Close' })[0]);
      await open('Playlists from Spotify');
      expect(await screen.findByText(playlist.name)).toBeInTheDocument();
      expect(screen.getByRole('heading', { name: 'Your playlists' })).toBeInTheDocument();
    });
  });

  describe('playing from a card', () => {
    it.each([
      ['releases', 'Play First', ['r1-1', 'r1-2'], 'release', 'r1', '/release/r1'],
      ['artists', 'Play songs by Oxia', ['a1-1', 'a1-2'], 'artist', oxia.id, '/artist/a1'],
    ])('of %s plays it as its page does', async (id, label, ids, type, from, href) => {
      music.save('r1').follow('a1');
      const { listens } = server();
      renderAt(`/library?tab=${id}`);
      await press(label);
      await waitFor(() => expect(now()).toBe(ids[0]));
      expect(await button(label.replace('Play', 'Pause'))).toBeInTheDocument();
      expect(within(bar()).getAllByRole('link').some((a) => a.getAttribute('href') === href)).toBe(true);
      at(40);
      finish();
      expect(now()).toBe(ids[1]);
      await waitFor(() => expect(listens()).toEqual([[ids[0], type, from]]));
    });
  });

  describe('a long list', () => {
    const CARD = 250;
    const COLUMNS = 2; // jsdom knows no grid

    it('draws only the cards near the screen, loads only their covers, and keeps the others to scroll to', async () => {
      const many = Array.from({ length: 5000 }, (_, i): SavedRelease => ({ id: `m${i}`, title: `Album ${i}`, album_artist: 'Oxia', song_count: 3, saved_at: day(1) }));
      server({ 'GET /api/saved-releases': () => ({ releases: many }) });
      let scrolled = 0;
      vi.spyOn(HTMLElement.prototype, 'getBoundingClientRect').mockImplementation(function (this: HTMLElement) {
        const height = this.tagName === 'LI' ? CARD : this.tagName === 'UL' ? (many.length / COLUMNS) * CARD : 0;
        return { top: 200 - scrolled, height } as DOMRect;
      });
      vi.spyOn(window, 'getComputedStyle').mockImplementation(() => ({ gridTemplateColumns: '1fr 1fr', rowGap: '0px', getPropertyValue: () => '' }) as unknown as CSSStyleDeclaration);
      const list = () => main().querySelector<HTMLElement>('ul[aria-label="Your saved releases"]')!;
      renderAt('/library?tab=releases');
      await waitFor(() => expect(cards()[0]).toBe('Album 0'));
      expect(cards().length).toBeLessThan(40);
      const room = () => parseFloat(list().style.paddingTop) + parseFloat(list().style.paddingBottom) + (cards().length / COLUMNS) * CARD;
      expect(room()).toBe(2500 * CARD);
      scrolled = 1000 * CARD;
      act(() => void window.dispatchEvent(new Event('scroll')));
      expect(cards()).toContain('Album 2000');
      expect(cards()).not.toContain('Album 0');
      expect(cards().length).toBeLessThan(40);
      expect(room()).toBe(2500 * CARD);
      expect(list().querySelector('li')).toHaveAttribute('aria-setsize', '5000');
      const covers = [...list().querySelectorAll('img')];
      expect(covers.length).toBeLessThan(40);
      covers.forEach((img) => expect(img).toHaveAttribute('loading', 'lazy'));
      vi.mocked(window.getComputedStyle).mockRestore();
    });
  });

  it('keeps the focus in the list when the card that has it goes', async () => {
    music.save('r1', 'r2');
    server();
    renderAt('/library?tab=releases');
    await shows('Second', 'First');
    act(() => within(main()).getByRole('link', { name: 'Second' }).focus());
    music.saves = music.saves.filter((s) => s.id !== 'r2');
    comeBack();
    await shows('First');
    expect(screen.getByRole('list', { name: 'Your saved releases' })).toHaveFocus();
  });
});
