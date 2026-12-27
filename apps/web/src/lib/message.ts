import { useSyncExternalStore } from 'react';

/** The small message over the page: what just happened, for a few seconds. */
export type Message = { id: number; text: string; action?: MessageAction };
/** A button in the message, such as "Undo". It can be pressed once. */
export type MessageAction = { label: string; onSelect: () => void };

const SHOWN_MS = 4000;
/** Long enough to read it and to reach the button. */
const SHOWN_WITH_BUTTON_MS = 10_000;
const listeners = new Set<() => void>();
let current: Message | null = null;
let timer: ReturnType<typeof setTimeout> | undefined;
let count = 0;

function set(message: Message | null) {
  current = message;
  listeners.forEach((l) => l());
}

function start() {
  clearTimeout(timer);
  timer = setTimeout(() => set(null), current?.action ? SHOWN_WITH_BUTTON_MS : SHOWN_MS);
}

/** Replaces the message that shows. */
export function showMessage(text: string, action?: MessageAction) {
  set({ id: ++count, text, action });
  start();
}

export function hideMessage() {
  clearTimeout(timer);
  set(null);
}

/** Keeps the message while the user is at it, and then for its full time again. */
export function holdMessage(held: boolean) {
  if (!current) return;
  if (held) clearTimeout(timer);
  else start();
}

/** Presses the button of the message, if it has one. */
export function pressMessage() {
  const action = current?.action;
  if (!action) return;
  hideMessage();
  action.onSelect();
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
