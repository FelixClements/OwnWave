import { createContext, useCallback, useContext, useEffect, useLayoutEffect, useRef, useState, type KeyboardEvent, type MouseEvent, type PointerEvent, type ReactNode } from 'react';
import { createPortal } from 'react-dom';
import { useLocation, useNavigate } from 'react-router-dom';
import clsx from 'clsx';
import { Ban, Disc3, EyeOff, Heart, ListEnd, ListPlus, ListStart, MoreHorizontal, Radio, RotateCcw, User, type LucideIcon } from 'lucide-react';
import type { Track } from '@/api/types';
import { usePlayer } from '@/player/PlayerProvider';
import type { Source } from '@/player/source';
import { useAddToPlaylist } from './personal-playlists';
import { IconButton } from './ui';

export type MenuItem = { label: string; icon: LucideIcon; onSelect: () => void };

/** What a menu is about. */
export type SongMenuTarget = {
  title: string;
  /** The song and where the user found it. A playlist track without a local file has none: only `extra` shows. */
  song?: Track;
  from?: Source;
  /** It is hidden on the station it is from. */
  hidden?: boolean;
  /** What only this place offers, after what every song has. */
  extra?: MenuItem[];
};

/** The button of the row, which gets the focus back, and the point that was pressed. */
export type MenuAnchor = { button: HTMLElement | null; at?: { x: number; y: number } };
export type ShowMenu = (target: SongMenuTarget, anchor: MenuAnchor) => void;

const MenuContext = createContext<ShowMenu>(() => {});
/** Opens the song menu. The function stays the same, so rows can hold it. */
export const useSongMenu = () => useContext(MenuContext);

/** Holds the one menu that can be open, for all rows. */
export function SongMenuProvider({ children }: { children: ReactNode }) {
  const [open, setOpen] = useState<{ target: SongMenuTarget; anchor: MenuAnchor } | null>(null);
  const show = useCallback<ShowMenu>((target, anchor) => setOpen({ target, anchor }), []);
  const close = useCallback(() => setOpen(null), []);
  const { key } = useLocation();
  useEffect(close, [close, key]);
  return (
    <MenuContext.Provider value={show}>
      {children}
      {open && <SongMenu {...open} onClose={close} />}
    </MenuContext.Provider>
  );
}

/** What can be done with a song, the same everywhere. New entries go here. */
function useSongItems({ song, from, hidden, extra = [] }: SongMenuTarget): MenuItem[] {
  const player = usePlayer();
  const navigate = useNavigate();
  const addToPlaylist = useAddToPlaylist();
  if (!song || !from) return extra;
  const artists = song.artists ?? [];
  const goTo = (path: string) => {
    player.setExpanded(false);
    navigate(path);
  };
  return [
    { label: 'Play next', icon: ListStart, onSelect: () => player.enqueue([song], from, true) },
    { label: 'Add to queue', icon: ListEnd, onSelect: () => player.enqueue([song], from) },
    { label: 'Add to playlist', icon: ListPlus, onSelect: () => addToPlaylist({ name: song.title, songs: [song] }) },
    { label: 'Start station', icon: Radio, onSelect: () => void player.startStation(song) },
    ...artists.map((a) => ({ label: artists.length > 1 ? `Go to ${a.name}` : 'Go to artist', icon: User, onSelect: () => goTo(`/artist/${a.id}`) })),
    ...(song.release_id ? [{ label: 'Go to release', icon: Disc3, onSelect: () => goTo(`/release/${song.release_id}`) }] : []),
    { label: player.liked(song) ? 'Unlike' : 'Like', icon: Heart, onSelect: () => player.like(song) },
    ...(from.type === 'station' && !hidden ? [{ label: 'Not in this station', icon: EyeOff, onSelect: () => player.hide({ ...song, from }) }] : []),
    player.banned(song)
      ? { label: 'Allow again', icon: RotateCcw, onSelect: () => player.allow(song) }
      : { label: 'Never play', icon: Ban, onSelect: () => player.ban(song) },
    ...extra,
  ];
}

const MARGIN = 8;

