import { Fragment, memo, useEffect, useRef, useState, type ReactNode } from 'react';
import { Link } from 'react-router-dom';
import clsx from 'clsx';
import { Ban, EyeOff, Heart, Sparkle } from 'lucide-react';
import type { CreditedArtist, Playlist, QueueTrack, Station, Track } from '@/api/types';
import { FALLBACK, imageColor, nameColor, rgb, type Rgb } from '@/lib/color';
import { formatDuration, plural } from '@/lib/format';
import { useGenreNames } from '@/lib/queries';
import { coverUrl, usePlayer } from '@/player/PlayerProvider';
import type { PlayerSong, Source } from '@/player/source';
import { HOLDABLE, MenuButton, useMenuPress, useSongMenu, type MenuAnchor } from './song-menu';
import { Art, Equalizer, IconButton, PlayButton } from './ui';

export const stationCover = (id: string) => `/api/stations/${encodeURIComponent(id)}/cover`;

export const artistCover = (id: string) => `/api/artists/${encodeURIComponent(id)}/cover`;

/** The playlist's Spotify cover, once a sync has downloaded it. */
export const playlistCover = (p: Pick<Playlist, 'id' | 'has_cover'>) =>
  p.has_cover ? `/api/playlists/${encodeURIComponent(p.id)}/cover` : undefined;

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
          <Link
            to={`/artist/${a.id}`}
            onClick={onNavigate}
            className="rounded-sm hover:text-ink hover:underline focus-visible:text-ink focus-visible:underline focus-visible:outline focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-accent"
          >
            {a.name}
          </Link>
        </Fragment>
      ))}
    </>
  );
}

/** "Techno, House", "All genres" or "Artist station". */
export function useStationGenreLabel() {
  const name = useGenreNames();
  return (s: Pick<Station, 'genres' | 'artist'>) => (s.artist ? 'Artist station' : s.genres.length ? s.genres.map(name).join(', ') : 'All genres');
}

/** Square station card with a play button that appears on hover. */
export function StationCard({ station, subtitle }: { station: Station; subtitle?: string }) {
  const player = usePlayer();
  const label = useStationGenreLabel();
  const active = player.station?.id === station.id;
  const playing = active && player.playing;
  return (
    <Link
      to={`/station/${station.id}`}
      className="group relative flex flex-col gap-3 rounded-lg bg-card/0 p-3 transition hover:bg-card focus-visible:bg-card focus-visible:outline-none"
    >
      <div className="relative">
        <Art src={stationCover(station.id)} name={station.name} className="aspect-square w-full shadow-lift" />
        <PlayButton
          size="md"
          playing={playing}
          label={playing ? `Pause ${station.name}` : `Play ${station.name}`}
          onClick={() => (active ? player.toggle() : void player.playStation(station))}
          className={clsx(
            'absolute bottom-2 right-2 transition duration-200',
            playing ? 'translate-y-0 opacity-100' : 'translate-y-2 opacity-0 group-hover:translate-y-0 group-hover:opacity-100 group-focus-visible:opacity-100',
          )}
        />
      </div>
      <div className="min-w-0">
        <div className={clsx('truncate font-semibold', active && 'text-accent')}>{station.name}</div>
        <div className="line-clamp-2 text-[13px] text-muted">{subtitle ?? `${label(station)} · ${plural(station.track_count, 'track')}`}</div>
      </div>
    </Link>
  );
}

/** Responsive grid of cards. */
export function CardGrid({ children }: { children: ReactNode }) {
  return <div className="-mx-3 grid grid-cols-2 gap-1 sm:grid-cols-3 md:grid-cols-4 xl:grid-cols-5 2xl:grid-cols-6">{children}</div>;
}

export function Section({ title, action, children }: { title: string; action?: ReactNode; children: ReactNode }) {
  return (
    <section className="mb-10">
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
        <div className="min-w-0 text-center sm:text-left">
          <div className="text-[13px] font-semibold">{kind}</div>
          <h1 className="mt-1 break-words text-4xl font-black leading-tight tracking-tight sm:text-5xl lg:text-6xl">{title}</h1>
          {meta && <div className="mt-3 text-sm text-ink/80">{meta}</div>}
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
        {t.album}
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
