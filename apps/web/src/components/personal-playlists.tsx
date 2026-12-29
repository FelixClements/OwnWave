import { createContext, useCallback, useContext, useEffect, useMemo, useRef, useState, useSyncExternalStore, type FormEvent, type ReactNode } from 'react';
import { useQueryClient } from '@tanstack/react-query';
import { useNavigate } from 'react-router-dom';
import { ArrowLeft, Plus, Search } from 'lucide-react';
import type { PersonalPlaylist, Station, Track } from '@/api/types';
import { plural, quoted } from '@/lib/format';
import { hideMessage, showMessage } from '@/lib/message';
import { ChangeError, PlaylistChanges, type AddResult, type PlaylistSong } from '@/lib/playlist-changes';
import { createPersonalPlaylist, dropFromHome, keys, playlistRequests, refreshHome, useInvalidateStations, usePersonalPlaylists } from '@/lib/queries';
import { searchable, textFilter } from '@/lib/names';
import { personalPlaylistCover } from './media';
import { Art, Button, Empty, ErrorText, Input, Modal, Spinner } from './ui';

/** Songs to put on a playlist, and what to call them: a song or a release. */
type ToAdd = { name: string; songs: readonly Track[] };

type Value = {
  /** The one place that changes this playlist, whatever page the user is on. */
  changesOf: (id: string) => PlaylistChanges;
  create: (name: string) => Promise<PersonalPlaylist>;
  /** Asks which playlist, and adds them. */
  add: (what: ToAdd) => void;
};

const Context = createContext<Value | null>(null);

export function usePlaylistChanges(): Pick<Value, 'changesOf' | 'create'> {
  const v = useContext(Context);
  if (!v) throw new Error('usePlaylistChanges outside PersonalPlaylistsProvider');
  return v;
}
const NOTHING = () => {};
/** Opens "Add to playlist". The function stays the same. */
export const useAddToPlaylist = () => useContext(Context)?.add ?? NOTHING;

const why = (e: unknown) => (e instanceof Error ? e.message : String(e));

/**
 * Says what happened, with Undo. It works from any page, once. When it fails
 * and trying again may help, the message offers that.
 */
function offerUndo(text: string, undo: () => Promise<string>) {
  const attempt = () =>
    void undo().then(
      (done) => showMessage(done),
      (e: unknown) => showMessage(`Not undone: ${why(e)}`, e instanceof ChangeError && e.again ? { label: 'Try again', onSelect: attempt } : undefined),
    );
  showMessage(text, { label: 'Undo', onSelect: attempt });
}

/** Takes a song off a playlist, with Undo. */
export async function removeSong(changes: PlaylistChanges, song: PlaylistSong) {
  const from = quoted(changes.view.playlist?.name ?? '');
  try {
    const runs = await changes.remove([song.key]);
    if (!runs.length) return; // another device was first
    offerUndo(`Removed ${quoted(song.title)} from ${from}`, async () => {
      // What is back stays back when a later one fails.
      while (runs.length) {
        const { track_ids, ...place } = runs[0];
        const { missing } = await changes.add(track_ids.map((id) => ({ ...song, id })), { place, again: true });
        if (missing.length) throw new ChangeError(`${quoted(song.title)} is not in the library any more`, false);
        runs.shift();
      }
      return `${quoted(song.title)} is on ${from} again`;
    });
  } catch (e) {
    showMessage(`Not removed: ${why(e)}`);
  }
}

/** "Added 9 songs to “Mix”. 3 were on it already", with Undo. */
function sayAdded(changes: PlaylistChanges, playlist: PersonalPlaylist, { songs }: ToAdd, { added, already_there, missing, stopped }: AddResult) {
  const name = quoted(playlist.name);
  const were = (n: number, what: string) => `${n.toLocaleString()} ${n === 1 ? 'was' : 'were'} ${what}`;
  const text = [
    songs.length === 1 ? `Added to ${name}` : `Added ${plural(added.length, 'song')} to ${name}`,
    already_there.length > 0 && were(already_there.length, 'on it already'),
    missing.length > 0 && were(missing.length, 'not in the library any more'),
    stopped && `The rest was not added: ${stopped.message}`,
  ];
  offerUndo(text.filter(Boolean).join('. '), async () => {
    await changes.remove(added.map((a) => a.id));
    return songs.length === 1 ? `Removed from ${name} again` : `Removed ${plural(added.length, 'song')} from ${name} again`;
  });
}

