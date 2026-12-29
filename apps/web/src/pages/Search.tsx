import { memo, useMemo, useRef, useState, type KeyboardEvent, type ReactNode, type RefObject } from 'react';
import { Link, useSearchParams } from 'react-router-dom';
import clsx from 'clsx';
import { useQueryClient } from '@tanstack/react-query';
import { Clock, Search as SearchIcon, X } from 'lucide-react';
import type { PersonalPlaylistHit, SearchHit, User } from '@/api/types';
import { useAuth } from '@/lib/auth';
import { nameColor, rgb } from '@/lib/color';
import { useDebounced, useSearchText } from '@/lib/debounce';
import { plural } from '@/lib/format';
import { keys, unreadPlaylist, useBrowse, usePersonalPlaylists, useSearch, useStationSearch, useUnreadLists } from '@/lib/queries';
import { forgetSearch, forgetSearches, recentSearches, rememberSearch } from '@/lib/recent-searches';
import { topResult, type TopResult } from '@/lib/search';
import { coverUrl, usePlayer } from '@/player/PlayerProvider';
import { personalPlaylistSource, stationSource, type ListSong, type SongList } from '@/player/source';
import { ArtistCard, PersonalPlaylistCard, ReleaseCard, releaseSubtitle } from '@/components/cards';
import { ArtistLinks, Card, CardGrid, ReleaseLink, Section, artistCover, personalPlaylistCover, releaseCover, stationCover } from '@/components/media';
import { BannedMark, SongArt, SongRow, useListPlay, useSongList, type RowState } from '@/components/songs';
import { Art, Button, Chip, Empty, ErrorText, IconButton, PlayButton, Spinner } from '@/components/ui';

const REASONS: Record<string, string> = {
  station: 'Station',
  genre: 'Genre match',
  playlist: 'From a matching playlist',
  artist: 'Has this artist',
};

/** The kinds of results, as `?type=` has them and in the order they show. */
const KINDS = [
  { id: 'stations', label: 'Stations', one: 'station' },
  { id: 'songs', label: 'Songs', one: 'song' },
  { id: 'playlists', label: 'Your playlists', one: 'playlist' },
  { id: 'artists', label: 'Artists', one: 'artist' },
  { id: 'releases', label: 'Releases', one: 'release' },
] as const;
type Kind = (typeof KINDS)[number]['id'];

/** How many of each kind show without a filter. */
const FEW = 6;

/** Text that a screen reader is told once it has stayed the same this long. */
const SAID_AFTER_MS = 700;

function BrowseGenres() {
  const { data, isLoading } = useBrowse('genres');
  if (isLoading) return <Spinner />;
  if (!data?.items.length) return <Empty title="Nothing to browse yet">Genres appear here once stations use them.</Empty>;
  return (
    <Section title="Browse genres">
      <div className="grid grid-cols-2 gap-4 sm:grid-cols-3 lg:grid-cols-4 2xl:grid-cols-6">
        {data.items.map((g) => {
          const c = nameColor(g.title);
          return (
            <Link
              key={g.id}
              to={`/genre/${g.id.replace(/^genre:/, '')}`}
              className="relative aspect-[16/10] overflow-hidden rounded-lg p-4 text-xl font-black transition hover:brightness-110"
              style={{ backgroundColor: rgb(c) }}
            >
              {g.title}
              <span className="absolute bottom-3 left-4 text-[12px] font-semibold text-white/70">{g.subtitle}</span>
            </Link>
          );
        })}
      </div>
    </Section>
  );
}

/** What this user searched for on this device. */
function useRecentSearches() {
  const id = useAuth().user?.id;
  const qc = useQueryClient();
  const [texts, setTexts] = useState(() => (id ? recentSearches(id) : []));
  return {
    texts,
    /** Not once the user has signed out: the page can still be there then. */
    remember: (text: string) => id && qc.getQueryData<User | null>(keys.me) && setTexts(rememberSearch(id, text)),
    forget: (text: string) => id && setTexts(forgetSearch(id, text)),
    clear: () => id && setTexts(forgetSearches(id)),
  };
}

