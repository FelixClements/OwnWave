import { useSyncExternalStore } from 'react';

/** The small message over the page: what just happened, for a few seconds. */
export type Message = { id: number; text: string };

const SHOWN_MS = 4000;
const listeners = new Set<() => void>();
let current: Message | null = null;
let timer: ReturnType<typeof setTimeout> | undefined;
let count = 0;

function set(message: Message | null) {
  current = message;
  listeners.forEach((l) => l());
}

/** Replaces the message that shows. */
export function showMessage(text: string) {
  clearTimeout(timer);
  set({ id: ++count, text });
  timer = setTimeout(() => set(null), SHOWN_MS);
}

export function useMessage(): Message | null {
  return useSyncExternalStore(
    (l) => {
      listeners.add(l);
      return () => listeners.delete(l);
    },
    () => current,
  );
}
