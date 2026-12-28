import { useEffect } from 'react';
import { Link } from 'react-router-dom';
import clsx from 'clsx';
import { Ban, EyeOff, ChevronDown, Heart, ListMusic, Radio, Repeat, Repeat1, Shuffle, SkipBack, SkipForward, Volume1, Volume2, VolumeX } from 'lucide-react';
import { formatDuration } from '@/lib/format';
import { QUALITY_LABELS, streamQuality, updateSettings, useSettings } from '@/lib/settings';
import { rgb } from '@/lib/color';
import { coverUrl, usePlaybackTime, usePlayer } from '@/player/PlayerProvider';
import type { Repeat as RepeatMode } from '@/player/engine';
import type { Source } from '@/player/source';
import { ArtistLinks, ReleaseLink, SimilarMark, useArtColor } from './media';
import { MenuButton, useSongMenu } from './song-menu';
import { UpNext } from './up-next';
import { Art, Button, IconButton, PauseGlyph, PlayGlyph } from './ui';

/** A range input styled as a thin bar that fills with the accent colour. */
export function Slider({ value, max, onChange, label, className, step = 'any' }: { value: number; max: number; onChange: (v: number) => void; label: string; className?: string; step?: number | 'any' }) {
  const pct = max > 0 ? Math.min(100, (value / max) * 100) : 0;
  return (
    <input
      type="range"
      aria-label={label}
      min={0}
      max={max || 1}
      step={step}
      value={Math.min(value, max || 1)}
      onChange={(e) => onChange(Number(e.target.value))}
      className={clsx('ow-slider', className)}
      style={{ '--pct': `${pct}%` } as React.CSSProperties}
    />
  );
}

function Seek({ compact }: { compact?: boolean }) {
  const { position, duration } = usePlaybackTime();
  const player = usePlayer();
  return (
    <div className={clsx('flex w-full items-center gap-2 text-[11px] tabular-nums text-muted', compact && 'gap-3')}>
      <span className="w-10 text-right">{formatDuration(position)}</span>
      <Slider label="Seek" value={position} max={duration} onChange={player.seek} className="flex-1" />
      <span className="w-10">{formatDuration(duration)}</span>
    </div>
  );
}

export const REPEAT_LABELS: Record<RepeatMode, string> = { off: 'Repeat off', all: 'Repeat all', one: 'Repeat one' };

/** For lists only: a station has its own order. */
function ShuffleButton({ className }: { className: string }) {
  const p = usePlayer();
  // Keeps the other buttons in the middle.
  if (!p.list) return <span className="w-9" />;
  return (
    <IconButton label="Shuffle" aria-pressed={p.shuffled} active={p.shuffled} onClick={() => p.setShuffle(!p.shuffled)}>
      <Shuffle className={className} />
    </IconButton>
  );
}

function RepeatButton({ className }: { className: string }) {
  const p = usePlayer();
  const Icon = p.repeat === 'one' ? Repeat1 : Repeat;
  return (
    <IconButton label={REPEAT_LABELS[p.repeat]} active={p.repeat !== 'off'} onClick={p.nextRepeat} disabled={!p.track}>
      <Icon className={className} />
    </IconButton>
  );
}

function Controls({ big }: { big?: boolean }) {
  const p = usePlayer();
  const disabled = !p.track && !p.source;
  const small = big ? 'h-5 w-5' : 'h-4 w-4';
  return (
    <div className={clsx('flex items-center justify-center', big ? 'gap-4 sm:gap-8' : 'gap-4')}>
      <ShuffleButton className={small} />
      <IconButton label="Previous" onClick={p.previous} disabled={!p.track}>
        <SkipBack className={big ? 'h-7 w-7' : 'h-5 w-5'} fill="currentColor" />
      </IconButton>
      <button
        type="button"
        onClick={p.toggle}
        disabled={disabled}
        aria-label={p.playing ? 'Pause' : 'Play'}
        className={clsx(
          'inline-flex items-center justify-center rounded-full bg-ink text-black transition hover:scale-105 disabled:opacity-40',
          big ? 'h-16 w-16' : 'h-9 w-9',
        )}
      >
        {p.playing ? <PauseGlyph className={big ? 'h-7 w-7' : 'h-4 w-4'} /> : <PlayGlyph className={big ? 'h-7 w-7' : 'h-4 w-4'} />}
      </button>
      <IconButton label="Next" onClick={p.next} disabled={!p.track}>
        <SkipForward className={big ? 'h-7 w-7' : 'h-5 w-5'} fill="currentColor" />
      </IconButton>
      <RepeatButton className={small} />
    </div>
  );
}

