import type { EndReason } from './listens';
import { interleaved, shuffled } from './source';

/**
 * Plays a queue of tracks through two audio elements: the active one plays,
 * the standby one preloads the next track (which also warms the server's
 * transcode cache), so tracks start without a gap. With a crossfade set,
 * the next track starts that many seconds before the current one ends and
 * the volumes cross.
 *
 * The source is a station, which never ends, or a list, which stops after its
 * last song. The songs the user queued are kept apart from it: they play
 * before the source goes on, and are gone once they have (ADR 0010).
 *
 * After a list similar songs can follow. They stand behind it in the source,
 * and are no part of it: shuffle and repeat leave them alone.
 */

export type EngineTrack = { id: string; duration_seconds?: number };

/** The parts of HTMLAudioElement the engine uses (a fake in tests). */
export interface AudioLike {
  src: string;
  currentTime: number;
  readonly duration: number;
  readonly paused: boolean;
  readonly ended: boolean;
  volume: number;
  preload: '' | 'none' | 'metadata' | 'auto';
  /** Null once another source is in: the event of an error can come after that. */
  readonly error?: unknown;
  readonly networkState?: number;
  readonly readyState?: number;
  play(): Promise<void>;
  pause(): void;
  load(): void;
  addEventListener(type: string, fn: () => void): void;
  removeEventListener(type: string, fn: () => void): void;
}

export type Repeat = 'off' | 'all' | 'one';

/** Why a track does not play: the server is away for now, it answers but cannot play this one, or it has nothing against it. */
export type Trouble = 'away' | 'broken' | 'none';

export type EngineEvents<T> = {
  /** A track became the current one; `index` is where the source is. */
  onTrack?: (track: T, index: number) => void;
  /** The current track is over; comes before the onTrack of the next one. */
  onEnd?: (reason: EndReason) => void;
  /** The current track makes a sound from now on, or stopped to: paused, or waiting for data. */
  onSound?: (on: boolean) => void;
  onPlaying?: (playing: boolean) => void;
  onTime?: (position: number, duration: number) => void;
  /** LOOKAHEAD tracks or fewer are left: append more, or add more of a list. */
  onNeedMore?: () => void;
  /**
   * Similar songs are wanted after the list: `answer` takes them, none, or null
   * when that failed. An answer that is no longer wanted changes nothing.
   */
  onNeedSimilar?: (answer: (tracks: T[] | null) => void) => void;
  /** Similar songs played, and there are no more, or getting them failed. The list is over. */
  onNoMoreSimilar?: (failed: boolean) => void;
  onError?: (track: T, error: unknown) => void;
  /** An audio element does not say why it fails. Without this, a track that fails is passed over. */
  onTrouble?: (track: T) => Promise<Trouble>;
  /** Stopped, because the server is away. play() goes on at the same place. */
  onAway?: () => void;
  /** The current track or what comes after it changed. */
  onChange?: () => void;
  /** Stopped, because nothing it tried could be played. */
  onGiveUp?: () => void;
};

