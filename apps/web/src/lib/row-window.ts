import { useEffect, useLayoutEffect, useState, type RefObject } from 'react';

/** Rows are drawn in steps, so that scrolling a little draws nothing. */
const STEP = 10;
/** As good a guess as any until the list is on the page. */
const START = 30;

/**
 * Which rows of a long list to draw: those on the screen and some around
 * them. All rows have the same height, and the list has that of all of them.
 */
export function useRowWindow(list: RefObject<HTMLElement>, count: number, step = STEP, start = START): { first: number; end: number } {
  const [rows, setRows] = useState({ first: 0, end: start });
  const measure = () => {
    const el = list.current;
    if (!el || !count) return;
    const { top, height } = el.getBoundingClientRect();
    if (!height) return; // not laid out
    const row = height / count;
    const first = Math.max(0, (Math.floor(-top / row / step) - 1) * step);
    const end = Math.max(first + start, (Math.ceil((window.innerHeight - top) / row / step) + 1) * step);
    // Compared here: a setter that returns the same rows would still draw again, and so measure again.
    if (rows.first !== first || rows.end !== end) setRows({ first, end });
  };
  // What is above the list can grow, so also when nothing scrolled.
  useLayoutEffect(measure);
  useEffect(() => {
    // Scrolling does not bubble, but it can be caught on the way down.
    window.addEventListener('scroll', measure, { capture: true, passive: true });
    window.addEventListener('resize', measure);
    return () => {
      window.removeEventListener('scroll', measure, { capture: true });
      window.removeEventListener('resize', measure);
    };
  });
  return { first: rows.first, end: Math.min(count, rows.end) };
}

/** Rows of cards are high: fewer of them fill the screen. */
const CARD_STEP = 2;
const CARD_START = 6;
/** What was measured last. A page the user comes back to has its full height with it, so that it can scroll to where it was. */
let measured = { columns: 2, row: 0 };

/**
 * Which cards of a long grid to draw, and the room to keep for the others.
 * All cards have the same height. How many are in a row is up to the grid.
 */
export function useCardWindow(grid: RefObject<HTMLElement>, count: number): { first: number; end: number; style: { paddingTop: number; paddingBottom: number } } {
  const [{ columns, row }, setSize] = useState(measured);
  const measure = () => {
    const el = grid.current;
    const height = el?.firstElementChild?.getBoundingClientRect().height;
    if (!el || !height) return; // not laid out
    const { gridTemplateColumns, rowGap } = getComputedStyle(el);
    const now = { columns: gridTemplateColumns.split(' ').length, row: height + (parseFloat(rowGap) || 0) };
    if (now.columns === columns && Math.abs(now.row - row) < 0.1) return;
    measured = now;
    setSize(now);
  };
  useLayoutEffect(measure);
  useEffect(() => {
    window.addEventListener('resize', measure);
    return () => window.removeEventListener('resize', measure);
  });
  const rows = Math.ceil(count / columns);
  const shown = useRowWindow(grid, rows, CARD_STEP, CARD_START);
  // A filter can leave fewer rows than there were above the screen.
  const first = shown.first < shown.end ? shown.first : 0;
  return {
    first: first * columns,
    end: Math.min(count, shown.end * columns),
    style: { paddingTop: first * row, paddingBottom: Math.max(0, rows - shown.end) * row },
  };
}
