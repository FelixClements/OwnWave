import { useEffect, useLayoutEffect, useState, type RefObject } from 'react';

/** Rows are drawn in steps, so that scrolling a little draws nothing. */
const STEP = 10;
/** As good a guess as any until the list is on the page. */
const START = 30;

/**
 * Which rows of a long list to draw: those on the screen and some around
 * them. All rows have the same height, and the list has that of all of them.
 */
export function useRowWindow(list: RefObject<HTMLElement>, count: number): { first: number; end: number } {
  const [rows, setRows] = useState({ first: 0, end: START });
  const measure = () => {
    const el = list.current;
    if (!el || !count) return;
    const { top, height } = el.getBoundingClientRect();
    if (!height) return; // not laid out
    const row = height / count;
    const first = Math.max(0, (Math.floor(-top / row / STEP) - 1) * STEP);
    const end = Math.max(first + START, (Math.ceil((window.innerHeight - top) / row / STEP) + 1) * STEP);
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
