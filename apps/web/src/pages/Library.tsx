import { memo, useCallback, useMemo, useRef } from 'react';
import { useSearchParams } from 'react-router-dom';
import clsx from 'clsx';
import { Ban, Heart, History, Library as LibraryIcon, Search } from 'lucide-react';
import { useSearchText } from '@/lib/debounce';
import { formatDuration, timeAgo } from '@/lib/format';
import { feedbackPages, historyPages, trackPages, useSongPages, type SongPages } from '@/lib/queries';
import { usePlayer } from '@/player/PlayerProvider';
import type { ListSong, SongList, Source } from '@/player/source';
import { ArtistLinks, ReleaseLink } from '@/components/media';
import { ListButtons, ListError, MoreSongs, SongArt, SongRow, useSongList, type RowState } from '@/components/songs';
import { Button, Empty, Spinner, Tabs } from '@/components/ui';

const TABS = [
  { id: 'tracks', label: 'All tracks' },
  { id: 'liked', label: 'Liked' },
  { id: 'history', label: 'Recently played' },
  { id: 'banned', label: 'Banned' },
] as const;
type Tab = (typeof TABS)[number]['id'];

const allTracks = (q: string): Source => ({
  type: 'library',
  name: q ? `All tracks: ${q}` : 'All tracks',
  href: q ? `/library?${new URLSearchParams({ q })}` : '/library',
});
const LIKED: Source = { type: 'liked', name: 'Liked songs', href: '/library?tab=liked' };
const RECENT: Source = { type: 'library', name: 'Recently played', href: '/library?tab=history' };
const BANNED: Source = { type: 'library', name: 'Banned songs', href: '/library?tab=banned' };

const LIKED_PAGES = feedbackPages('like');
const BANNED_PAGES = feedbackPages('ban');

/** The songs of a list that are loaded, for the page and for the player, which reads on by itself. */
function useLibraryList(source: Source, from: SongPages, once = false) {
  const pages = useSongPages(from);
  const { data, hasNextPage } = pages;
  const list = useMemo<SongList>(() => {
    const rows = data?.pages.flatMap((p) => p.rows) ?? [];
    // A list that changed between two pages repeats a row.
    const songs = [...new Map(rows.map((s) => [s.key, s])).values()];
    return { source, songs, once, rest: hasNextPage ? { offset: rows.length, load: from.load, key: from.queryKey } : undefined };
  }, [source, data, hasNextPage, from, once]);
  return { pages, list };
}

/** A button on every row. */
type Action = { label: string; onClick: (song: ListSong) => void };

const Row = memo(function Row({
  song,
  right,
  action,
  onAction,
  ...state
}: RowState & { song: ListSong; right?: (song: ListSong) => string; action?: string; onAction: (song: ListSong) => void }) {
  return (
    <SongRow
      song={song}
      {...state}
      className="grid grid-cols-[minmax(0,1fr)_auto] items-center gap-4 px-3 py-2 text-sm md:grid-cols-[minmax(0,3fr)_minmax(0,2fr)_auto]"
    >
      <span className="flex min-w-0 items-center gap-3">
        <SongArt id={song.id} name={song.album || song.title} {...state} />
        <span className="min-w-0">
          <span className={clsx('block truncate font-medium', state.mark && 'text-accent')}>{song.title}</span>
          <span className="block truncate text-[13px] text-muted">
            <ArtistLinks artists={song.artists} text={song.artist} />
          </span>
        </span>
      </span>
      <span className="hidden truncate text-muted md:block">
        <ReleaseLink song={song} />
      </span>
      <span className="text-right text-[13px] tabular-nums text-muted">
        {right?.(song)}
        {action && (
          <Button size="sm" variant="ghost" aria-label={`${action} ${song.title}`} onClick={() => onAction(song)}>
            {action}
          </Button>
        )}
      </span>
    </SongRow>
  );
});