function RecentSearches({ recent, field }: { recent: ReturnType<typeof useRecentSearches>; field: RefObject<HTMLInputElement> }) {
  const list = useRef<HTMLUListElement>(null);
  const { texts, remember, forget, clear } = recent;
  if (!texts.length) return null;
  const remove = (i: number) => {
    // The button goes with its row: the focus moves to the next one, or back to the field.
    const buttons = list.current!.querySelectorAll('button');
    (buttons[i + 1] ?? buttons[i - 1] ?? field.current)?.focus();
    forget(texts[i]);
  };
  return (
    <Section
      title="Recent searches"
      action={
        <Button
          size="sm"
          variant="ghost"
          aria-label="Clear all recent searches"
          onClick={() => {
            field.current?.focus();
            clear();
          }}
        >
          Clear all
        </Button>
      }
    >
      <ul ref={list} className="max-w-xl">
        {texts.map((text, i) => (
          <li key={text} className="relative flex items-center gap-3 rounded-md px-3 py-2.5 hover:bg-raised/70">
            <Clock className="h-4 w-4 shrink-0 text-muted" aria-hidden />
            <Link
              to={`/search?${new URLSearchParams({ q: text })}`}
              onClick={() => remember(text)}
              className="min-w-0 flex-1 truncate font-medium after:absolute after:inset-0 after:rounded-md focus-visible:outline-none focus-visible:after:outline focus-visible:after:outline-2 focus-visible:after:-outline-offset-2 focus-visible:after:outline-accent"
            >
              {text}
            </Link>
            <IconButton label={`Remove “${text}” from recent searches`} size="sm" className="relative" onClick={() => remove(i)}>
              <X className="h-4 w-4" />
            </IconButton>
          </li>
        ))}
      </ul>
    </Section>
  );
}

/** A song that was found. It plays by itself: the others only match the text. */
const Hit = memo(function Hit({ song, banned, ...state }: RowState & { song: ListSong; banned: boolean }) {
  return (
    <SongRow as="li" song={song} {...state} className="flex items-center gap-3 p-2">
      <SongArt id={song.id} name={song.album || song.title} {...state} />
      <div className="min-w-0">
        <div className="flex items-center gap-2">
          <span className={clsx('truncate font-medium', state.mark && 'text-accent', banned && 'opacity-50')}>{song.title}</span>
          {banned && <BannedMark />}
        </div>
        <div className="truncate text-[13px] text-muted">
          <ArtistLinks artists={song.artists} text={song.artist} />
          {song.album && (
            <>
              {' · '}
              <ReleaseLink song={song} />
            </>
          )}
        </div>
      </div>
    </SongRow>
  );
});

/** Plays a station that was found, or pauses it. */
function useStationPlay({ station_id: id = '', title: name }: SearchHit) {
  const player = usePlayer();
  const active = player.station?.id === id;
  return { active, playing: active && player.playing, onPlay: () => (active ? player.toggle() : void player.playStation({ id, name })) };
}

/** A station as a row with its button. All have the same height, so the songs below keep their place. */
function StationTile({ hit }: { hit: SearchHit }) {
  const { active, playing, onPlay } = useStationPlay(hit);
  return (
    <li className="relative flex h-20 min-w-0 items-center gap-3 rounded-lg bg-card p-2.5 transition hover:bg-raised">
      <Art src={stationCover(hit.station_id ?? '')} name={hit.title} className="h-[60px] w-[60px]" />
      <div className="min-w-0 flex-1">
        <Link
          to={`/station/${hit.station_id}`}
          className={clsx(
            'block truncate font-semibold after:absolute after:inset-0 after:rounded-lg focus-visible:outline-none focus-visible:after:outline focus-visible:after:outline-2 focus-visible:after:-outline-offset-2 focus-visible:after:outline-accent',
            active && 'text-accent',
          )}
        >
          {hit.title}
        </Link>
        <div className="truncate text-[13px] text-muted">{REASONS[hit.reason] ?? 'Station'}</div>
      </div>
      <PlayButton size="md" playing={playing} label={`${playing ? 'Pause' : 'Play'} ${hit.title}`} onClick={onPlay} className="relative" />
    </li>
  );
}

function StationHitCard({ hit }: { hit: SearchHit }) {
  return (
    <Card
      to={`/station/${hit.station_id}`}
      art={<Art src={stationCover(hit.station_id ?? '')} name={hit.title} className="aspect-square w-full shadow-lift" />}
      title={hit.title}
      subtitle={REASONS[hit.reason] ?? 'Station'}
      playLabel={`Play ${hit.title}`}
      {...useStationPlay(hit)}
    />
  );
}

