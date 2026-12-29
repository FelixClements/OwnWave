import { Fragment, memo, useEffect, useRef, useState, type ReactNode } from 'react';
import { Link } from 'react-router-dom';
import clsx from 'clsx';
import { Ban, EyeOff, Heart, Sparkle } from 'lucide-react';
import type { CreditedArtist, PersonalPlaylist, Playlist, QueueTrack, Station, Track } from '@/api/types';
import { FALLBACK, imageColor, nameColor, rgb, type Rgb } from '@/lib/color';
import { formatDuration, plural } from '@/lib/format';
import { useGenreNames } from '@/lib/queries';
import { useCardWindow } from '@/lib/row-window';
import { coverUrl, usePlayer } from '@/player/PlayerProvider';
import type { PlayerSong, Source } from '@/player/source';
import { HOLDABLE, MenuButton, useMenuPress, useSongMenu, type MenuAnchor } from './song-menu';
import { Art, Equalizer, ErrorText, IconButton, PlayButton } from './ui';

export const stationCover = (id: string) => `/api/stations/${encodeURIComponent(id)}/cover`;

export const artistCover = (id: string) => `/api/artists/${encodeURIComponent(id)}/cover`;

/** The playlist's Spotify cover, once a sync has downloaded it. */
export const playlistCover = (p: Pick<Playlist, 'id' | 'has_cover'>) =>
  p.has_cover ? `/api/playlists/${encodeURIComponent(p.id)}/cover` : undefined;

/**
 * The cover of a personal playlist: that of its first song that has one. A
 * browser keeps it, also that there is none, so each version has its own.
 */
export const personalPlaylistCover = (p: Pick<PersonalPlaylist, 'id'> & { song_count?: number; version?: string }) =>
  p.song_count && p.version ? `/api/personal-playlists/${encodeURIComponent(p.id)}/cover?v=${encodeURIComponent(p.version)}` : undefined;

export const releaseCover = (id: string) => `/api/releases/${encodeURIComponent(id)}/cover`;

const TEXT_LINK =
  'rounded-sm hover:text-ink hover:underline focus-visible:text-ink focus-visible:underline focus-visible:outline focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-accent';

/**
 * A song's artists, each name a link to their page. `text` is the credit as
 * written, shown while the song's artists are not known yet.
 */
export function ArtistLinks({ artists, text, onNavigate }: { artists?: CreditedArtist[]; text?: string | null; onNavigate?: () => void }) {
  if (!artists?.length) return <>{text || 'Unknown artist'}</>;
  return (
    <>
      {artists.map((a, i) => (
        <Fragment key={a.id}>
          {i > 0 && ', '}
          <Link to={`/artist/${a.id}`} onClick={onNavigate} className={TEXT_LINK}>
            {a.name}
          </Link>
        </Fragment>
      ))}
    </>
  );
}

/** The name of the release a song is on, as a link to its page. A song can have the name only. */
export function ReleaseLink({ song, onNavigate }: { song: Pick<Track, 'album' | 'release_id'>; onNavigate?: () => void }) {
  if (!song.album || !song.release_id) return <>{song.album}</>;
  return (
    <Link to={`/release/${song.release_id}`} onClick={onNavigate} className={TEXT_LINK}>
      {song.album}
    </Link>
  );
}

/** Marks a song that is there because it sounds like the others. */
export const SimilarMark = () => (
  <span title="Similar song" className="shrink-0">
    <Sparkle className="h-3.5 w-3.5" aria-hidden />
    <span className="sr-only">Similar song by </span>
  </span>
);

type Origin = Pick<Station, 'artist' | 'song' | 'personal_playlist' | 'made_for_you'>;
/** What a station that OwnWave made for the user or that started from one thing is, or null for another one. */
export const startedFrom = (s: Origin) =>
  s.made_for_you ? 'Made for you' : s.artist ? 'Artist station' : s.song ? 'Song station' : s.personal_playlist ? 'Playlist station' : null;

/** "Techno, House", "All genres", or what it started from, as in "Artist station". */
export function useStationGenreLabel() {
  const name = useGenreNames();
  return (s: Pick<Station, 'genres'> & Origin) => startedFrom(s) ?? (s.genres.length ? s.genres.map(name).join(', ') : 'All genres');
}

