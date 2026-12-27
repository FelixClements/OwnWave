import { useMessage } from '@/lib/message';

/** The small message over the page, also read out by a screen reader. */
export function Messages() {
  const message = useMessage();
  return (
    <div aria-live="polite" className="pointer-events-none fixed inset-x-4 bottom-36 z-[70] flex justify-center md:bottom-28">
      {message && (
        <div key={message.id} data-message className="max-w-md rounded-full bg-ink px-5 py-2.5 text-center text-sm font-semibold text-black shadow-lift">
          {message.text}
        </div>
      )}
    </div>
  );
}
