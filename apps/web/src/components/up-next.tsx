import { memo, useCallback, useRef, useState, type ReactNode } from 'react';
import { Link } from 'react-router-dom';
import clsx from 'clsx';
import { Sparkle, X } from 'lucide-react';
import { formatDuration } from '@/lib/format';
import { useSettings } from '@/lib/settings';
import { coverUrl, usePlayer } from '@/player/PlayerProvider';
import type { PlayerSong } from '@/player/source';
import { ArtistLinks } from './media';
import { MoveHandle, useFocusNext, useReorder } from './reorder';
import { HOLDABLE, MenuButton, useMenuPress, useSongMenu, type MenuAnchor } from './song-menu';
import { PlayOnSwitch } from './settings-ui';
import { Art, Button, IconButton } from './ui';

type OnMenu = (song: PlayerSong, anchor: MenuAnchor) => void;

function Song({ song, onMenu, before, after }: { song: PlayerSong; onMenu: OnMenu; before?: ReactNode; after?: ReactNode }) {
  const player = usePlayer();
  const open = (anchor: MenuAnchor) => onMenu(song, anchor);
  const { button, handlers } = useMenuPress(open);
  return (
    <div {...handlers} className={clsx('flex items-center gap-3 rounded-md p-2 hover:bg-white/5', HOLDABLE)}>
      {before}
      <Art src={coverUrl(song.id)} name={song.album || song.title} className="h-10 w-10" />
      <div className="min-w-0 flex-1">
        <div className="truncate text-sm font-medium">{song.title}</div>
        <div className="truncate text-[12px] text-muted">
          <ArtistLinks artists={song.artists} text={song.artist} onNavigate={() => player.setExpanded(false)} />
        </div>
      </div>
      <span className="text-[12px] tabular-nums text-muted">{formatDuration(song.duration_seconds)}</span>
      <span className="flex items-center">
        {after}
        <MenuButton button={button} title={song.title} onOpen={open} />
      </span>
    </div>
  );
}

const Row = memo(function Row({ song, onMenu }: { song: PlayerSong; onMenu: OnMenu }) {
  return (
    <li>
      <Song song={song} onMenu={onMenu} />
    </li>
  );
});

/** The songs the user queued: take out, clear, and move by dragging or with the arrow keys. */
function QueuedSongs({ onMenu, onEmptied }: { onMenu: OnMenu; onEmptied: () => void }) {
  const player = usePlayer();
  const { queued } = player;
  const list = useRef<HTMLOListElement>(null);
  /** The last move with the keys, read out to a screen reader. */
  const [moved, setMoved] = useState('');
  const focusNext = useFocusNext(list, queued);

  const indexOf = (key: string) => queued.findIndex((s) => `${s.queued}` === key);
  const order = useReorder({
    list,
    count: queued.length,
    indexOf,
    onMove: (key, to, byKey) => {
      const song = queued[indexOf(key)];
      if (byKey) {
        focusNext(`[data-move="${key}"]`);
        setMoved(`${song.title}: ${to + 1} of ${queued.length}`);
      }
      player.moveQueued(song, to);
    },
  });
  const remove = (song: PlayerSong, i: number) => {
    const next = queued[i + 1] ?? queued[i - 1];
    if (next) focusNext(`[data-remove="${next.queued}"]`);
    else onEmptied();
    player.dequeue(song);
  };

  return (
    <section className="mb-5" aria-label="Queued songs">
      <div className="mb-1 flex items-center justify-between gap-3">
        <h4 className="text-[13px] font-semibold text-muted">You queued</h4>
        <Button
          size="sm"
          variant="ghost"
          aria-label="Clear queued songs"
          onClick={() => {
            onEmptied();
            player.clearQueued();
          }}
        >
          Clear
        </Button>
      </div>
      <ol ref={list}>
        {queued.map((song, i) => {
          const key = `${song.queued}`;
          const { style, className } = order.rowProps(i);
          return (
            <li key={key} style={style} className={clsx('relative', className)}>
              <Song
                song={song}
                onMenu={onMenu}
                before={<MoveHandle title={song.title} dragged={order.dragged === key} {...order.handleProps(key, i)} />}
                after={
                  <IconButton label={`Remove ${song.title} from the queue`} data-remove={song.queued} size="sm" onClick={() => remove(song, i)}>
                    <X className="h-4 w-4" />
                  </IconButton>
                }
              />
            </li>
          );
        })}
      </ol>
      <p aria-live="polite" className="sr-only">
        {moved}
      </p>
    </section>
  );
}

