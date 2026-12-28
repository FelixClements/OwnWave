import { useEffect, useRef } from 'react';
import { pressMessage, showMessage } from '@/lib/message';
import { getSettings, updateSettings } from '@/lib/settings';
import { usePlayer } from '@/player/PlayerProvider';
import { REPEAT_LABELS } from './player-ui';
import { Modal } from './ui';

const SEEK_SECONDS = 10;
const VOLUME_STEP = 0.05;

const HELP: [string, string][] = [
  ['Space', 'Play or pause'],
  ['← →', `Back or forward ${SEEK_SECONDS} seconds`],
  ['↑ ↓', 'Volume up or down'],
  ['N', 'Next song'],
  ['P', 'Previous song'],
  ['S', 'Shuffle on or off'],
  ['R', 'Repeat: off, all, one'],
  ['L', 'Like the playing song'],
  ['U', 'Undo, while a message offers it'],
  ['?', 'Show these shortcuts'],
];

/** Text goes in here, or letters pick an option. */
const TYPING = 'input:not([type="range"], [type="checkbox"], [type="radio"], [type="button"]), textarea, select, [contenteditable]:not([contenteditable="false"])';
/** Keys that a control uses itself while it has the focus. */
const OWN_KEYS: [string[], string][] = [
  [[' '], 'button, summary, input, [role="button"], [role="tab"], [role="switch"], [role="menuitem"]'],
  [['ArrowLeft', 'ArrowRight', 'ArrowUp', 'ArrowDown'], 'input, [role="slider"], [role="tablist"], [role="radiogroup"], [role="listbox"]'],
];
/** While one of these is open, keys are for it. The full player is a dialog too, but it is the player. */
const OPEN = '[role="menu"], dialog[open], [role="dialog"]:not([data-player])';

/** Whether a key press is meant for something else than the player. */
export function isTaken(e: Pick<KeyboardEvent, 'key' | 'target' | 'defaultPrevented' | 'ctrlKey' | 'altKey' | 'metaKey' | 'shiftKey' | 'isComposing'>): boolean {
  // Many keyboards have the question mark on a key with shift.
  if (e.defaultPrevented || e.isComposing || e.ctrlKey || e.altKey || e.metaKey || (e.shiftKey && e.key !== '?')) return true;
  if (document.querySelector(OPEN)) return true;
  const el = e.target instanceof Element ? e.target : null;
  return !!el && (!!el.closest(TYPING) || OWN_KEYS.some(([keys, controls]) => keys.includes(e.key) && el.closest(controls)));
}

/** The keys that work on every page, and the window that lists them. */
export function Shortcuts({ help, onHelp }: { help: boolean; onHelp: (open: boolean) => void }) {
  const player = usePlayer();
  const onKey = (e: KeyboardEvent) => {
    if (isTaken(e)) return;
    const volume = (by: number) => updateSettings({ volume: Math.round(Math.max(0, Math.min(1, getSettings().volume + by)) * 100) / 100 });
    const held: Record<string, () => void> = {
      ArrowLeft: () => player.seekBy(-SEEK_SECONDS),
      ArrowRight: () => player.seekBy(SEEK_SECONDS),
      ArrowUp: () => volume(VOLUME_STEP),
      ArrowDown: () => volume(-VOLUME_STEP),
    };
    const once: Record<string, () => void> = {
      ' ': player.toggle,
      n: player.next,
      p: player.previous,
      s: () => {
        if (!player.list) return showMessage(player.current ? 'A station is always shuffled' : 'Nothing to shuffle');
        player.setShuffle(!player.shuffled);
        showMessage(player.shuffled ? 'Shuffle off' : 'Shuffle on');
      },
      r: () => showMessage(REPEAT_LABELS[player.nextRepeat()]),
      l: () => {
        if (!player.track) return;
        showMessage(player.liked(player.track) ? 'Removed from liked songs' : 'Added to liked songs');
        player.like(player.track);
      },
      u: pressMessage,
      '?': () => onHelp(true),
    };
    const key = e.key.length === 1 ? e.key.toLowerCase() : e.key;
    const action = held[key] ?? once[key];
    if (!action) return;
    e.preventDefault();
    if (held[key] || !e.repeat) action();
  };
  const latest = useRef(onKey);
  latest.current = onKey;
  useEffect(() => {
    const listen = (e: KeyboardEvent) => latest.current(e);
    window.addEventListener('keydown', listen);
    return () => window.removeEventListener('keydown', listen);
  }, []);

  return (
    <Modal title="Keyboard shortcuts" open={help} onClose={() => onHelp(false)}>
      <dl className="grid grid-cols-[auto_1fr] items-center gap-x-5 gap-y-3 pb-4 text-sm">
        {HELP.map(([key, what]) => (
          <div key={key} className="contents">
            <dt>
              <kbd className="inline-block min-w-8 rounded border border-line bg-card px-2 py-1 text-center font-sans text-[13px] font-semibold">{key}</kbd>
            </dt>
            <dd>{what}</dd>
          </div>
        ))}
      </dl>
    </Modal>
  );
}
