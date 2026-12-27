import { useEffect, useRef, useState, type CSSProperties, type KeyboardEvent, type PointerEvent, type RefObject } from 'react';
import clsx from 'clsx';
import { GripVertical } from 'lucide-react';

/** The page scrolls by itself while a row is dragged this close to its edge, and faster the closer it is. */
const EDGE = 72;
const SCROLL_STEP = 10;

type Drag = {
  key: string;
  /** Where in its row it was taken, and where the pointer is on the screen. */
  grabbed: number;
  y: number;
};

/** What scrolls the list, and the part of the screen it takes. */
function scrollerOf(el: HTMLElement | null) {
  for (let p = el?.parentElement; p; p = p.parentElement) {
    if (p.scrollHeight > p.clientHeight && /auto|scroll/.test(getComputedStyle(p).overflowY)) {
      const { top, bottom } = p.getBoundingClientRect();
      return { el: p, top: Math.max(0, top), bottom: Math.min(window.innerHeight, bottom) };
    }
  }
  return { el: null, top: 0, bottom: window.innerHeight };
}

/**
 * Puts the rows of a list in another order, by dragging or with the arrow
 * keys. All rows have the same height. `list`: the element that holds them.
 */
export function useReorder({
  list,
  count,
  indexOf,
  onMove,
}: {
  list: RefObject<HTMLElement>;
  count: number;
  /** Where a row is now, or -1 when it has gone. */
  indexOf: (key: string) => number;
  /** `byKey`: with the keyboard, so the row should keep the focus. */
  onMove: (key: string, to: number, byKey: boolean) => void;
}) {
  const [drag, setDrag] = useState<Drag | null>(null);
  // The row that is dragged may go.
  const from = drag ? indexOf(drag.key) : -1;
  const height = () => (list.current ? list.current.offsetHeight / count : 0);
  const top = () => list.current!.getBoundingClientRect().top;
  const targetOf = (d: Drag) => Math.max(0, Math.min(count - 1, Math.round((d.y - d.grabbed - top()) / height())));
  const to = drag && from >= 0 ? targetOf(drag) : -1;

  // Near an edge the rows move under a pointer that stands still.
  const [, redraw] = useState(0);
  const y = drag?.y;
  useEffect(() => {
    if (y === undefined) return;
    const { el, top, bottom } = scrollerOf(list.current);
    const near = Math.max(top + EDGE - y, y - (bottom - EDGE)) / EDGE;
    if (!el || near <= 0) return;
    const step = Math.round(SCROLL_STEP * (1 + 2 * Math.min(1, near))) * (y < top + EDGE ? -1 : 1);
    let frame = 0;
    const scroll = () => {
      const before = el.scrollTop;
      el.scrollTop += step;
      if (el.scrollTop !== before) redraw((n) => n + 1);
      frame = requestAnimationFrame(scroll);
    };
    frame = requestAnimationFrame(scroll);
    return () => cancelAnimationFrame(frame);
  }, [y, list]);

  const start = (key: string, e: PointerEvent<HTMLElement>) => {
    if (e.button !== 0) return;
    // Not a long press of the row.
    e.stopPropagation();
    e.currentTarget.setPointerCapture?.(e.pointerId);
    setDrag({ key, grabbed: e.clientY - e.currentTarget.closest('li')!.getBoundingClientRect().top, y: e.clientY });
  };

  return {
    /** The row that is dragged. */
    dragged: from >= 0 ? drag!.key : undefined,
    /** Where a row shows: the dragged one is under the pointer, and those it passes make room. */
    rowProps: (i: number): { style?: CSSProperties; className?: string } => {
      if (from < 0) return {};
      const shift = i > from && i <= to ? -1 : i < from && i >= to ? 1 : 0;
      const offset = i === from ? drag!.y - drag!.grabbed - (top() + i * height()) : shift * height();
      return { style: { transform: `translateY(${offset}px)` }, className: i === from ? 'z-10 rounded-md bg-raised shadow-lift' : 'transition-transform' };
    },
    /** What the handle of a row needs. */
    handleProps: (key: string, i: number) => ({
      rowKey: key,
      onPointerDown: (e: PointerEvent<HTMLElement>) => start(key, e),
      onPointerMove: (e: PointerEvent) => drag && setDrag({ ...drag, y: e.clientY }),
      onPointerUp: (e: PointerEvent) => {
        if (drag && from >= 0) onMove(drag.key, targetOf({ ...drag, y: e.clientY }), false);
        setDrag(null);
      },
      onPointerCancel: () => setDrag(null),
      onKeyDown: (e: KeyboardEvent) => {
        const step = { ArrowUp: -1, ArrowDown: 1 }[e.key];
        if (!step || e.ctrlKey || e.altKey || e.metaKey) return;
        e.preventDefault(); // and not the volume
        if (i + step >= 0 && i + step < count) onMove(key, i + step, true);
      },
    }),
  };
}

/** The part of a row that drags it. Only this one, so the page still scrolls by touch next to it. */
export function MoveHandle({ title, rowKey, dragged, ...handlers }: { title: string; dragged: boolean } & ReturnType<ReturnType<typeof useReorder>['handleProps']>) {
  return (
    <button
      type="button"
      data-move={rowKey}
      aria-label={`Move ${title}`}
      aria-description="Drag, or use the up and down arrow keys"
      title="Drag, or use the arrow keys"
      className={clsx(
        '-mx-1 flex h-10 w-7 shrink-0 touch-none items-center justify-center rounded text-muted hover:text-ink focus-visible:outline focus-visible:outline-2 focus-visible:outline-accent',
        dragged ? 'cursor-grabbing' : 'cursor-grab',
      )}
      {...handlers}
    >
      <GripVertical className="h-4 w-4" aria-hidden />
    </button>
  );
}

/** Gives the focus to what matches once the list is drawn again: a row that was moved, or one next to a row that has gone. */
export function useFocusNext(list: RefObject<HTMLElement>, drawn: unknown) {
  const next = useRef<string | null>(null);
  useEffect(() => {
    if (next.current) list.current?.querySelector<HTMLElement>(next.current)?.focus();
    next.current = null;
  }, [list, drawn]);
  return (selector: string) => void (next.current = selector);
}
