import type { EndReason } from './listens';

/**
 * Plays a queue of tracks through two audio elements: the active one plays,
 * the standby one preloads the next track (which also warms the server's
 * transcode cache), so tracks start without a gap. With a crossfade set,
 * the next track starts that many seconds before the current one ends and
 * the volumes cross.
 *
 * The queue comes from a station, which never ends, or from a list, which
 * stops after its last song (ADR 0010).
 */

export type EngineTrack = { id: string; duration_seconds?: number };

/** The parts of HTMLAudioElement the engine uses (a fake in tests). */
export interface AudioLike {
  src: string;
  currentTime: number;
  readonly duration: number;
  readonly paused: boolean;
  volume: number;
  preload: '' | 'none' | 'metadata' | 'auto';
  play(): Promise<void>;
  pause(): void;
  load(): void;
  addEventListener(type: string, fn: () => void): void;
  removeEventListener(type: string, fn: () => void): void;
}

export type EngineEvents<T> = {
  /** A track became the current one (index into the engine's queue). */
  onTrack?: (track: T, index: number) => void;
  /** The current track is over; comes before the onTrack of the next one. */
  onEnd?: (reason: EndReason) => void;
  /** The current track makes a sound from now on, or stopped to: paused, or waiting for data. */
  onSound?: (on: boolean) => void;
  onPlaying?: (playing: boolean) => void;
  onTime?: (position: number, duration: number) => void;
  /** LOOKAHEAD tracks or fewer are left: append more, or add more of a list. */
  onNeedMore?: () => void;
  onError?: (track: T, error: unknown) => void;
};

/** Ask for more tracks when this many (or fewer) are left after the current one. */
export const LOOKAHEAD = 2;
const RAMP_STEP_MS = 50;
/** A track comes back after this many others, or after all others of a smaller station. */
const RECENT_SKIP = 50;
/** previous() restarts the track instead when it has played this long. */
const RESTART_AFTER = 3;
/**
 * In a list the next track is preloaded once the current one has played this
 * long, so that clicking through songs costs one stream request each.
 */
const PRELOAD_AFTER = 3;
/** A list stops when this many tracks in a row cannot be played. */
const GIVE_UP_AFTER = 3;

export class PlayerEngine<T extends EngineTrack> {
  private queue: T[] = [];
  private index = -1;
  /** Set while a list plays, not a station: whether it has tracks that are not in the queue yet. */
  private list: { more: boolean } | null = null;
  private active: AudioLike;
  private standby: AudioLike;
  private standbyFor = -1; // queue index loaded in standby
  private volume = 1;
  private crossfade = 0;
  private fading: ReturnType<typeof setInterval> | null = null;
  private askedMore = false;
  /** Tracks that failed since a track last played. */
  private failed = new Set<string>();
  /** The current track of a list could not be played, and play() has to load it again. */
  private stuck = false;
  private wantPlaying = false;
  private sound = false;
  private readonly detach: (() => void)[] = [];

  constructor(
    private readonly urlFor: (track: T) => string,
    private readonly events: EngineEvents<T> = {},
    audio: [AudioLike, AudioLike] = [new Audio(), new Audio()],
  ) {
    [this.active, this.standby] = audio;
    for (const el of audio) {
      el.preload = 'auto';
      this.listen(el, 'timeupdate', () => el === this.active && this.onTimeUpdate());
      this.listen(el, 'ended', () => el === this.active && this.advance('finished'));
      this.listen(el, 'play', () => el === this.active && this.events.onPlaying?.(true));
      this.listen(el, 'pause', () => el === this.active && !this.fading && this.events.onPlaying?.(false));
      // 'play' only says that it wants to; 'playing' that it does.
      this.listen(el, 'playing', () => el === this.active && this.setSound(true));
      this.listen(el, 'waiting', () => el === this.active && this.setSound(false));
      this.listen(el, 'pause', () => el === this.active && this.setSound(false));
      this.listen(el, 'error', () => {
        if (el !== this.active) return;
        const t = this.queue[this.index];
        if (t) {
          this.failed.add(t.id);
          this.events.onError?.(t, new Error('playback error'));
        }
        if (this.list && (!this.wantPlaying || this.failed.size >= GIVE_UP_AFTER)) {
          this.leave('stopped');
          this.pause();
          this.stuck = true;
          return;
        }
        this.advance('stopped');
      });
    }
  }

  private listen(el: AudioLike, type: string, fn: () => void) {
    el.addEventListener(type, fn);
    this.detach.push(() => el.removeEventListener(type, fn));
  }

  get current(): T | null {
    return this.queue[this.index] ?? null;
  }
  get currentIndex(): number {
    return this.index;
  }
  get tracks(): readonly T[] {
    return this.queue;
  }
  get upcoming(): readonly T[] {
    return this.queue.slice(this.index + 1);
  }
  get position(): number {
    return this.active.currentTime || 0;
  }
  get duration(): number {
    const d = this.active.duration;
    return isFinite(d) && d > 0 ? d : (this.current?.duration_seconds ?? 0);
  }
  get playing(): boolean {
    return this.wantPlaying;
  }
  /** Whether the current track makes a sound right now. */
  get sounding(): boolean {
    return this.sound && !this.active.paused;
  }

