import { memo, useCallback, useMemo, useRef, useState } from 'react';
import { Link, useNavigate, useParams } from 'react-router-dom';
import clsx from 'clsx';
import { ListX, Pencil, Radio, Trash2, X } from 'lucide-react';
import type { PersonalPlaylist, Station } from '@/api/types';
import { useDebounced } from '@/lib/debounce';
import { formatDuration, plural, quoted } from '@/lib/format';
import { showMessage } from '@/lib/message';
import type { PlaylistChanges, PlaylistSong, PlaylistView } from '@/lib/playlist-changes';
import { personalPages, usePlaylistStation, useSaveStation } from '@/lib/queries';
import { useRowWindow } from '@/lib/row-window';
import { usePlayer } from '@/player/PlayerProvider';
import { personalPlaylistSource, stationSource, type SongList } from '@/player/source';
import { ArtistLinks, HeroBody, HeroHeader, ReleaseLink, personalPlaylistCover, useArtColor } from '@/components/media';
import { NameDialog, removeSong, usePersonalPlaylist } from '@/components/personal-playlists';
import { MoveHandle, useFocusNext, useReorder } from '@/components/reorder';
import { useSongMenu, type MenuAnchor } from '@/components/song-menu';
import { BannedMark, ListButtons, ListError, MoreSongs, SongArt, SongRow, useSongList, type RowState } from '@/components/songs';
import { Art, Button, Empty, ErrorText, IconButton, Modal, Spinner } from '@/components/ui';

/** The cover follows this long after the last change, and not each step of a move. */
const COVER_AFTER_MS = 1000;
/** The height of a row, as a class and a length. */
const ROW = 'h-14';
const ROW_REM = 3.5;

const EntryRow = memo(function EntryRow({ song, n, banned, onRemove, ...state }: RowState & { song: PlaylistSong; n: number; banned: boolean; onRemove?: (key: string) => void }) {
  return (
    <SongRow
      song={song}
      {...state}
      className={clsx(
        'grid grid-cols-[minmax(0,1fr)_auto] items-center gap-4 py-2 pl-2 pr-3 text-sm md:grid-cols-[2.5rem_minmax(0,3fr)_minmax(0,2fr)_auto_2rem]',
        song.pending && 'opacity-60',
      )}
    >
      <span className="hidden text-right tabular-nums text-muted md:block">{n}</span>
      <span className="flex min-w-0 items-center gap-3">
        <SongArt id={song.id} name={song.album || song.title} {...state} />
        <span className="min-w-0">
          <span className="flex items-center gap-2">
            <span className={clsx('truncate font-medium', state.mark && 'text-accent', banned && 'opacity-50')}>{song.title}</span>
            {banned && <BannedMark />}
          </span>
          <span className="block truncate text-[13px] text-muted">
            <ArtistLinks artists={song.artists} text={song.artist} />
          </span>
        </span>
      </span>
      <span className="hidden truncate text-muted md:block">
        <ReleaseLink song={song} />
      </span>
      <span className="text-right text-[13px] tabular-nums text-muted">{formatDuration(song.duration_seconds)}</span>
      {/* A phone has this in the menu only. */}
      {onRemove ? (
        <IconButton label={`Remove ${song.title} from this playlist`} data-remove={song.key} size="sm" className="hidden opacity-0 focus:opacity-100 group-hover:opacity-100 md:inline-flex" onClick={() => onRemove(song.key)}>
          <X className="h-4 w-4" />
        </IconButton>
      ) : (
        <span className="hidden md:block" />
      )}
    </SongRow>
  );
});

