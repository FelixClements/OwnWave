/** Something that is on or off for the user, as they left it. */
export type Change<T> = { item: T; on: boolean };

/** What a list shows of the items that are on, with changes that are not in it yet. New ones come first. */
export function applied<T extends { id: string }>(list: readonly T[], changes: Iterable<Change<T>>): T[] {
  const all = [...changes];
  const off = new Set(all.filter((c) => !c.on).map((c) => c.item.id));
  const there = new Set(list.map((i) => i.id));
  const added = all.filter((c) => c.on && !there.has(c.item.id)).map((c) => c.item);
  return [...added.reverse(), ...list.filter((i) => !off.has(i.id))];
}

/**
 * What the user turns on and off: the releases they save, or the artists they
 * follow. A change shows at once. For each item there is one request at a
 * time, so none overtakes another, and only what the user wants by then is
 * asked next: however often they press, it ends where they left it.
 */
export class Switches<T extends { id: string }> {
  /** The changes that the server has not answered yet, by id. Another object after each change. */
  waiting: ReadonlyMap<string, Change<T>> = new Map();
  private ended = false;
  private readonly listeners = new Set<() => void>();

  constructor(
    private readonly on: {
      send: (item: T, on: boolean) => Promise<unknown>;
      /** The server has done it. The change shows until this is over: then what is loaded has to have it. */
      done: (item: T, on: boolean) => Promise<void>;
      /** It has not, and what was before shows again. */
      failed: (item: T, on: boolean, error: unknown) => void;
    },
  ) {}

  readonly subscribe = (listener: () => void) => {
    this.listeners.add(listener);
    return () => void this.listeners.delete(listener);
  };

  set(item: T, on: boolean) {
    if (this.ended) return;
    const runs = this.waiting.has(item.id);
    this.change(item.id, { item, on });
    if (!runs) void this.run(item.id);
  }

  /** Until the function that this returns is called: then the user is gone, nothing more is sent, and nobody hears of what was. */
  open(): () => void {
    this.ended = false; // React's strict mode takes the app away once and puts it back
    return () => {
      this.ended = true;
      this.waiting = new Map();
    };
  }

  private change(id: string, to?: Change<T>) {
    const next = new Map(this.waiting);
    if (to) next.set(id, to);
    else next.delete(id);
    this.waiting = next;
    this.listeners.forEach((l) => l());
  }

  private async run(id: string) {
    for (;;) {
      const { item, on } = this.waiting.get(id)!;
      let failed: { error: unknown } | null = null;
      try {
        await this.on.send(item, on);
        if (!this.ended) await this.on.done(item, on);
      } catch (error) {
        failed = { error };
      }
      const wanted = this.waiting.get(id);
      if (this.ended || !wanted) return;
      // The user wants something else by now. After a failure too: the server may have done it all the same.
      if (wanted.on !== on) continue;
      this.change(id);
      if (failed) this.on.failed(item, on, failed.error);
      return;
    }
  }
}