  /** Whether a list has played all that is in the queue, and more of it is to come. */
  get waiting(): boolean {
    return !!this.list?.more && this.index >= this.queue.length;
  }

  /**
   * Replaces the queue and starts at index. With `list` the tracks are a list:
   * `more` says whether add() brings more of it. Without, they are a station.
   */
  load(tracks: T[], index = 0, autoplay = true, list: { more: boolean } | null = null) {
    this.stopFade();
    this.leave('replaced');
    this.queue = [...tracks];
    this.list = list && { more: list.more };
    this.askedMore = false;
    this.failed.clear();
    this.standbyFor = -1;
    this.standby.src = '';
    this.start(index, autoplay);
  }

  /**
   * Adds the next tracks of a list to the end, as they are. When loading them
   * failed, `add([], true)`: that is tried again at the next track, or when
   * the user presses play at the end of what is loaded.
   */
  add(tracks: T[], more: boolean) {
    const waiting = this.waiting;
    this.queue.push(...tracks);
    this.list = { more };
    this.askedMore = false;
    if (!waiting) this.preloadNext();
    else if (this.index < this.queue.length) this.start(this.index, this.wantPlaying);
    else if (more) this.pause();
    else this.finish();
  }

  /**
   * Adds a station's next page to the end, without the tracks still queued
   * and the last RECENT_SKIP played. When that leaves nothing, the station is
   * small and plays again. Tracks that failed wait until another one plays,
   * so a station that cannot play at all ends instead of asking forever.
   */
  append(tracks: T[]) {
    const page = [...new Map(tracks.filter((t) => !this.failed.has(t.id)).map((t) => [t.id, t])).values()];
    const skip = new Set(this.queue.slice(Math.max(0, this.index - RECENT_SKIP)).map((t) => t.id));
    const fresh = page.filter((t) => !skip.has(t.id));
    const waiting = this.index >= this.queue.length; // ran out of tracks
    this.queue.push(...(fresh.length ? fresh : this.again(page)));
    this.askedMore = false;
    if (waiting && this.index < this.queue.length) this.start(this.index, this.wantPlaying);
    else this.preloadNext();
  }

  /**
   * One more round of a small station: each time the first track of the page
   * that enough others were queued after. One always is: of n tracks, the one
   * queued longest ago has at least n - 1 after it.
   */
  private again(page: T[]): T[] {
    const others = Math.min(RECENT_SKIP, page.length - 1);
    const last = new Map(this.queue.map((t, i) => [t.id, i]));
    const left = [...page];
    const round: T[] = [];
    while (left.length) {
      const at = this.queue.length + round.length;
      const i = left.findIndex((t) => at - (last.get(t.id) ?? -Infinity) > others);
      const [track] = left.splice(Math.max(0, i), 1);
      last.set(track.id, at);
      round.push(track);
    }
    return round;
  }

  /**
   * Drops a track (e.g. banned), wherever it is still to come, and in a list
   * also where it was: a list can start again. Removing the current one skips it.
   */
  remove(id: string) {
    const current = this.current?.id === id;
    const next = this.queue[this.index + 1];
    const preloaded = this.standbyFor === this.index + 1;
    const stays = (t: T, k: number) => t.id !== id || (!this.list && k < this.index);
    const keep = this.queue.filter(stays);
    if (keep.length === this.queue.length) return;
    if (current) this.leave('removed');
    this.index = this.queue.slice(0, this.index).filter(stays).length;
    this.queue = keep;
    if (current) {
      this.standbyFor = -1;
      this.start(this.index, this.wantPlaying);
      return;
    }
    // The preloaded track is always the next one.
    this.standbyFor = preloaded && this.queue[this.index + 1] === next ? this.index + 1 : -1;
    this.preloadNext();
  }

  play() {
    if (this.waiting) {
      this.wantPlaying = true;
      this.events.onPlaying?.(true);
      this.events.onNeedMore?.();
      return;
    }
    if (!this.current) return;
    if (this.stuck) {
      this.failed.clear();
      this.start(this.index, true);
      return;
    }
    this.wantPlaying = true;
    void Promise.resolve(this.active.play()).catch((e) => this.handlePlayError(e));
    this.events.onPlaying?.(true);
  }

  pause() {
    this.wantPlaying = false;
    this.stopFade();
    this.active.pause();
    this.events.onPlaying?.(false);
  }

  toggle() {
    if (this.wantPlaying) this.pause();
    else this.play();
  }

  next() {
    this.stopFade();
    this.advance('next');
  }