/** Holds what the user does with their playlists, and the one "Add to playlist" that can be open. */
export function PersonalPlaylistsProvider({ children }: { children: ReactNode }) {
  const qc = useQueryClient();
  const all = useRef(new Map<string, PlaylistChanges>());
  const [adding, setAdding] = useState<ToAdd | null>(null);
  const invalidateStations = useRef(() => {});
  invalidateStations.current = useInvalidateStations();

  /** The list of playlists follows each answer about one of them, and so does its station. */
  const tell = useCallback(
    (id: string, now: PersonalPlaylist | null) => {
      const before = qc.getQueryData<PersonalPlaylist[]>(keys.personalPlaylists);
      const old = before?.find((p) => p.id === id);
      if (old?.name !== now?.name) {
        void qc.invalidateQueries({ queryKey: ['search'] });
        refreshHome(qc);
      } else {
        void qc.invalidateQueries({ queryKey: keys.home });
      }
      const station = qc.getQueryData<Station[]>(keys.stations)?.find((s) => s.personal_playlist?.id === id);
      if (!now) {
        qc.setQueryData<Station[]>(keys.stations, (list) => list?.filter((s) => s !== station));
        dropFromHome(qc, 'personal_playlist', id);
        if (station) dropFromHome(qc, 'station', station.id);
      }
      if (!now || (station && (old?.name !== now.name || old.version !== now.version))) {
        if (station) void qc.invalidateQueries({ queryKey: keys.queue(station.id) });
        invalidateStations.current();
      }
      const others = (before ?? []).filter((p) => p.id !== id);
      const used = (p: PersonalPlaylist) => Date.parse(p.last_used_at);
      if (before) qc.setQueryData(keys.personalPlaylists, now ? [now, ...others].sort((a, b) => used(b) - used(a)) : others);
      void qc.invalidateQueries({ queryKey: keys.personalPlaylists });
    },
    [qc],
  );

  const value = useMemo<Value>(
    () => ({
      changesOf: (id) => {
        const known = all.current.get(id);
        if (known) return known;
        const changes = new PlaylistChanges(playlistRequests(id), (p) => tell(id, p));
        all.current.set(id, changes);
        return changes;
      },
      create: async (name) => {
        const playlist = await createPersonalPlaylist(name);
        tell(playlist.id, playlist);
        return playlist;
      },
      add: setAdding,
    }),
    [tell],
  );

  // The next user hears nothing of what this one did.
  useEffect(() => {
    const mine = all.current;
    return () => {
      mine.forEach((changes) => changes.dispose());
      hideMessage();
    };
  }, []);

  return (
    <Context.Provider value={value}>
      {children}
      {adding && <AddToPlaylist what={adding} onClose={() => setAdding(null)} />}
    </Context.Provider>
  );
}

/** A name for a playlist, new or old. The server says what is wrong with one. */
function NameForm({ initial = '', submit, busy, error, onSubmit, children }: { initial?: string; submit: string; busy: boolean; error: unknown; onSubmit: (name: string) => void; children?: ReactNode }) {
  const [name, setName] = useState(initial);
  const field = useRef<HTMLInputElement>(null);
  // Typing replaces the old name.
  useEffect(() => field.current?.select(), []);
  const send = (e: FormEvent) => {
    e.preventDefault();
    if (name.trim() && !busy) onSubmit(name.trim());
  };
  return (
    <form onSubmit={send} className="flex flex-col gap-4 pb-3">
      <Input ref={field} data-first label="Name" dir="auto" autoComplete="off" value={name} onChange={(e) => setName(e.target.value)} />
      <ErrorText error={error} />
      <div className="flex justify-end gap-2">
        {children}
        <Button type="submit" variant="primary" loading={busy} disabled={!name.trim()}>
          {submit}
        </Button>
      </div>
    </form>
  );
}