function SongMenu({ target, anchor, onClose }: { target: SongMenuTarget; anchor: MenuAnchor; onClose: () => void }) {
  const items = useSongItems(target);
  const menu = useRef<HTMLDivElement>(null);

  // Next to where it was opened, and always on the screen.
  useLayoutEffect(() => {
    const el = menu.current!;
    const { width, height } = el.getBoundingClientRect();
    const button = anchor.button?.getBoundingClientRect();
    const { x, y } = anchor.at ?? { x: (button?.right ?? 0) - width, y: (button?.bottom ?? 0) + 4 };
    const above = anchor.at ? y - height : (button?.top ?? 0) - height - 4;
    const top = y + height + MARGIN > window.innerHeight ? above : y;
    el.style.left = `${Math.max(MARGIN, Math.min(x, window.innerWidth - width - MARGIN))}px`;
    el.style.top = `${Math.max(MARGIN, Math.min(top, window.innerHeight - height - MARGIN))}px`;
  }, [anchor]);

  useEffect(() => {
    menu.current!.querySelector<HTMLElement>('[role="menuitem"]')?.focus({ preventScroll: true });
    window.addEventListener('resize', onClose);
    return () => window.removeEventListener('resize', onClose);
  }, [target, onClose]);

  const close = () => {
    onClose();
    if (anchor.button?.isConnected) anchor.button.focus({ preventScroll: true });
  };
  const onKeyDown = (e: KeyboardEvent) => {
    // The page and the full player have keys of their own.
    e.stopPropagation();
    const all = [...menu.current!.querySelectorAll<HTMLElement>('[role="menuitem"]')];
    const at = all.indexOf(document.activeElement as HTMLElement);
    const to = { ArrowDown: at + 1, ArrowUp: at < 0 ? -1 : at - 1, Home: 0, End: -1 }[e.key];
    if (to !== undefined) all.at(to % all.length)?.focus();
    else if (e.key === 'Escape' || e.key === 'Tab') close();
    else return;
    e.preventDefault();
  };

  return createPortal(
    <div onKeyDown={onKeyDown}>
      <div
        className="fixed inset-0 z-[60]"
        onClick={close}
        onContextMenu={(e) => {
          e.preventDefault();
          close();
        }}
      />
      <div
        ref={menu}
        role="menu"
        aria-label={target.title}
        onContextMenu={(e) => e.preventDefault()}
        className="fixed z-[60] max-h-[calc(100dvh-16px)] w-60 max-w-[calc(100vw-16px)] select-none overflow-y-auto rounded-md bg-raised p-1 text-ink shadow-lift ring-1 ring-line"
      >
        <div className="truncate px-3 py-2 text-[12px] text-muted" aria-hidden>
          {target.title}
        </div>
        {items.map(({ label, icon: Icon, onSelect }) => (
          <button
            key={label}
            role="menuitem"
            type="button"
            tabIndex={-1}
            onClick={() => {
              close();
              onSelect();
            }}
            className="flex w-full items-center gap-3 rounded px-3 py-2.5 text-left text-sm outline-none hover:bg-line focus-visible:bg-line"
          >
            <Icon className="h-4 w-4 shrink-0 text-muted" aria-hidden />
            <span className="min-w-0">{label}</span>
          </button>
        ))}
      </div>
    </div>,
    // A screen reader stays inside an open dialog, so the menu goes there too.
    anchor.button?.closest('[role="dialog"]') ?? document.body,
  );
}

/** A long press opens the menu, so it must not select the text of the row. */
export const HOLDABLE = '[-webkit-touch-callout:none] [@media(pointer:coarse)]:select-none';

const LONG_PRESS_MS = 500;
/** A finger that moves this far scrolls. */
const SCROLLS_FROM = 10;
/** The browser sends the last events of a press this soon after the finger is lifted. */
const RELEASE_MS = 400;

/**
 * The menu opened under a finger. When that is lifted, the browser clicks what
 * is there by then: the row, an entry of the menu or what is behind it. None
 * of them is meant.
 */
function ignoreRelease() {
  const events = ['mousedown', 'mouseup', 'click', 'contextmenu'];
  const ignore = (e: Event) => {
    e.preventDefault();
    e.stopPropagation();
  };
  const stop = () => {
    events.forEach((type) => window.removeEventListener(type, ignore, true));
    ['pointerup', 'pointercancel'].forEach((type) => window.removeEventListener(type, lifted, true));
    window.removeEventListener('pointerdown', stop, true);
  };
  const lifted = () => void setTimeout(stop, RELEASE_MS);
  events.forEach((type) => window.addEventListener(type, ignore, true));
  ['pointerup', 'pointercancel'].forEach((type) => window.addEventListener(type, lifted, true));
  window.addEventListener('pointerdown', stop, true); // the next press
}

/**
 * Opens a row's menu with a right click, a long press or the menu key, at that
 * point. `button`: the row's menu button. A link in the row keeps the
 * browser's own menu.
 */
export function useMenuPress(show: ((anchor: MenuAnchor) => void) | undefined) {
  const button = useRef<HTMLButtonElement>(null);
  const press = useRef<{ timer: ReturnType<typeof setTimeout>; x: number; y: number } | null>(null);
  const stop = () => {
    clearTimeout(press.current?.timer);
    press.current = null;
  };
  useEffect(() => stop, []);
  if (!show) return { button, handlers: {} };
  const onLink = (e: { target: EventTarget }) => (e.target as Element).closest('a');
  return {
    button,
    handlers: {
      onContextMenu: (e: MouseEvent) => {
        if (onLink(e)) return;
        e.preventDefault();
        if (press.current) ignoreRelease();
        stop();
        const { clientX: x, clientY: y } = e;
        show({ button: button.current, at: x || y ? { x, y } : undefined });
      },
      onPointerDown: (e: PointerEvent) => {
        stop();
        if (e.pointerType === 'mouse' || onLink(e)) return;
        const { clientX: x, clientY: y } = e;
        const timer = setTimeout(() => {
          press.current = null;
          ignoreRelease();
          show({ button: button.current, at: { x, y } });
        }, LONG_PRESS_MS);
        press.current = { timer, x, y };
      },
      onPointerMove: (e: PointerEvent) => {
        const p = press.current;
        if (p && Math.hypot(e.clientX - p.x, e.clientY - p.y) > SCROLLS_FROM) stop();
      },
      onPointerUp: stop,
      onPointerCancel: stop,
    },
  };
}

/** The button that opens a song's menu. */
export function MenuButton({ title, onOpen, button, className }: { title: string; onOpen: (anchor: MenuAnchor) => void; button?: React.Ref<HTMLButtonElement>; className?: string }) {
  return (
    <IconButton
      ref={button}
      label={`More for ${title}`}
      aria-haspopup="menu"
      size="sm"
      className={clsx('shrink-0', className)}
      onClick={(e) => onOpen({ button: e.currentTarget })}
    >
      <MoreHorizontal className="h-4 w-4" />
    </IconButton>
  );
}