/** As high as three station tiles. */
const TOP_HEIGHT = 'h-64';
const Pill = ({ children }: { children: ReactNode }) => <span className="rounded-full bg-base px-2.5 py-1 text-[12px] font-bold text-ink">{children}</span>;
const TOP_TITLE = 'line-clamp-2 break-words text-2xl font-black leading-tight tracking-tight';

/** The best match, when it is something with a page of its own. */
function TopCard({ to, art, title, kind, about, active, playing, playLabel, onPlay }: { to: string; art: ReactNode; title: string; kind: string; about?: string; playLabel: string } & ReturnType<typeof useListPlay>) {
  return (
    <div className={clsx('relative flex flex-col justify-between rounded-lg bg-card p-5 transition hover:bg-raised', TOP_HEIGHT)}>
      {art}
      <div className="min-w-0 pr-14">
        <Link
          to={to}
          className={clsx(
            TOP_TITLE,
            'after:absolute after:inset-0 after:rounded-lg focus-visible:outline-none focus-visible:after:outline focus-visible:after:outline-2 focus-visible:after:outline-accent',
            active && 'text-accent',
          )}
        >
          {title}
        </Link>
        <div className="mt-2 flex items-center gap-2 text-sm text-muted">
          <Pill>{kind}</Pill>
          <span className="truncate">{about}</span>
        </div>
      </div>
      <PlayButton size="md" playing={playing} label={playing ? playLabel.replace(/^Play/, 'Pause') : playLabel} onClick={onPlay} className="absolute bottom-5 right-5" />
    </div>
  );
}

const TOP_ART = 'h-24 w-24 shadow-lift';

function TopStation({ hit }: { hit: SearchHit }) {
  return (
    <TopCard
      to={`/station/${hit.station_id}`}
      art={<Art src={stationCover(hit.station_id ?? '')} name={hit.title} className={TOP_ART} />}
      title={hit.title}
      kind="Station"
      about={hit.reason === 'station' ? undefined : REASONS[hit.reason]}
      playLabel={`Play ${hit.title}`}
      {...useStationPlay(hit)}
    />
  );
}

function TopArtist({ artist, songs }: { artist: Extract<TopResult, { kind: 'artist' }>['artist']; songs: SongList }) {
  return (
    <TopCard
      to={`/artist/${artist.id}`}
      art={<Art src={artistCover(artist.id)} name={artist.name} rounded="full" className={TOP_ART} />}
      title={artist.name}
      kind="Artist"
      about={artist.song_count === undefined ? undefined : plural(artist.song_count, 'song')}
      playLabel={`Play songs by ${artist.name}`}
      {...useListPlay(songs)}
    />
  );
}

function TopPlaylist({ playlist }: { playlist: Found }) {
  return (
    <TopCard
      to={`/personal-playlist/${playlist.id}`}
      art={<Art src={personalPlaylistCover(playlist)} name={playlist.name} className={TOP_ART} />}
      title={playlist.name}
      kind="Your playlist"
      about={plural(playlist.song_count, 'song')}
      playLabel={`Play ${playlist.name}`}
      {...useListPlay(unreadPlaylist(playlist))}
    />
  );
}

function TopRelease({ release, songs }: { release: Extract<TopResult, { kind: 'release' }>['release']; songs: SongList }) {
  return (
    <TopCard
      to={`/release/${release.id}`}
      art={<Art src={releaseCover(release.id)} name={release.title} className={TOP_ART} />}
      title={release.title}
      kind="Release"
      about={releaseSubtitle(release)}
      playLabel={`Play ${release.title}`}
      {...useListPlay(songs)}
    />
  );
}

/** A song has no page: the card plays it, and links to its artists and release. */
function TopSong({ song, ...state }: RowState & { song: ListSong }) {
  return (
    <div className={clsx('rounded-lg bg-card [&>*]:h-full', TOP_HEIGHT)}>
      <SongRow song={song} {...state} className="flex h-full flex-col justify-between p-5 pr-0">
        <Art src={coverUrl(song.id)} name={song.album || song.title} className={TOP_ART} />
        <div className="min-w-0">
          <div className={clsx(TOP_TITLE, state.mark && 'text-accent')}>{song.title}</div>
          <div className="mt-2 flex items-center gap-2 text-sm text-muted">
            <Pill>Song</Pill>
            <span className="min-w-0 truncate">
              <ArtistLinks artists={song.artists} text={song.artist} />
              {song.album && (
                <>
                  {' · '}
                  <ReleaseLink song={song} />
                </>
              )}
            </span>
          </div>
        </div>
      </SongRow>
    </div>
  );
}

