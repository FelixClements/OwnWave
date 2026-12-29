import { act, cleanup, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { Station } from '@/api/types';
import { hideMessage } from '@/lib/message';
import { TestAudio, at, bar, finish, main, now, playing, renderAt, settle, signedIn, songs, station, type Handler } from '@/test-app';
import { FakePlaylists } from '@/test-playlist';

const EMPTY = 'This playlist is empty. Add songs to it, then start its station.';

describe('a playlist station', () => {
  let user: ReturnType<typeof userEvent.setup>;
  let mine: FakePlaylists;
  /** What the server knows of the station of playlist m1, null for none. */
  let made: { own?: string; similar: boolean } | null;
  beforeEach(() => {
    localStorage.clear();
    TestAudio.all = [];
    mine = new FakePlaylists().make('m1', 'Mix', ['a', 'b']);
    made = null;
    vi.stubGlobal('Audio', TestAudio);
    vi.stubGlobal('IntersectionObserver', class { observe() {} disconnect() {} });
    act(hideMessage);
    user = userEvent.setup();
  });
  afterEach(() => {
    cleanup();
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
  });

  /** As the real server does: the station follows its playlist, and goes with it. */
  function stationNow(): Station | null {
    if (!made || !mine.has('m1')) return null;
    const own = mine.tracks('m1').length;
    const similar = made.similar && own ? 5 : 0;
    const name = mine.nameOf('m1');
    return {
      ...station,
      id: 'st1',
      name: made.own ?? name,
      shared: false,
      playlist_ids: [],
      genres: [],
      enhance: made.similar,
      similar_songs: made.similar,
      personal_playlist: { id: 'm1', name },
      playlist_track_count: own,
      similar_track_count: similar,
      track_count: own + similar,
    };
  }
  const gone = () => {
    throw { status: 404, text: 'station not found' };
  };
  function server(extra: Record<string, Handler> = {}) {
    return signedIn({
      ...mine.routes(),
      'GET /api/stations': () => ({ stations: [station, ...(stationNow() ? [stationNow()] : [])] }),
      'POST /api/stations': (body) => {
        const { personal_playlist_id: id } = body as { personal_playlist_id: string };
        if (!mine.has(id)) throw { status: 404, text: 'playlist not found' };
        if (!made && !mine.tracks(id).length) throw { status: 409, text: EMPTY };
        made ??= { similar: true };
        return stationNow();
      },
      'GET /api/stations/st1': () => stationNow() ?? gone(),
      'PUT /api/stations/st1': (body) => {
        const { name, similar_songs } = body as { name?: string; similar_songs?: boolean };
        made = { own: name === undefined ? made!.own : name === mine.nameOf('m1') ? undefined : name, similar: similar_songs ?? made!.similar };
        return stationNow();
      },
      'DELETE /api/stations/st1': () => void (made = null),
      'GET /api/stations/st1/queue': () => (stationNow() ? { queue: mine.tracks('m1').map((id, position) => ({ ...songs(id, 1)[0], position })) } : gone()),
      'GET /api/stations/{id}/hidden-tracks': () => ({ tracks: [] }),
      'GET /api/tracks/{id}': (_b, url) => ({ id: url.pathname.split('/')[3], title: 'x' }),
      'GET /api/feedback': () => ({ tracks: [], total: 0 }),
      'POST /api/listens': () => undefined,
      'POST /api/tracks/{id}/played': () => undefined,
      ...extra,
    });
  }
  const page = async () => within(await screen.findByRole('main'));
  const press = async (name: string | RegExp) => user.click(await (await page()).findByRole('button', { name }));
  const sidebar = () => within(screen.getByRole('complementary', { name: 'Sidebar' }));
  const plain = (text?: string | null) => text?.replace(/[\u2068\u2069]/g, '');
  const message = () => plain(document.querySelector('[data-message]')?.textContent);
  const posts = (calls: ReturnType<typeof server>) => calls.filter((c) => c.method === 'POST' && c.path === '/api/stations').map((c) => c.body);
  /** Every song that is loaded plays to its end. */
  const playOut = async () => {
    for (let n = 0; playing() && n < 50; n++) {
      at(40);
      finish();
      await settle();
    }
  };
  const openPlaylist = async () => {
    renderAt('/personal-playlist/m1');
    await screen.findByRole('list', { name: 'Songs of Mix' });
  };

  describe('on the page of its playlist', () => {
    it('is made and played at once, and then played again', async () => {
      const calls = server();
      await openPlaylist();
      const buttons = (await page()).getAllByRole('button', { name: /Mix$/ });
      expect(buttons.slice(0, 3).map((b) => b.textContent?.trim())).toEqual(['Play', 'Shuffle', 'Start station']);
      expect(screen.queryByRole('link', { name: 'Go to its station' })).not.toBeInTheDocument();
      await press('Start station of Mix');
      await waitFor(() => expect(now()).toBe('a0'));
      expect(posts(calls)).toEqual([{ personal_playlist_id: 'm1' }]);
      expect(within(bar()).getAllByRole('link', { name: 'Mix' })[0]).toHaveAttribute('href', '/station/st1');
      expect(await (await page()).findByRole('link', { name: 'Go to its station' })).toHaveAttribute('href', '/station/st1');
      expect(sidebar().getByRole('link', { name: /Mix/ })).toHaveTextContent('Playlist station · 7 tracks');

      // It is the button to stop it by, too.
      await press('Pause station of Mix');
      expect(playing()).toBeUndefined();
      await press('Start station of Mix');
      await waitFor(() => expect(now()).toBe('a0'));
      // Playing the playlist is something else.
      await press('Play Mix');
      await waitFor(() => expect(now()).toBe('a'));
      await press('Start station of Mix');
      await waitFor(() => expect(now()).toBe('a0'));
      expect(posts(calls)).toHaveLength(2); // that gave the same one
    });

    it('is the one that another device made meanwhile', async () => {
      server();
      await openPlaylist();
      made = { own: 'Named there', similar: false };
      await press('Start station of Mix');
      await waitFor(() => expect(now()).toBe('a0'));
      expect(await sidebar().findByRole('link', { name: /Named there/ })).toBeInTheDocument();
    });

    it('is made again when another device deleted it meanwhile', async () => {
      made = { similar: true };
      const calls = server();
      await openPlaylist();
      await (await page()).findByRole('link', { name: 'Go to its station' });
      made = null;
      await press('Start station of Mix');
      await waitFor(() => expect(now()).toBe('a0'));
      expect(posts(calls)).toHaveLength(1);
    });

    it('is not offered for an empty playlist, and says why when that is news', async () => {
      server();
      await openPlaylist();
      mine.edit('m1', () => []);
      await press('Start station of Mix');
      expect(await (await page()).findByText(EMPTY)).toBeInTheDocument();
      cleanup();
      renderAt('/personal-playlist/m1');
      await (await page()).findByRole('heading', { name: 'This playlist is empty' });
      expect(screen.queryByRole('button', { name: /station of Mix/ })).not.toBeInTheDocument();
    });

    it('can be opened while the playlist is empty, and says that it follows it', async () => {
      made = { similar: true };
      mine.edit('m1', () => []);
      server();
      renderAt('/personal-playlist/m1');
      await user.click(await (await page()).findByRole('link', { name: 'Go to its station' }));
      expect(await (await page()).findByText('Mix is empty. Add songs to it, and this station plays them.')).toBeInTheDocument();
    });

    it('follows a song that is taken off and a new name', async () => {
      made = { similar: true };
      server();
      await openPlaylist();
      expect(await sidebar().findByRole('link', { name: /Mix/ })).toHaveTextContent('7 tracks');
      await press('Remove Title a from this playlist');
      await waitFor(() => expect(sidebar().getByRole('link', { name: /Mix/ })).toHaveTextContent('6 tracks'));
      await press('Rename Mix');
      const name = await screen.findByRole('textbox', { name: 'Name' });
      await user.clear(name);
      await user.type(name, 'Night{Enter}');
      await waitFor(() => expect(sidebar().getByRole('link', { name: /Night/ })).toHaveTextContent('6 tracks'));
    });

    it('is not asked about when its playlist has none', async () => {
      const calls = server();
      await openPlaylist();
      const before = calls.filter((c) => c.path === '/api/stations').length;
      await press('Remove Title a from this playlist');
      await waitFor(() => expect(screen.queryByText('Title a')).not.toBeInTheDocument());
      expect(calls.filter((c) => c.path === '/api/stations')).toHaveLength(before);
    });
  });

  describe('when its playlist is deleted', () => {
    const ask = async () => {
      await press('Delete Mix');
      return screen.findByRole('dialog', { name: /^Delete/ });
    };

    it('the question says so, only when there is a station', async () => {
      server();
      await openPlaylist();
      expect(plain((await ask()).textContent)).not.toContain('station');
      await user.click(screen.getByRole('button', { name: 'Cancel' }));
      made = { own: 'Evening', similar: true }; // on another device
      const dialog = await ask();
      await waitFor(() => expect(plain(dialog.textContent)).toContain('Its station “Evening” is deleted too.'));
    });

    it('it goes from the lists, and what plays plays on to its last song', async () => {
      server();
      await openPlaylist();
      await press('Start station of Mix');
      await waitFor(() => expect(now()).toBe('a0'));
      await ask();
      await user.click(screen.getByRole('button', { name: 'Delete playlist' }));
      await waitFor(() => expect(message()).toBe('Deleted “Mix”'));
      await waitFor(() => expect(sidebar().queryByRole('link', { name: /Mix/ })).not.toBeInTheDocument());
      expect(now()).toBe('a0');
      at(40);
      finish();
      expect(now()).toBe('b0');
      await user.click(within(bar()).getAllByRole('link', { name: 'Mix' })[0]);
      expect(await (await page()).findByRole('heading', { name: 'Station not found' })).toBeInTheDocument();
      await playOut();
      await waitFor(() => expect(message()).toBe('Playback stopped: could not load more songs of Mix'));
    });
  });

  it('stops with a reason when its playlist has become empty', async () => {
    made = { similar: true };
    server();
    renderAt('/station/st1');
    await press('Play Mix');
    await waitFor(() => expect(now()).toBe('a0'));
    mine.edit('m1', () => []);
    await playOut();
    await waitFor(() => expect(message()).toBe('Playback stopped: Mix has no songs right now'));
    expect(within(bar()).getByRole('button', { name: 'Play' })).toBeInTheDocument();
  });

  describe('has a page', () => {
    const open = async () => {
      renderAt('/station/st1');
      return page();
    };

    it('that names its playlist, links to it and shows what it has of each', async () => {
      made = { own: 'Evening', similar: true };
      server();
      const p = await open();
      expect(await p.findByRole('heading', { level: 1, name: 'Evening' })).toBeInTheDocument();
      expect(p.getByText('Your playlist station')).toBeInTheDocument();
      expect(p.getByRole('link', { name: 'Mix' })).toHaveAttribute('href', '/personal-playlist/m1');
      expect(main()).toHaveTextContent('Mix•7 tracks•2 from the playlist, 5 similar');
      expect(p.queryByRole('button', { name: /Enhance/ })).not.toBeInTheDocument();
    });

    it('where similar songs are switched off and on', async () => {
      made = { similar: true };
      const calls = server();
      const p = await open();
      await user.click(await p.findByRole('button', { name: 'Similar songs', pressed: true }));
      expect(await p.findByRole('button', { name: 'Similar songs', pressed: false })).toBeInTheDocument();
      expect(main()).toHaveTextContent('2 tracks•2 from the playlist');
      expect(main()).not.toHaveTextContent('5 similar');
      expect(calls.filter((c) => c.method === 'PUT').map((c) => c.body)).toEqual([{ similar_songs: false }]);
    });

    it('and an editor for its name and similar songs only', async () => {
      made = { similar: true };
      const calls = server();
      const p = await open();
      const edit = async () => {
        await user.click(await p.findByRole('button', { name: 'Edit station' }));
        return within(await screen.findByRole('dialog', { name: 'Edit station' }));
      };
      let dialog = await edit();
      expect(dialog.queryByRole('group')).not.toBeInTheDocument();
      expect(dialog.queryByRole('checkbox')).not.toBeInTheDocument();
      expect(plain(dialog.getByText(/goes by the name of/).textContent)).toBe('This station plays your playlist “Mix” as it is now. It goes by the name of the playlist until you give it another.');
      await user.click(dialog.getByRole('switch', { name: 'Similar songs' }));
      await user.click(dialog.getByRole('button', { name: /Save/ }));
      await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());
      dialog = await edit();
      await user.clear(dialog.getByLabelText('Name'));
      await user.type(dialog.getByLabelText('Name'), 'Evening');
      await user.click(dialog.getByRole('button', { name: /Save/ }));
      expect(await p.findByRole('heading', { level: 1, name: 'Evening' })).toBeInTheDocument();
      // A name that was left alone is not sent, or it would no longer follow the playlist's.
      expect(calls.filter((c) => c.method === 'PUT').map((c) => c.body)).toEqual([{ similar_songs: false }, { name: 'Evening', similar_songs: false }]);
    });

    it('where it is deleted without its playlist', async () => {
      made = { similar: true };
      server();
      const question = vi.fn(() => true);
      vi.stubGlobal('confirm', question);
      const p = await open();
      await user.click(await p.findByRole('button', { name: 'Delete station' }));
      expect(question).toHaveBeenCalledWith('Delete “Mix”? The playlist stays.');
      await waitFor(() => expect(sidebar().queryByRole('link', { name: /Mix/ })).not.toBeInTheDocument());
      expect(mine.has('m1')).toBe(true);
    });

    it('that says when every song is off it', async () => {
      made = { similar: false };
      server({ 'GET /api/stations/st1': () => ({ ...stationNow(), track_count: 0, playlist_track_count: 0 }), 'GET /api/stations/st1/queue': () => ({ queue: [] }) });
      const p = await open();
      expect(await p.findByText('You hid or banned every song of this station.')).toBeInTheDocument();
    });
  });

  it('says what it is on its card', async () => {
    made = { similar: true };
    server();
    renderAt('/stations');
    const card = (await (await page()).findByRole('link', { name: 'Mix' })).closest('.group')!;
    expect(card).toHaveTextContent('Playlist station · 7 tracks');
  });

  it('is not made in the editor, which lists no playlist of the user', async () => {
    server();
    renderAt('/stations');
    await screen.findByRole('main');
    await user.click(await sidebar().findByRole('button', { name: 'New station' }));
    const dialog = within(await screen.findByRole('dialog', { name: 'New station' }));
    expect(await dialog.findByRole('checkbox', { name: /Techno Bunker/ })).toBeInTheDocument();
    expect(dialog.queryByText('Mix')).not.toBeInTheDocument();
  });
});