/** The songs that are loaded. Only the rows near the screen are drawn. */
function Entries({ changes, view, list }: { changes: PlaylistChanges; view: PlaylistView & { playlist: PersonalPlaylist }; list: SongList }) {
  const { songs, playlist } = view;
  const { banned } = usePlayer();
  const rows = useSongList(list);
  const showMenu = useSongMenu();
  const box = useRef<HTMLDivElement>(null);
  const ol = useRef<HTMLOListElement>(null);
  /** The last move with the keys, read out to a screen reader. */
  const [moved, setMoved] = useState('');
  const focusNext = useFocusNext(ol, songs);
  const { first, end } = useRowWindow(ol, songs.length);
  const indexOf = (key: string) => songs.findIndex((s) => s.key === key);

  const order = useReorder({
    list: ol,
    count: songs.length,
    indexOf,
    onMove: (key, to, byKey) => {
      const from = indexOf(key);
      const song = songs[from];
      if (!song || song.pending || from === to) return;
      if (byKey) {
        focusNext(`[data-move="${key}"]`);
        setMoved(`${song.title}: ${to + 1} of ${playlist.song_count}`);
      }
      // The one it follows is another when it moves down: its own place is free then.
      const place = to === 0 ? { first: true } : { after: songs[to < from ? to - 1 : to].key };
      changes.move(key, place).catch((e: Error) => {
        setMoved('');
        showMessage(`Not moved: ${e.message}`);
      });
    },
  });

  const remove = (key: string, focus: 'remove' | 'move') => {
    const i = indexOf(key);
    const song = songs[i];
    if (!song) return;
    const next = songs[i + 1] ?? songs[i - 1];
    if (next) focusNext(`[data-${focus}="${next.key}"]`);
    else box.current?.focus();
    void removeSong(changes, song);
  };
  const menu = (key: string, anchor: MenuAnchor) => {
    const song = songs[indexOf(key)];
    if (song) showMenu({ title: song.title, song, from: list.source, extra: [{ label: 'Remove from this playlist', icon: ListX, onSelect: () => remove(key, 'move') }] }, anchor);
  };
  const latest = useRef({ remove, menu });
  latest.current = { remove, menu };
  const onRemove = useCallback((key: string) => latest.current.remove(key, 'remove'), []);
  const onMenu = useCallback((key: string, anchor: MenuAnchor) => latest.current.menu(key, anchor), []);

  // A row that has the focus or is dragged stays, however far the page scrolls.
  const [focused, setFocused] = useState<string | null>(null);
  const drawn = new Set(Array.from({ length: Math.max(0, end - first) }, (_, i) => first + i));
  for (const key of [focused, order.dragged]) if (key) drawn.add(indexOf(key));
  drawn.delete(-1);

  return (
    <div ref={box} tabIndex={-1} className="outline-none">
      {songs.length > 0 && (
        <ol
          ref={ol}
          aria-label={`Songs of ${playlist.name}`}
          className="relative"
          style={{ height: `${songs.length * ROW_REM}rem` }}
          onFocus={(e) => setFocused((e.target as Element).closest('li')?.dataset.entry ?? null)}
          onBlur={() => setFocused(null)}
        >
          {[...drawn]
            .sort((a, b) => a - b)
            .map((i) => {
              const song = songs[i];
              const { key, pending } = song;
              const { style, className } = order.rowProps(i);
              return (
                <li
                  key={key}
                  data-entry={key}
                  aria-posinset={i + 1}
                  aria-setsize={playlist.song_count}
                  style={{ top: `${i * ROW_REM}rem`, ...style }}
                  className={clsx('absolute inset-x-0 flex scroll-mb-4 scroll-mt-20 items-center gap-1 pl-1', ROW, className)}
                >
                  {pending ? <span className="w-5 shrink-0" /> : <MoveHandle title={song.title} dragged={order.dragged === key} {...order.handleProps(key, i)} />}
                  <div className="min-w-0 flex-1">
                    <EntryRow
                      song={song}
                      n={i + 1}
                      banned={banned(song)}
                      mark={rows.markOf(key)}
                      pauses={rows.pauses(key)}
                      onPlay={pending ? undefined : rows.onPlay}
                      onMenu={pending ? undefined : onMenu}
                      onRemove={pending ? undefined : onRemove}
                    />
                  </div>
                </li>
              );
            })}
        </ol>
      )}
      {songs.length === 0 && !view.more && (
        <Empty
          title="This playlist is empty"
          action={
            <Link to="/search" className="rounded-full bg-ink px-5 py-2 text-sm font-bold text-black">
              Find songs
            </Link>
          }
        >
          Choose “Add to playlist” in the menu of any song, or on the page of a release.
        </Empty>
      )}
      <p aria-live="polite" className="sr-only">
        {moved}
      </p>
      <MoreSongs pages={{ hasNextPage: view.more, isFetchingNextPage: view.reading, isFetchNextPageError: view.readFailed, fetchNextPage: () => changes.loadMore() }} />
    </div>
  );
}

/** Asks first. The playlist is gone from the pages the user goes back to as well. */
function DeleteDialog({ changes, playlist, onClose }: { changes: PlaylistChanges; playlist: PersonalPlaylist; onClose: () => void }) {
  const navigate = useNavigate();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<unknown>(null);
  const { data: station } = usePlaylistStation(playlist.id);
  const remove = async () => {
    setBusy(true);
    setError(null);
    try {
      await changes.delete();
      navigate('/playlists', { replace: true });
      showMessage(`Deleted ${quoted(playlist.name)}`);
    } catch (e) {
      setError(e);
      setBusy(false);
    }
  };
  return (
    <Modal
      title={`Delete ${quoted(playlist.name)}?`}
      open
      onClose={onClose}
      footer={
        <>
          <Button data-first onClick={onClose}>
            Cancel
          </Button>
          <Button variant="danger" loading={busy} onClick={() => void remove()}>
            Delete playlist
          </Button>
        </>
      }
    >
      <p>
        {playlist.song_count > 0 && `It has ${plural(playlist.song_count, 'song')}, which stay in the library. `}
        {station && `Its station ${quoted(station.name)} is deleted too. `}
        This cannot be undone.
      </p>
      <ErrorText error={error} />
    </Modal>
  );
}