/** A playlist of the user that was found, with the version that its cover needs. */
type Found = PersonalPlaylistHit & { version?: string };
const NONE: PersonalPlaylistHit[] = [];

/** The search does not say which version of a playlist it found. The list of them does. */
function useVersions(hits: readonly PersonalPlaylistHit[]): Found[] {
  const { data } = usePersonalPlaylists({ enabled: hits.length > 0 });
  return hits.map((hit) => ({ ...hit, version: data?.find((p) => p.id === hit.id)?.version }));
}

/** Stands where results will be, with their size, so that nothing moves when they come. */
const Placeholder = ({ className }: { className: string }) => <div aria-hidden className={clsx('animate-pulse rounded-lg bg-card', className)} />;
const placeholders = (className: string) => Array.from({ length: FEW }, (_, i) => <Placeholder key={i} className={className} />);

/** One of the two requests of a search. */
type Part = { waits: boolean; failed: boolean; again: () => void };
const partOf = (q: ReturnType<typeof useSearch> | ReturnType<typeof useStationSearch>): Part => ({
  // The results of the text before are none for this one.
  waits: q.isPending || q.isPlaceholderData,
  failed: q.isError,
  again: () => void q.refetch(),
});

/** What shows in place of results: that they are still to come, could not be loaded, or that there are none. */
function Instead({ part, what, loading, none }: { part: Part; what: string; loading: ReactNode; none: ReactNode }) {
  if (part.waits) return <>{loading}</>;
  if (!part.failed) return <>{none}</>;
  return (
    <div className="flex flex-wrap items-center gap-3 py-2">
      <ErrorText error={`Could not load ${what}`} />
      <Button size="sm" onClick={part.again}>
        Try again
      </Button>
    </div>
  );
}