export type CardProps = {
  to: string;
  art: ReactNode;
  title: string;
  subtitle: ReactNode;
  /** It is what plays, also while it is paused. */
  active: boolean;
  playing: boolean;
  /** What the button plays, as in "Play Techno". */
  playLabel: string;
  onPlay?: () => void;
  /** Why it does not play. It takes the place of the subtitle. */
  error?: unknown;
};

export const pauseLabel = (playLabel: string) => playLabel.replace(/^Play/, 'Pause');

/**
 * Square card that opens its page wherever it is pressed, with a play button
 * of its own: under the pointer, or always on a touch screen. Without
 * `onPlay` there is nothing to play, and no button.
 */
export function Card({ to, art, title, subtitle, active, playing, playLabel, onPlay, error }: CardProps) {
  return (
    <div className="group relative flex flex-col gap-3 rounded-lg bg-card/0 p-3 transition focus-within:bg-card hover:bg-card">
      {art}
      <div className="min-w-0">
        {/* The link lies over the whole card, and the play button over the link. */}
        <Link
          to={to}
          className={clsx(
            'block truncate font-semibold after:absolute after:inset-0 after:rounded-lg focus-visible:outline-none focus-visible:after:outline focus-visible:after:outline-2 focus-visible:after:outline-accent',
            active && 'text-accent',
          )}
        >
          {title}
        </Link>
        <div data-about className={clsx('text-[13px] text-muted', !error && 'line-clamp-2')}>
          {error ? <ErrorText error={error} /> : subtitle}
        </div>
      </div>
      {/* As high as the artwork, which is square. */}
      {onPlay && (
        <div className="pointer-events-none absolute inset-x-3 top-3 aspect-square">
          <PlayButton
            size="md"
            playing={playing}
            label={playing ? pauseLabel(playLabel) : playLabel}
            onClick={onPlay}
            className={clsx(
              'pointer-events-auto absolute bottom-2 right-2 duration-200',
              playing
                ? 'translate-y-0 opacity-100'
                : 'translate-y-2 opacity-0 focus-visible:translate-y-0 focus-visible:opacity-100 group-focus-within:translate-y-0 group-focus-within:opacity-100 group-hover:translate-y-0 group-hover:opacity-100 [@media(hover:none)]:translate-y-0 [@media(hover:none)]:opacity-100',
            )}
          />
        </div>
      )}
    </div>
  );
}

/** Whether a station plays, and a button's press on it. */
export function useStationPlay({ id, name }: Pick<Station, 'id' | 'name'>) {
  const player = usePlayer();
  const active = player.station?.id === id;
  return { active, playing: active && player.playing, onPlay: () => (active ? player.toggle() : void player.playStation({ id, name })) };
}

export function StationCard({ station, subtitle }: { station: Station; subtitle?: string }) {
  const label = useStationGenreLabel();
  return (
    <Card
      to={`/station/${station.id}`}
      art={<Art src={stationCover(station.id)} name={station.name} className="aspect-square w-full shadow-lift" />}
      title={station.name}
      subtitle={subtitle ?? `${label(station)} · ${plural(station.track_count, 'track')}`}
      playLabel={`Play ${station.name}`}
      {...useStationPlay(station)}
    />
  );
}

// The sidebar comes with md and takes more room than the window has gained.
const CARD_GRID = '-mx-3 grid grid-cols-2 gap-1 sm:grid-cols-3 lg:grid-cols-4 xl:grid-cols-5 2xl:grid-cols-6';

/** Responsive grid of cards. */
export function CardGrid({ children, className }: { children: ReactNode; className?: string }) {
  return <div className={clsx(CARD_GRID, className)}>{children}</div>;
}

/** The same for a list that can have thousands. Only the cards near the screen are drawn, and so only their covers are loaded. */
export function LongCardGrid<T extends { id: string }>({ label, items, card }: { label: string; items: readonly T[]; card: (item: T) => ReactNode }) {
  const list = useRef<HTMLUListElement>(null);
  const { first, end, style } = useCardWindow(list, items.length);
  /** The focus is on a card, as far as we know. */
  const focused = useRef(false);
  // A card that goes, because the list has changed or was scrolled away, must not take the focus to the top of the page.
  useEffect(() => {
    if (focused.current && document.activeElement === document.body) list.current?.focus({ preventScroll: true });
  });
  return (
    <ul
      ref={list}
      aria-label={label}
      tabIndex={-1}
      style={style}
      onFocus={(e) => (focused.current = e.target !== e.currentTarget)}
      onBlur={() => (focused.current = false)}
      // Room for two lines under each name, so that all cards have the same height.
      className={clsx(CARD_GRID, 'outline-none [&_[data-about]]:h-10')}
    >
      {items.slice(first, end).map((item, i) => (
        <li key={item.id} aria-setsize={items.length} aria-posinset={first + i + 1} className="min-w-0">
          {card(item)}
        </li>
      ))}
    </ul>
  );
}