/** What it takes to go on later where the player was. */
export type EngineState<T> = {
  /** The source's tracks as they play, and in the order of the list when that is another one. */
  source: readonly T[];
  order: readonly T[] | null;
  /** The similar songs behind the list. */
  similar?: readonly T[];
  /** The place in the source, and on into the similar songs, of the track that plays, or that played before the queued one that does. */
  at: number;
  /** The queued track that plays. */
  detour: T | null;
  queued: readonly T[];
  position: number;
  list: { more: boolean } | null;
  /** The list has ended and waits at its first track. */
  over?: boolean;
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
 * long, so that clicking through songs costs one stream request each. Changes
 * to the queue that follow each other faster than this cost one together.
 */
const PRELOAD_AFTER = 3;
/** A list stops when this many tracks in a row cannot be played. */
const GIVE_UP_AFTER = 3;
/** Without a sound or any data for this long, in seconds, something may be wrong. */
const SILENT_FOR = 5;
/** The next track that could not be loaded ahead gets a second try this long before its turn. */
const SECOND_TRY = 15;
/** A track that broke off is loaded once more, and again only if it got this much further. */
const FURTHER = 10;
/** HTMLMediaElement.NETWORK_LOADING and HAVE_FUTURE_DATA. */
const LOADING = 2;
const CAN_PLAY = 3;
/** A list that is over waits this long for similar songs, in seconds. */
const WAIT_FOR_SIMILAR = 10;

/** A play counts (history, "recently played last", what similar songs go by) after this many seconds or half the track. */
const PLAY_COUNTS_AFTER = 30;
export const playCounts = (position: number, duration: number) => position >= Math.min(PLAY_COUNTS_AFTER, duration / 2 || PLAY_COUNTS_AFTER);

export class PlayerEngine<T extends EngineTrack> {
  /** The songs of the station or list, as they play, and the similar songs that follow the list. */
  private source: T[] = [];
  /** How many at the end of it are similar songs. */
  private similar = 0;
  /** Similar songs may follow a list. */
  private playOn = false;
  /** The request for similar songs that is on its way. */
  private asking: object | null = null;
  /** They were asked for during the current track, and there were none. */
  private asked = false;
  private none = false;
  /** Ends the wait for them. */
  private patience: ReturnType<typeof setTimeout> | null = null;
  /** The source's track that plays or played last; its length when it ran out of tracks. */
  private at = -1;
  /** The queued tracks that are still to come. */
  private ahead: T[] = [];
  /** The queued track that plays, while the source waits. */
  private detour: T | null = null;
  /** Queued tracks that have played, each with the place of the source it came after. */
  private past: { track: T; at: number }[] = [];
  /** Set while a list plays, not a station: whether it has tracks that are not here yet. No source is an empty list. */
  private list: { more: boolean } | null = { more: false };
  /** The order of a list that is shuffled. */
  private order: T[] | null = null;
  private repeat: Repeat = 'off';
  private active: AudioLike;
  private standby: AudioLike;
  private standbyFor: T | null = null; // loaded in standby
  private volume = 1;
  private crossfade = 0;
  private fading: ReturnType<typeof setInterval> | null = null;
  /** Runs after a change to the queue: more changes may follow. */
  private settling: ReturnType<typeof setTimeout> | null = null;
  private askedMore = false;
  /** Tracks that failed since a track last played, and how many times one did. */
  private failed = new Set<string>();
  private failures = 0;
  /** The current track is not in the active element: play() has to load it, and go on at this position. */
  private unloaded: { at: number } | null = null;
  /** Where the current track starts, until the browser knows the song. */
  private startAt: number | null = null;
  /** The current track has only been shown, never played. */
  private untouched = false;
  /** The list has ended, and nothing has played since. */
  private finished = false;
  private wantPlaying = false;
  private sound = false;
  /** The question why the current track is silent, and whether it failed for sure. */
  private doubt: { failed: boolean } | null = null;
  /** Runs while the current track should make a sound and does not; `silentFor` is how long. */
  private silence: ReturnType<typeof setTimeout> | null = null;
  private silentFor = SILENT_FOR;
  /** Where the current track had its second try. */
  private triedAt: number | null = null;
  /** The next track, if loading it ahead failed. */
  private missed: { track: T; tries: number; broken: boolean } | null = null;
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
      this.listen(el, 'ended', () => el === this.active && this.onEnded());
      this.listen(el, 'loadedmetadata', () => el === this.active && this.onMetadata());
      this.listen(el, 'play', () => el === this.active && this.events.onPlaying?.(true));
      // 'play' only says that it wants to; 'playing' that it does.
      this.listen(el, 'playing', () => el === this.active && this.setSound(true));
      this.listen(el, 'waiting', () => el === this.active && this.setSound(false));
      this.listen(el, 'pause', () => el === this.active && this.onPause());
      this.listen(el, 'progress', () => el === this.active && this.silence && this.watch());
      this.listen(el, 'error', () => el.error !== null && (el === this.active ? this.onError() : this.onMissed()));
    }
  }

  private listen(el: AudioLike, type: string, fn: () => void) {
    el.addEventListener(type, fn);
    this.detach.push(() => el.removeEventListener(type, fn));
  }

  get current(): T | null {
    return this.detour ?? this.source[this.at] ?? null;
  }
  /** Where the source is, also while a queued track plays. */
  get currentIndex(): number {
    return this.at;
  }
  /** The source's tracks, and the similar songs behind them. */
  get tracks(): readonly T[] {
    return this.source;
  }
  /** The tracks the user queued, without the one that plays. */
  get queued(): readonly T[] {
    return this.ahead;
  }
  /** What the source plays from here on, into its next round if there is one. */
  get following(): readonly T[] {
    const { own } = this;
    if (this.playsOn) return this.source.slice(this.at + 1);
    const rest = this.source.slice(this.at + 1, own);
    // Of a shuffled list's next round only the first is known.
    return this.loops ? [...rest, ...this.source.slice(0, this.order ? 1 : Math.min(this.at + 1, own))] : rest;
  }
  get upcoming(): readonly T[] {
    return [...this.ahead, ...this.following];
  }
  get shuffled(): boolean {
    return this.order !== null;
  }
  get state(): EngineState<T> {
    const { source, order, own, at, detour, position } = this;
    return { source: source.slice(0, own), order, similar: source.slice(own), at: Math.min(at, source.length - 1), detour, queued: this.ahead, position, list: this.list, over: this.over };
  }
  get position(): number {
    return this.unloaded?.at ?? (this.active.currentTime || 0);
  }
  get duration(): number {
    const d = this.unloaded ? NaN : this.active.duration;
    return isFinite(d) && d > 0 ? d : (this.current?.duration_seconds ?? 0);
  }
  get playing(): boolean {
    return this.wantPlaying;
  }
  /** Whether the current track makes a sound right now. */
  get sounding(): boolean {
    return this.sound && !this.active.paused;
  }

  /** Whether a list has played all that is here, and more of it or similar songs are to come. */
  get waiting(): boolean {
    return this.ranOut && (!!this.list?.more || this.playsOn);
  }
  /** Whether the list is behind it, and similar songs play. */
  get beyond(): boolean {
    return this.similar > 0 && this.at >= this.own;
  }
  /** Whether similar songs were asked for in this track, and there are none. */
  get dry(): boolean {
    return this.none;
  }
  /** How many tracks of the source are the station's or the list's own. */
  private get own(): number {
    return this.source.length - this.similar;
  }
  /** Whether similar songs follow. "Repeat one" keeps to those that play already. */
  private get playsOn(): boolean {
    return this.playOn && !!this.list && !this.list.more && this.source.length > 0 && (this.repeat === 'off' || (this.repeat === 'one' && this.at >= this.own));
  }
  /** Whether a list has ended and waits at its first track, to start again. */
  get over(): boolean {
    return this.finished && this.at === 0 && !this.detour && this.position === 0;
  }
  private get ranOut(): boolean {
    return !this.detour && this.at >= this.source.length;
  }
  /** Whether the first track of the list follows on its last. */
  private get loops(): boolean {
    return this.repeat === 'all' && !!this.list && !this.list.more && this.own > 0;
  }
  /** The track after the current one, as far as it is known. */
  private get upNext(): T | undefined {
    return this.ahead[0] ?? this.source[this.after];
  }
  /** The place in the source after this one. */
  private get after(): number {
    if (this.at + 1 < this.own) return this.at + 1;
    if (this.loops) return 0;
    return this.list && !this.playsOn ? this.source.length : this.at + 1;
  }
  /** Whether the list ends after the current track. */
  private get ends(): boolean {
    if (!this.list || this.list.more || this.loops || this.ahead.length || this.at + 1 < this.own) return false;
    return !this.playsOn || (this.none && this.at + 1 >= this.source.length);
  }

  /**
   * Replaces the source and starts at index; queued tracks stay. With `list`
   * the tracks are a list: `more` says whether add() brings more of it, and
   * `shuffled` mixes all of it. Without, they are a station.
   */
  load(tracks: T[], index = 0, autoplay = true, list: { more: boolean; shuffled?: boolean } | null = null) {
    this.stopFade();
    this.leave('replaced');
    this.dropRequest();
    this.similar = 0;
    this.finished = false;
    // It was queued into an empty player and never had its turn.
    if (this.detour && this.untouched) this.ahead.unshift(this.detour);
    this.order = list?.shuffled ? [...tracks] : null;
    this.source = list?.shuffled ? shuffled(tracks) : [...tracks];
    this.list = list && { more: list.more };
    this.at = index;
    this.detour = null;
    this.past = [];
    this.askedMore = false;
    this.failed.clear();
    this.failures = 0;
    this.standbyFor = null;
    this.standby.src = '';
    const track = this.source[index];
    if (track) this.begin(track, autoplay);
    else this.runOut(autoplay);
  }

  /** Shows a stored queue, paused. Nothing is asked of the server until play(). */
  restore(state: EngineState<T>) {
    this.stopFade();
    this.dropRequest();
    this.source = [...state.source, ...(state.similar ?? [])];
    this.similar = state.similar?.length ?? 0;
    this.order = state.order && [...state.order];
    this.list = state.list && { more: state.list.more };
    this.at = state.at;
    this.detour = state.detour;
    this.ahead = [...state.queued];
    this.past = [];
    this.finished = !!state.over;
    if (!this.playOn) this.dropSimilar();
    this.show(state.position);
  }

  /**
   * Adds the next tracks of a list to the end, or mixed into what is to come
   * when it is shuffled. When loading them failed, `more` stays true: that is
   * tried again at the next track, or when the user presses play at the end of
   * what is loaded.
   */
  add(tracks: T[], more: boolean) {
    const waiting = this.waiting;
    if (this.order) {
      this.order.push(...tracks);
      this.source = [...this.source.slice(0, this.at + 1), ...interleaved(this.source.slice(this.at + 1), shuffled(tracks))];
    } else {
      this.source.push(...tracks);
    }
    this.list = { more };
    this.askedMore = false;
    if (!waiting) {
      this.grown();
      return;
    }
    const next = this.source[this.at];
    if (next) {
      this.begin(next, this.wantPlaying);
    } else if (more) {
      this.pause();
    } else {
      this.at = this.source.length - 1;
      this.go(this.wantPlaying);
    }
  }

  /**
   * Adds a station's next page to the end, without the tracks still to come
   * and the last RECENT_SKIP played. When that leaves nothing, the station is
   * small and plays again. Tracks that failed wait until another one plays,
   * so a station that cannot play at all ends instead of asking forever.
   */
  append(tracks: T[]) {
    const page = [...new Map(tracks.filter((t) => !this.failed.has(t.id)).map((t) => [t.id, t])).values()];
    const before = this.heard();
    const line = [...before, ...(this.current ? [this.current] : []), ...this.ahead, ...this.source.slice(this.at + 1)];
    const skip = new Set(line.slice(Math.max(0, before.length - RECENT_SKIP)).map((t) => t.id));
    const fresh = page.filter((t) => !skip.has(t.id));
    const waiting = this.ranOut;
    this.source.push(...(fresh.length ? fresh : this.again(page, line)));
    this.askedMore = false;
    const next = waiting && this.source[this.at];
    if (next) this.begin(next, this.wantPlaying);
    else this.grown();
  }

  /** The source has more tracks, and the next one may have been missing. */
  private grown() {
    this.preloadNext();
    this.events.onChange?.();
  }

  /** What played before the current track, queued ones included. */
  private heard(): T[] {
    const out: T[] = [];
    const queuedAfter = (at: number) => out.push(...this.past.filter((p) => p.at === at).map((p) => p.track));
    queuedAfter(-1);
    this.source.slice(0, this.detour ? this.at + 1 : this.at).forEach((t, i) => {
      out.push(t);
      queuedAfter(i);
    });
    return out;
  }

  /** Queues a track behind the ones queued before, or in front of them. In an empty player it waits for play(). */
  enqueue(tracks: T[], first = false) {
    this.ahead = first ? [...tracks, ...this.ahead] : [...this.ahead, ...tracks];
    if (this.current) this.changed();
    else this.go(this.wantPlaying);
  }

  /** Takes a queued track out. */
  dequeue(track: T) {
    this.ahead = this.ahead.filter((t) => t !== track);
    this.changed();
  }

  /** Puts a queued track at this place among the queued ones. */
  move(track: T, to: number) {
    if (!this.ahead.includes(track)) return; // it plays by now
    const others = this.ahead.filter((t) => t !== track);
    others.splice(to, 0, track);
    this.ahead = others;
    this.changed();
  }

  /** Takes every queued track out. */
  clear() {
    this.ahead = [];
    this.changed();
  }

  /**
   * Goes on with a station from the current track, which plays on without a
   * break and is the first of it. Queued tracks stay.
   */
  continueWith(tracks: T[]) {
    const track = this.current;
    if (!track) return;
    this.dropRequest();
    this.similar = 0;
    this.source = [track, ...tracks];
    this.at = 0;
    this.detour = null;
    this.past = [];
    this.order = null;
    this.list = null;
    this.askedMore = false;
    this.play();
    this.checkMore();
    this.changed();
  }

  /** Whether similar songs follow a list. Switched off, one that plays is the last. */
  setPlayOn(on: boolean) {
    if (on === this.playOn) return;
    const waiting = this.waiting && !this.list?.more;
    this.playOn = on;
    this.asked = this.none = false;
    if (!on) {
      this.dropRequest();
      this.dropSimilar();
    }
    if (waiting) this.finish();
    else if (this.source.length) this.changed();
  }

  /** Takes away the similar songs that are still to come. */
  private dropSimilar() {
    const { own } = this;
    this.source = this.source.slice(0, Math.max(own, this.at + 1));
    this.similar = this.source.length - own;
  }

  /** Asks for similar songs, in time so that the first one can be loaded and fade in. */
  private askInTime() {
    // A song that goes on from a stored position tells it before it makes a sound.
    if (!this.playsOn || this.asked || !this.sounding) return;
    const left = this.source.length - this.at - 1;
    const last = !left && !this.ahead.length && playCounts(this.position, this.duration);
    if (this.at >= this.own ? left <= LOOKAHEAD : last) this.ask();
  }

  private ask() {
    if (this.asking) return;
    const request = (this.asking = {});
    this.asked = true;
    this.events.onNeedSimilar?.((tracks) => this.asking === request && this.answer(tracks));
  }

  private answer(tracks: T[] | null) {
    this.dropRequest();
    const { waiting } = this;
    const known = new Set([...this.source, ...this.ahead, ...(this.detour ? [this.detour] : [])].map((t) => t.id));
    const fresh = (tracks ?? []).filter((t) => !known.has(t.id) && known.add(t.id));
    this.none = !!tracks && !fresh.length;
    this.source.push(...fresh);
    this.similar += fresh.length;
    const next = waiting && this.source[this.at];
    if (next) this.begin(next, this.wantPlaying);
    else if (waiting) this.finish(!tracks);
    else this.grown();
  }

  /** The list is over and nothing is here yet. It does not wait for long: music that starts by itself much later is a surprise. */
  private waitForSimilar() {
    if (this.patience) clearTimeout(this.patience);
    this.patience = setTimeout(() => this.waiting && this.answer(null), WAIT_FOR_SIMILAR * 1000);
    this.ask();
  }

  /** An answer to it is no longer wanted. */
  private dropRequest() {
    this.asking = null;
    if (this.patience) clearTimeout(this.patience);
    this.patience = null;
  }

  /** Mixes what is to come of a list, or puts it back in the list's order after the current track. */
  shuffle(on: boolean) {
    if (!this.list || on === this.shuffled) return;
    const { own } = this;
    const similar = this.source.slice(own);
    if (on) {
      this.order = this.source.slice(0, own);
      this.source = [...this.source.slice(0, Math.min(this.at + 1, own)), ...shuffled(this.source.slice(this.at + 1, own)), ...similar];
    } else {
      const at = this.at < own ? this.order!.indexOf(this.source[this.at]) : this.at;
      // Going back leads through the list, and to the queued tracks since its last one.
      this.past = this.past.filter((p) => p.at === this.at).map((p) => ({ ...p, at }));
      this.source = [...this.order!, ...similar];
      this.order = null;
      this.at = at;
    }
    this.changed();
  }

  /** `all` is for lists only; a station goes on by itself. */
  setRepeat(repeat: Repeat) {
    const waiting = this.waiting && !this.list?.more;
    this.repeat = repeat;
    // The list starts again instead of the similar songs.
    if (waiting && this.loops) this.go(this.wantPlaying);
    else this.changed();
  }

  /**
   * One more round of a small station: each time the first track of the page
   * that enough others were queued after. One always is: of n tracks, the one
   * queued longest ago has at least n - 1 after it.
   */
  private again(page: T[], line: readonly T[]): T[] {
    const others = Math.min(RECENT_SKIP, page.length - 1);
    const last = new Map(line.map((t, i) => [t.id, i]));
    const left = [...page];
    const round: T[] = [];
    while (left.length) {
      const at = line.length + round.length;
      const i = left.findIndex((t) => at - (last.get(t.id) ?? -Infinity) > others);
      const [track] = left.splice(Math.max(0, i), 1);
      last.set(track.id, at);
      round.push(track);
    }
    return round;
  }

  /**
   * Drops a track (e.g. banned), wherever it is still to come, and in a list
   * also where it was: a list can start again. Removing the current one skips
   * it. `only`: those of this song that it is about, such as a station's own.
   */
  remove(id: string, only: (track: T) => boolean = () => true) {
    const gone = (t: T) => t.id === id && only(t);
    const current = !!this.current && gone(this.current);
    const stays = (t: T, i: number) => !gone(t) || (!this.list && i < this.at);
    const keep = this.source.filter(stays);
    const queued = this.ahead.filter((t) => !gone(t));
    if (!current && keep.length === this.source.length && queued.length === this.ahead.length) return;
    if (current) this.leave('removed');
    const place = (at: number) => this.source.slice(0, at + 1).filter(stays).length - 1;
    this.past = this.past.filter((p) => !gone(p.track)).map((p) => ({ ...p, at: place(p.at) }));
    const own = this.source.slice(0, this.own).filter(stays).length;
    const { waiting, beyond } = this;
    this.at = this.ranOut ? keep.length : place(this.at);
    this.source = keep;
    this.similar = keep.length - own;
    this.order = this.order && this.order.filter((t) => !gone(t));
    this.ahead = queued;
    if (!current) {
      if (waiting && !this.waiting) this.finish(); // nothing is left to go on from
      else this.changed();
      return;
    }
    this.detour = null;
    if (beyond && !this.ahead.length && !this.loops && this.at + 1 < keep.length) {
      this.at++; // also with "repeat one", which would not go there from the list
      this.begin(keep[this.at], this.wantPlaying);
      return;
    }
    this.go(this.wantPlaying);
  }

  play() {
    if (this.waiting) {
      this.wantPlaying = true;
      this.events.onPlaying?.(true);
      if (this.list?.more) this.events.onNeedMore?.();
      else this.waitForSimilar();
      return;
    }
    if (!this.current) return;
    this.untouched = false;
    this.finished = false;
    const { unloaded } = this;
    if (unloaded) {
      this.failed.clear();
      this.failures = 0;
      this.put(this.current, unloaded.at);
    }
    this.wantPlaying = true;
    void Promise.resolve(this.active.play()).catch((e) => this.handlePlayError(e));
    this.events.onPlaying?.(true);
    this.watch();
    if (unloaded) this.goOn();
  }

  pause() {
    this.wantPlaying = false;
    this.trust();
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

  /**
   * Back to the track before, or to the start of this one when it has played
   * for a while. A queued track that is left this way is the next one again.
   */
  previous() {
    const before = this.detour ? this.at : this.at - 1; // where the source was
    const queued = this.past.at(-1)?.at === before;
    if (this.current && (this.position > RESTART_AFTER || (!queued && before < 0))) {
      this.seek(0);
      return;
    }
    if (!queued && before < 0) return;
    this.stopFade();
    this.leave('previous');
    if (this.detour) this.ahead.unshift(this.detour);
    this.at = before;
    this.detour = queued ? this.past.pop()!.track : null;
    this.begin(this.current!, this.wantPlaying);
  }

  seek(seconds: number) {
    const to = Math.max(0, Math.min(seconds, this.duration || seconds));
    this.startAt = null;
    if (this.unloaded) {
      this.unloaded = { at: to };
      this.events.onTime?.(to, this.duration);
    } else {
      this.active.currentTime = to;
    }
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
    this.dropRequest();
    if (this.settling) clearTimeout(this.settling);
    this.leave('stopped');
    this.active.pause();
    this.standby.pause();
    this.detach.forEach((d) => d());
    // A song that is still loading would go on with it.
    this.active.src = this.standby.src = '';
  }

  private handlePlayError(e: unknown) {
    // Autoplay blocked: the user must press play.
    if (e instanceof DOMException && e.name === 'NotAllowedError') {
      this.wantPlaying = false;
      this.events.onPlaying?.(false);
    }
  }

  /** Goes on with what comes next. */
  private go(autoplay: boolean) {
    if (this.ends) {
      this.finish();
      return;
    }
    const next = this.step();
    if (next) this.begin(next, autoplay);
    else this.runOut(autoplay);
  }

  /** Makes what comes next the current track, and returns it: a queued one, or else the source's next. */
  private step(): T | undefined {
    if (this.detour) this.past.push({ track: this.detour, at: this.at });
    this.detour = this.ahead[0] ?? null;
    if (this.detour) {
      const { id } = this.detour;
      this.ahead = this.ahead.slice(1);
      this.at = Math.min(this.at, this.source.length - 1);
      // A station brings its songs back by itself, so this one has had its turn. Similar songs are like a station.
      const own = this.list ? this.own : 0;
      const had = this.source.length;
      this.source = this.source.filter((t, i) => i <= this.at || i < own || t.id !== id);
      if (this.list) this.similar -= had - this.source.length;
      return this.detour;
    }
    const n = this.after;
    if (n <= this.at) this.newRound();
    this.at = n;
    return this.source[n];
  }

  /** The list starts again: without the queued tracks and the similar songs, and in a new order when it is shuffled. */
  private newRound() {
    this.past = [];
    this.dropRequest();
    this.source = this.source.slice(0, this.own);
    this.similar = 0;
    if (this.order) this.source = [...this.source.slice(0, 1), ...shuffled(this.source.slice(1))];
  }

  /** Plays or shows the current track from its start. */
  private begin(track: T, autoplay: boolean) {
    if (this.unloaded && !autoplay) {
      this.show(0); // still nothing the user wants to hear
      return;
    }
    const missed = this.missed?.track === track && this.standbyFor !== track ? this.missed : null;
    this.missed = null;
    this.triedAt = missed && 0;
    if (missed?.broken && autoplay) {
      this.unloaded = null;
      this.standbyFor = null;
      this.wantPlaying = true;
      this.events.onTrack?.(track, this.at);
      this.passOver(track);
      return;
    }
    if (this.standbyFor === track) {
      this.unloaded = null;
      this.startAt = null;
      this.swap();
      this.active.volume = this.volume;
    } else {
      this.put(track, 0);
    }
    this.standbyFor = null;
    this.asked = this.none = false;
    this.untouched = !autoplay;
    this.events.onTrack?.(track, this.at);
    if (autoplay) this.play();
    this.goOn();
    this.events.onChange?.();
  }

  /** Shows the current track paused at this position; play() loads it. */
  private show(position: number) {
    this.wantPlaying = false;
    this.trust(true);
    this.unloaded = { at: position };
    this.untouched = position === 0;
    this.standbyFor = null;
    this.asked = this.none = false;
    if (this.current) this.events.onTrack?.(this.current, this.at);
    this.events.onTime?.(position, this.duration);
    this.events.onChange?.();
  }

  /** Loads a track into the active element, to start at this position. */
  private put(track: T, position: number) {
    this.trust(true);
    this.unloaded = null;
    this.active.pause();
    this.active.src = this.urlFor(track);
    this.active.currentTime = position;
    this.active.volume = this.volume;
    // Not every browser keeps a position it was given before it knows the song.
    this.startAt = position || null;
  }

  private onMetadata() {
    if (this.startAt !== null && Math.abs(this.active.currentTime - this.startAt) > 1) this.active.currentTime = this.startAt;
    this.startAt = null;
  }

  /** Gets what follows ready. */
  private goOn() {
    this.preloadNext();
    this.checkMore();
  }

  /** The source has no track to go on with now. */
  private runOut(autoplay: boolean) {
    if (this.list && !this.list.more && !this.playsOn) {
      this.finish();
      return;
    }
    this.at = this.source.length;
    this.wantPlaying = autoplay;
    if (this.list) {
      this.active.pause();
      this.events.onPlaying?.(autoplay);
    }
    if (this.list && !this.list.more) this.waitForSimilar();
    else this.events.onNeedMore?.();
    this.events.onChange?.();
  }

  /** The list is over: back to its first track, which waits for play(). `failed`: similar songs could not be had. */
  private finish(failed = false) {
    const similarEnded = this.beyond && this.playsOn;
    this.wantPlaying = false;
    this.standbyFor = null;
    this.detour = null;
    this.newRound();
    const [first] = this.source;
    this.at = first ? 0 : -1;
    this.finished = true;
    if (first) {
      this.begin(first, false);
    } else {
      this.unloaded = null;
      this.active.pause();
      this.events.onChange?.();
      if (this.failures) this.events.onGiveUp?.();
    }
    this.events.onPlaying?.(false);
    if (similarEnded) this.events.onNoMoreSimilar?.(failed);
  }

  private swap() {
    [this.active, this.standby] = [this.standby, this.active];
    this.standby.pause();
  }

  private advance(reason: EndReason) {
    if (this.ranOut) return;
    this.leave(reason);
    this.go(this.wantPlaying);
  }

  private onPause() {
    this.setSound(false);
    // The event comes after the fact: a song that was put in since may play by now.
    if (this.active.paused && !this.fading) this.events.onPlaying?.(false);
    this.recheck();
  }

  /**
   * The browser can pause the song by itself: when it keeps the page to come
   * back to, or when a headset is unplugged. Then the player is paused, as if
   * the user had done it, so that one press on Play goes on. Not every browser
   * tells it with an event.
   */
  recheck() {
    const { active } = this;
    if (this.wantPlaying && this.current && !this.unloaded && active.paused && !active.ended) this.pause();
  }

  private onEnded() {
    const track = this.current;
    if (this.repeat !== 'one' || !track) {
      this.advance('finished');
      return;
    }
    this.leave('finished');
    this.active.currentTime = 0;
    this.events.onTrack?.(track, this.at);
    this.play();
  }

  private onError() {
    const track = this.current;
    if (!track || this.unloaded) return;
    if (!this.events.onTrouble) {
      this.passOver(track);
      return;
    }
    this.setSound(false);
    this.askWhy(track, true);
  }

  /** The next track could not be loaded ahead. It is tried again, unless the server says that it cannot play it. */
  private onMissed() {
    const track = this.standbyFor;
    if (!track) return; // it was emptied
    this.standbyFor = null;
    const tries = this.missed?.track === track ? this.missed.tries + 1 : 1;
    const missed = { track, tries, broken: false };
    this.missed = missed;
    void this.events.onTrouble?.(track).then((why) => {
      missed.broken = why === 'broken';
    });
  }

  /** Finds out why the current track is silent. `failed`: it will not go on by itself. */
  private askWhy(track: T, failed: boolean) {
    if (this.doubt) {
      this.doubt.failed ||= failed;
      return;
    }
    const doubt = (this.doubt = { failed });
    void this.events.onTrouble!(track).then((why) => {
      if (this.doubt !== doubt) return;
      this.doubt = null;
      if (why === 'broken') this.passOver(track);
      else if (why === 'away' || (doubt.failed && !this.wantPlaying)) this.stopHere();
      else this.tryAgain(track, doubt.failed);
    });
  }

  /** The server has the track, so what broke may be whole again. */
  private tryAgain(track: T, failed: boolean) {
    const at = this.startAt ?? this.position;
    if (!failed && this.silentFor === SILENT_FOR) {
      // It may only be slow.
    } else if (!failed || this.triedAt === null || at > this.triedAt + FURTHER) {
      this.triedAt = at;
      this.put(track, at);
      this.play();
    } else {
      this.passOver(track);
      return;
    }
    this.silentFor *= 2;
    this.watch();
  }

  /** The server is away: other tracks would fail too, so this one waits at its place for play(). */
  private stopHere() {
    const at = this.startAt ?? this.position;
    const wanted = this.wantPlaying;
    this.leave('stopped');
    this.pause();
    this.unloaded = { at };
    this.active.src = ''; // the browser would go on asking for the rest
    this.events.onTime?.(at, this.duration);
    if (wanted) this.events.onAway?.();
  }

  /** While the current track should make a sound and does not. Browsers try on for long without an error. */
  private watch() {
    if (this.silence) clearTimeout(this.silence);
    this.silence = null;
    if (!this.events.onTrouble || !this.wantPlaying || this.sound || this.unloaded || !this.current) return;
    this.silence = setTimeout(() => {
      this.silence = null;
      if (this.wantPlaying && !this.sound && this.current) this.askWhy(this.current, false);
    }, this.silentFor * 1000);
  }

  /** Ends the watch and the question. An error still needs its answer, unless the track is `gone`. */
  private trust(gone = false) {
    if (this.silence) clearTimeout(this.silence);
    this.silence = null;
    if (gone || !this.doubt?.failed) this.doubt = null;
  }

  /** The current track cannot be played. */
  private passOver(track: T) {
    const tried = this.failures > 0;
    this.failed.add(track.id);
    this.failures++;
    this.events.onError?.(track, new Error('playback error'));
    if (this.list && (!this.wantPlaying || this.failures >= GIVE_UP_AFTER)) {
      this.leave('stopped');
      this.pause();
      this.unloaded = { at: 0 };
      if (tried) this.events.onGiveUp?.();
      return;
    }
    this.advance('stopped');
  }

  private leave(reason: EndReason) {
    this.sound = false;
    this.silentFor = SILENT_FOR;
    this.trust(true);
    if (this.current) this.events.onEnd?.(reason);
  }

  private setSound(on: boolean) {
    this.sound = on;
    this.events.onSound?.(on);
    if (on) {
      this.silentFor = SILENT_FOR;
      this.trust();
    } else {
      this.watch();
    }
  }

  /**
   * The queue changed, so another track may be next. That one is loaded at
   * once, unless there was a change just before: then when they are over.
   */
  private changed() {
    if (this.settling) clearTimeout(this.settling);
    else this.preloadNext();
    this.settling = setTimeout(() => {
      this.settling = null;
      this.preloadNext();
    }, PRELOAD_AFTER * 1000);
    this.events.onChange?.();
  }

  /** `now`: also when a list's track has only just started. */
  private preloadNext(now = false) {
    const next = this.upNext;
    if (!next || !this.current || this.standbyFor === next || this.fading || this.unloaded) return;
    if (this.list && !now && this.position < PRELOAD_AFTER) return;
    const { missed } = this;
    if (missed?.track === next && (missed.broken || missed.tries > 1 || this.duration - this.position > this.crossfade + SECOND_TRY)) return;
    this.standby.pause();
    this.standby.src = this.urlFor(next);
    this.standby.load();
    this.standbyFor = next;
  }

  private checkMore() {
    if (this.list && !this.list.more) return;
    if (!this.askedMore && this.source.length - this.at - 1 <= LOOKAHEAD) {
      this.askedMore = true;
      this.events.onNeedMore?.();
    }
  }

  private onTimeUpdate() {
    const pos = this.position;
    const dur = this.duration;
    if (pos > 0) {
      this.failed.clear();
      this.failures = 0;
    }
    this.events.onTime?.(pos, dur);
    if (!this.settling) this.preloadNext();
    this.askInTime();
    if (this.crossfade > 0 && this.repeat !== 'one' && !this.fading && dur > 0 && this.wantPlaying) {
      if (dur - pos <= this.crossfade && this.upNext && dur > this.crossfade * 2) {
        this.preloadNext(true);
        if (this.canFade) this.startFade();
      }
    }
  }

  /** Whether the next track is there, as far as the browser says. One that it does not load ahead may start late. */
  private get canFade(): boolean {
    const { networkState, readyState = CAN_PLAY } = this.standby;
    return this.standbyFor === this.upNext && !(networkState === LOADING && readyState < CAN_PLAY);
  }

  private startFade() {
    const from = this.active;
    const to = this.standby;
    const steps = Math.max(1, Math.round((this.crossfade * 1000) / RAMP_STEP_MS));
    let step = 0;
    to.volume = 0;
    void Promise.resolve(to.play()).catch((e) => this.handlePlayError(e));
    this.leave('finished');
    // The incoming track is now the current one.
    const track = this.step()!;
    [this.active, this.standby] = [to, from];
    this.standbyFor = null;
    this.startAt = null;
    this.asked = this.none = false;
    this.events.onTrack?.(track, this.at);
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
    this.events.onChange?.();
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
