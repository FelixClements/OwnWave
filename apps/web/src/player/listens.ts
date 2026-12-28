import type { Listen } from '@/api/types';

export type EndReason = Listen['end_reason'];

/** The server stores a `from_type` it does not know as it is, so they are listed here. */
export const FROM_TYPES = ['station', 'release', 'playlist', 'personal_playlist', 'artist', 'liked', 'library', 'search', 'similar'] as const;

/** What a song is played from: a `from_type` of the API, and its id if it has one. */
export type PlayedFrom = { type: (typeof FROM_TYPES)[number]; id?: string };

/**
 * Turns what the player does into listens: one per time a song was played,
 * with the seconds it really made sound. Those come from a clock and not from
 * the position, so jumps in the song do not count, and no timer runs, so a
 * slowed down background tab changes nothing.
 */
export class ListenTracker {
  private current: { trackId: string; from: PlayedFrom } | null = null;
  private listen: { id: string; startedAt: Date } | null = null;
  private heardMs = 0;
  /** When the sound came on, while it is on. */
  private since: number | null = null;

  constructor(
    // Not Date.now(): that one jumps when the device's clock is set.
    private readonly clock: () => number = () => performance.now(),
    private readonly now: () => number = () => Date.now(),
  ) {}

  /** This song plays now. Its listen starts with its first sound. */
  song(trackId: string, from: PlayedFrom) {
    this.reset();
    this.current = { trackId, from };
  }

  /** The current song makes a sound from now on, or no longer does (paused, or waiting for data). */
  sound(on: boolean) {
    if (!on) {
      this.stopClock();
    } else if (this.current && this.since === null) {
      this.listen ??= { id: uuid(), startedAt: new Date(this.now()) };
      this.since = this.clock();
    }
  }

  /**
   * The listen that ends here, or null when the song was not heard since its
   * last end. If the song goes on after all, that is a new listen.
   */
  end(reason: EndReason): Listen | null {
    this.stopClock();
    const { current, listen, heardMs } = this;
    this.reset();
    if (!current || !listen) return null;
    return {
      id: listen.id,
      track_id: current.trackId,
      started_at: listen.startedAt.toISOString(),
      seconds_heard: Math.round(heardMs) / 1000,
      end_reason: reason,
      from_type: current.from.type,
      ...(current.from.id && { from_id: current.from.id }),
    };
  }

  private stopClock() {
    if (this.since !== null) this.heardMs += this.clock() - this.since;
    this.since = null;
  }

  private reset() {
    this.listen = null;
    this.heardMs = 0;
    this.since = null;
  }
}

/** A random UUID. crypto.randomUUID() is missing on plain http, which a home server may use. */
function uuid(): string {
  const b = crypto.getRandomValues(new Uint8Array(16));
  b[6] = (b[6] & 0x0f) | 0x40;
  b[8] = (b[8] & 0x3f) | 0x80;
  const hex = Array.from(b, (v) => v.toString(16).padStart(2, '0')).join('');
  return hex.replace(/^(.{8})(.{4})(.{4})(.{4})/, '$1-$2-$3-$4-');
}
