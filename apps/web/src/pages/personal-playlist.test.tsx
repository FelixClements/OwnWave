import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import type { ArtistPage, Listen, PlaylistItem, ReleasePage } from '@/api/types';
import { formatDuration } from '@/lib/format';
import { hideMessage } from '@/lib/message';
import { defaultSettings, getSettings, updateSettings } from '@/lib/settings';
import { TestAudio, admin, at, bar, finish, main, now, oxia, paged, playing, playlist, renderAt, settle, signedIn, song, songs, station, type Handler } from '@/test-app';
import { FakePlaylists } from '@/test-playlist';

// Counts how often rows are drawn: each shows its song's length.
vi.mock('@/lib/format', async (original) => {
  const real = await original<typeof import('@/lib/format')>();
  return { ...real, formatDuration: vi.fn(real.formatDuration) };
});

/** jsdom has no pointer events. */
class TestPointer extends MouseEvent {
  readonly pointerType: string;
  readonly pointerId: number;
  constructor(type: string, init: PointerEventInit = {}) {
    super(type, init);
    this.pointerType = init.pointerType ?? 'mouse';
    this.pointerId = init.pointerId ?? 1;
  }
}

const release: ReleasePage = { id: 'r1', title: 'First', album_artist: 'Oxia', is_compilation: false, song_count: 4, duration_seconds: 1284, songs: songs('r', 4).map((s, i) => ({ ...s, track_number: i + 1 })) };
const artistPage: ArtistPage = { ...oxia, song_count: 4, similar_count: 0, main_genres: [], releases: [{ id: 'r1', title: 'First', songs: release.songs }] };
const item = (id: string, track?: string): PlaylistItem => ({ spotify_track_id: id, title: `Spotify ${id}`, artists: ['Oxia'], first_seen_at: '2026-11-03T12:00:00Z', last_seen_at: '2026-11-03T12:00:00Z', manual: false, hidden: false, ...(track && { track_id: track, local_title: `Title ${track}`, local_artist: 'Oxia' }) });