export function Section({ title, action, children }: { title: string; action?: ReactNode; children: ReactNode }) {
  return (
    <section className="mb-10" aria-label={title}>
      <div className="mb-3 flex items-end justify-between gap-4">
        <h2 className="text-2xl font-bold tracking-tight">{title}</h2>
        {action}
      </div>
      {children}
    </section>
  );
}

/** Colour sampled from artwork, for hero gradients. */
export function useArtColor(src: string | undefined, name: string): Rgb {
  const [c, setC] = useState<Rgb>(() => nameColor(name));
  useEffect(() => {
    let live = true;
    if (src) void imageColor(src).then((col) => live && setC(col === FALLBACK ? nameColor(name) : col));
    return () => {
      live = false;
    };
  }, [src, name]);
  return c;
}

/** Big page header with artwork and a gradient taken from it. */
export function HeroHeader({ color, art, kind, title, meta }: { color: Rgb; art: ReactNode; kind: string; title: string; meta?: ReactNode }) {
  return (
    <header
      className="-mx-4 -mt-16 px-4 pb-6 pt-24 md:-mx-8 md:px-8"
      style={{ backgroundImage: `linear-gradient(to bottom, ${rgb(color)}, ${rgb(color, 0.35)} 70%, transparent)` }}
    >
      <div className="flex flex-col items-center gap-6 sm:flex-row sm:items-end">
        <div className="w-44 shrink-0 shadow-[0_8px_40px_rgba(0,0,0,.6)] sm:w-56">{art}</div>
        <div className="min-w-0 max-w-full text-center sm:text-left">
          <div className="text-[13px] font-semibold">{kind}</div>
          <h1 className="mt-1 break-words text-4xl font-black leading-tight tracking-tight sm:text-5xl lg:text-6xl">{title}</h1>
          {meta && <div className="mt-3 break-words text-sm text-ink/80">{meta}</div>}
        </div>
      </div>
    </header>
  );
}

/** Area under a hero: continues its colour faintly. */
export function HeroBody({ color, children }: { color: Rgb; children: ReactNode }) {
  return (
    <div className="-mx-4 px-4 md:-mx-8 md:px-8" style={{ backgroundImage: `linear-gradient(to bottom, ${rgb(color, 0.18)}, transparent 240px)` }}>
      {children}
    </div>
  );
}

type StationTrack = Track & Pick<QueueTrack, 'similar'>;
/** What the buttons of a row do. */
type TrackActions = { onLike: (t: StationTrack) => void; onBan: (t: StationTrack) => void; onHide: (t: StationTrack) => void; onMenu: (t: StationTrack, anchor: MenuAnchor) => void };