/** What a list goes on with when it is over, and the switch for it. */
function AfterList({ children, loaded }: { children: ReactNode; loaded: boolean }) {
  const { repeat, more, nothingSimilar, similar, current } = usePlayer();
  const { playOn } = useSettings();
  const beyond = current?.type === 'similar';
  const text = () => {
    if (!playOn) return beyond ? 'Playback stops after this song.' : 'Playback stops when the list ends.';
    if (repeat === 'all' || (repeat === 'one' && !beyond)) return 'Not while repeat is on.';
    if (loaded) return null;
    if (nothingSimilar) return beyond ? 'No more similar songs were found.' : 'No similar songs were found.';
    if (beyond) return 'More load as you listen.';
    return more ? 'They follow when the list ends.' : 'They load while the last song plays.';
  };
  return (
    <section aria-label="Similar songs" className="mt-4 border-t border-white/10 pt-3">
      <div className="mb-1 flex items-center justify-between gap-3">
        <h4 className="flex min-w-0 items-center gap-1.5 text-[13px] font-semibold text-muted">
          <Sparkle className="h-3.5 w-3.5 shrink-0" aria-hidden />
          <span className="truncate" title={similar ?? undefined}>
            {similar}
          </span>
        </h4>
        <PlayOnSwitch />
      </div>
      {text() && <p className="text-[13px] text-muted">{text()}</p>}
      {children}
    </section>
  );
}

/** What plays next: first what the user queued, then the station or list. */
export function UpNext() {
  const player = usePlayer();
  const { queued, more } = player;
  const upcoming = player.upcoming.slice(0, 30);
  const similar = upcoming.filter((s) => s.from.type === 'similar');
  const own = upcoming.slice(0, upcoming.length - similar.length);
  const beyond = player.current?.type === 'similar';
  const showMenu = useSongMenu();
  const title = useRef<HTMLHeadingElement>(null);
  // A song can come more than once. Its number stays the same while the songs move up.
  const count = new Map<string, number>();
  const rowKey = (song: PlayerSong) => {
    const id = song.key ?? song.id;
    count.set(id, (count.get(id) ?? 0) + 1);
    return `${id} ${count.get(id)}`;
  };
  const onMenu = useCallback<OnMenu>((song, anchor) => showMenu({ title: song.title, song, from: song.from }, anchor), [showMenu]);
  const rows = (songs: readonly PlayerSong[]) => (
    <ol className="space-y-1">
      {songs.map((song) => (
        <Row key={rowKey(song)} song={song} onMenu={onMenu} />
      ))}
    </ol>
  );
  return (
    <div className="min-w-0 self-stretch rounded-xl bg-black/25 p-4 md:max-h-[75vh] md:overflow-y-auto">
      <h3 ref={title} tabIndex={-1} className="mb-3 font-bold outline-none">
        Up next
      </h3>
      {/* The buttons that had the focus go with the last queued song. */}
      {queued.length > 0 && <QueuedSongs onMenu={onMenu} onEmptied={() => title.current?.focus()} />}
      {queued.length > 0 && own.length > 0 && (
        <h4 className="mb-1 truncate text-[13px] font-semibold text-muted">
          Then from{' '}
          <Link to={own[0].from.href} onClick={() => player.setExpanded(false)} className="text-ink hover:underline">
            {own[0].from.name}
          </Link>
        </h4>
      )}
      {own.length === 0 && !beyond && (more || queued.length === 0) && (
        <p className="text-sm text-muted">{more ? 'More tracks load as you listen.' : player.list ? 'This is the last song of the list.' : 'This is the last song.'}</p>
      )}
      {rows(own)}
      {player.list && <AfterList loaded={similar.length > 0}>{rows(similar)}</AfterList>}
    </div>
  );
}
