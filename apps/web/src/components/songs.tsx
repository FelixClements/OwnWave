import { memo, useCallback, useEffect, useRef, type ReactNode } from 'react';
import clsx from 'clsx';
import { Ban, Shuffle } from 'lucide-react';
import type { Track } from '@/api/types';
import { formatDuration } from '@/lib/format';
import type { useSongPages } from '@/lib/queries';
import { coverUrl, usePlayer } from '@/player/PlayerProvider';
import { playingRow, sameSource, type SongList } from '@/player/source';
import { ArtistLinks } from './media';
import { HOLDABLE, MenuButton, useMenuPress, useSongMenu, type MenuAnchor } from './song-menu';
import { Art, Button, Equalizer, ErrorText, PauseGlyph, PlayGlyph, Spinner } from './ui';

/** How a row shows that its song is the playing one. */
export type Mark = 'playing' | 'paused' | undefined;

/**
 * What a page needs to play its list. `only`: a row plays its own song and
 * not the list after it.
 */
export function useSongList(list: SongList, { only = false }: { only?: boolean } = {}) {
  const player = usePlayer();
  const showMenu = useSongMenu();
  const { href } = list.source;
  const row = playingRow(list.songs, href, player.track);
  /** The row itself plays, and not the same song from another list or from the queue. */
  const active = sameSource(player.track?.from, list.source) && !player.track?.queued;
  const mark: Mark = player.playing ? 'playing' : 'paused';

  // Rows keep the same function, so they are only drawn again when they change.
  const press = (key: string) => {
    if (active && key === row && !player.over()) player.toggle();
    else if (only) void player.playList({ ...list, songs: list.songs.filter((s) => s.key === key) });
    else void player.playList(list, { from: key });
  };
  const menu = (key: string, anchor: MenuAnchor) => {
    const song = list.songs.find((s) => s.key === key);
    if (song) showMenu({ title: song.title, song, from: list.source }, anchor);
  };
  const latest = useRef({ press, menu });
  latest.current = { press, menu };
  return {
    active,
    markOf: (key: string): Mark => (key === row ? mark : undefined),
    /** Whether a press on this row pauses its song. */
    pauses: (key: string) => active && player.playing && key === row,
    onPlay: useCallback((key: string) => latest.current.press(key), []),
    onMenu: useCallback((key: string, anchor: MenuAnchor) => latest.current.menu(key, anchor), []),
  };
}

/** What a row of a list is given. */
export type RowState = { mark: Mark; pauses: boolean; onPlay?: (key: string) => void; onMenu?: (key: string, anchor: MenuAnchor) => void };

/**
 * A row that plays its song wherever it is pressed. The button lies under the
 * row's content, so links and other buttons in the row stay on their own.
 * Without `onPlay` the row only shows the song. With `onMenu` it has the song
 * menu: by its button, a right click or a long press.
 */
export function SongRow({
  as: Tag = 'div',
  song,
  mark,
  pauses,
  onPlay,
  onMenu,
  className,
  children,
}: RowState & { as?: 'div' | 'li'; song: Pick<Track, 'title' | 'artist'> & { key: string }; className?: string; children: ReactNode }) {
  const name = song.artist ? `${song.title} by ${song.artist}` : song.title;
  const open = onMenu && ((anchor: MenuAnchor) => onMenu(song.key, anchor));
  const { button, handlers } = useMenuPress(open);
  return (
    <Tag
      {...handlers}
      aria-current={mark ? 'true' : undefined}
      className={clsx('group relative flex items-center rounded-md hover:bg-raised/70', mark && 'bg-raised/50', onMenu && HOLDABLE)}
    >
      {onPlay && (
        <button
          type="button"
          aria-label={`${pauses ? 'Pause' : 'Play'} ${name}`}
          onClick={() => onPlay(song.key)}
          className="absolute inset-0 w-full rounded-md focus-visible:outline focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-accent"
        />
      )}
      <div
        className={clsx(
          'min-w-0 flex-1',
          className,
          onPlay && 'pointer-events-none relative [&_[title]]:pointer-events-auto [&_a]:pointer-events-auto [&_button]:pointer-events-auto',
        )}
      >
        {children}
      </div>
      {open && <MenuButton button={button} title={song.title} onOpen={open} className="relative mr-2" />}
    </Tag>
  );
}

/** A row's number: bars while its song plays, and a play sign under the pointer. */
export function SongNumber({ n, mark, pauses, onPlay }: RowState & { n: number }) {
  const sign = pauses ? <PauseGlyph className="h-3.5 w-3.5" /> : <PlayGlyph className="h-3.5 w-3.5" />;
  return (
    <span className="tabular-nums text-muted">
      <span className={clsx(onPlay && 'group-hover:hidden')}>{mark ? <Equalizer paused={mark === 'paused'} /> : n}</span>
      {onPlay && <span className="hidden text-ink group-hover:block">{sign}</span>}
    </span>
  );
}

