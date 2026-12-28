import { memo, useCallback, useEffect, useMemo, useRef, useState, type ReactNode } from 'react';
import { Link, Navigate, useSearchParams } from 'react-router-dom';
import clsx from 'clsx';
import { ArrowDownUp, Ban, Disc3, Heart, History, Library as LibraryIcon, MicVocal, Search } from 'lucide-react';
import { useAuth } from '@/lib/auth';
import { useDebounced, useSearchText, useVisitText } from '@/lib/debounce';
import { formatDuration, plural, timeAgo } from '@/lib/format';
import { searchable, sortedByName, textFilter } from '@/lib/names';
import { feedbackPages, historyPages, trackPages, usePersonalPlaylists, useSongPages, useUnreadLists, type SongPages } from '@/lib/queries';
import { getSettings, updateSettings, useSettings, type SortedTab } from '@/lib/settings';
import { usePlayer } from '@/player/PlayerProvider';
import { artistSource, personalPlaylistSource, releaseSource, type ListSong, type SongList, type Source } from '@/player/source';
import { ArtistCard, PersonalPlaylistCard, ReleaseCard } from '@/components/cards';
import { ArtistLinks, LongCardGrid, ReleaseLink } from '@/components/media';
import { NewPlaylistButton, NoPlaylists } from '@/components/personal-playlists';
import { ListButtons, ListError, MoreSongs, SongArt, SongRow, useSongList, type RowState } from '@/components/songs';
import { Button, Empty, ErrorText, Spinner, Tabs } from '@/components/ui';
import { useFollowedArtists, useSavedReleases } from '@/components/your-music';

/** The first one is what `/library` opens. */
const TABS = [
  { id: 'liked', label: 'Liked songs' },
  { id: 'playlists', label: 'Playlists' },
  { id: 'releases', label: 'Releases' },
  { id: 'artists', label: 'Artists' },
  { id: 'tracks', label: 'All tracks' },
  { id: 'history', label: 'Recently played' },
  { id: 'banned', label: 'Banned' },
] as const;
type Tab = (typeof TABS)[number]['id'];

