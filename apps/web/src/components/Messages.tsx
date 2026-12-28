import { useRef } from 'react';
import { holdMessage, pressMessage, useMessage } from '@/lib/message';

/** The small message over the page, also read out by a screen reader. */
export function Messages() {
  const message = useMessage();
  /** What had the focus before the button got it. */
  const before = useRef<HTMLElement | null>(null);
  return (
    <div aria-live="polite" className="pointer-events-none fixed inset-x-4 bottom-36 z-[70] flex justify-center md:bottom-28">
      {message && (
        <div
          key={message.id}
          onPointerEnter={() => holdMessage(true)}
          onPointerLeave={() => holdMessage(false)}
          className={`flex max-w-md items-center gap-4 rounded-3xl bg-ink px-5 text-center text-sm font-semibold text-black shadow-lift ${message.action ? 'pointer-events-auto' : ''}`}
        >
          <span data-message className="line-clamp-4 min-w-0 break-words py-2.5">
            {message.text}
          </span>
          {message.action && (
            <button
              type="button"
              aria-keyshortcuts="u"
              title={`${message.action.label} (U)`}
              onFocus={(e) => {
                before.current = e.relatedTarget as HTMLElement | null;
                holdMessage(true);
              }}
              onBlur={() => holdMessage(false)}
              onClick={() => {
                const back = before.current;
                pressMessage();
                if (back?.isConnected) back.focus({ preventScroll: true });
              }}
              className="-mr-2 shrink-0 rounded-full bg-black/10 px-3 py-1.5 font-bold hover:bg-black/20 focus-visible:outline focus-visible:outline-2 focus-visible:outline-black"
            >
              {message.action.label}
            </button>
          )}
        </div>
      )}
    </div>
  );
}