/** Asks for a name in a window of its own. It stays open until the name is taken. */
export function NameDialog({ title, initial, submit, onName, onClose }: { title: string; initial?: string; submit: string; onName: (name: string) => Promise<void>; onClose: () => void }) {
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<unknown>(null);
  // The page shows the new name at once, but this is about the old one.
  const [about] = useState(title);
  const save = async (name: string) => {
    setBusy(true);
    setError(null);
    try {
      await onName(name);
      onClose();
    } catch (e) {
      setError(e);
      setBusy(false);
    }
  };
  return (
    <Modal title={about} open onClose={onClose}>
      <NameForm initial={initial} submit={submit} busy={busy} error={error} onSubmit={(name) => void save(name)}>
        <Button variant="ghost" onClick={onClose}>
          Cancel
        </Button>
      </NameForm>
    </Modal>
  );
}

/** Asks for a name, makes a playlist and opens it. */
export function NewPlaylistButton() {
  const { create } = usePlaylistChanges();
  const [naming, setNaming] = useState(false);
  const navigate = useNavigate();
  return (
    <>
      <Button onClick={() => setNaming(true)}>
        <Plus className="h-4 w-4" aria-hidden /> New playlist
      </Button>
      {naming && (
        <NameDialog
          title="New playlist"
          submit="Make playlist"
          onName={async (name) => {
            const { id } = await create(name);
            navigate(`/personal-playlist/${id}`);
          }}
          onClose={() => setNaming(false)}
        />
      )}
    </>
  );
}

export const NoPlaylists = () => (
  <Empty title="Make your first playlist">Choose “Add to playlist” in the menu of any song or on the page of a release. Only you see your playlists.</Empty>
);

/** With more playlists than this there is a field to find one. */
const MANY = 8;

/**
 * "Add to playlist": the user's playlists, the last used first, and a new
 * one. It stays open until the server has answered, so what goes wrong can be
 * read and tried again here. Closed before that, a message says what came of it.
 */