describe('personal playlists', () => {
  let user: ReturnType<typeof userEvent.setup>;
  let mine: FakePlaylists;
  /** What the pages wait for before they load on. */
  let atEnd: Set<() => void>;
  beforeEach(() => {
    localStorage.clear();
    TestAudio.all = [];
    mine = new FakePlaylists();
    atEnd = new Set();
    vi.stubGlobal('Audio', TestAudio);
    vi.stubGlobal('PointerEvent', TestPointer);
    vi.stubGlobal(
      'IntersectionObserver',
      class {
        private readonly seen: () => void;
        constructor(cb: (e: { isIntersecting: boolean }[]) => void) {
          this.seen = () => cb([{ isIntersecting: true }]);
        }
        observe() {
          atEnd.add(this.seen);
        }
        disconnect() {
          atEnd.delete(this.seen);
        }
      },
    );
    act(hideMessage);
    user = userEvent.setup();
  });
  afterEach(() => {
    vi.useRealTimers();
    updateSettings(defaultSettings);
    cleanup();
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
  });

  function server(extra: Record<string, Handler> = {}) {
    const calls = signedIn({
      'GET /api/tracks': paged('tracks', () => songs('t', 6)),
      'GET /api/tracks/{id}': (_b, url) => ({ id: url.pathname.split('/')[3], title: 'x' }),
      'GET /api/feedback': () => ({ tracks: [], total: 0 }),
      'GET /api/releases/{id}': () => release,
      'GET /api/artists/{id}': () => artistPage,
      'GET /api/playlists/{id}': () => ({ playlist, items: [item('i1', 'p1'), item('i2')] }),
      'GET /api/stations/{id}': () => station,
      'GET /api/stations/{id}/queue': () => ({ queue: songs('b', 12).map((s, position) => ({ ...s, position })) }),
      'GET /api/stations/{id}/hidden-tracks': () => ({ tracks: [] }),
      'GET /api/search': () => ({ tracks: songs('s', 2), albums: [], artists: [], releases: [] }),
      'GET /api/search/stations': () => ({ results: [] }),
      'POST /api/listens': () => undefined,
      'POST /api/tracks/{id}/played': () => undefined,
      'POST /api/tracks/{id}/feedback': () => undefined,
      'DELETE /api/tracks/{id}/feedback': () => undefined,
      'POST /api/logout': () => undefined,
      ...mine.routes(),
      ...extra,
    });
    return {
      calls,
      listens: () => calls.filter((c) => c.path === '/api/listens').flatMap((c) => (c.body as { listens: Listen[] }).listens).map((l) => [l.track_id, l.from_type, l.from_id]),
      /** What was asked about personal playlists. */
      asked: () => calls.filter((c) => c.path.startsWith('/api/personal-playlists')).map((c) => `${c.method} ${c.path.slice(23)}${c.search}`.trim()),
    };
  }
  const page = async () => within(await screen.findByRole('main'));
  const button = async (name: string | RegExp) => (await page()).findByRole('button', { name });
  const press = async (name: string | RegExp) => user.click((await screen.findAllByRole('button', { name }))[0]);
  const go = async (name: string | RegExp) => user.click(await within(await screen.findByRole('complementary', { name: 'Sidebar' })).findByRole('link', { name }));
  const entries = () => [...main().querySelectorAll<HTMLElement>('li[data-entry]')];
  /** The songs that show, by their id. */
  const shown = () => entries().map((li) => /Title ([a-z]+\d*)/.exec(li.textContent ?? '')?.[1]);
  const shows = (ids: string[]) => waitFor(() => expect(shown()).toEqual(ids));
  const plain = (text?: string | null) => text?.replace(/[\u2068\u2069]/g, '');
  const message = () => plain(document.querySelector('[data-message]')?.textContent);
  const says = (text: string | RegExp) => waitFor(() => (typeof text === 'string' ? expect(message()).toBe(text) : expect(message()).toMatch(text)));
  const undo = async () => user.click(await screen.findByRole('button', { name: 'Undo' }));
  const picker = async () => within(await screen.findByRole('dialog', { name: /to a playlist$/ }));
  /** "Add to playlist" in the menu of a song of the page. */
  const pick = async (title: string) => {
    await user.click((await (await page()).findAllByRole('button', { name: `More for ${title}` }))[0]);
    await user.click(await screen.findByRole('menuitem', { name: 'Add to playlist' }));
    return picker();
  };
  const addTo = async (title: string, name: string) => user.click(await (await pick(title)).findByRole('button', { name: `Add to ${name}` }));
  const hear = () => {
    const heard: (string | undefined)[] = [];
    while (playing() && heard.length < 1000) {
      heard.push(now());
      at(40);
      finish();
    }
    return heard;
  };
  const dialogs = () => screen.queryAllByRole('dialog').length;

  describe('adding songs', () => {
    it('makes a playlist from the menu of a song, adds a release, reorders it and plays it', async () => {
      const { listens } = server();
      renderAt('/library?tab=tracks');
      await pick('Title t1');
      const name = await screen.findByRole('textbox', { name: 'Name' }); // there is none to choose
      expect(name).toHaveFocus();
      await user.type(name, 'Night{Enter}');
      await says('Added to “Night”');
      expect(dialogs()).toBe(0);
      const id = 'n1';
      expect(mine.tracks(id)).toEqual(['t1']);

      cleanup();
      renderAt('/release/r1');
      await press('Add First to a playlist');
      await user.click(await (await picker()).findByRole('button', { name: 'Add to Night' }));
      await says('Added 4 songs to “Night”');

      cleanup();
      renderAt(`/personal-playlist/${id}`);
      await shows(['t1', 'r0', 'r1', 'r2', 'r3']);
      (await button('Move Title r2')).focus();
      await user.keyboard('{ArrowUp}{ArrowUp}{ArrowUp}');
      await shows(['r2', 't1', 'r0', 'r1', 'r3']);
      await waitFor(() => expect(mine.tracks(id)).toEqual(['r2', 't1', 'r0', 'r1', 'r3']));
      await press('Play Night');
      expect(hear()).toEqual(['r2', 't1', 'r0', 'r1', 'r3']);
      await waitFor(() => expect(listens()).toEqual(['r2', 't1', 'r0', 'r1', 'r3'].map((t) => [t, 'personal_playlist', id])));
    });

    it('offers the playlists last used first, asks for them once and nothing about each', async () => {
      mine.make('m1', 'Old', ['a']).make('m2', 'New', ['b']).make('m3', 'Middle');
      const { asked } = server();
      renderAt('/library?tab=tracks');
      const dialog = await pick('Title t1');
      await dialog.findByRole('button', { name: 'Add to New' });
      const names = () => dialog.getAllByRole('button', { name: /^Add to/ }).map((b) => b.getAttribute('aria-label'));
      expect(names()).toEqual(['Add to Middle', 'Add to New', 'Add to Old']);
      expect(dialog.getByRole('button', { name: 'Add to Middle' })).toHaveFocus();
      expect(dialog.queryByRole('textbox')).not.toBeInTheDocument(); // a few need no filter
      expect(asked()).toEqual(['GET']);
      await user.click(dialog.getByRole('button', { name: 'Add to Old' }));
      await says('Added to “Old”');
      const again = await pick('Title t2');
      await waitFor(() => expect(again.getAllByRole('button', { name: /^Add to/ })[0]).toHaveAccessibleName('Add to Old'));
    });

    it('has a filter for many, which names a new one', async () => {
      for (let i = 0; i < 12; i++) mine.make(`m${i}`, i === 3 ? 'Crème Brûlée' : `Mix ${i}`);
      server();
      renderAt('/library?tab=tracks');
      const dialog = await pick('Title t1');
      const filter = await dialog.findByRole('textbox', { name: 'Find a playlist' });
      await user.type(filter, 'creme');
      expect(dialog.getAllByRole('button', { name: /^Add to/ }).map((b) => b.getAttribute('aria-label'))).toEqual(['Add to Crème Brûlée']);
      await user.clear(filter);
      await user.type(filter, 'Road trip');
      expect(dialog.getByText('No playlist of yours has this name.')).toBeInTheDocument();
      await user.click(dialog.getByRole('button', { name: 'New playlist' }));
      expect(dialog.getByRole('textbox', { name: 'Name' })).toHaveValue('Road trip');
      await user.click(dialog.getByRole('button', { name: 'Make playlist and add' }));
      await says('Added to “Road trip”');
    });

    it('asks before it adds a song again, with the focus on the safe answer', async () => {
      mine.make('m1', 'Mix', ['t1']);
      server();
      renderAt('/library?tab=tracks');
      await addTo('Title t1', 'Mix');
      const ask = await screen.findByRole('dialog', { name: 'Add again?' });
      expect(plain(ask.textContent)).toContain('“Title t1” is on “Mix” already.');
      const no = within(ask).getByRole('button', { name: 'Do not add' });
      expect(no).toHaveFocus();
      expect(plain(document.getElementById(no.getAttribute('aria-describedby')!)?.textContent)).toContain('already');
      await user.click(no);
      expect(dialogs()).toBe(0);
      expect(mine.tracks('m1')).toEqual(['t1']);
      await addTo('Title t1', 'Mix');
      await user.click(await screen.findByRole('button', { name: 'Add again' }));
      await says('Added to “Mix”');
      expect(mine.tracks('m1')).toEqual(['t1', 't1']);
      await undo();
      await says('Removed from “Mix” again');
      expect(mine.entries('m1')).toEqual(['e1']); // and not the one from before
    });

    it('says how many songs of a release were added and how many were not', async () => {
      mine.make('m1', 'Mix', ['r1', 'r3']);
      server();
      renderAt('/release/r1');
      await press('Add First to a playlist');
      await user.click(await (await picker()).findByRole('button', { name: 'Add to Mix' }));
      await says('Added 2 songs to “Mix”. 2 were on it already');
      expect(mine.tracks('m1')).toEqual(['r1', 'r3', 'r0', 'r2']);
      await undo();
      await waitFor(() => expect(mine.tracks('m1')).toEqual(['r1', 'r3']));
      await press('Add First to a playlist');
      await user.click(await (await picker()).findByRole('button', { name: 'Add to Mix' }));
      await says(/2 were on it already$/);
      await press('Add First to a playlist');
      await user.click(await (await picker()).findByRole('button', { name: 'Add to Mix' }));
      expect(plain((await screen.findByRole('dialog', { name: 'Add again?' })).textContent)).toContain('All 4 songs of “First” are on “Mix” already.');
    });

    it('keeps a new playlist when adding to it fails, and adds to that one the next time', async () => {
      server();
      renderAt('/library?tab=tracks');
      await pick('Title t1');
      const name = await screen.findByRole('textbox', { name: 'Name' });
      let changes = 0;
      mine.before = (kind) => void (kind === 'change' && ++changes === 2 && (mine.refuse = 503));
      await user.type(name, 'Night{Enter}');
      const dialog = await picker();
      expect(plain((await dialog.findByRole('alert')).textContent)).toBe('“Night” was made, but nothing was added: the library is being scanned; try again in a minute');
      await user.click(await dialog.findByRole('button', { name: 'Add to Night' }));
      await says('Added to “Night”');
      expect(mine.names()).toEqual(['Night']);
      expect(mine.tracks('n1')).toEqual(['t1']);
    });

    it("shows the server's words when it refuses a name, and takes the same name twice", async () => {
      mine.make('m1', 'Mix');
      server();
      renderAt('/playlists');
      await press('New playlist');
      const dialog = within(await screen.findByRole('dialog', { name: 'New playlist' }));
      const name = dialog.getByRole('textbox', { name: 'Name' });
      expect(name).toHaveFocus();
      expect(dialog.getByRole('button', { name: 'Make playlist' })).toBeDisabled();
      fireEvent.change(name, { target: { value: 'x'.repeat(101) } });
      await user.click(dialog.getByRole('button', { name: 'Make playlist' }));
      expect(await dialog.findByRole('alert')).toHaveTextContent('name must be 1 to 100 characters');
      fireEvent.change(name, { target: { value: 'Mix' } });
      await user.click(dialog.getByRole('button', { name: 'Make playlist' }));
      expect(await (await page()).findByRole('heading', { level: 1, name: 'Mix' })).toBeInTheDocument();
      expect(mine.names()).toEqual(['Mix', 'Mix']);
    });

    it('is there for the playing song, over the full player, and gives the focus back', async () => {
      mine.make('m1', 'Mix');
      server();
      renderAt('/library?tab=tracks');
      await press('Play Title t0 by Oxia');
      await press('Open now playing');
      const full = screen.getByRole('dialog', { name: 'Now playing' });
      const more = within(full).getAllByRole('button', { name: 'More for Title t0' })[0];
      const openPicker = async () => {
        await user.click(more);
        await user.click(await screen.findByRole('menuitem', { name: 'Add to playlist' }));
        return picker();
      };
      await (await openPicker()).findByRole('button', { name: 'Add to Mix' });
      fireEvent.keyDown(document.activeElement!, { key: 'Escape' }); // the browser closes the window, and the player stays
      expect(full).toBeInTheDocument();
      await user.click((await picker()).getByRole('button', { name: 'Close' }));
      expect(more).toHaveFocus();
      await user.click(await (await openPicker()).findByRole('button', { name: 'Add to Mix' }));
      await says('Added to “Mix”');
      expect(mine.tracks('m1')).toEqual(['t0']);
      // A song that is still to come has the same menu.
      await user.click(within(full).getByRole('button', { name: 'More for Title t1' }));
      expect(screen.getByRole('menuitem', { name: 'Add to playlist' })).toBeInTheDocument();
    });

    it.each([
      ['/library?tab=tracks', 'Title t0'],
      ['/artist/a1', 'Title r0'],
      ['/release/r1', 'Title r0'],
      ['/playlist/p1', 'Spotify i1'],
      ['/station/s1', 'Title b0'],
      ['/search?q=title', 'Title s0'],
      ['/personal-playlist/m1', 'Title z'],
    ])('is in the menu of a song of %s', async (path, title) => {
      mine.make('m1', 'Mix', ['z']).make('m2', 'Other');
      server();
      renderAt(path);
      await addTo(title, 'Other');
      await says('Added to “Other”');
      expect(mine.tracks('m2')).toEqual([{ 'Spotify i1': 'p1' }[title] ?? title.slice(6)]);
    });

    it('is not offered for a song of a Spotify playlist that is not in the library', async () => {
      server();
      renderAt('/playlist/p1');
      await user.click(await screen.findByRole('tab', { name: /Missing/ }));
      await press('More for Spotify i2');
      expect(await screen.findByRole('menuitem', { name: 'Pick the file' })).toBeInTheDocument();
      expect(screen.queryByRole('menuitem', { name: 'Add to playlist' })).not.toBeInTheDocument();
    });

    it('says what came of it when the window was closed before the answer', async () => {
      mine.make('m1', 'Mix', ['t1']);
      server();
      renderAt('/library?tab=tracks');
      const answer = async (title: string) => {
        const dialog = await pick(title);
        const choice = await dialog.findByRole('button', { name: 'Add to Mix' });
        let let_ = () => {};
        mine.before = (kind) => (kind === 'change' ? new Promise<void>((r) => (let_ = r)) : undefined);
        await user.click(choice);
        await user.click(dialog.getByRole('button', { name: 'Close' }));
        mine.before = () => {};
        let_();
      };
      await answer('Title t1');
      await says('Not added: “Title t1” is on “Mix” already');
      expect(dialogs()).toBe(0);
      await answer('Title t2');
      await says('Added to “Mix”');
    });
  });

  describe('undo', () => {
    it('takes back an addition from another page, once', async () => {
      mine.make('m1', 'Mix', ['a']);
      const { asked } = server();
      renderAt('/library?tab=tracks');
      await addTo('Title t1', 'Mix');
      await says('Added to “Mix”');
      await go('Playlists');
      const undoButton = await screen.findByRole('button', { name: 'Undo' });
      act(() => {
        undoButton.click();
        undoButton.click();
      });
      await says('Removed from “Mix” again');
      expect(screen.queryByRole('button', { name: 'Undo' })).not.toBeInTheDocument();
      expect(mine.tracks('m1')).toEqual(['a']);
      expect(asked().filter((c) => c.includes('remove'))).toHaveLength(1);
    });

    it('puts a removed song back in its old place, also after leaving the page', async () => {
      mine.make('m1', 'Mix', ['a', 'b', 'c']);
      server();
      renderAt('/personal-playlist/m1');
      await press('Remove Title b from this playlist');
      await shows(['a', 'c']);
      await says('Removed “Title b” from “Mix”');
      expect(await button('Remove Title c from this playlist')).toHaveFocus();
      await go('Library');
      await undo();
      await says('“Title b” is on “Mix” again');
      expect(mine.tracks('m1')).toEqual(['a', 'b', 'c']);
      await go('Playlists');
      await user.click(await (await page()).findByRole('link', { name: 'Mix' }));
      await shows(['a', 'b', 'c']);
    });

    it('puts one of two entries with the same song back', async () => {
      mine.make('m1', 'Mix', ['a', 'b', 'a']);
      server();
      renderAt('/personal-playlist/m1');
      await user.click((await (await page()).findAllByRole('button', { name: 'Remove Title a from this playlist' }))[1]);
      await shows(['a', 'b']);
      await undo();
      await says('“Title a” is on “Mix” again');
      await shows(['a', 'b', 'a']);
      expect(mine.tracks('m1')).toEqual(['a', 'b', 'a']);
    });

    it('can be tried again when it fails, and says so', async () => {
      mine.make('m1', 'Mix', ['a', 'b', 'c']);
      server();
      renderAt('/personal-playlist/m1');
      await press('Remove Title a from this playlist');
      await says('Removed “Title a” from “Mix”');
      mine.refuse = 503;
      await undo();
      await says('Not undone: the library is being scanned; try again in a minute');
      await shows(['b', 'c']);
      await user.click(screen.getByRole('button', { name: 'Try again' }));
      await says('“Title a” is on “Mix” again');
      await shows(['a', 'b', 'c']);
      expect(mine.tracks('m1')).toEqual(['a', 'b', 'c']);
    });

    it('says that the playlist is gone, and does not offer to try that again', async () => {
      mine.make('m1', 'Mix');
      server();
      renderAt('/library?tab=tracks');
      await addTo('Title t1', 'Mix');
      await says('Added to “Mix”');
      mine.drop('m1');
      await undo();
      await says('Not undone: this playlist no longer exists');
      expect(screen.queryByRole('button', { name: 'Try again' })).not.toBeInTheDocument();
    });

    it('stays long enough, longer while it has the focus, and can be reached with a key', async () => {
      mine.make('m1', 'Mix', ['a', 'b', 'c']);
      server();
      renderAt('/personal-playlist/m1');
      await press('Remove Title a from this playlist');
      await says('Removed “Title a” from “Mix”');
      expect(document.querySelector('[data-message]')!.closest('[aria-live="polite"]')).toContainElement(screen.getByRole('button', { name: 'Undo' }));
      vi.useFakeTimers();
      const before = document.activeElement as HTMLElement;
      act(() => screen.getByRole('button', { name: 'Undo' }).focus());
      act(() => void vi.advanceTimersByTime(60_000));
      act(() => before.focus());
      act(() => void vi.advanceTimersByTime(9_000));
      const text = document.querySelector('[data-message]')!;
      fireEvent.pointerEnter(text.parentElement!);
      act(() => void vi.advanceTimersByTime(60_000));
      fireEvent.pointerLeave(text.parentElement!);
      act(() => void vi.advanceTimersByTime(9_000));
      expect(message()).toBe('Removed “Title a” from “Mix”');
      vi.useRealTimers();
      await user.keyboard('u');
      await says('“Title a” is on “Mix” again');
      expect(mine.tracks('m1')).toEqual(['a', 'b', 'c']);
    });
  });

  describe('the page', () => {
    it('removes and moves the entry and not the first one with the same song', async () => {
      mine.make('m1', 'Mix', ['a', 'b', 'a', 'c']);
      server();
      renderAt('/personal-playlist/m1');
      await shows(['a', 'b', 'a', 'c']);
      within(entries()[2]).getByRole('button', { name: 'Move Title a' }).focus();
      await user.keyboard('{ArrowDown}');
      await shows(['a', 'b', 'c', 'a']);
      await waitFor(() => expect(mine.entries('m1')).toEqual(['e1', 'e2', 'e4', 'e3']));
      await user.click(within(entries()[3]).getByRole('button', { name: 'More for Title a' }));
      await user.click(screen.getByRole('menuitem', { name: 'Remove from this playlist' }));
      await waitFor(() => expect(mine.entries('m1')).toEqual(['e1', 'e2', 'e4']));
      await shows(['a', 'b', 'c']);
    });

    it('plays from the entry that was pressed, and marks that one', async () => {
      mine.make('m1', 'Mix', ['a', 'b', 'a', 'c']);
      server();
      renderAt('/personal-playlist/m1');
      await shows(['a', 'b', 'a', 'c']);
      const marked = () => entries().map((li) => !!li.querySelector('[aria-current]'));
      await user.click(within(entries()[2]).getByRole('button', { name: 'Play Title a by Oxia' }));
      expect(marked()).toEqual([false, false, true, false]);
      // It stays that one when it is moved.
      within(entries()[2]).getByRole('button', { name: 'Move Title a' }).focus();
      await user.keyboard('{ArrowUp}');
      await shows(['a', 'a', 'b', 'c']);
      expect(marked()).toEqual([false, true, false, false]);
      await user.click(within(entries()[1]).getByRole('button', { name: 'Pause Title a by Oxia' }));
      expect(playing()).toBeUndefined();
    });

    it('moves with the keyboard, says where to, and keeps the focus', async () => {
      mine.make('m1', 'Mix', ['a', 'b', 'c']);
      server();
      renderAt('/personal-playlist/m1');
      const handle = await button('Move Title a');
      handle.focus();
      await user.keyboard('{ArrowDown}');
      await shows(['b', 'a', 'c']);
      expect(await button('Move Title a')).toHaveFocus();
      const said = screen.getByText('Title a: 2 of 3');
      expect(said).toHaveAttribute('aria-live', 'polite');
      await user.keyboard('{ArrowDown}{ArrowDown}');
      await shows(['b', 'c', 'a']);
      expect(await button('Move Title a')).toHaveFocus();
      await waitFor(() => expect(mine.tracks('m1')).toEqual(['b', 'c', 'a']));
      expect(entries().map((li) => [li.getAttribute('aria-posinset'), li.getAttribute('aria-setsize')])).toEqual([['1', '3'], ['2', '3'], ['3', '3']]);
    });

    it('does not change the volume with the keys that move', async () => {
      mine.make('m1', 'Mix', ['a', 'b']);
      server();
      renderAt('/personal-playlist/m1');
      const { volume } = getSettings();
      (await button('Move Title a')).focus();
      await user.keyboard('{ArrowDown}');
      await shows(['b', 'a']);
      expect(getSettings().volume).toBe(volume);
    });

    it('moves by dragging', async () => {
      mine.make('m1', 'Mix', ['a', 'b', 'c', 'd']);
      server();
      renderAt('/personal-playlist/m1');
      await shows(['a', 'b', 'c', 'd']);
      vi.spyOn(HTMLElement.prototype, 'offsetHeight', 'get').mockReturnValue(200);
      vi.spyOn(HTMLElement.prototype, 'getBoundingClientRect').mockImplementation(function (this: HTMLElement) {
        return new DOMRect(0, 200 + Math.max(0, entries().indexOf(this)) * 50, 300, this.tagName === 'OL' ? 200 : 50);
      });
      const drag = async (title: string, from: number, to: number) => {
        const handle = await button(`Move ${title}`);
        expect(handle).toHaveClass('touch-none'); // only the handle keeps a finger from scrolling
        fireEvent.pointerDown(handle, { pointerId: 1, button: 0, clientY: from });
        fireEvent.pointerMove(handle, { pointerId: 1, clientY: to });
        fireEvent.pointerUp(handle, { pointerId: 1, clientY: to });
      };
      await drag('Title a', 220, 330);
      await shows(['b', 'c', 'a', 'd']);
      await drag('Title d', 370, 0);
      await shows(['d', 'b', 'c', 'a']);
      await drag('Title b', 270, 900);
      await shows(['d', 'c', 'a', 'b']);
      await waitFor(() => expect(mine.tracks('m1')).toEqual(['d', 'c', 'a', 'b']));
    });

    it.each([
      [503, 'Not moved: the library is being scanned; try again in a minute'],
      [500, 'Not moved: Internal server error'],
    ])('puts a move back that the server refuses (%i), and says why', async (status, text) => {
      mine.make('m1', 'Mix', ['a', 'b', 'c']);
      server();
      renderAt('/personal-playlist/m1');
      (await button('Move Title a')).focus();
      mine.refuse = status;
      await user.keyboard('{ArrowDown}');
      await says(text);
      await shows(['a', 'b', 'c']);
      expect(screen.queryByText(/Title a: 2 of 3/)).not.toBeInTheDocument();
    });

    it('puts a song back that the server does not remove, and says why', async () => {
      mine.make('m1', 'Mix', ['a', 'b']);
      server();
      renderAt('/personal-playlist/m1');
      await shows(['a', 'b']);
      mine.refuse = 503;
      await press('Remove Title a from this playlist');
      await says('Not removed: the library is being scanned; try again in a minute');
      await shows(['a', 'b']);
      expect(screen.getByText('2 songs')).toBeInTheDocument();
    });

    it('reads the playlist again when another device changed it, and says so', async () => {
      mine.make('m1', 'Mix', ['a', 'b', 'c']);
      server();
      renderAt('/personal-playlist/m1');
      await shows(['a', 'b', 'c']);
      let changes = 0;
      mine.before = (kind) => void (kind === 'change' && !changes++ && mine.edit('m1', (l) => l.filter((e) => e.track !== 'b')));
      (await button('Move Title a')).focus();
      await user.keyboard('{ArrowDown}');
      await says('Not moved: another device changed this playlist. It shows what is on it now');
      await shows(['a', 'c']);
    });

    it('is up to date when the user comes back to the window', async () => {
      mine.make('m1', 'Mix', ['a', 'b']);
      server();
      renderAt('/personal-playlist/m1');
      await shows(['a', 'b']);
      mine.edit('m1', (l) => [...l].reverse());
      document.dispatchEvent(new Event('visibilitychange'));
      await shows(['b', 'a']);
    });

    it('is renamed, with the old name when the new one is refused', async () => {
      mine.make('m1', 'Mix', ['a']);
      server();
      renderAt('/personal-playlist/m1');
      await press('Rename Mix');
      const dialog = within(await screen.findByRole('dialog', { name: /^Rename/ }));
      const name = dialog.getByRole('textbox', { name: 'Name' });
      expect(name).toHaveFocus();
      expect(name).toHaveValue('Mix');
      fireEvent.change(name, { target: { value: 'x'.repeat(101) } });
      await user.click(dialog.getByRole('button', { name: 'Save' }));
      expect(await dialog.findByRole('alert')).toHaveTextContent('name must be 1 to 100 characters');
      expect(main().querySelector('h1')).toHaveTextContent('Mix');
      fireEvent.change(name, { target: { value: '夜の音楽 🎧' } });
      await user.click(dialog.getByRole('button', { name: 'Save' }));
      await waitFor(() => expect(dialogs()).toBe(0));
      expect(main().querySelector('h1')).toHaveTextContent('夜の音楽 🎧');
      expect(mine.names()).toEqual(['夜の音楽 🎧']);
      expect(await button('Rename 夜の音楽 🎧')).toHaveFocus();
    });

    it('is deleted after a question that names it, and back does not lead there', async () => {
      mine.make('m1', 'Mix', ['a']).make('m2', 'Other');
      server();
      renderAt('/playlists');
      await user.click(await (await page()).findByRole('link', { name: 'Mix' }));
      await press('Delete Mix');
      const dialog = await screen.findByRole('dialog', { name: /^Delete/ });
      expect(plain(dialog.textContent)).toContain('Delete “Mix”?');
      const cancel = within(dialog).getByRole('button', { name: 'Cancel' });
      expect(cancel).toHaveFocus();
      await user.click(cancel);
      expect(mine.has('m1')).toBe(true);
      await press('Delete Mix');
      mine.refuse = 503;
      const confirm = await screen.findByRole('button', { name: 'Delete playlist' });
      await user.click(confirm);
      expect(await screen.findByRole('alert')).toHaveTextContent('the library is being scanned');
      await user.click(confirm);
      await says('Deleted “Mix”');
      expect(await (await page()).findByRole('heading', { level: 1, name: 'Playlists' })).toBeInTheDocument();
      await waitFor(() => expect(within(main()).queryByRole('link', { name: 'Mix' })).not.toBeInTheDocument());
      await press('Back');
      expect(within(main()).getByRole('heading', { level: 1, name: 'Playlists' })).toBeInTheDocument();
      expect(mine.names()).toEqual(['Other']);
    });

    it('says so when it is not there, at once and while it is open', async () => {
      mine.make('m1', 'Mix', ['a', 'b']);
      server();
      renderAt('/personal-playlist/none');
      expect(await (await page()).findByRole('heading', { name: 'Playlist not found' })).toBeInTheDocument();
      cleanup();
      renderAt('/personal-playlist/m1');
      await shows(['a', 'b']);
      mine.drop('m1');
      await press('Remove Title a from this playlist');
      expect(await (await page()).findByRole('heading', { name: 'Playlist not found' })).toBeInTheDocument();
      await says('Not removed: this playlist no longer exists');
      expect(within(main()).getByRole('link', { name: 'Your playlists' })).toHaveAttribute('href', '/playlists');
    });

    it('can be asked for again when it cannot be loaded', async () => {
      mine.make('m1', 'Mix', ['a']);
      server();
      mine.before = () => Promise.reject({ status: 500, text: 'no' });
      renderAt('/personal-playlist/m1');
      const again = await button('Try again');
      mine.before = () => {};
      await user.click(again);
      await shows(['a']);
    });

    it('has a hint how to fill an empty one, and nothing to play', async () => {
      mine.make('m1', 'Mix');
      server();
      renderAt('/personal-playlist/m1');
      expect(await (await page()).findByRole('heading', { name: 'This playlist is empty' })).toBeInTheDocument();
      expect(within(main()).getByRole('link', { name: 'Find songs' })).toHaveAttribute('href', '/search');
      expect(within(main()).queryByRole('button', { name: /^(Play|Shuffle)/ })).not.toBeInTheDocument();
      expect(main().querySelector('header img')).toBeNull();
    });

    it('has a cover for each version', async () => {
      mine.make('m1', 'Mix', ['a', 'b']);
      server();
      renderAt('/personal-playlist/m1');
      await shows(['a', 'b']);
      const cover = () => main().querySelector('header img')?.getAttribute('src');
      expect(cover()).toBe('/api/personal-playlists/m1/cover?v=0-2');
      await press('Remove Title a from this playlist');
      await waitFor(() => expect(cover()).toBe('/api/personal-playlists/m1/cover?v=1-1'), { timeout: 2500 });
    });
  });

  describe('playing', () => {
    it('leaves out banned songs, marks them, and plays one that is pressed', async () => {
      mine = new FakePlaylists((id) => song(id, { banned: id === 'b' }));
      mine.make('m1', 'Mix', ['a', 'b', 'c']);
      const { calls } = server();
      renderAt('/personal-playlist/m1');
      await shows(['a', 'b', 'c']);
      expect(within(entries()[1]).getAllByText('Never plays')).toHaveLength(1);
      await press('Play Mix');
      expect(hear()).toEqual(['a', 'c']);
      await press('Play Title b by Oxia');
      expect(now()).toBe('b');
      // Banning one from here works as elsewhere, and it stays on the playlist.
      await press('More for Title c');
      await user.click(screen.getByRole('menuitem', { name: 'Never play' }));
      expect(calls.at(-1)).toMatchObject({ path: '/api/tracks/c/feedback', body: { feedback: 'ban' } });
      await waitFor(() => expect(within(entries()[2]).getByText('Never plays')).toBeInTheDocument());
      expect(shown()).toEqual(['a', 'b', 'c']);
    });

    it('goes on in the order it was started in when the playlist changes', async () => {
      mine.make('m1', 'Mix', ['a', 'b', 'c', 'd']);
      server();
      renderAt('/personal-playlist/m1');
      await press('Play Mix');
      (await button('Move Title d')).focus();
      await user.keyboard('{ArrowUp}{ArrowUp}');
      await press('Remove Title b from this playlist');
      await shows(['a', 'd', 'c']);
      expect(hear()).toEqual(['a', 'b', 'c', 'd']);
      // Started from a row it is as the page shows it.
      await user.click(await button('Play Title d by Oxia'));
      expect(hear()).toEqual(['d', 'c']);
    });

    it.each([
      ['without similar songs after it', false],
      ['when the server has no similar songs to give', true],
    ])('starts what the page shows when the list is over, and goes on with the old one when it is not, %s', async (_, playOn) => {
      updateSettings({ playOn });
      mine.make('m1', 'Mix', ['a', 'b']);
      server();
      renderAt('/personal-playlist/m1');
      await press('Play Mix');
      const added = async (track: string) => {
        act(() => mine.edit('m1', (l) => [...l, { id: `e-${track}`, track }]));
        document.dispatchEvent(new Event('visibilitychange'));
        await waitFor(() => expect(shown()).toContain(track));
      };
      await added('c');
      await press('Pause Mix');
      await press('Play Mix');
      expect(hear()).toEqual(['a', 'b']);
      // It is over and waits at its first song. The bar starts it again as it was.
      if (playOn) await within(bar()).findByRole('button', { name: 'Play' }); // once the server has answered
      await user.click(within(bar()).getByRole('button', { name: 'Play' }));
      expect(hear()).toEqual(['a', 'b']);
      await press('Play Mix');
      expect(hear()).toEqual(['a', 'b', 'c']);
      // The same by the row of that first song, by the card on another page, and after a reload.
      await added('d');
      await press('Play Title a by Oxia');
      expect(hear()).toEqual(['a', 'b', 'c', 'd']);
      await added('e');
      await go('Playlists');
      await press('Play Mix');
      await waitFor(() => expect(now()).toBe('a'));
      expect(hear()).toEqual(['a', 'b', 'c', 'd', 'e']);
      if (playOn) await within(bar()).findByRole('button', { name: 'Play' });
      window.dispatchEvent(new Event('pagehide'));
      cleanup();
      TestAudio.all = [];
      mine.edit('m1', (l) => [...l, { id: 'e-f', track: 'f' }]);
      renderAt('/personal-playlist/m1');
      await shows(['a', 'b', 'c', 'd', 'e', 'f']);
      await press('Play Mix');
      expect(hear()).toEqual(['a', 'b', 'c', 'd', 'e', 'f']);
    });

    it('shuffles all of a long one, and plays all of it, also entries that are on it twice', async () => {
      const ids = songs('x', 219).map((s) => s.id);
      mine.make('m1', 'Mix', [...ids, 'x0']);
      const { asked } = server();
      renderAt('/personal-playlist/m1');
      await press('Shuffle Mix');
      await waitFor(() => expect(playing()).toBeTruthy());
      const shuffled = hear();
      expect(shuffled).toHaveLength(220);
      expect([...shuffled].sort()).toEqual([...ids, 'x0'].sort());
      expect(shuffled).not.toEqual([...ids, 'x0']);
      expect(asked().filter((c) => c.includes('limit=200')).length).toBeLessThanOrEqual(3);
    }, 20_000);

    it('is there again after a reload, with its page and the entry that played', async () => {
      mine.make('m1', 'Mix', ['a', 'b', 'a', 'c']);
      server();
      renderAt('/personal-playlist/m1');
      await shows(['a', 'b', 'a', 'c']);
      await user.click(within(entries()[2]).getByRole('button', { name: 'Play Title a by Oxia' }));
      at(20);
      window.dispatchEvent(new Event('pagehide'));
      cleanup();
      TestAudio.all = [];
      renderAt('/personal-playlist/m1');
      await waitFor(() => expect(entries().map((li) => !!li.querySelector('[aria-current]'))).toEqual([false, false, true, false]));
      expect(within(bar()).getByRole('link', { name: 'Mix' })).toHaveAttribute('href', '/personal-playlist/m1');
      await user.click(within(bar()).getByRole('button', { name: 'Play' }));
      expect(hear()).toEqual(['a', 'c']);
    });

    it('ends after what is loaded when the playlist is deleted meanwhile', async () => {
      mine.make('m1', 'Mix', songs('x', 250).map((s) => s.id));
      server();
      renderAt('/personal-playlist/m1');
      await press('Play Mix');
      mine.drop('m1');
      for (let i = 0; i < 199; i++) finish();
      await settle();
      expect(now()).toBe('x199');
      finish();
      expect(playing()).toBeUndefined();
      expect(within(bar()).getByText('Title x0')).toBeInTheDocument();
      expect(message()).toBeUndefined();
    }, 20_000);

    it('says in the full player that it is a playlist of the user', async () => {
      mine.make('m1', 'Mix', ['a']);
      server();
      renderAt('/personal-playlist/m1');
      await press('Play Mix');
      await press('Open now playing');
      expect(screen.getByText('Playing from your playlist')).toBeInTheDocument();
    });
  });

  describe('a long playlist', () => {
    it('loads on at its end, and draws only the rows on the screen', async () => {
      mine.make('m1', 'Mix', songs('x', 900).map((s) => s.id));
      const { asked } = server();
      renderAt('/personal-playlist/m1');
      await waitFor(() => expect(entries().length).toBeGreaterThan(10));
      expect(asked()).toEqual(['GET /m1?limit=200&offset=0']);
      const height = () => main().querySelector<HTMLElement>('ol[aria-label="Songs of Mix"]')!.style.height;
      expect(height()).toBe('700rem');
      act(() => atEnd.forEach((seen) => seen()));
      await waitFor(() => expect(height()).toBe('1400rem'));
      expect(asked()).toEqual(['GET /m1?limit=200&offset=0', 'GET /m1?limit=200&offset=200']);
      expect(entries().length).toBeLessThan(60);
      expect(screen.getByText('900 songs')).toBeInTheDocument();
      // Scrolled down, other rows are drawn. The one with the focus stays.
      (await button('Move Title x3')).focus();
      vi.spyOn(HTMLElement.prototype, 'getBoundingClientRect').mockImplementation(function (this: HTMLElement) {
        return this.tagName === 'OL' ? new DOMRect(0, -5600, 300, 400 * 56) : new DOMRect();
      });
      act(() => void window.dispatchEvent(new Event('scroll')));
      expect(shown()).toContain('x105');
      expect(shown()).toContain('x3');
      expect(shown()).not.toContain('x20');
      expect(entries().length).toBeLessThan(60);
    });

    it('asks for nothing per row, and does not draw them again while a song plays or is queued', async () => {
      mine.make('m1', 'Mix', songs('x', 100).map((s) => s.id));
      const { calls, asked } = server();
      renderAt('/personal-playlist/m1');
      await press('Play Title x1 by Oxia');
      await settle();
      expect(asked()).toEqual(['GET /m1?limit=200&offset=0']);
      expect(calls.filter((c) => /^\/api\/(tracks|artists|releases)/.test(c.path) && !c.path.endsWith('/played'))).toEqual([]);
      const drawn = () => vi.mocked(formatDuration).mock.calls.filter(([seconds]) => seconds === 321).length;
      at(1);
      const before = drawn();
      for (let s = 2; s < 12; s++) at(s);
      await press('More for Title x5');
      await user.click(screen.getByRole('menuitem', { name: 'Add to queue' }));
      expect(drawn() - before).toBeLessThan(20);
    });
  });

  describe('the list of playlists', () => {
    it("has the user's own first, then those from Spotify, each under its name", async () => {
      mine.make('m1', 'Mix', ['a', 'b']);
      server();
      renderAt('/playlists');
      const own = within(await screen.findByRole('region', { name: 'Your playlists' }));
      const spotify = within(screen.getByRole('region', { name: 'From Spotify' }));
      expect(await own.findByRole('link', { name: 'Mix' })).toHaveAttribute('href', '/personal-playlist/m1');
      expect(own.getByText('Your playlist · 2 songs')).toBeInTheDocument();
      expect(await spotify.findByRole('link', { name: /Techno Bunker/ })).toHaveAttribute('href', '/playlist/p1');
      expect(within(main()).getAllByRole('heading', { level: 2 }).map((h) => h.textContent)).toEqual(['Your playlists', 'From Spotify']);
      expect(own.queryByRole('link', { name: /Techno Bunker/ })).not.toBeInTheDocument();
      expect(own.getByRole('link', { name: 'Mix' }).closest('.group')!.querySelector('img')).toHaveAttribute('src', '/api/personal-playlists/m1/cover?v=0-2');
      await user.click(own.getByRole('button', { name: 'Play Mix' }));
      await waitFor(() => expect(now()).toBe('a'));
      expect(hear()).toEqual(['a', 'b']);
    });

    it('lets an admin add from Spotify, and nobody else', async () => {
      let me = admin;
      server({ 'GET /api/me': () => me, 'POST /api/admin/playlists': () => undefined });
      renderAt('/playlists');
      await press('Add Spotify playlist');
      expect(screen.getByRole('textbox', { name: 'Spotify playlist link' })).toBeInTheDocument();
      cleanup();
      me = { ...admin, is_admin: false };
      renderAt('/playlists');
      expect(await button('New playlist')).toBeInTheDocument();
      expect(within(main()).queryByRole('button', { name: 'Add Spotify playlist' })).not.toBeInTheDocument();
    });

    it('shows one kind when the other cannot be loaded, and says how to start', async () => {
      let down = true;
      const routes = mine.routes();
      server({ 'GET /api/personal-playlists': (b, url) => { if (down) throw 500; return routes['GET /api/personal-playlists'](b, url); } });
      renderAt('/playlists');
      expect(await screen.findByText('Could not load your playlists')).toBeInTheDocument();
      expect(await screen.findByRole('link', { name: /Techno Bunker/ })).toBeInTheDocument();
      down = false;
      await press('Try again');
      expect(await screen.findByRole('heading', { name: 'Make your first playlist' })).toBeInTheDocument();
    });
  });

  describe('search', () => {
    const found = { tracks: songs('s', 2), albums: [], artists: [{ ...oxia, match_rank: 1 }], releases: [], personal_playlists: [{ id: 'm1', name: 'Title mix', song_count: 2, match_rank: 1 }, { id: 'm2', name: 'My title', song_count: 0, match_rank: 3 }] };
    const headings = () => within(main()).getAllByRole('heading', { level: 2 }).map((h) => h.textContent);

    it("shows the user's own playlists under their name, between the songs and the artists, and on top", async () => {
      mine.make('m1', 'Title mix', ['a', 'b']).make('m2', 'My title');
      server({ 'GET /api/search': () => found });
      renderAt('/search?q=title');
      await waitFor(() => expect(headings()).toEqual(['Top result', 'Stations', 'Songs', 'Your playlists', 'Artists']));
      const top = within(main().querySelector('section')!);
      expect(top.getByRole('link', { name: 'Title mix' })).toHaveAttribute('href', '/personal-playlist/m1');
      expect(top.getByText('Your playlist')).toBeInTheDocument();
      const own = within(screen.getByRole('region', { name: 'Your playlists' }));
      expect(own.getAllByRole('link').map((a) => a.textContent)).toEqual(['Title mix', 'My title']);
      expect(await screen.findByText(/2 songs, 2 playlists, 1 artist for “title”/)).toBeInTheDocument();
      // Search does not know the version of the cover. No address without one is ever asked for.
      const covers = () => [...main().querySelectorAll('img')].map((i) => i.getAttribute('src')).filter((s) => s?.includes('personal-playlists'));
      await waitFor(() => expect(covers()).toContain('/api/personal-playlists/m1/cover?v=0-2'));
      expect(covers().every((s) => s?.includes('?v='))).toBe(true);
      await user.click(own.getByRole('button', { name: 'Play Title mix' }));
      await waitFor(() => expect(now()).toBe('a'));
    });

    it('can show them only, and asks for no playlists when there are none', async () => {
      mine.make('m1', 'Title mix', ['a', 'b']).make('m2', 'My title');
      let answer: object = found;
      const { asked } = server({ 'GET /api/search': () => answer });
      renderAt('/search?q=title');
      await user.click(await screen.findByRole('button', { name: 'Your playlists' }));
      expect(headings()).toEqual(['Your playlists']);
      expect(within(main()).getAllByRole('link', { name: /title/i })).toHaveLength(2);
      cleanup();
      answer = { ...found, personal_playlists: undefined }; // a server that does not know them yet
      const before = asked().length;
      renderAt('/search?q=title&type=playlists');
      expect(await screen.findByText('No playlist of yours matches “title”')).toBeInTheDocument();
      expect(asked()).toHaveLength(before);
    });

    it('has the new name after a playlist was renamed', async () => {
      mine.make('m1', 'Title mix', ['a']);
      server({ 'GET /api/search': () => ({ ...found, personal_playlists: mine.names().map((name) => ({ id: 'm1', name, song_count: 1, match_rank: 1 })) }) });
      renderAt('/search?q=title', 30_000);
      await user.click((await screen.findAllByRole('link', { name: 'Title mix' }))[0]);
      await press('Rename Title mix');
      const name = await screen.findByRole('textbox', { name: 'Name' });
      fireEvent.change(name, { target: { value: 'New title' } });
      await press('Save');
      await waitFor(() => expect(dialogs()).toBe(0));
      await press('Back');
      expect((await screen.findAllByRole('link', { name: 'New title' })).length).toBeGreaterThan(0);
      await waitFor(() => expect(within(main()).queryByRole('link', { name: 'Title mix' })).not.toBeInTheDocument());
    });
  });

  it('shows the next user nothing of the one who signed out', async () => {
    let me: typeof admin | null = admin;
    mine.make('m1', 'Secret mix', ['a', 'b']);
    const theirs = new FakePlaylists().make('m2', 'Theirs');
    const who = () => (me?.id === 'u1' ? mine : theirs).routes();
    const { calls } = server({
      'GET /api/me': () => { if (!me) throw 401; return me; },
      'POST /api/login': () => void (me = { ...admin, id: 'u2', username: 'sam' }),
      ...Object.fromEntries(Object.keys(mine.routes()).map((k) => [k, ((b, url) => { if (!me) throw 401; return who()[k](b, url); }) as Handler])),
    });
    renderAt('/personal-playlist/m1');
    await shows(['a', 'b']);
    await press('Remove Title a from this playlist');
    await says('Removed “Title a” from “Secret mix”');
    me = null; // the session has ended
    await press('Remove Title b from this playlist');
    await user.type(await screen.findByLabelText('Username'), 'sam');
    expect(screen.queryByText(/Secret mix/)).not.toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Undo' })).not.toBeInTheDocument();
    await user.type(screen.getByLabelText('Password'), 'password');
    await press(/^(Log|Sign) in$/);
    await screen.findByRole('main');
    expect(message()).toBeUndefined();
    await go('Playlists');
    expect(await screen.findByRole('link', { name: 'Theirs' })).toBeInTheDocument();
    expect(document.body.textContent).not.toContain('Secret mix');
    expect(calls.length).toBeGreaterThan(0);
    expect(mine.tracks('m1')).toEqual(['b']);
  });

  it('says nothing to the next user of a change that was still on its way', async () => {
    mine.make('m1', 'Secret mix', ['a', 'b']);
    server();
    renderAt('/personal-playlist/m1');
    await shows(['a', 'b']);
    let answer = () => {};
    mine.before = (kind) => (kind === 'change' ? new Promise<void>((r) => (answer = r)) : undefined);
    await press('Remove Title a from this playlist');
    await press('Remove Title b from this playlist'); // waits for its turn
    cleanup(); // as signing out does
    mine.before = () => {};
    answer();
    await settle();
    await settle();
    expect(mine.tracks('m1')).toEqual(['b']);
    const { container } = renderAt('/playlists');
    expect(container.textContent).not.toContain('Secret');
    expect(message()).toBeUndefined();
  });
});