function Results({ query, kind, onUsed }: { query: string; kind: Kind | null; onUsed: () => void }) {
  const player = usePlayer();
  const stationSearch = useStationSearch(query);
  const librarySearch = useSearch(query);
  const { artistSongs, releaseSongs } = useUnreadLists();
  const [fromStations, fromLibrary] = [partOf(stationSearch), partOf(librarySearch)];
  const found = fromLibrary.waits ? undefined : librarySearch.data;
  const stations = (fromStations.waits ? undefined : stationSearch.data?.results) ?? [];
  const { artists = [], releases = [] } = found ?? {};
  const playlists = useVersions(found?.personal_playlists ?? NONE);
  const tracks = found?.tracks;
  const list = useMemo<SongList & { songs: ListSong[] }>(
    () => ({
      source: { type: 'search', name: `Search: ${query}`, href: `/search?${new URLSearchParams({ q: query })}` },
      songs: (tracks ?? []).map((t) => ({ ...t, key: t.id })),
    }),
    [query, tracks],
  );
  const { songs } = list;
  const { markOf, pauses, onPlay, onMenu } = useSongList(list, { only: true });
  const rowOf = (key: string): RowState => ({ mark: markOf(key), pauses: pauses(key), onPlay, onMenu });

  // The best of all, so it waits for both. A request that failed has nothing to add.
  const ready = !fromStations.waits && !fromLibrary.waits;
  const top = ready ? topResult({ text: query, searched: stationSearch.data?.query, stations, playlists, artists, releases, songs, banned: player.banned }) : null;
  const topPlaylist = top?.kind === 'playlist' ? playlists.find((p) => p.id === top.playlist.id) : undefined;
  const topSong = top?.kind === 'song' ? songs.find((s) => s.id === top.song.id) : undefined;

  const counts: Record<Kind, number> = { stations: stations.length, songs: songs.length, playlists: playlists.length, artists: artists.length, releases: releases.length };
  const shown = KINDS.filter((k) => !kind || k.id === kind);
  const summary = shown.filter((k) => counts[k.id]).map((k) => plural(counts[k.id], k.one));
  const said = useDebounced(ready ? `${summary.join(', ') || 'No results'} for “${query}”` : '', SAID_AFTER_MS);

  const nothing = ready && !fromStations.failed && !fromLibrary.failed && !Object.values(counts).some(Boolean);
  const failed = player.error?.href;
  const mine =
    !!failed &&
    (failed === list.source.href ||
      stations.some((h) => stationSource({ id: h.station_id ?? '', name: h.title }).href === failed) ||
      playlists.some((p) => personalPlaylistSource(p).href === failed) ||
      artists.some((a) => `/artist/${a.id}` === failed) ||
      releases.some((r) => `/release/${r.id}` === failed));

  const songRows = (some: ListSong[]) => (
    <ul data-results className="grid gap-x-4 gap-y-1 xl:grid-cols-2">
      {some.map((t) => (
        <Hit key={t.key} song={t} banned={player.banned(t)} {...rowOf(t.key)} />
      ))}
    </ul>
  );
  const playlistCards = (n: number) => (
    <CardGrid>
      {playlists.slice(0, n).map((p) => (
        <PersonalPlaylistCard key={p.id} playlist={p} />
      ))}
    </CardGrid>
  );
  const artistCards = (n: number) => (
    <CardGrid>
      {artists.slice(0, n).map((a) => (
        <ArtistCard key={a.id} artist={a} songs={artistSongs(a)} />
      ))}
    </CardGrid>
  );
  const releaseCards = (n: number) => (
    <CardGrid>
      {releases.slice(0, n).map((r) => (
        <ReleaseCard key={r.id} release={r} songs={releaseSongs(r)} />
      ))}
    </CardGrid>
  );
  const LIBRARY = 'songs, artists and releases';
  const songPlaces = <div className="grid gap-x-4 gap-y-1 xl:grid-cols-2">{placeholders('h-14')}</div>;
  const cardPlaces = <CardGrid>{placeholders('m-3 aspect-square')}</CardGrid>;
  const no = (what: string) => <p className="text-sm text-muted">No {what} match.</p>;

  return (
    // A search counts once one of its results is pressed.
    <div onClickCapture={(e) => (e.target as Element).closest('a, button')?.closest('[data-results]') && onUsed()}>
      <p role="status" className="sr-only">
        {said}
      </p>
      {mine && (
        <div className="mb-4">
          <ErrorText error={player.error?.message} />
        </div>
      )}
      {nothing ? (
        <Empty title={`No results for “${query}”`}>Try a genre, a playlist name or an artist.</Empty>
      ) : kind ? (
        <Section title={KINDS.find((k) => k.id === kind)!.label}>
          {counts[kind] === 0 ? (
            <Instead
              part={kind === 'stations' ? fromStations : fromLibrary}
              what={kind === 'stations' ? 'stations' : LIBRARY}
              loading={kind === 'songs' ? songPlaces : cardPlaces}
              none={<Empty title={kind === 'playlists' ? `No playlist of yours matches “${query}”` : `No ${kind} match “${query}”`} />}
            />
          ) : kind === 'songs' ? (
            songRows(songs)
          ) : (
            <div data-results>
              {kind === 'playlists' && playlistCards(playlists.length)}
              {kind === 'artists' && artistCards(artists.length)}
              {kind === 'releases' && releaseCards(releases.length)}
              {kind === 'stations' && (
                <CardGrid>
                  {stations.map((h) => (
                    <StationHitCard key={h.id} hit={h} />
                  ))}
                </CardGrid>
              )}
            </div>
          )}
        </Section>
      ) : (
        <>
          <div className="grid gap-x-6 lg:grid-cols-[minmax(0,2fr)_minmax(0,3fr)]">
            <Section title="Top result">
              <div data-results>
                {!ready ? (
                  <Placeholder className={TOP_HEIGHT} />
                ) : top?.kind === 'station' ? (
                  <TopStation hit={top.hit} />
                ) : topPlaylist ? (
                  <TopPlaylist playlist={topPlaylist} />
                ) : top?.kind === 'artist' ? (
                  <TopArtist artist={top.artist} songs={artistSongs(top.artist)} />
                ) : top?.kind === 'release' ? (
                  <TopRelease release={top.release} songs={releaseSongs(top.release)} />
                ) : topSong ? (
                  <TopSong song={topSong} {...rowOf(topSong.key)} />
                ) : (
                  <div className={clsx('flex items-center rounded-lg bg-card p-5 text-sm text-muted', TOP_HEIGHT)}>No top result.</div>
                )}
              </div>
            </Section>
            <Section title="Stations">
              {/* One row to scroll through on a phone, three rows next to the top result. */}
              <div className="h-20 lg:h-64">
                {stations.length > 0 ? (
                  <ul data-results className="-mx-4 grid h-full auto-cols-[min(18rem,80%)] grid-flow-col grid-rows-1 gap-2 overflow-x-auto px-4 lg:mx-0 lg:auto-cols-[minmax(0,1fr)] lg:grid-rows-3 lg:overflow-visible lg:px-0">
                    {stations.slice(0, FEW).map((h) => (
                      <StationTile key={h.id} hit={h} />
                    ))}
                  </ul>
                ) : (
                  <Instead part={fromStations} what="stations" loading={<Placeholder className="h-full" />} none={no('stations')} />
                )}
              </div>
            </Section>
          </div>
          <Section title="Songs">
            {songs.length > 0 ? songRows(songs.slice(0, FEW)) : <Instead part={fromLibrary} what={LIBRARY} loading={songPlaces} none={no('songs')} />}
          </Section>
          {playlists.length > 0 && (
            <Section title="Your playlists">
              <div data-results>{playlistCards(FEW)}</div>
            </Section>
          )}
          {artists.length > 0 && (
            <Section title="Artists">
              <div data-results>{artistCards(FEW)}</div>
            </Section>
          )}
          {releases.length > 0 && (
            <Section title="Releases">
              <div data-results>{releaseCards(FEW)}</div>
            </Section>
          )}
        </>
      )}
    </div>
  );
}