function AddToPlaylist({ what, onClose }: { what: ToAdd; onClose: () => void }) {
  const { changesOf, create } = usePlaylistChanges();
  // What was read before may have another order, and must not change under the user's finger.
  const list = usePersonalPlaylists({ fresh: true });
  const playlists = list.isFetchedAfterMount || list.isError ? list.data : undefined;
  const [naming, setNaming] = useState(false);
  const [there, setThere] = useState<PersonalPlaylist | null>(null);
  const [filter, setFilter] = useState('');
  const [busy, setBusy] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);
  const body = useRef<HTMLDivElement>(null);
  const open = useRef(true);
  useEffect(() => {
    open.current = true;
    return () => void (open.current = false);
  }, []);

  const step = there ? 'ask' : naming || playlists?.length === 0 ? 'name' : 'choose';
  // Each step takes the focus: what had it is gone. The first one waits for the playlists.
  const ready = !!playlists;
  useEffect(() => {
    const now = document.activeElement;
    // By then the user may have chosen something else in the window than its first button.
    const chosen = body.current?.closest('dialog')?.contains(now) && now?.getAttribute('aria-label') !== 'Close' && now?.tagName !== 'DIALOG';
    if (step === 'choose' && (!ready || chosen)) return;
    body.current?.querySelector<HTMLElement>('[data-first]')?.focus();
  }, [step, ready]);

  const close = () => {
    open.current = false;
    onClose();
  };
  const failed = (text: string) => (open.current ? setError(text) : showMessage(text));

  const add = async (playlist: PersonalPlaylist, again = false, made = false) => {
    setBusy(playlist.id);
    setError(null);
    const changes = changesOf(playlist.id);
    try {
      const result = await changes.add(what.songs, { again });
      if (result.added.length) {
        if (open.current) close();
        sayAdded(changes, playlist, what, result);
      } else if (!result.already_there.length) {
        failed(`Not added: ${what.songs.length === 1 ? 'the song is' : 'these songs are'} not in the library any more`);
      } else if (open.current) {
        setThere(playlist);
      } else {
        showMessage(`Not added: ${quoted(what.name)} is on ${quoted(playlist.name)} already`);
      }
    } catch (e) {
      // The new playlist stays: it is the first in the list now, ready for another try.
      failed(made ? `${quoted(playlist.name)} was made, but nothing was added: ${why(e)}` : `Not added: ${why(e)}`);
      setNaming(false);
      setThere(null);
    }
    setBusy(null);
  };
  const make = async (name: string) => {
    setBusy('new');
    setError(null);
    try {
      const playlist = await create(name);
      await add(playlist, false, true);
    } catch (e) {
      failed(why(e));
      setBusy(null);
    }
  };

  const found = textFilter(filter);
  const shown = (playlists ?? []).filter((p) => found(searchable(p.name)));
  const single = what.songs.length === 1;
  return (
    // The full player closes with Escape too.
    <div onKeyDown={(e) => e.stopPropagation()}>
      <Modal title={there ? 'Add again?' : `Add ${quoted(what.name)} to a playlist`} open onClose={close}>
        <div ref={body}>
          {step === 'ask' ? (
            <>
              <p id="already-there" className="break-words">
                {single ? quoted(what.name) : `All ${plural(what.songs.length, 'song')} of ${quoted(what.name)}`} {single ? 'is' : 'are'} on {quoted(there!.name)} already.
              </p>
              <div className="flex justify-end gap-2 pb-3 pt-5">
                <Button data-first aria-describedby="already-there" onClick={close}>
                  Do not add
                </Button>
                <Button variant="primary" loading={!!busy} onClick={() => void add(there!, true)}>
                  Add again
                </Button>
              </div>
            </>
          ) : step === 'name' ? (
            <NameForm initial={shown.length ? '' : filter.trim()} submit="Make playlist and add" busy={!!busy} error={error} onSubmit={(name) => void make(name)}>
              {!!playlists?.length && (
                <Button
                  variant="ghost"
                  onClick={() => {
                    setNaming(false);
                    setError(null);
                  }}
                >
                  <ArrowLeft className="h-4 w-4" aria-hidden /> Your playlists
                </Button>
              )}
            </NameForm>
          ) : (
            <>
              <ErrorText error={error ?? (list.isError ? 'Could not load your playlists' : null)} />
              <button type="button" aria-disabled={!!busy} onClick={() => !busy && setNaming(true)} className={CHOICE}>
                <span className="flex h-12 w-12 shrink-0 items-center justify-center rounded-md bg-line">
                  <Plus className="h-5 w-5" aria-hidden />
                </span>
                New playlist
              </button>
              {(playlists?.length ?? 0) > MANY && (
                <label className="my-2 flex h-10 items-center gap-2 rounded-md bg-card px-3 ring-ink focus-within:ring-2">
                  <Search className="h-4 w-4 text-muted" aria-hidden />
                  <input dir="auto" value={filter} onChange={(e) => setFilter(e.target.value)} placeholder="Find a playlist" aria-label="Find a playlist" className="min-w-0 flex-1 bg-transparent text-sm outline-none placeholder:text-faint" />
                </label>
              )}
              {!playlists && !list.isError && <Spinner />}
              <ul className="pb-2">
                {shown.map((p, i) => (
                  <li key={p.id}>
                    <button type="button" data-first={i === 0 || undefined} aria-label={`Add to ${p.name}`} aria-disabled={!!busy} aria-busy={busy === p.id} onClick={() => !busy && void add(p)} className={CHOICE}>
                      <Art src={personalPlaylistCover(p)} name={p.name} className="h-12 w-12" />
                      <span className="min-w-0">
                        <span className="block truncate" dir="auto">
                          {p.name}
                        </span>
                        <span className="block text-[13px] font-normal text-muted">{plural(p.song_count, 'song')}</span>
                      </span>
                    </button>
                  </li>
                ))}
              </ul>
              {!!playlists && !shown.length && <p className="pb-4 text-center text-sm text-muted">No playlist of yours has this name.</p>}
            </>
          )}
        </div>
      </Modal>
    </div>
  );
}

/** Not disabled while the server is asked: they would lose the focus. */
const CHOICE =
  'flex w-full items-center gap-3 rounded-md p-2 text-left text-[15px] font-medium hover:bg-line aria-disabled:opacity-60 focus-visible:outline focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-accent';

/** A playlist for its page: read, kept up to date, and with the changes that are on their way. */
export function usePersonalPlaylist(id: string) {
  const { changesOf } = usePlaylistChanges();
  const changes = useMemo(() => changesOf(id), [changesOf, id]);
  const view = useSyncExternalStore(changes.subscribe, () => changes.view);
  useEffect(() => {
    changes.open();
    // Another device may have changed it while the user was there.
    const back = () => document.visibilityState === 'visible' && changes.open();
    document.addEventListener('visibilitychange', back);
    return () => document.removeEventListener('visibilitychange', back);
  }, [changes]);
  return { changes, view };
}