/** The rows of a list, with the next ones as the user scrolls. */
function Songs({
  pages,
  list,
  right,
  action,
  playable = true,
}: {
  pages: ReturnType<typeof useSongPages>;
  list: SongList;
  /** What stands at the end of a row. */
  right?: (song: ListSong) => string;
  action?: Action;
  playable?: boolean;
}) {
  const { markOf, pauses, onPlay, onMenu } = useSongList(list);
  const latest = useRef(action);
  latest.current = action;
  const onAction = useCallback((s: ListSong) => latest.current?.onClick(s), []);
  return (
    <>
      <ListError list={list} />
      {list.songs.map((s) => (
        <Row
          key={s.key}
          song={s}
          mark={markOf(s.key)}
          pauses={pauses(s.key)}
          onPlay={playable ? onPlay : undefined}
          onMenu={onMenu}
          right={right}
          action={action?.label}
          onAction={onAction}
        />
      ))}
      <MoreSongs pages={pages} />
    </>
  );
}

const duration = (s: ListSong) => formatDuration(s.duration_seconds);
const playedAt = (s: ListSong) => (s.played_at ? timeAgo(s.played_at) : '');

function AllTracks() {
  const { text, setText, query } = useSearchText();
  const { pages, list } = useLibraryList(
    useMemo(() => allTracks(query), [query]),
    useMemo(() => trackPages(query), [query]),
  );
  return (
    <>
      <label className="mb-4 flex h-10 max-w-sm items-center gap-2 rounded-md bg-raised px-3">
        <Search className="h-4 w-4 text-muted" aria-hidden />
        <input value={text} onChange={(e) => setText(e.target.value)} placeholder="Filter by title, artist or album" aria-label="Filter tracks" className="flex-1 bg-transparent text-sm outline-none placeholder:text-faint" />
      </label>
      {pages.isLoading ? (
        <Spinner />
      ) : list.songs.length ? (
        <Songs pages={pages} list={list} right={duration} />
      ) : (
        <Empty icon={<LibraryIcon className="h-12 w-12" />} title={query ? `No tracks match “${query}”` : 'Your library is empty'}>
          {!query && 'An admin scans the music folder from the Admin page.'}
        </Empty>
      )}
    </>
  );
}

function Liked() {
  const { like } = usePlayer();
  const { pages, list } = useLibraryList(LIKED, LIKED_PAGES);
  if (pages.isLoading) return <Spinner />;
  if (!list.songs.length) return <Empty icon={<Heart className="h-12 w-12" />} title="No liked songs yet">Tap the heart while a song plays.</Empty>;
  return (
    <>
      <div className="mb-4 flex flex-wrap items-center gap-3">
        <ListButtons list={list} what="liked songs" primary />
      </div>
      <Songs pages={pages} list={list} action={{ label: 'Unlike', onClick: like }} />
    </>
  );
}

function Banned() {
  const { allow } = usePlayer();
  const { pages, list } = useLibraryList(BANNED, BANNED_PAGES);
  if (pages.isLoading) return <Spinner />;
  if (!list.songs.length) return <Empty icon={<Ban className="h-12 w-12" />} title="Nothing banned">Songs you ban never play again on any station.</Empty>;
  return <Songs pages={pages} list={list} action={{ label: 'Allow again', onClick: allow }} playable={false} />;
}

function Recent() {
  const { pages, list } = useLibraryList(RECENT, historyPages, true);
  if (pages.isLoading) return <Spinner />;
  if (!list.songs.length) return <Empty icon={<History className="h-12 w-12" />} title="Nothing played yet" />;
  return <Songs pages={pages} list={list} right={playedAt} />;
}

export function LibraryPage() {
  // In the address, so the player can link to what it plays.
  const [params, setParams] = useSearchParams();
  const tab = TABS.find((t) => t.id === params.get('tab'))?.id ?? 'tracks';
  return (
    <div className="pt-2">
      <h1 className="mb-6 text-3xl font-black tracking-tight">Library</h1>
      <div className="mb-6">
        <Tabs<Tab> label="Library" value={tab} onChange={(id) => setParams(id === 'tracks' ? {} : { tab: id }, { replace: true })} tabs={[...TABS]} />
      </div>
      {tab === 'tracks' && <AllTracks />}
      {tab === 'liked' && <Liked />}
      {tab === 'banned' && <Banned />}
      {tab === 'history' && <Recent />}
    </div>
  );
}