type StationProps = { playlist: PersonalPlaylist; station?: Station; save: ReturnType<typeof useSaveStation> };

/** Starts the playlist's station. The server makes it, or gives the one there is. */
function StationButton({ playlist: { id, name }, station, save }: StationProps) {
  const player = usePlayer();
  const active = !!station && player.station?.id === station.id;
  const pauses = active && player.playing;
  const loading = save.isPending || (active && player.loading);
  const start = () => save.mutate({ body: { personal_playlist_id: id } }, { onSuccess: (s) => void player.playStation(s) });
  return (
    <Button aria-label={`${pauses ? 'Pause' : 'Start'} station of ${name}`} loading={loading} onClick={() => (active ? player.toggle() : start())}>
      {!loading && <Radio className="h-4 w-4" aria-hidden />} {pauses ? 'Pause' : 'Start'} station
    </Button>
  );
}

/** What went wrong with starting it. */
function StationError({ station, save }: StationProps) {
  const { error } = usePlayer();
  return <ErrorText error={save.error ?? (station && error?.href === stationSource(station).href ? error.message : null)} />;
}

function PlaylistPageOf({ changes, view }: { changes: PlaylistChanges; view: PlaylistView & { playlist: PersonalPlaylist } }) {
  const { playlist, songs, more } = view;
  const { id, name } = playlist;
  const version = useDebounced(playlist.version, COVER_AFTER_MS);
  const cover = personalPlaylistCover({ ...playlist, version });
  const color = useArtColor(cover, name);
  const [dialog, setDialog] = useState<'rename' | 'delete' | null>(null);
  const ofStation: StationProps = { playlist, station: usePlaylistStation(id).data, save: useSaveStation() };
  const list = useMemo<SongList>(() => {
    const { load, queryKey: key } = personalPages(id);
    return { source: personalPlaylistSource({ id, name }), songs, rest: more ? { offset: songs.length, load, key } : undefined };
  }, [id, name, songs, more]);
  const close = () => setDialog(null);
  return (
    <>
      <HeroHeader
        color={color}
        art={<Art src={cover} name={name} className="aspect-square w-full" />}
        kind="Your playlist"
        title={name}
        meta={
          <>
            <span className="font-semibold">{plural(playlist.song_count, 'song')}</span>
            {playlist.duration_seconds > 0 && (
              <>
                <span className="mx-1.5">•</span>
                {formatDuration(playlist.duration_seconds)}
              </>
            )}
            <span className="mx-1.5">•</span>
            Only you see it
          </>
        }
      />
      <HeroBody color={color}>
        <div className="flex flex-wrap items-center gap-3 py-6">
          {playlist.song_count > 0 && (
            <>
              <ListButtons list={list} what={name} primary />
              <StationButton {...ofStation} />
            </>
          )}
          <IconButton label={`Rename ${name}`} onClick={() => setDialog('rename')}>
            <Pencil className="h-5 w-5" />
          </IconButton>
          <IconButton label={`Delete ${name}`} onClick={() => setDialog('delete')}>
            <Trash2 className="h-5 w-5" />
          </IconButton>
          {ofStation.station && (
            <Link to={`/station/${ofStation.station.id}`} className="text-sm font-semibold hover:underline">
              Go to its station
            </Link>
          )}
        </div>
        <StationError {...ofStation} />
        <ListError list={list} />
        <Entries changes={changes} view={view} list={list} />
      </HeroBody>
      {dialog === 'rename' && <NameDialog title={`Rename ${quoted(name)}`} initial={name} submit="Save" onName={(to) => changes.rename(to)} onClose={close} />}
      {dialog === 'delete' && <DeleteDialog changes={changes} playlist={playlist} onClose={close} />}
    </>
  );
}

/** The page of one of the user's own playlists. */
export function PersonalPlaylistPage() {
  const { id = '' } = useParams();
  const { changes, view } = usePersonalPlaylist(id);
  const { playlist } = view;
  if (view.gone)
    return (
      <Empty
        title="Playlist not found"
        action={
          <Link to="/playlists" className="rounded-full bg-ink px-5 py-2 text-sm font-bold text-black">
            Your playlists
          </Link>
        }
      >
        It was deleted, maybe on another device, or it is not one of yours.
      </Empty>
    );
  if (playlist) return <PlaylistPageOf key={id} changes={changes} view={{ ...view, playlist }} />;
  if (!view.error) return <Spinner />;
  return (
    <Empty title="Could not load this playlist" action={<Button onClick={() => changes.open()}>Try again</Button>}>
      {view.error.message}
    </Empty>
  );
}
