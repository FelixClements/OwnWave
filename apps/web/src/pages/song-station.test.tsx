import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { cleanup, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import type { SearchHit, Station } from '@/api/types';
import { TestAudio, main, now, oxia, renderAt, signedIn, song, songs, station, type Handler } from '@/test-app';

const mine: Station = {
  ...station,
  id: 'st1',
  name: 'Deep Tide',
  shared: false,
  enhance: false,
  playlist_ids: [],
  genres: [],
  track_count: 40,
  song: { id: 't1', title: 'Deep Tide', artist: 'Oxia', in_library: true },
};
const queueOf = (prefix: string, n: number) => ({ queue: songs(prefix, n).map((s, position) => ({ ...s, position })) });

describe('a song station', () => {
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

  function server(over: Partial<Station> = {}, extra: Record<string, Handler> = {}) {
    let now: Station | null = { ...mine, ...over };
    return signedIn({
      'GET /api/stations': () => ({ stations: [station, ...(now ? [now] : [])] }),
      'GET /api/stations/st1': () => now,
      'PUT /api/stations/st1': (body) => (now = { ...now!, ...(body as Partial<Station>) }),
      'DELETE /api/stations/st1': () => void (now = null),
      'GET /api/stations/{id}/queue': () => queueOf('b', 12),
      'GET /api/stations/{id}/hidden-tracks': () => ({ tracks: [] }),
      'GET /api/tracks/t1': () => song('t1', { release_id: 'r1' }),
      'GET /api/search': () => ({ tracks: [], albums: [], artists: [], releases: [] }),
      ...extra,
    });
  }
  const open = async () => {
    renderAt('/station/st1');
    return within(await screen.findByRole('main'));
  };

  it('has a page that names its song and links to its release and artist', async () => {
    server();
    const page = await open();
    expect(await page.findByRole('heading', { level: 1, name: 'Deep Tide' })).toBeInTheDocument();
    expect(page.getByText('Your song station')).toBeInTheDocument();
    expect(await page.findByRole('link', { name: 'Deep Tide' })).toHaveAttribute('href', '/release/r1');
    expect(page.getAllByRole('link', { name: oxia.name })[0]).toHaveAttribute('href', '/artist/a1');
    expect(main()).toHaveTextContent('Deep Tide by Oxia and songs that sound like it');
    expect(main()).not.toHaveTextContent(/repeats quickly|not in the library/);
    // Nothing to enhance, and its order is not random.
    expect(page.queryByRole('button', { name: /Enhance|Similar songs|Shuffle/ })).not.toBeInTheDocument();
    expect(page.getByText(/^Coming up when you press play/)).not.toHaveTextContent('shuffled');
    await user.click(page.getByRole('button', { name: 'Play Deep Tide' }));
    await waitFor(() => expect(now()).toBe('b0'));
  });

  it('has no link when its song is on no release', async () => {
    server({}, { 'GET /api/tracks/t1': () => song('t1') });
    const page = await open();
    await page.findAllByRole('link', { name: oxia.name });
    expect(page.queryByRole('link', { name: 'Deep Tide' })).not.toBeInTheDocument();
  });

  it('says that it plays on without its song, and does not look for it', async () => {
    const calls = server({ song: { ...mine.song!, in_library: false } });
    const page = await open();
    expect(await page.findByText(/is not in the library right now\. The station plays on with songs that sound like it\.$/)).toBeInTheDocument();
    expect(page.queryByRole('link', { name: 'Deep Tide' })).not.toBeInTheDocument();
    expect(calls.some((c) => c.path === '/api/tracks/t1')).toBe(false);
  });

  it('says that it repeats quickly when it has only a few songs', async () => {
    server({ track_count: 3 }, { 'GET /api/stations/{id}/queue': () => queueOf('b', 3) });
    const page = await open();
    expect(await page.findByText('Only 3 songs: few songs in your library sound like this one, so the station repeats quickly.')).toBeInTheDocument();
  });

  it.each([
    [true, /You hid or banned every song of this station/],
    [false, /The station plays again when they are back/],
  ])('says why it has no songs (song in the library: %s)', async (in_library, text) => {
    server({ track_count: 0, song: { ...mine.song!, in_library } }, { 'GET /api/stations/{id}/queue': () => ({ queue: [] }) });
    const page = await open();
    expect(await page.findByText(text)).toBeInTheDocument();
    expect(main()).not.toHaveTextContent('plays on with songs');
  });

  it('can be renamed, and nothing else', async () => {
    const calls = server();
    const page = await open();
    await user.click(await page.findByRole('button', { name: 'Rename station' }));
    const dialog = within(await screen.findByRole('dialog'));
    expect(dialog.queryByRole('group')).not.toBeInTheDocument();
    expect(dialog.queryByRole('switch')).not.toBeInTheDocument();
    expect(dialog.getByText(/Only its name changes/)).toBeInTheDocument();
    const name = dialog.getByLabelText('Name');
    await user.clear(name);
    await user.type(name, 'Late night');
    await user.click(dialog.getByRole('button', { name: /Save/ }));
    expect(await page.findByRole('heading', { level: 1, name: 'Late night' })).toBeInTheDocument();
    expect(calls.filter((c) => c.method === 'PUT').map((c) => c.body)).toEqual([{ name: 'Late night' }]);
    expect(within(screen.getByRole('complementary', { name: 'Sidebar' })).getByRole('link', { name: /Late night/ })).toHaveTextContent('Song station · 40 tracks');
  });

  it('can be deleted, and is gone from the lists', async () => {
    server();
    const ask = vi.fn(() => true);
    vi.stubGlobal('confirm', ask);
    const page = await open();
    await user.click(await page.findByRole('button', { name: 'Delete station' }));
    expect(ask).toHaveBeenCalledWith('Delete “Deep Tide”?'); // not "for everyone"
    await waitFor(() => expect(screen.queryByRole('link', { name: /Deep Tide/ })).not.toBeInTheDocument());
  });

  it('says what it is on its card and in the sidebar', async () => {
    server();
    renderAt('/stations');
    const card = (await within(await screen.findByRole('main')).findByRole('link', { name: 'Deep Tide' })).closest('.group')!;
    expect(card).toHaveTextContent('Song station');
    expect(within(screen.getByRole('complementary', { name: 'Sidebar' })).getByRole('link', { name: /Deep Tide/ })).toHaveTextContent('Song station · 40 tracks');
  });

  it('is found by search, and plays from there', async () => {
    const hit: SearchHit = { id: 'station:st1', station_id: 'st1', title: 'Deep Tide', subtitle: 'Song station', reason: 'station', browsable: false, playable: true, track_count: 40 };
    server({}, { 'GET /api/search/stations': () => ({ results: [hit] }) });
    renderAt('/search?q=deep');
    const page = within(await screen.findByRole('main'));
    const links = await page.findAllByRole('link', { name: 'Deep Tide' }); // the best match is there twice
    links.forEach((a) => expect(a).toHaveAttribute('href', '/station/st1'));
    await user.click(page.getAllByRole('button', { name: 'Play Deep Tide' })[0]);
    await waitFor(() => expect(now()).toBe('b0'));
  });
});