/** A song's cover with the same signs, for rows without a number. */
export function SongArt({ id, name, mark, pauses, onPlay }: RowState & { id: string; name: string }) {
  return (
    <span className="relative block h-10 w-10 shrink-0">
      <Art src={coverUrl(id)} name={name} className="h-10 w-10" />
      {(mark || onPlay) && (
        <span className={clsx('absolute inset-0 flex items-center justify-center rounded-md bg-black/60', !mark && 'opacity-0 group-hover:opacity-100')}>
          <span className={clsx(onPlay && 'group-hover:hidden')}>{mark && <Equalizer paused={mark === 'paused'} />}</span>
          {onPlay && <span className="hidden group-hover:block">{pauses ? <PauseGlyph className="h-4 w-4" /> : <PlayGlyph className="h-4 w-4" />}</span>}
        </span>
      )}
    </span>
  );
}

/** Shows that lists leave this song out. */
export const BannedMark = () => (
  <span title="Never plays">
    <Ban className="h-3.5 w-3.5 text-muted" aria-hidden />
    <span className="sr-only">Never plays</span>
  </span>
);

/** A song of an artist or a release, with its number. */
export const NumberedSong = memo(function NumberedSong({ song, n, banned, ...state }: RowState & { song: Track; n: number; banned: boolean }) {
  return (
    <SongRow as="li" song={{ ...song, key: song.id }} {...state} className="grid grid-cols-[1.5rem_minmax(0,1fr)_auto] items-center gap-4 px-3 py-2 text-sm">
      <SongNumber n={n} {...state} />
      <span className="min-w-0">
        <span className="flex items-center gap-2">
          <span className={clsx('truncate font-medium', state.mark && 'text-accent', banned && 'opacity-50')}>{song.title}</span>
          {banned && <BannedMark />}
        </span>
        <span className="block truncate text-[13px] text-muted">
          <ArtistLinks artists={song.artists} text={song.artist} />
        </span>
      </span>
      <span className="text-[13px] tabular-nums text-muted">{formatDuration(song.duration_seconds)}</span>
    </SongRow>
  );
});

/**
 * Whether a list plays, and a button's press on it: play from the first song,
 * pause or go on. A list that is over starts as it is now: it may have more songs.
 */
export function useListPlay(list: SongList) {
  const player = usePlayer();
  // Also while a queued song plays: this list goes on after it.
  const active = !!player.track && sameSource(player.current, list.source);
  return { active, playing: active && player.playing, onPlay: () => (active && !player.over() ? player.toggle() : void player.playList(list)) };
}

/** Play and Shuffle for a whole list. `what` names it, as in "Play liked songs". */
export function ListButtons({ list, what, primary }: { list: SongList; what: string; primary?: boolean }) {
  const player = usePlayer();
  const { playing: pauses, onPlay } = useListPlay(list);
  const loading = player.loading && player.source?.href === list.source.href;
  return (
    <>
      <Button variant={primary ? 'primary' : 'secondary'} aria-label={`${pauses ? 'Pause' : 'Play'} ${what}`} onClick={onPlay}>
        {pauses ? <PauseGlyph className="h-4 w-4" /> : <PlayGlyph className="h-4 w-4" />} {pauses ? 'Pause' : 'Play'}
      </Button>
      <Button aria-label={`Shuffle ${what}`} loading={loading} onClick={() => void player.playList(list, { shuffle: true })}>
        {!loading && <Shuffle className="h-4 w-4" aria-hidden />} Shuffle
      </Button>
    </>
  );
}

/** What went wrong with playing this list. */
export function ListError({ list }: { list: SongList }) {
  const { error } = usePlayer();
  return <ErrorText error={error?.href === list.source.href ? error.message : null} />;
}

/** The end of a list on the page: loads the next part when it comes into view. */
export function MoreSongs({ pages }: { pages: Pick<ReturnType<typeof useSongPages>, 'hasNextPage' | 'isFetchingNextPage' | 'isFetchNextPageError'> & { fetchNextPage: () => unknown } }) {
  const end = useRef<HTMLDivElement>(null);
  const { hasNextPage, isFetchingNextPage, isFetchNextPageError, fetchNextPage } = pages;
  // After a failure only the button asks again, or it would never stop.
  const auto = hasNextPage && !isFetchingNextPage && !isFetchNextPageError;
  useEffect(() => {
    if (!end.current || !auto) return;
    const io = new IntersectionObserver((e) => e[0]?.isIntersecting && void fetchNextPage());
    io.observe(end.current);
    return () => io.disconnect();
  }, [auto, fetchNextPage]);
  return (
    <>
      <div ref={end} className="h-8" />
      {isFetchingNextPage && <Spinner />}
      {isFetchNextPageError && !isFetchingNextPage && (
        <div className="flex flex-col items-center gap-3 pb-8">
          <ErrorText error="Could not load more songs" />
          <Button size="sm" onClick={() => void fetchNextPage()}>
            Try again
          </Button>
        </div>
      )}
    </>
  );
}