export function SearchPage() {
  const { text: q, setText: setQ, query } = useSearchText('type');
  const [params, setParams] = useSearchParams();
  const recent = useRecentSearches();
  const field = useRef<HTMLInputElement>(null);
  const searching = query.length > 1;
  const kind = KINDS.find((k) => k.id === params.get('type'))?.id ?? null;
  /** In the address, so that back and forward go through the filters. */
  const show = (next: Kind | null) => {
    if (next === kind) return;
    const to = new URLSearchParams(params);
    if (next) to.set('type', next);
    else to.delete('type');
    setParams(to);
  };
  const onKeyDown = (e: KeyboardEvent) => {
    if (e.key === 'Enter' && !e.nativeEvent.isComposing && q.trim().length > 1) recent.remember(q);
  };

  return (
    <div className="pt-1">
      {/* It lies over the top bar, and leaves the account button free. */}
      <div className="sticky top-3 z-30 -mt-14 mb-8 ml-0 mr-12 max-w-md md:ml-24">
        <label className="flex h-12 items-center gap-3 rounded-full bg-raised px-4 ring-ink focus-within:ring-2">
          <SearchIcon className="h-5 w-5 text-muted" aria-hidden />
          <input
            ref={field}
            // Not over results the user comes back to: a phone would open its keyboard.
            autoFocus={!query}
            value={q}
            onChange={(e) => setQ(e.target.value)}
            onKeyDown={onKeyDown}
            placeholder="Stations, songs, playlists, artists"
            aria-label="Search"
            className="min-w-0 flex-1 bg-transparent text-[15px] outline-none placeholder:text-faint"
          />
          {q && (
            <IconButton
              label="Clear search"
              size="sm"
              onClick={() => {
                setQ('');
                field.current?.focus();
              }}
            >
              <X className="h-4 w-4" />
            </IconButton>
          )}
        </label>
      </div>

      {searching ? (
        <>
          <div role="group" aria-label="Filter results" className="mb-6 flex flex-wrap gap-2">
            <Chip selected={!kind} onClick={() => show(null)}>
              All
            </Chip>
            {KINDS.map((k) => (
              <Chip key={k.id} selected={kind === k.id} onClick={() => show(kind === k.id ? null : k.id)}>
                {k.label}
              </Chip>
            ))}
          </div>
          <Results query={query} kind={kind} onUsed={() => recent.remember(query)} />
        </>
      ) : (
        <>
          <RecentSearches recent={recent} field={field} />
          <BrowseGenres />
        </>
      )}
    </div>
  );
}