function Volume() {
  const s = useSettings();
  const Icon = s.volume === 0 ? VolumeX : s.volume < 0.5 ? Volume1 : Volume2;
  return (
    <div className="flex w-36 items-center gap-1">
      <IconButton label={s.volume === 0 ? 'Unmute' : 'Mute'} size="sm" onClick={() => updateSettings({ volume: s.volume === 0 ? 0.8 : 0 })}>
        <Icon className="h-4 w-4" />
      </IconButton>
      <Slider label="Volume" value={s.volume} max={1} onChange={(v) => updateSettings({ volume: v })} className="flex-1" />
    </div>
  );
}

function LikeButton({ size = 'md' }: { size?: 'sm' | 'md' }) {
  const p = usePlayer();
  if (!p.track) return null;
  const liked = p.liked(p.track);
  return (
    <IconButton label={liked ? 'Unlike' : 'Like'} active={liked} size={size === 'sm' ? 'sm' : 'md'} onClick={() => p.track && p.like(p.track)}>
      <Heart className="h-[18px] w-[18px]" fill={liked ? 'currentColor' : 'none'} />
    </IconButton>
  );
}

/** The song menu of the playing song. */
function SongMenuButton() {
  const { track } = usePlayer();
  const showMenu = useSongMenu();
  if (!track) return null;
  return <MenuButton title={track.title} onOpen={(anchor) => showMenu({ title: track.title, song: track, from: track.from }, anchor)} />;
}

/**
 * Starts a station from the playing song, which plays on. It stays where it is
 * and can be pressed again, so the focus is not lost.
 */
function StationButton() {
  const { track, starting, startStation } = usePlayer();
  if (!track) return null;
  const label = track.from.type === 'similar' ? 'Make it a station' : 'Start station';
  return (
    <Button size="sm" aria-label={`${label}: ${track.title}`} title="Plays this song, then songs that sound like it" aria-busy={starting === track.id} onClick={() => void startStation(track)}>
      <Radio className={clsx('h-4 w-4', starting === track.id && 'animate-pulse')} aria-hidden /> {label}
    </Button>
  );
}

/** Bottom bar: desktop player, or a mini player on phones. */
export function PlayerBar() {
  const p = usePlayer();
  const s = useSettings();
  const t = p.track;
  const similar = t?.from.type === 'similar';
  return (
    <>
      {/* The list has ended, and something else plays. */}
      <p aria-live="polite" className="sr-only">
        {p.source?.type === 'similar' && `The list has ended. Now playing songs: ${p.source.name}`}
      </p>
      {/* desktop */}
      <div className="hidden h-[76px] grid-cols-[minmax(0,1fr)_minmax(0,1.4fr)_minmax(0,1fr)] items-center gap-4 px-2 md:grid" aria-label="Player">
        <div className="flex min-w-0 items-center gap-3">
          {t ? (
            <>
              <button type="button" onClick={() => p.setExpanded(true)} aria-label="Open now playing" className="shrink-0">
                <Art src={coverUrl(t.id)} name={t.album || t.title} className="h-14 w-14" />
              </button>
              <div className="min-w-0">
                <div className="truncate text-sm font-semibold">{t.title}</div>
                <div className="truncate text-[12px] text-muted">
                  <ArtistLinks artists={t.artists} text={t.artist} />
                </div>
              </div>
              <LikeButton />
              <SongMenuButton />
            </>
          ) : (
            <div className="text-sm text-muted">{p.error?.message ?? (p.station ? 'Loading station…' : p.source ? 'Loading songs…' : 'Pick a station or a song to start listening')}</div>
          )}
        </div>
        <div className="flex flex-col items-center gap-1">
          <Controls />
          <Seek />
        </div>
        <div className="flex items-center justify-end gap-2">
          {p.source && (
            <Link to={p.source.href} title={p.source.name} className="hidden max-w-[10rem] truncate text-[12px] text-muted hover:text-ink lg:block">
              {p.source.name}
            </Link>
          )}
          <span className="hidden rounded border border-line px-1.5 py-0.5 text-[10px] font-semibold uppercase text-muted xl:inline" title={QUALITY_LABELS[streamQuality(s)]}>
            {streamQuality(s)}
          </span>
          <IconButton label="Now playing and queue" size="sm" onClick={() => p.setExpanded(true)} disabled={!t}>
            <ListMusic className="h-4 w-4" />
          </IconButton>
          <Volume />
        </div>
      </div>

      {/* phone mini player */}
      {t && (
        <div className="relative mx-1 flex items-center gap-3 overflow-hidden rounded-md bg-raised p-2 md:hidden" aria-label="Player">
          {/* The button lies under the text, so the artist links are not inside it. */}
          <div className="relative min-w-0 flex-1">
            <button type="button" className="absolute inset-0 w-full rounded" onClick={() => p.setExpanded(true)} aria-label="Open now playing" />
            <div className="pointer-events-none relative flex items-center gap-3">
              <Art src={coverUrl(t.id)} name={t.album || t.title} className="h-10 w-10" />
              <div className="min-w-0">
                <div className="truncate text-sm font-semibold">{t.title}</div>
                <div className="flex items-center gap-1 text-[12px] text-muted">
                  {similar && <SimilarMark />}
                  <span className="truncate [&>a]:pointer-events-auto">
                    <ArtistLinks artists={t.artists} text={t.artist} />
                  </span>
                </div>
              </div>
            </div>
          </div>
          <LikeButton size="sm" />
          <IconButton label={p.playing ? 'Pause' : 'Play'} onClick={p.toggle} className="text-ink">
            {p.playing ? <PauseGlyph /> : <PlayGlyph />}
          </IconButton>
          <MiniProgress />
        </div>
      )}
    </>
  );
}

