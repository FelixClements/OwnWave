import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import type { ArtistPage, Listen, ReleasePage, Station } from '@/api/types';
import { quoted } from '@/lib/format';
import { showMessage } from '@/lib/message';
import { defaultSettings, getSettings, updateSettings } from '@/lib/settings';
import { TestAudio, at, bar, finish, main, now, oxia, paged, playing, renderAt, settle, signedIn, song, songs, station, type Handler } from '@/test-app';
import type { SavedQueue } from './saved';

const release: ReleasePage = { id: 'r1', title: 'First', album_artist: 'Oxia', is_compilation: false, song_count: 3, duration_seconds: 963, songs: songs('r', 3) };
const artistPage: ArtistPage = { ...oxia, song_count: 2, similar_count: 0, main_genres: [], releases: [{ id: 'r1', title: 'First', songs: songs('o', 2) }] };

type Asked = { track_ids: string[]; exclude_track_ids: string[] };
const KEY = 'ownwave.queue.u1';
const stored = () => JSON.parse(localStorage.getItem(KEY) ?? 'null') as SavedQueue | null;

/** An answer that comes when the test says so. */
function later(answer: Handler) {
  const waiting: (() => void)[] = [];
  const handler: Handler = (body, url) =>
    new Promise((resolve, reject) => {
      waiting.push(() => {
        try {
          resolve(answer(body, url));
        } catch (e) {
          reject(e);
        }
      });
    });
  const come = async () => {
    await waitFor(() => expect(waiting.length).toBeGreaterThan(0));
    await act(async () => waiting.splice(0).forEach((w) => w()));
    await settle();
  };
  return { handler, come, waiting: () => waiting.length };
}

/** A song station of the fake server. */
const songStation = (id: string, extra: Partial<Station> = {}): Station => ({
  ...station,
  id: `st-${id}`,
  name: `Title ${id}`,
  enhance: false,
  shared: false,
  playlist_ids: [],
  genres: [],
  track_count: 40,
  song: { id, title: `Title ${id}`, artist: 'Oxia', in_library: true },
  ...extra,
});