const allTracks = (q: string): Source => ({
  type: 'library',
  name: q ? `All tracks: ${q}` : 'All tracks',
  href: `/library?${new URLSearchParams({ tab: 'tracks', ...(q && { q }) })}`,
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

/** What a tab of cards needs to know about its items. */
type Kind<T> = {
  tab: SortedTab;
  /** One of them, and all of them in this tab. */
  one: string;
  all: string;
  /** What the order of the server is called. */
  newest: string;
  /** What it is found and sorted by. The second one decides between equal names. */
  names: (item: T) => [name: string, by?: string];
  source: (item: T) => Source;
};
const PLAYLISTS: Kind<{ id: string; name: string }> = { tab: 'playlists', one: 'playlist', all: 'your playlists', newest: 'Last used', names: (p) => [p.name], source: personalPlaylistSource };
const RELEASES: Kind<{ id: string; title: string; album_artist?: string }> = { tab: 'releases', one: 'release', all: 'your saved releases', newest: 'Recently added', names: (r) => [r.title, r.album_artist], source: releaseSource };
const ARTISTS: Kind<{ id: string; name: string }> = { tab: 'artists', one: 'artist', all: 'the artists you follow', newest: 'Recently added', names: (a) => [a.name], source: artistSource };

/** The number of results is read out once it has stayed the same this long. */
const SAID_AFTER_MS = 700;
const FIELD = 'flex h-10 min-w-0 items-center gap-2 rounded-md bg-raised px-3 ring-ink focus-within:ring-2';

/** A tab of cards: the whole list, to sort and to filter by text. */
function Cards<T extends { id: string }>({
  kind: { tab, one, all, newest, names, source },
  list: { data, isError, refetch },
  card,
  empty,
  action,
}: {
  kind: Kind<T>;
  list: { data?: T[]; isError: boolean; refetch: () => unknown };
  card: (item: T) => ReactNode;
  /** How to fill it. */
  empty: ReactNode;
  action?: ReactNode;
}) {
  const { user } = useAuth();
  const byName = useSettings().librarySort?.[tab] === 'name';
  const { text, setText } = useVisitText(user?.id);
  const field = useRef<HTMLInputElement>(null);
  const filter = text.trim();
  // Only the filter runs with each key that is pressed.
  const sorted = useMemo(() => {
    const items = data ?? [];
    const inOrder = byName ? sortedByName(items, (i) => names(i)[0], (i) => names(i)[1]) : items;
    return inOrder.map((item) => ({ item, text: searchable(...names(item)) }));
  }, [data, byName, names]);
  const shown = useMemo(() => {
    const found = textFilter(filter);
    return sorted.filter((s) => found(s.text)).map((s) => s.item);
  }, [sorted, filter]);
  const said = useDebounced(filter && data ? `${shown.length ? plural(shown.length, one) : `No ${one}s`} for “${filter}”` : '', SAID_AFTER_MS);

  // One of these could not be played. It may have moved since the list was read, and be in it with another id then.
  const { error } = usePlayer();
  const [failure, setFailure] = useState<typeof error>(null);
  const failed = !!error && !!data?.some((i) => source(i).href === error.href);
  const readAgain = useRef(refetch);
  readAgain.current = refetch;
  useEffect(() => {
    if (!failed) return;
    setFailure(error);
    void readAgain.current();
  }, [failed, error]);

  if (!data)
    return isError ? (
      <Empty title={`Could not load ${all}`} action={<Button onClick={() => void refetch()}>Try again</Button>} />
    ) : (
      <Spinner />
    );
  return (
    <>
      <div className="mb-4 flex flex-wrap items-center gap-3">
        {data.length > 0 && (
          <>
            <label className={clsx(FIELD, 'max-w-sm flex-1 basis-40')}>
              <Search className="h-4 w-4 shrink-0 text-muted" aria-hidden />
              <input
                ref={field}
                dir="auto"
                value={text}
                onChange={(e) => setText(e.target.value)}
                placeholder="Filter"
                aria-label={`Filter ${all}`}
                className="min-w-0 flex-1 bg-transparent text-sm outline-none placeholder:text-faint"
              />
            </label>
            <label className={FIELD}>
              <ArrowDownUp className="h-4 w-4 shrink-0 text-muted" aria-hidden />
              <select
                value={byName ? 'name' : 'newest'}
                onChange={(e) => {
                  const { [tab]: _, ...others } = { ...getSettings().librarySort };
                  updateSettings({ librarySort: e.target.value === 'name' ? { ...others, [tab]: 'name' } : others });
                }}
                aria-label={`Sort ${all}`}
                className="min-w-0 cursor-pointer bg-raised text-sm text-ink outline-none"
              >
                <option value="newest">{newest}</option>
                <option value="name">Name</option>
              </select>
            </label>
          </>
        )}
        {action}
      </div>
      <p role="status" className="sr-only">
        {said}
      </p>
      {error && error === failure && (
        <div className="mb-4">
          <ErrorText error={error.message} />
        </div>
      )}
      {shown.length ? (
        <LongCardGrid label={all[0].toUpperCase() + all.slice(1)} items={shown} card={card} />
      ) : data.length ? (
        <Empty
          title={`No ${one} matches “${filter}”`}
          action={
            <Button
              onClick={() => {
                setText('');
                field.current?.focus();
              }}
            >
              Clear filter
            </Button>
          }
        />
      ) : (
        empty
      )}
    </>
  );
}

const FIND = 'rounded-full bg-ink px-5 py-2 text-sm font-bold text-black';

function YourPlaylists() {
  return (
    <Cards
      kind={PLAYLISTS}
      list={usePersonalPlaylists({ live: true })}
      card={(p) => <PersonalPlaylistCard playlist={p} />}
      empty={<NoPlaylists />}
      action={
        <>
          <NewPlaylistButton />
          <Link to="/playlists" className="text-sm font-semibold text-muted hover:text-ink hover:underline">
            Playlists from Spotify
          </Link>
        </>
      }
    />
  );
}

function Releases() {
  const { releaseSongs } = useUnreadLists();
  return (
    <Cards
      kind={RELEASES}
      list={useSavedReleases()}
      card={(r) => <ReleaseCard release={r} songs={releaseSongs(r)} />}
      empty={
        <Empty
          icon={<Disc3 className="h-12 w-12" />}
          title="No saved releases yet"
          action={
            <Link to="/search" className={FIND}>
              Find releases
            </Link>
          }
        >
          Press “Save” on the page of a release to keep it here. Only you see what you save.
        </Empty>
      }
    />
  );
}

function Artists() {
  const { artistSongs } = useUnreadLists();
  return (
    <Cards
      kind={ARTISTS}
      list={useFollowedArtists()}
      card={(a) => <ArtistCard artist={a} songs={artistSongs(a)} />}
      empty={
        <Empty
          icon={<MicVocal className="h-12 w-12" />}
          title="You follow no artists yet"
          action={
            <Link to="/search" className={FIND}>
              Find artists
            </Link>
          }
        >
          Press “Follow” on the page of an artist to keep them here. Only you see whom you follow.
        </Empty>
      }
    />
  );
}

export function LibraryPage() {
  // In the address, so the player can link to what it plays.
  const [params, setParams] = useSearchParams();
  // The library with a text and no tab was "All tracks", and may be in a bookmark.
  if (!params.has('tab') && params.has('q')) return <Navigate to={allTracks(params.get('q')!).href} replace />;
  const tab = TABS.find((t) => t.id === params.get('tab'))?.id ?? TABS[0].id;
  return (
    <div className="pt-2">
      <h1 className="mb-6 text-3xl font-black tracking-tight">Library</h1>
      <div className="mb-6">
        <Tabs<Tab> label="Library" value={tab} onChange={(id) => setParams({ tab: id }, { replace: true })} tabs={[...TABS]} />
      </div>
      {tab === 'liked' && <Liked />}
      {tab === 'playlists' && <YourPlaylists />}
      {tab === 'releases' && <Releases />}
      {tab === 'artists' && <Artists />}
      {tab === 'tracks' && <AllTracks />}
      {tab === 'history' && <Recent />}
      {tab === 'banned' && <Banned />}
    </div>
  );
}
