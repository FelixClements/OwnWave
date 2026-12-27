import { memo, useCallback, useEffect, useRef, useState, type KeyboardEvent, type PointerEvent, type ReactNode } from 'react';
import { Link } from 'react-router-dom';
import clsx from 'clsx';
import { GripVertical, X } from 'lucide-react';
import { formatDuration } from '@/lib/format';
import { coverUrl, usePlayer } from '@/player/PlayerProvider';
import type { PlayerSong } from '@/player/source';
import { ArtistLinks } from './media';
import { HOLDABLE, MenuButton, useMenuPress, useSongMenu, type MenuAnchor } from './song-menu';
import { Art, Button, IconButton } from './ui';

/** The page scrolls by itself while a song is dragged this close to its edge. */
const EDGE = 72;
const SCROLL_STEP = 10;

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

type Drag = {
  song: PlayerSong;
  /** Where in its row the song was taken, and where the pointer is on the screen. */
  grabbed: number;
  y: number;
};

/** The songs the user queued: take out, clear, and move by dragging or with the arrow keys. */
function QueuedSongs({ onMenu, onEmptied }: { onMenu: OnMenu; onEmptied: () => void }) {
  const player = usePlayer();
  const { queued } = player;
  const list = useRef<HTMLOListElement>(null);
  const [drag, setDrag] = useState<Drag | null>(null);
  /** The last move with the keys, read out to a screen reader. */
  const [moved, setMoved] = useState('');
  /** What gets the focus once the list is drawn again. */
  const focus = useRef<string | null>(null);

  useEffect(() => {
    if (focus.current) list.current?.querySelector<HTMLElement>(focus.current)?.focus();
    focus.current = null;
  }, [queued]);

  // The song that is dragged may start to play.
  const from = drag ? queued.indexOf(drag.song) : -1;
  const height = () => (list.current ? list.current.offsetHeight / queued.length : 0);
  const targetOf = (d: Drag) => {
    const top = list.current!.getBoundingClientRect().top;
    return Math.max(0, Math.min(queued.length - 1, Math.round((d.y - d.grabbed - top) / height())));
  };
  const to = drag && from >= 0 ? targetOf(drag) : -1;

  // Near an edge the songs move under a pointer that stands still.
  const [, redraw] = useState(0);
  const y = drag?.y;
  useEffect(() => {
    const step = y === undefined ? 0 : y < EDGE ? -SCROLL_STEP : y > window.innerHeight - EDGE ? SCROLL_STEP : 0;
    if (!step) return;
    let frame = 0;
    const scroll = () => {
      for (let el = list.current?.parentElement; el; el = el.parentElement) {
        const before = el.scrollTop;
        el.scrollTop += step;
        if (el.scrollTop !== before) {
          redraw((n) => n + 1);
          break;
        }
      }
      frame = requestAnimationFrame(scroll);
    };
    frame = requestAnimationFrame(scroll);
    return () => cancelAnimationFrame(frame);
  }, [y]);

  const move = (song: PlayerSong, place: number) => {
    if (place < 0 || place >= queued.length) return;
    focus.current = `[data-move="${song.queued}"]`;
    player.moveQueued(song, place);
    setMoved(`${song.title}: ${place + 1} of ${queued.length}`);
  };
  const remove = (song: PlayerSong, i: number) => {
    const next = queued[i + 1] ?? queued[i - 1];
    if (next) focus.current = `[data-remove="${next.queued}"]`;
    else onEmptied();
    player.dequeue(song);
  };
  const handle = (song: PlayerSong, i: number) => ({
    onPointerDown: (e: PointerEvent<HTMLElement>) => {
      if (e.button !== 0) return;
      // Not a long press of the row.
      e.stopPropagation();
      e.currentTarget.setPointerCapture?.(e.pointerId);
      setDrag({ song, grabbed: e.clientY - e.currentTarget.closest('li')!.getBoundingClientRect().top, y: e.clientY });
    },
    onPointerMove: (e: PointerEvent) => drag && setDrag({ ...drag, y: e.clientY }),
    onPointerUp: (e: PointerEvent) => {
      if (drag && from >= 0) player.moveQueued(drag.song, targetOf({ ...drag, y: e.clientY }));
      setDrag(null);
    },
    onPointerCancel: () => setDrag(null),
    onKeyDown: (e: KeyboardEvent) => {
      const step = { ArrowUp: -1, ArrowDown: 1 }[e.key];
      if (!step || e.ctrlKey || e.altKey || e.metaKey) return;
      e.preventDefault(); // and not the volume
      move(song, i + step);
    },
  });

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
          const dragged = i === from;
          // The songs between where it was and where it goes make room.
          const shift = from < 0 || dragged ? 0 : i > from && i <= to ? -1 : i < from && i >= to ? 1 : 0;
          const offset = dragged ? drag!.y - drag!.grabbed - (list.current!.getBoundingClientRect().top + i * height()) : shift * height();
          return (
            <li
              key={song.queued}
              style={from >= 0 ? { transform: `translateY(${offset}px)` } : undefined}
              className={clsx('relative', dragged ? 'z-10 rounded-md bg-raised shadow-lift' : from >= 0 && 'transition-transform')}
            >
              <Song
                song={song}
                onMenu={onMenu}
                before={
                  // Only this part drags, so the page still scrolls by touch next to it.
                  <button
                    type="button"
                    data-move={song.queued}
                    aria-label={`Move ${song.title}`}
                    aria-description="Drag, or use the up and down arrow keys"
                    title="Drag, or use the arrow keys"
                    className={clsx('-mx-1 flex h-10 w-7 shrink-0 touch-none items-center justify-center rounded text-muted hover:text-ink focus-visible:outline focus-visible:outline-2 focus-visible:outline-accent', dragged ? 'cursor-grabbing' : 'cursor-grab')}
                    {...handle(song, i)}
                  >
                    <GripVertical className="h-4 w-4" aria-hidden />
                  </button>
                }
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

/** What plays next: first what the user queued, then the station or list. */
export function UpNext() {
  const player = usePlayer();
  const { queued, upcoming, current, more } = player;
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
  return (
    <div className="min-w-0 self-stretch rounded-xl bg-black/25 p-4 md:max-h-[75vh] md:overflow-y-auto">
      <h3 ref={title} tabIndex={-1} className="mb-3 font-bold outline-none">
        Up next
      </h3>
      {/* The buttons that had the focus go with the last queued song. */}
      {queued.length > 0 && <QueuedSongs onMenu={onMenu} onEmptied={() => title.current?.focus()} />}
      {queued.length > 0 && current && upcoming.length > 0 && (
        <h4 className="mb-1 truncate text-[13px] font-semibold text-muted">
          Then from{' '}
          <Link to={current.href} onClick={() => player.setExpanded(false)} className="text-ink hover:underline">
            {current.name}
          </Link>
        </h4>
      )}
      {upcoming.length === 0 && (more || queued.length === 0) && <p className="text-sm text-muted">{more ? 'More tracks load as you listen.' : 'This is the last song.'}</p>}
      <ol className="space-y-1">
        {upcoming.slice(0, 30).map((song) => (
          <Row key={rowKey(song)} song={song} onMenu={onMenu} />
        ))}
      </ol>
    </div>
  );
}