describe('after a list', () => {
  let user: ReturnType<typeof userEvent.setup>;
  beforeEach(() => {
    localStorage.clear();
    made = [];
    TestAudio.all = [];
    vi.stubGlobal('Audio', TestAudio);
    vi.stubGlobal('IntersectionObserver', class { observe() {} disconnect() {} });
    act(() => showMessage(''));
    user = userEvent.setup();
  });
  afterEach(() => {
    vi.useRealTimers();
    cleanup();
    updateSettings(defaultSettings);
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
  });

  /** Five similar songs at a time: z0, z1 and so on, without those the player leaves out. */
  const fitting: Handler = (body) => {
    const { exclude_track_ids } = body as Asked;
    return { songs: songs('z', 200).filter((s) => !exclude_track_ids.includes(s.id)).slice(0, 5) };
  };

  /** The song stations the server has. */
  let made: Station[];
  /** A song has one station at most. */
  const make = (id: string) => {
    const known = made.find((s) => s.song!.id === id);
    if (!known) made.push(songStation(id));
    return known ?? made.at(-1)!;
  };

  function server(extra: Record<string, Handler> = {}) {
    const calls = signedIn({
      'GET /api/stations': () => ({ stations: [station, ...made] }),
      'POST /api/stations': (body) => make((body as { song_id: string }).song_id),
      'GET /api/tracks': paged('tracks', () => songs('t', 3)),
      'GET /api/tracks/{id}': (_b, url) => song(url.pathname.split('/')[3]),
      'GET /api/feedback': (body, url) => paged('tracks', () => (url.searchParams.get('feedback') === 'like' ? songs('l', 2).map((s) => ({ ...s, liked: true })) : []))(body, url),
      'GET /api/history': paged('history', () => []),
      'GET /api/artists/{id}': () => artistPage,
      'GET /api/releases/{id}': () => release,
      'GET /api/search': () => ({ tracks: songs('s', 3), albums: [], artists: [], releases: [] }),
      'GET /api/search/stations': () => ({ results: [] }),
      'GET /api/stations/{id}': (_b, url) => made.find((s) => url.pathname.endsWith(s.id)) ?? station,
      // A song station starts with its song.
      'GET /api/stations/{id}/queue': (_b, url) => {
        const own = made.find((s) => url.pathname.includes(`/${s.id}/`))?.song;
        return { queue: [...(own ? [song(own.id)] : []), ...songs('b', 12)].map((s, position) => ({ ...s, position })) };
      },
      'GET /api/stations/{id}/hidden-tracks': () => ({ tracks: [] }),
      'POST /api/similar-songs': fitting,
      'POST /api/listens': () => undefined,
      'POST /api/tracks/{id}/played': () => undefined,
      'POST /api/tracks/{id}/feedback': () => undefined,
      'POST /api/logout': () => undefined,
      ...extra,
    });
    return {
      calls,
      asked: () => calls.filter((c) => c.path === '/api/similar-songs').map((c) => c.body as Asked),
      stations: () => calls.filter((c) => c.method === 'POST' && c.path === '/api/stations').map((c) => c.body),
      listens: () => calls.filter((c) => c.path === '/api/listens').flatMap((c) => (c.body as { listens: Listen[] }).listens).map((l) => [l.track_id, l.from_type, l.from_id]),
      played: () => calls.filter((c) => c.path.endsWith('/played')).map((c) => [c.path.split('/')[3], (c.body as { station_id: string }).station_id]),
    };
  }

  const play = async (title: string) => user.click(await within(await screen.findByRole('main')).findByRole('button', { name: `Play ${title} by Oxia` }));
  const press = async (name: string | RegExp) => user.click((await screen.findAllByRole('button', { name }))[0]);
  const inBar = (name: string) => within(bar()).getByRole('button', { name });
  const more = async (title: string) => user.click((await within(await screen.findByRole('main')).findAllByRole('button', { name: `More for ${title}` }))[0]);
  const choose = async (label: string) => user.click(within(await screen.findByRole('menu')).getByRole('menuitem', { name: label }));
  const message = () => document.querySelector('[data-message]')?.textContent ?? '';
  const full = async () => {
    if (!screen.queryByRole('dialog', { name: 'Now playing' })) await press('Open now playing');
    return screen.getByRole('dialog', { name: 'Now playing' });
  };
  const titles = (root: HTMLElement) => within(root).queryAllByRole('listitem').map((li) => /Title ([a-z]+\d+)/.exec(li.textContent ?? '')?.[1]);
  /** The part of "Up next" that says what follows the list. */
  const follows = async () => within(await full()).getByRole('region', { name: 'Similar songs' });
  const thatSwitch = async () => within(await follows()).getByRole('switch', { name: 'Play similar songs after a list' });
  /** The song counts as played, and the server's answer to that comes in. */
  const hear = async (seconds = 40) => {
    at(seconds);
    await settle();
  };
  /** Hears the song to its end, and the next `n` songs. */
  const hearOn = async (n: number) => {
    const heard: (string | undefined)[] = [];
    for (let i = 0; i < n; i++) {
      heard.push(now());
      await hear();
      finish();
    }
    return heard;
  };
  /** Release r1 plays, and the first similar song after it. */
  const beyond = async () => {
    renderAt('/release/r1');
    await play('Title r2');
    await hear();
    finish();
    expect(now()).toBe('z0');
  };

  describe('one song from search', () => {
    it('goes on with songs that fit, without a gap, and asks again before they run out', async () => {
      const { asked, listens, played } = server();
      renderAt('/search?q=title');
      await play('Title s1');
      at(20);
      await settle();
      expect(asked()).toEqual([]); // a song nobody hears out costs no request
      await hear(31);
      expect(asked()).toEqual([{ track_ids: ['s1'], exclude_track_ids: ['s1'] }]);
      expect(TestAudio.all.some((a) => a.paused && a.src.includes('/z0?'))).toBe(true); // ready before it is its turn
      finish();
      const heard = await hearOn(12);
      expect(heard).toEqual(songs('z', 12).map((s) => s.id));
      expect(playing()).toBeDefined();
      // By the last five that really played, without those that are there.
      expect(asked()[1]).toEqual({ track_ids: ['s1', 'z0', 'z1', 'z2'], exclude_track_ids: ['z4', 'z3', 'z2', 'z1', 'z0', 's1'] });
      expect(asked()[2].track_ids).toEqual(['z3', 'z4', 'z5', 'z6', 'z7']);
      expect(asked()).toHaveLength(3);
      expect(listens().slice(0, 3)).toEqual([['s1', 'search', undefined], ['z0', 'similar', undefined], ['z1', 'similar', undefined]]);
      expect(played().slice(0, 3)).toEqual([['s1', ''], ['z0', ''], ['z1', '']]);
    });

    it('is called after the song', async () => {
      server();
      renderAt('/search?q=title');
      await play('Title s1');
      const next = await follows();
      expect(next).toHaveTextContent('Similar to Title s1');
      expect(next).toHaveTextContent('They load while the last song plays.');
      await hear();
      expect(titles(next)).toEqual(['z0', 'z1', 'z2', 'z3', 'z4']);
    });
  });

  it.each([
    { what: 'a release', path: '/release/r1', last: 'Title r2', name: 'Similar to First', href: '/release/r1', leaveOut: ['r2', 'r1', 'r0'] },
    { what: 'liked songs', path: '/library?tab=liked', last: 'Title l1', name: 'Similar to Liked songs', href: '/library?tab=liked', leaveOut: ['l1', 'l0'] },
    { what: 'an artist', path: '/artist/a1', last: 'Title o1', name: 'Similar to Oxia', href: '/artist/a1', leaveOut: ['o1', 'o0'] },
  ])('$what goes on, and the player says what it is', async ({ path, last, name, href, leaveOut }) => {
    const { asked } = server();
    renderAt(path);
    await play(last);
    const dialog = await full();
    const next = await follows();
    expect(within(next).getByRole('heading', { name })).toBeInTheDocument();
    expect(within(next).getByTitle(name)).toBeInTheDocument(); // when it is cut off
    await hear();
    expect(asked()).toEqual([{ track_ids: [leaveOut[0]], exclude_track_ids: leaveOut }]);
    // It shows where they start before they play.
    expect(titles(next)).toEqual(['z0', 'z1', 'z2', 'z3', 'z4']);
    expect(dialog).toHaveTextContent('This is the last song of the list.');
    finish();
    expect(within(dialog).getByText('Playing similar songs')).toBeInTheDocument();
    expect(within(dialog).getByRole('link', { name })).toHaveAttribute('href', href);
    expect(within(bar()).getByRole('link', { name })).toHaveAttribute('href', href);
    // For a screen reader too, once.
    const told = [...document.querySelectorAll('[aria-live="polite"]')].filter((el) => el.textContent?.includes('The list has ended'));
    expect(told.map((el) => el.textContent)).toEqual([`The list has ended. Now playing songs: ${name}`]);
  });

  it('leaves out every song of a list, also of the pages that were not loaded, and asks only at its end', async () => {
    const { asked } = server({ 'GET /api/tracks': paged('tracks', () => songs('t', 103)) });
    renderAt('/library?tab=tracks');
    await play('Title t96');
    await hear(); // the next page is not here yet
    expect(await follows()).toHaveTextContent('They follow when the list ends.');
    await user.keyboard('{Escape}');
    for (let i = 97; i < 103; i++) {
      await user.click(inBar('Next'));
      await waitFor(() => expect(now()).toBe(`t${i}`));
    }
    await settle();
    expect(asked()).toEqual([]);
    await hear();
    expect(asked()).toHaveLength(1);
    expect(asked()[0].track_ids).toEqual(['t96', 't102']);
    expect(asked()[0].exclude_track_ids).toHaveLength(103);
    expect(new Set(asked()[0].exclude_track_ids)).toEqual(new Set(songs('t', 103).map((x) => x.id)));
  });

  it('gives a long name in full to the pointer', async () => {
    const title = 'A Very Long Title of a Release That Goes On '.repeat(4).trim();
    server({ 'GET /api/releases/{id}': () => ({ ...release, title }) });
    await beyond();
    expect(within(bar()).getByRole('link', { name: `Similar to ${title}` })).toHaveAttribute('title', `Similar to ${title}`);
  });

  describe('the setting', () => {
    it('is on, and in the settings and under "Up next" the same', async () => {
      server();
      renderAt('/settings/playback');
      const row = await screen.findByRole('switch', { name: 'Play similar songs after a list' });
      expect(row).toBeChecked();
      await user.click(row);
      expect(getSettings().playOn).toBe(false);
      expect(JSON.parse(localStorage.getItem('ownwave.settings')!)).toMatchObject({ playOn: false });
      cleanup();
      renderAt('/release/r1');
      await play('Title r2');
      expect(await thatSwitch()).not.toBeChecked();
      expect(await follows()).toHaveTextContent('Playback stops when the list ends.');
      await user.click(await thatSwitch());
      expect(getSettings().playOn).toBe(true);
    });

    it('off: the list ends, and nothing is asked', async () => {
      updateSettings({ playOn: false });
      const { asked } = server();
      renderAt('/release/r1');
      await play('Title r2');
      await hear();
      finish();
      expect(playing()).toBeUndefined();
      expect(within(bar()).getByText('Title r0')).toBeInTheDocument();
      expect(inBar('Play')).toBeEnabled();
      await settle();
      expect(asked()).toEqual([]);
      expect(message()).toBe('');
    });

    it('switched off takes away what was loaded, and on brings similar songs again', async () => {
      const { asked } = server();
      renderAt('/release/r1');
      await play('Title r2');
      await hear();
      const next = await follows();
      expect(titles(next)).toHaveLength(5);
      const toggle = await thatSwitch();
      await user.click(toggle);
      expect(titles(next)).toEqual([]);
      expect(toggle).toHaveFocus();
      await user.click(toggle);
      await hear(41);
      expect(asked()).toHaveLength(2);
      expect(titles(next)).toHaveLength(5);
    });

    it('switched off while one plays: it is the last one', async () => {
      const { asked } = server();
      await beyond();
      await user.click(await thatSwitch());
      expect(now()).toBe('z0');
      expect(await follows()).toHaveTextContent('Playback stops after this song.');
      await hear();
      finish();
      expect(playing()).toBeUndefined();
      expect(within(bar()).getByText('Title r0')).toBeInTheDocument();
      expect(within(bar()).getByRole('link', { name: 'First' })).toBeInTheDocument();
      expect(asked()).toHaveLength(1);
      expect(message()).toBe('');
      await user.keyboard('{Escape}');
      await user.click(inBar('Play'));
      expect(now()).toBe('r0');
    });
  });

  it('do not follow while repeat is on', async () => {
    const { asked } = server();
    renderAt('/release/r1');
    await play('Title r2');
    await user.click(inBar('Repeat off'));
    expect(await follows()).toHaveTextContent('Not while repeat is on.');
    await user.keyboard('{Escape}');
    await hear();
    finish();
    expect(now()).toBe('r0');
    await user.click(inBar('Repeat all'));
    await hear();
    finish();
    expect(now()).toBe('r0');
    expect(asked()).toEqual([]);
  });

  it('queued songs come first, and are neither lost nor counted to the list', async () => {
    const { asked, listens } = server();
    renderAt('/library?tab=tracks');
    await more('Title t0');
    await choose('Add to queue');
    await play('Title t2');
    // One waits: the list's last song is not the last one.
    await hear();
    expect(asked()).toEqual([]);
    finish();
    expect(now()).toBe('t0');
    await hear();
    expect(asked()).toEqual([{ track_ids: ['t2', 't0'], exclude_track_ids: ['t2', 't1', 't0'] }]);
    await more('Title t1');
    await choose('Play next');
    const dialog = await full();
    expect(titles(within(dialog).getByRole('region', { name: 'Queued songs' }))).toEqual(['t1']);
    expect(titles(await follows())).toEqual(['z0', 'z1', 'z2', 'z3', 'z4']);
    expect(await hearOn(3)).toEqual(['t0', 't1', 'z0']);
    await waitFor(() => expect(listens()).toEqual([['t2', 'library', undefined], ['t0', 'library', undefined], ['t1', 'library', undefined], ['z0', 'similar', undefined]]));
  });

  it('nothing follows songs that were queued into an empty player', async () => {
    const { asked } = server();
    renderAt('/library?tab=tracks');
    await more('Title t0');
    await choose('Add to queue');
    await user.click(inBar('Play'));
    expect(within(await full()).queryByRole('region', { name: 'Similar songs' })).not.toBeInTheDocument();
    await user.keyboard('{Escape}');
    await hear();
    finish();
    await settle();
    expect(playing()).toBeUndefined();
    expect(asked()).toEqual([]);
  });

  it('a banned one goes, and does not come back', async () => {
    const { asked } = server({ 'POST /api/similar-songs': () => ({ songs: songs('z', 4) }) }); // a server that forgets
    await beyond();
    await user.click(inBar('More for Title z0'));
    await choose('Never play');
    expect(now()).toBe('z1');
    await hear();
    await waitFor(() => expect(asked()).toHaveLength(2));
    expect(await hearOn(3)).toEqual(['z1', 'z2', 'z3']);
    await settle();
    expect(playing()).toBeUndefined();
    expect(message()).toBe('Playback stopped: there are no more similar songs');
  });

  describe('when the server', () => {
    const at_end = async () => {
      renderAt('/release/r1');
      await play('Title r2');
      await hear();
    };
    /** As at the end of a list, with nothing said about it. */
    const ended = async () => {
      expect(await within(bar()).findByText('Title r0')).toBeInTheDocument();
      expect(playing()).toBeUndefined();
      expect(inBar('Play')).toBeEnabled();
      expect(message()).toBe('');
    };

    it('knows none, the list ends', async () => {
      const { asked } = server({ 'POST /api/similar-songs': () => ({ songs: [], reason: 'not_analysed' }) });
      await at_end();
      expect(await follows()).toHaveTextContent('No similar songs were found.');
      await user.keyboard('{Escape}');
      finish();
      await ended();
      await settle();
      expect(asked()).toHaveLength(1);
      await user.click(inBar('Play'));
      expect(now()).toBe('r0');
    });

    it('does not answer, it is asked twice and no more, and works at the next end', async () => {
      let broken = true;
      const { asked } = server({
        'POST /api/similar-songs': (body, url) => {
          if (broken) throw { status: 502, text: 'bad gateway' };
          return fitting(body, url);
        },
      });
      await at_end();
      expect(asked()).toHaveLength(1);
      finish();
      await ended();
      await settle();
      expect(asked()).toHaveLength(2);
      broken = false;
      await play('Title r2');
      await hear();
      finish();
      expect(now()).toBe('z0');
      expect(asked()).toHaveLength(3);
    });

    it('stops while similar songs play, the player says why it stopped', async () => {
      let broken = false;
      const { asked } = server({
        'POST /api/similar-songs': (body, url) => {
          if (broken) throw { status: 502, text: 'bad gateway' };
          return fitting(body, url);
        },
      });
      await beyond();
      broken = true;
      expect(await hearOn(5)).toEqual(['z0', 'z1', 'z2', 'z3', 'z4']);
      await waitFor(() => expect(message()).toBe('Playback stopped: could not load more similar songs'));
      expect(playing()).toBeUndefined();
      expect(await within(bar()).findByText('Title r0')).toBeInTheDocument();
      // Once in each of the last three songs, and once more at the end.
      expect(asked()).toHaveLength(5);
      await settle();
      expect(asked()).toHaveLength(5);
    });

    it('is slow, the player waits for ten seconds at most', async () => {
      const slow = later(fitting);
      const { asked } = server({ 'POST /api/similar-songs': slow.handler });
      await at_end();
      vi.useFakeTimers();
      finish();
      expect(playing()).toBeUndefined();
      expect(within(bar()).getByText('Title r2')).toBeInTheDocument();
      act(() => void vi.advanceTimersByTime(9_000));
      expect(within(bar()).getByText('Title r2')).toBeInTheDocument();
      act(() => void vi.advanceTimersByTime(2_000));
      vi.useRealTimers();
      await ended();
      await slow.come(); // music that starts by itself much later would be a surprise
      await ended();
      expect(asked()).toHaveLength(1);
    });

    it('is slow and comes in time, the music goes on', async () => {
      const slow = later(fitting);
      server({ 'POST /api/similar-songs': slow.handler });
      await at_end();
      finish();
      expect(playing()).toBeUndefined();
      await slow.come();
      expect(now()).toBe('z0');
    });
  });

  describe('a late answer changes nothing', () => {
    const waitingForIt = async () => {
      const slow = later(fitting);
      const s = server({ 'POST /api/similar-songs': slow.handler });
      renderAt('/release/r1');
      await play('Title r2');
      await hear();
      expect(slow.waiting()).toBe(1);
      return { ...s, slow };
    };
    const upNext = async () => titles(await full());

    it('when another list was started', async () => {
      const { slow } = await waitingForIt();
      await play('Title r0');
      await slow.come();
      expect(now()).toBe('r0');
      expect(await upNext()).toEqual(['r1', 'r2']);
    });

    it('when a station was started', async () => {
      const { slow } = await waitingForIt();
      await full();
      await press('Start station: Title r2');
      await waitFor(() => expect(message()).toContain('This song plays on.'));
      await slow.come();
      expect(await upNext()).toEqual(songs('b', 12).map((x) => x.id));
    });

    it('when the setting was switched off', async () => {
      const { slow } = await waitingForIt();
      await user.click(await thatSwitch());
      await slow.come();
      expect(await upNext()).toEqual([]);
    });

    it('when the user signed out', async () => {
      const { slow } = await waitingForIt();
      cleanup();
      await slow.come();
      expect(playing()).toBeUndefined();
      expect(TestAudio.all.some((a) => a.src.includes('/z0'))).toBe(false);
    });

    it('for songs that were queued or banned meanwhile', async () => {
      const { slow } = await waitingForIt();
      cleanup();
      TestAudio.all = [];
      expect(slow.waiting()).toBe(1);
      const other = later(() => ({ songs: songs('t', 6, 3) }));
      server({ 'GET /api/tracks': paged('tracks', () => songs('t', 9)), 'GET /api/search': () => ({ tracks: songs('s', 1), albums: [], artists: [], releases: [] }), 'POST /api/similar-songs': other.handler });
      renderAt('/search?q=title');
      await play('Title s0');
      await hear();
      await user.click(await within(screen.getByRole('complementary', { name: 'Sidebar' })).findByRole('link', { name: /Library/ }));
      await user.click(await screen.findByRole('tab', { name: /tracks/i }));
      await more('Title t3');
      await choose('Never play');
      await more('Title t4');
      await choose('Add to queue');
      await other.come();
      const dialog = await full();
      expect(titles(within(dialog).getByRole('region', { name: 'Queued songs' }))).toEqual(['t4']);
      expect(titles(await follows())).toEqual(['t5', 't6', 't7', 't8']);
    });
  });

  describe('while similar songs play', () => {
    it('previous goes back to the list, and next on again', async () => {
      server();
      await beyond();
      await user.click(inBar('Previous'));
      expect(now()).toBe('r2');
      expect(within(bar()).getByRole('link', { name: 'First' })).toBeInTheDocument();
      await user.click(inBar('Next'));
      expect(now()).toBe('z0');
    });

    it('play on the page of the list starts the list', async () => {
      server();
      await beyond();
      const page = within(main());
      expect(page.queryByRole('button', { name: 'Pause First' })).not.toBeInTheDocument();
      await user.click(page.getByRole('button', { name: 'Play First' }));
      expect(now()).toBe('r0');
      expect(within(bar()).getByRole('link', { name: 'First' })).toBeInTheDocument();
    });

    it('the button of the player pauses and goes on with the similar song', async () => {
      server();
      await beyond();
      await user.click(inBar('Pause'));
      await user.click(inBar('Play'));
      expect(now()).toBe('z0');
    });

    it('shuffle leaves them as they are', async () => {
      server();
      await beyond();
      const before = titles(await follows());
      await user.click(within(await full()).getByRole('button', { name: /shuffle/i }));
      expect(titles(await follows())).toEqual(before);
      expect(now()).toBe('z0');
    });

    it('it can be made a station, which plays on without a break', async () => {
      const { stations, listens, played, calls } = server();
      await beyond();
      const audio = playing()!;
      const src = audio.src;
      await hear(50);
      const button = within(await full()).getByRole('button', { name: 'Make it a station: Title z0' });
      await user.click(button);
      await waitFor(() => expect(message()).toBe(`Started the station ${quoted('Title z0')}. This song plays on.`));
      expect(playing()).toBe(audio);
      expect([audio.src, audio.currentTime]).toEqual([src, 50]);
      expect(stations()).toEqual([{ song_id: 'z0' }]);
      // In the sidebar at once.
      expect(within(screen.getByRole('complementary', { name: 'Sidebar' })).getByRole('link', { name: /Title z0/ })).toHaveTextContent('Song station');
      expect(screen.queryByRole('region', { name: 'Similar songs' })).not.toBeInTheDocument();
      expect(titles(await full())).toEqual(songs('b', 12).map((x) => x.id));
      finish();
      expect(now()).toBe('b0');
      await hear();
      finish();
      // One listen of the song, as the similar song it was started as.
      await waitFor(() => expect(listens().slice(1)).toEqual([['z0', 'similar', undefined], ['b0', 'station', 'st-z0']]));
      expect(played()).toEqual([['r2', ''], ['z0', ''], ['b0', 'st-z0']]);
      expect(calls.filter((c) => c.path === '/api/similar-songs')).toHaveLength(1);
    });
  });

  describe('after a reload', () => {
    const reload = async (path = '/playlists') => {
      window.dispatchEvent(new Event('pagehide'));
      cleanup();
      TestAudio.all = [];
      renderAt(path);
      await screen.findByRole('complementary', { name: 'Sidebar' });
      await settle();
    };

    it('shows the similar song that played, and goes on with them', async () => {
      const { asked } = server();
      await beyond();
      finish();
      await hear(50);
      await reload('/release/r1');
      expect(playing()).toBeUndefined();
      expect(within(bar()).getByText('Title z1')).toBeInTheDocument();
      expect(within(bar()).getByText('0:50')).toBeInTheDocument();
      expect(within(bar()).getByRole('link', { name: 'Similar to First' })).toHaveAttribute('href', '/release/r1');
      expect(titles(await follows())).toEqual(['z2', 'z3', 'z4']);
      await user.keyboard('{Escape}');
      expect(asked()).toHaveLength(1);
      await user.click(inBar('Play'));
      expect(await hearOn(3)).toEqual(['z1', 'z2', 'z3']);
      // By songs from before the reload too.
      expect(asked()[1]).toEqual({ track_ids: ['r2', 'z1', 'z2'], exclude_track_ids: ['z4', 'z3', 'z2', 'z1', 'z0', 'r2', 'r1', 'r0'] });
      at(0);
      await user.click(inBar('Previous'));
      expect(now()).toBe('z3');
    });

    it('has those that were loaded before the list was over', async () => {
      server();
      renderAt('/release/r1');
      await play('Title r2');
      await hear();
      await reload();
      expect(within(bar()).getByText('Title r2')).toBeInTheDocument();
      expect(titles(await follows())).toEqual(['z0', 'z1', 'z2', 'z3', 'z4']);
      expect(within(bar()).getByRole('link', { name: 'First' })).toBeInTheDocument();
    });

    it('with the setting off since, the list is as it was', async () => {
      server();
      renderAt('/release/r1');
      await play('Title r2');
      await hear();
      window.dispatchEvent(new Event('pagehide'));
      cleanup();
      updateSettings({ playOn: false });
      await reload();
      expect(within(bar()).getByText('Title r2')).toBeInTheDocument();
      expect(titles(await follows())).toEqual([]);
    });

    it('has a queued song that played among them, and the place it came from', async () => {
      server();
      await beyond();
      await more('Title r1');
      await choose('Play next');
      finish();
      await hear(60);
      expect(now()).toBe('r1');
      await reload();
      expect(within(bar()).getByText('Title r1')).toBeInTheDocument();
      expect(within(bar()).getByText('1:00')).toBeInTheDocument();
      expect(titles(await follows())).toEqual(['z1', 'z2', 'z3', 'z4']);
      await user.keyboard('{Escape}');
      await user.click(inBar('Play'));
      finish();
      expect(now()).toBe('z1');
    });

    it('goes on after a queue that the version before this one stored', async () => {
      const { asked } = server();
      const { songs: rows } = release;
      localStorage.setItem(
        KEY,
        JSON.stringify({ v: 1, source: { type: 'release', id: 'r1', name: 'First', href: '/release/r1' }, list: true, songs: rows.map((s) => ({ ...s, key: s.id })), at: 2, detour: null, queued: [], position: 100, counted: true, repeat: 'off' }),
      );
      renderAt('/playlists');
      await screen.findByRole('complementary', { name: 'Sidebar' });
      await settle();
      expect(within(bar()).getByText('Title r2')).toBeInTheDocument();
      await user.click(inBar('Play'));
      // The browser tells the position before the song makes a sound.
      const audio = playing()!;
      act(() => void audio.dispatchEvent(new Event('timeupdate')));
      await hear(101);
      expect(asked()).toEqual([{ track_ids: ['r2'], exclude_track_ids: ['r2', 'r1', 'r0'] }]);
      finish();
      expect(now()).toBe('z0');
    });

    it('stores the list as the version before this one can read it, at its last song', async () => {
      server();
      await beyond();
      await hear(50);
      window.dispatchEvent(new Event('pagehide'));
      const { similar, heard, ...known } = stored()!;
      expect(known).toMatchObject({ v: 1, source: { type: 'release', id: 'r1' }, at: 2, position: 0, counted: false, detour: null });
      expect(known.songs.map((s) => s.id)).toEqual(['r0', 'r1', 'r2']);
      expect(similar).toMatchObject({ at: 0, position: 50, counted: true });
      expect(heard).toEqual(['r2', 'z0']);
    });
  });

  describe('Start station', () => {
    const started = (id: string) => `Started the station ${quoted(`Title ${id}`)}`;

    it('is in the menu of a song, plays the song and what is like it, and is in the lists at once', async () => {
      const { stations, listens, played } = server();
      renderAt('/release/r1');
      await play('Title r0');
      await more('Title r1');
      await choose('Start station');
      await waitFor(() => expect(now()).toBe('r1'));
      expect(message()).toBe(started('r1'));
      expect(stations()).toEqual([{ song_id: 'r1' }]);
      expect(within(bar()).getByRole('link', { name: 'Title r1' })).toHaveAttribute('href', '/station/st-r1');
      expect(within(screen.getByRole('complementary', { name: 'Sidebar' })).getByRole('link', { name: /Title r1/ })).toHaveTextContent('Song station');
      expect(within(main()).getAllByRole('button', { name: 'More for Title r1' })[0]).toHaveFocus();
      await hear();
      finish();
      expect(now()).toBe('b0');
      await waitFor(() => expect(listens()).toEqual([['r1', 'station', 'st-r1']]));
      expect(played()).toEqual([['r1', 'st-r1']]);
    });

    it('from the song that plays goes on without a break, and keeps what the user queued', async () => {
      const { listens, played } = server();
      renderAt('/release/r1');
      await play('Title r0');
      await more('Title r2');
      await choose('Add to queue');
      const audio = playing()!;
      const { src } = audio;
      await hear(50);
      const button = within(await full()).getByRole('button', { name: 'Start station: Title r0' });
      await user.click(button);
      await waitFor(() => expect(message()).toBe(`${started('r0')}. This song plays on.`));
      expect(button).toHaveFocus();
      expect(playing()).toBe(audio);
      expect([audio.src, audio.currentTime]).toEqual([src, 50]);
      expect(within(bar()).getByRole('link', { name: 'Title r0' })).toHaveAttribute('href', '/station/st-r0');
      expect(await hearOn(2)).toEqual(['r0', 'r2']);
      expect(now()).toBe('b0');
      expect(played()).toEqual([['r0', ''], ['r2', '']]);
      await waitFor(() => expect(listens()).toEqual([['r0', 'release', 'r1'], ['r2', 'release', 'r1']]));
    });

    it('of a paused song plays it on from its place', async () => {
      server();
      renderAt('/release/r1');
      await play('Title r0');
      await hear(50);
      const audio = playing()!;
      await user.click(inBar('Pause'));
      await more('Title r0');
      await choose('Start station');
      await waitFor(() => expect(playing()).toBe(audio));
      expect(audio.currentTime).toBe(50);
    });

    it('pressed twice asks once, and a station that plays already is not started again', async () => {
      const slow = later(() => make('r1'));
      const { stations } = server({ 'POST /api/stations': slow.handler });
      renderAt('/release/r1');
      await more('Title r1');
      await choose('Start station');
      await more('Title r1');
      await choose('Start station');
      await slow.come();
      expect(stations()).toHaveLength(1);
      await waitFor(() => expect(playing()).toBeDefined());
      const audio = playing()!;
      at(50);
      await more('Title r1');
      await choose('Start station');
      await slow.come();
      expect(message()).toBe(`The station ${quoted('Title r1')} plays already`);
      expect(playing()).toBe(audio);
      expect(audio.currentTime).toBe(50);
    });

    it('says so when the server takes long, and what played goes on', async () => {
      const slow = later(() => make('r1'));
      server({ 'POST /api/stations': slow.handler });
      renderAt('/release/r1');
      await play('Title r0');
      await more('Title r1');
      await choose('Start station');
      expect(message()).toBe('');
      await waitFor(() => expect(message()).toBe('Starting the station…'), { timeout: 2000 });
      expect(now()).toBe('r0');
      await slow.come();
      expect(playing()?.src).not.toContain('/r0?');
    });

    it.each([
      ['a list', () => play('Title r2'), 'r2'],
      ['a station', () => press('Play Bunker Techno'), 'b0'],
    ])('gives way to %s that was started meanwhile, but the station is there', async (_, start, plays) => {
      const slow = later(() => make('r1'));
      server({ 'POST /api/stations': slow.handler, 'GET /api/browse': () => ({ id: 'recent', title: 'Recently played', items: [] }) });
      renderAt('/release/r1');
      await more('Title r1');
      await choose('Start station');
      if (plays === 'b0') await user.click(await within(screen.getByRole('complementary', { name: 'Sidebar' })).findByRole('link', { name: /Bunker/ }));
      await start();
      await waitFor(() => expect(now()).toBe(plays));
      await slow.come();
      expect(now()).toBe(plays);
      expect(message()).not.toContain('Started');
      expect(within(screen.getByRole('complementary', { name: 'Sidebar' })).getByRole('link', { name: /Title r1/ })).toBeInTheDocument();
    });

    it('of two songs plays the one that was pressed last, however the answers come', async () => {
      const answers = new Map<string, () => void>();
      const { stations } = server({
        'POST /api/stations': (body) => {
          const { song_id } = body as { song_id: string };
          return new Promise((resolve) => answers.set(song_id, () => resolve(make(song_id))));
        },
      });
      renderAt('/release/r1');
      await more('Title r1');
      await choose('Start station');
      await more('Title r2');
      await choose('Start station');
      await waitFor(() => expect(answers.size).toBe(2));
      await act(async () => answers.get('r2')!());
      await waitFor(() => expect(within(bar()).getByRole('link', { name: 'Title r2' })).toBeInTheDocument());
      await act(async () => answers.get('r1')!());
      await settle();
      expect(within(bar()).getByRole('link', { name: 'Title r2' })).toBeInTheDocument();
      expect(stations()).toHaveLength(2);
    });

    it.each([
      [400, 'This song is not analysed yet, so nothing is known to sound like it.'],
      [409, 'No song in your library sounds like this one.'],
    ])('shows what the server says with status %i, and what played goes on', async (status, text) => {
      server({
        'POST /api/stations': () => {
          throw { status, text };
        },
      });
      renderAt('/release/r1');
      await play('Title r0');
      const audio = playing();
      await more('Title r0');
      await choose('Start station');
      await waitFor(() => expect(message()).toBe(text));
      expect(playing()).toBe(audio);
      expect(within(bar()).getByRole('link', { name: 'First' })).toBeInTheDocument();
      // It can be tried again.
      act(() => showMessage(''));
      await more('Title r0');
      await choose('Start station');
      await waitFor(() => expect(message()).toBe(text));
    });

    it('says in its own words when the server is broken, and starts nothing after the user signed out', async () => {
      server({
        'POST /api/stations': () => {
          throw { status: 502, text: '<html>bad gateway</html>' };
        },
      });
      renderAt('/release/r1');
      await more('Title r0');
      await choose('Start station');
      await waitFor(() => expect(message()).toBe('Could not start the station. Try again.'));
      cleanup();
      act(() => showMessage(''));
      const slow = later(() => make('r1'));
      server({ 'POST /api/stations': slow.handler });
      renderAt('/release/r1');
      await more('Title r1');
      await choose('Start station');
      cleanup();
      await slow.come();
      expect(playing()).toBeUndefined();
      expect(message()).toBe('');
    });
  });
});