  previous() {
    if (!this.waiting && (this.position > RESTART_AFTER || this.index <= 0)) {
      this.seek(0);
      return;
    }
    this.stopFade();
    this.leave('previous');
    this.start(this.index - 1, this.wantPlaying);
  }

  seek(seconds: number) {
    this.active.currentTime = Math.max(0, Math.min(seconds, this.duration || seconds));
  }

  setVolume(v: number) {
    this.volume = Math.max(0, Math.min(1, v));
    if (!this.fading) this.active.volume = this.volume;
  }

  setCrossfade(seconds: number) {
    this.crossfade = Math.max(0, seconds);
  }

  dispose() {
    this.stopFade();
    this.leave('stopped');
    this.active.pause();
    this.standby.pause();
    this.detach.forEach((d) => d());
  }

  private handlePlayError(e: unknown) {
    // Autoplay blocked: the user must press play.
    if (e instanceof DOMException && e.name === 'NotAllowedError') {
      this.wantPlaying = false;
      this.events.onPlaying?.(false);
    }
  }

  private start(index: number, autoplay: boolean) {
    this.stuck = false;
    if (index >= this.queue.length) {
      if (this.list && !this.list.more) {
        this.finish();
        return;
      }
      this.index = this.queue.length;
      this.wantPlaying = autoplay;
      if (this.list) {
        this.active.pause();
        this.events.onPlaying?.(autoplay);
      }
      this.events.onNeedMore?.();
      return;
    }
    this.index = Math.max(0, index);
    const track = this.queue[this.index];
    if (this.standbyFor === this.index) {
      this.swap();
    } else {
      this.active.pause();
      this.active.src = this.urlFor(track);
      this.active.currentTime = 0;
    }
    this.active.volume = this.volume;
    this.standbyFor = -1;
    this.events.onTrack?.(track, this.index);
    if (autoplay) this.play();
    this.preloadNext();
    this.checkMore();
  }

  /** The list is over: back to its first track, which waits for play(). */
  private finish() {
    this.wantPlaying = false;
    this.standbyFor = -1;
    if (this.queue.length) {
      this.start(0, false);
    } else {
      this.index = -1;
      this.active.pause();
    }
    this.events.onPlaying?.(false);
  }

  private swap() {
    [this.active, this.standby] = [this.standby, this.active];
    this.standby.pause();
  }

  private advance(reason: EndReason) {
    if (this.index >= this.queue.length) return;
    this.leave(reason);
    this.start(this.index + 1, this.wantPlaying);
  }

  private leave(reason: EndReason) {
    this.sound = false;
    if (this.current) this.events.onEnd?.(reason);
  }

  private setSound(on: boolean) {
    this.sound = on;
    this.events.onSound?.(on);
  }

  /** `now`: also when a list's track has only just started. */
  private preloadNext(now = false) {
    const n = this.index + 1;
    if (n >= this.queue.length || this.standbyFor === n || this.fading) return;
    if (this.list && !now && this.position < PRELOAD_AFTER) return;
    this.standby.pause();
    this.standby.src = this.urlFor(this.queue[n]);
    this.standby.load();
    this.standbyFor = n;
  }

  private checkMore() {
    if (this.list && !this.list.more) return;
    if (!this.askedMore && this.queue.length - this.index - 1 <= LOOKAHEAD) {
      this.askedMore = true;
      this.events.onNeedMore?.();
    }
  }

  private onTimeUpdate() {
    const pos = this.position;
    const dur = this.duration;
    if (pos > 0) this.failed.clear();
    this.events.onTime?.(pos, dur);
    if (this.list) this.preloadNext();
    if (this.crossfade > 0 && !this.fading && dur > 0 && this.wantPlaying) {
      const n = this.index + 1;
      if (dur - pos <= this.crossfade && n < this.queue.length && dur > this.crossfade * 2) {
        this.startFade(n);
      }
    }
  }

  private startFade(n: number) {
    if (this.standbyFor !== n) this.preloadNext(true);
    const from = this.active;
    const to = this.standby;
    const steps = Math.max(1, Math.round((this.crossfade * 1000) / RAMP_STEP_MS));
    let step = 0;
    to.volume = 0;
    void Promise.resolve(to.play()).catch((e) => this.handlePlayError(e));
    this.leave('finished');
    // The incoming track is now the current one.
    [this.active, this.standby] = [to, from];
    this.index = n;
    this.standbyFor = -1;
    this.events.onTrack?.(this.queue[n], n);
    this.fading = setInterval(() => {
      step++;
      const k = Math.min(1, step / steps);
      to.volume = this.volume * k;
      from.volume = this.volume * (1 - k);
      if (k >= 1) {
        this.stopFade();
        from.pause();
        this.preloadNext();
      }
    }, RAMP_STEP_MS);
    this.checkMore();
  }

  private stopFade() {
    if (this.fading) {
      clearInterval(this.fading);
      this.fading = null;
      this.standby.pause();
      this.active.volume = this.volume;
    }
  }
}