const TrackRow = memo(function TrackRow({
  track: t,
  n,
  mark,
  liked,
  hides,
  onLike,
  onBan,
  onHide,
  onMenu,
}: TrackActions & { track: StationTrack; n: number; mark?: 'playing' | 'paused'; liked: boolean; hides: boolean }) {
  const open = (anchor: MenuAnchor) => onMenu(t, anchor);
  const { button, handlers } = useMenuPress(open);
  return (
    <div
      role="row"
      {...handlers}
      aria-current={mark ? true : undefined}
      className={clsx(
        'group grid grid-cols-[2rem_1fr_auto] items-center gap-4 rounded-md px-4 py-2 hover:bg-raised/70 md:grid-cols-[2rem_minmax(0,4fr)_minmax(0,3fr)_5rem_auto]',
        mark && 'bg-raised/50',
        HOLDABLE,
      )}
    >
      <span role="cell" className="tabular-nums text-muted">
        {mark ? <Equalizer paused={mark === 'paused'} /> : n}
      </span>
      <span role="cell" className="flex min-w-0 items-center gap-3">
        <Art src={coverUrl(t.id)} name={t.album || t.title} className="h-10 w-10" rounded="md" />
        <span className="min-w-0 flex-1">
          <span className={clsx('block truncate font-medium', mark ? 'text-accent' : 'text-ink')}>{t.title}</span>
          <span className="block truncate text-[13px] text-muted">
            <ArtistLinks artists={t.artists} text={t.artist} />
          </span>
        </span>
        {t.similar && (
          <span className="flex shrink-0 items-center gap-1 text-[12px] text-muted" title="Similar song">
            <Sparkle className="h-3.5 w-3.5" aria-hidden />
            <span className="sr-only sm:not-sr-only">Similar</span>
          </span>
        )}
      </span>
      <span role="cell" className="hidden truncate text-muted md:block">
        <ReleaseLink song={t} />
      </span>
      <span role="cell" className="hidden text-right tabular-nums text-muted md:block">
        {formatDuration(t.duration_seconds)}
      </span>
      <span role="cell" className="flex items-center gap-0.5">
        <IconButton label={liked ? `Unlike ${t.title}` : `Like ${t.title}`} active={liked} size="sm" onClick={() => onLike(t)}>
          <Heart className="h-4 w-4" fill={liked ? 'currentColor' : 'none'} />
        </IconButton>
        {/* A phone has these two in the menu only. */}
        {hides && (
          <IconButton label={`Not in this station: ${t.title}`} size="sm" className="hidden opacity-0 focus:opacity-100 group-hover:opacity-100 md:inline-flex" onClick={() => onHide(t)}>
            <EyeOff className="h-4 w-4" />
          </IconButton>
        )}
        <IconButton label={`Never play ${t.title}`} size="sm" className="hidden opacity-0 focus:opacity-100 group-hover:opacity-100 md:inline-flex" onClick={() => onBan(t)}>
          <Ban className="h-4 w-4" />
        </IconButton>
        <MenuButton button={button} title={t.title} onOpen={open} />
      </span>
    </div>
  );
});

/** A station's queue. Songs the user queued from elsewhere can be among them. */
export function TrackList({
  tracks,
  source,
  empty,
  onHide,
}: {
  tracks: readonly StationTrack[];
  /** The station. */
  source: Source;
  empty?: ReactNode;
  /** "Not in this station", for the station's own songs. */
  onHide: (track: StationTrack) => void;
}) {
  const player = usePlayer();
  const showMenu = useSongMenu();
  const fromOf = (t: StationTrack) => ('from' in t ? (t as PlayerSong).from : source);
  // Rows keep the same functions, so they are only drawn again when they change.
  const actions: TrackActions = {
    onLike: player.like,
    onBan: player.ban,
    onHide,
    onMenu: (song, anchor) => showMenu({ title: song.title, song, from: fromOf(song) }, anchor),
  };
  const latest = useRef(actions);
  latest.current = actions;
  const [stable] = useState<TrackActions>(() => ({
    onLike: (t) => latest.current.onLike(t),
    onBan: (t) => latest.current.onBan(t),
    onHide: (t) => latest.current.onHide(t),
    onMenu: (t, anchor) => latest.current.onMenu(t, anchor),
  }));
  if (!tracks.length) return <>{empty}</>;
  // A small station's list can hold the playing track again further down.
  const playing = tracks.findIndex((t) => t.id === player.track?.id);
  return (
    <div role="table" aria-label="Tracks" className="text-sm">
      <div role="row" className="grid grid-cols-[2rem_1fr_auto] items-center gap-4 border-b border-line px-4 pb-2 text-[12px] uppercase tracking-wider text-muted md:grid-cols-[2rem_minmax(0,4fr)_minmax(0,3fr)_5rem_auto]">
        <span role="columnheader">#</span>
        <span role="columnheader">Title</span>
        <span role="columnheader" className="hidden md:block">Album</span>
        <span role="columnheader" className="hidden text-right md:block">Time</span>
        <span role="columnheader" className="sr-only">Actions</span>
      </div>
      <div className="mt-2">
        {tracks.map((t, i) => (
          <TrackRow
            key={`${t.id}-${i}`}
            track={t}
            n={i + 1}
            mark={i === playing ? (player.playing ? 'playing' : 'paused') : undefined}
            liked={player.liked(t)}
            hides={fromOf(t).href === source.href}
            {...stable}
          />
        ))}
      </div>
    </div>
  );
}