function MiniProgress() {
  const { position, duration } = usePlaybackTime();
  return (
    <div className="absolute inset-x-2 bottom-0 h-[2px] bg-white/20">
      <div className="h-full bg-ink" style={{ width: `${duration ? (position / duration) * 100 : 0}%` }} />
    </div>
  );
}

const PLAYING_FROM: Record<Source['type'], string> = {
  station: 'Playing from station',
  release: 'Playing from release',
  artist: 'Playing from artist',
  playlist: 'Playing from playlist',
  personal_playlist: 'Playing from your playlist',
  liked: 'Playing from your library',
  library: 'Playing from your library',
  search: 'Playing from search',
  similar: 'Playing similar songs',
};

/** Full-screen now playing with the up-next queue. */
export function NowPlaying() {
  const p = usePlayer();
  const t = p.track;
  const color = useArtColor(t ? coverUrl(t.id) : undefined, t?.album || t?.title || 'OwnWave');

  useEffect(() => {
    if (!p.expanded) return;
    const onKey = (e: KeyboardEvent) => e.key === 'Escape' && p.setExpanded(false);
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, [p]);

  if (!p.expanded || !t) return null;
  // A queued song is not from what plays around it.
  const from = t.queued ? t.from : p.source;
  return (
    <div
      role="dialog"
      aria-modal="true"
      aria-label="Now playing"
      data-player
      className="fixed inset-0 z-50 flex flex-col overflow-y-auto bg-base"
      style={{ backgroundImage: `linear-gradient(to bottom, ${rgb(color)}, ${rgb(color, 0.4)} 45%, #0d0d0f 90%)` }}
    >
      <div className="flex items-center justify-between px-4 py-3 md:px-8">
        <IconButton label="Close now playing" onClick={() => p.setExpanded(false)} className="text-ink">
          <ChevronDown className="h-6 w-6" />
        </IconButton>
        <div className="min-w-0 text-center">
          {from && (
            <>
              <div className="text-[11px] uppercase tracking-widest text-ink/70">{t.queued ? 'You queued this from' : PLAYING_FROM[from.type]}</div>
              <Link to={from.href} title={from.name} onClick={() => p.setExpanded(false)} className="block truncate text-sm font-bold hover:underline">
                {from.name}
              </Link>
            </>
          )}
        </div>
        <span className="w-9" />
      </div>
      <div className="mx-auto grid w-full max-w-6xl flex-1 gap-10 px-6 pb-10 md:grid-cols-[minmax(0,1fr)_minmax(0,1fr)] md:items-center md:px-10">
        <div className="mx-auto w-full max-w-[min(70vh,520px)]">
          <Art src={coverUrl(t.id)} name={t.album || t.title} className="aspect-square w-full rounded-lg shadow-[0_16px_60px_rgba(0,0,0,.6)]" />
          <div className="mt-6 flex items-center gap-3">
            <div className="min-w-0 flex-1">
              <h2 className="truncate text-2xl font-bold">{t.title}</h2>
              <p className="truncate text-ink/70">
                <ArtistLinks artists={t.artists} text={t.artist} onNavigate={() => p.setExpanded(false)} />
                {t.album && (
                  <>
                    {' · '}
                    <ReleaseLink song={t} onNavigate={() => p.setExpanded(false)} />
                  </>
                )}
              </p>
            </div>
            {t.from.type === 'station' && (
              <IconButton label={`Not in this station: ${t.title}`} onClick={() => p.hide(t)}>
                <EyeOff className="h-5 w-5" />
              </IconButton>
            )}
            <IconButton label={`Never play ${t.title}`} onClick={() => p.ban(t)}>
              <Ban className="h-5 w-5" />
            </IconButton>
            <LikeButton />
            <SongMenuButton />
          </div>
          <div className="mt-4">
            <Seek compact />
          </div>
          <div className="mt-4">
            <Controls big />
          </div>
          <div className="mt-5 flex justify-center">
            <StationButton />
          </div>
        </div>
        <UpNext />
      </div>
    </div>
  );
}
