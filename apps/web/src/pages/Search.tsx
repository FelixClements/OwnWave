import { memo, useMemo } from 'react';
import { Link } from 'react-router-dom';
import clsx from 'clsx';
import { Search as SearchIcon, X } from 'lucide-react';
import type { Station } from '@/api/types';
import { nameColor, rgb } from '@/lib/color';
import { useSearchText } from '@/lib/debounce';
import { useBrowse, useSearch, useStationSearch, useStations } from '@/lib/queries';
import { usePlayer } from '@/player/PlayerProvider';
import type { ListSong, SongList } from '@/player/source';
import { ArtistLinks, CardGrid, Section, StationCard, stationCover } from '@/components/media';
import { ListError, SongArt, SongRow, useSongList, type RowState } from '@/components/songs';
import { Art, Empty, IconButton, PlayButton, Spinner } from '@/components/ui';

const REASONS: Record<string, string> = {
  station: 'Station',
  genre: 'Genre match',
  playlist: 'From a matching playlist',
  artist: 'Has this artist',
};

function TopResult({ station, reason }: { station: Station; reason: string }) {
  const player = usePlayer();
  const active = player.station?.id === station.id;
  return (
    <Link to={`/station/${station.id}`} className="group relative flex flex-col gap-5 rounded-lg bg-card p-5 transition hover:bg-raised">
      <Art src={stationCover(station.id)} name={station.name} className="h-24 w-24 shadow-lift" />
      <div>
        <div className="text-3xl font-black tracking-tight">{station.name}</div>
        <div className="mt-1 text-sm text-muted">
          <span className="rounded-full bg-base px-2.5 py-1 text-[12px] font-bold text-ink">{REASONS[reason] ?? 'Station'}</span>
        </div>
      </div>
      <PlayButton
        size="md"
        playing={active && player.playing}
        label={`Play ${station.name}`}
        onClick={() => (active ? player.toggle() : void player.playStation(station))}
        className="absolute bottom-5 right-5 opacity-0 transition group-hover:opacity-100"
      />
    </Link>
  );
}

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

/** A song that was found. It plays by itself: the others only match the text. */
const Hit = memo(function Hit({ song, album, ...state }: RowState & { song: ListSong; album?: boolean }) {
  return (
    <SongRow as="li" song={song} {...state} className="flex items-center gap-3 p-2">
      <SongArt id={song.id} name={song.album || song.title} {...state} />
      <div className="min-w-0">
        <div className={clsx('truncate font-medium', state.mark && 'text-accent')}>{song.title}</div>
        <div className="truncate text-[13px] text-muted">
          <ArtistLinks artists={song.artists} text={song.artist} />
          {album && song.album && ` · ${song.album}`}
        </div>
      </div>
    </SongRow>
  );
});

export function SearchPage() {
  const { text: q, setText: setQ, query } = useSearchText();
  const stations = useStationSearch(query);
  const library = useSearch(query);
  const { data: all = [] } = useStations();
  const byId = new Map(all.map((s) => [s.id, s]));

  const hits = (stations.data?.results ?? []).map((h) => ({ hit: h, station: byId.get(h.station_id ?? '') })).filter((x) => x.station);
  const found = library.data?.tracks;
  const list = useMemo<SongList & { songs: ListSong[] }>(
    () => ({
      source: { type: 'search', name: `Search: ${query}`, href: `/search?${new URLSearchParams({ q: query })}` },
      songs: (found ?? []).map((t) => ({ ...t, key: t.id })),
    }),
    [query, found],
  );
  const { markOf, pauses, onPlay, onMenu } = useSongList(list, { only: true });
  const tracks = list.songs;
  const artists = library.data?.artists ?? [];
  const searching = query.length > 1;

  return (
    <div className="pt-1">
      <div className="sticky top-3 z-30 -mt-14 mb-8 ml-0 max-w-md md:ml-24">
        <label className="flex h-12 items-center gap-3 rounded-full bg-raised px-4 ring-ink focus-within:ring-2">
          <SearchIcon className="h-5 w-5 text-muted" aria-hidden />
          <input
            autoFocus
            value={q}
            onChange={(e) => setQ(e.target.value)}
            placeholder="Stations, genres, playlists, artists"
            aria-label="Search"
            className="min-w-0 flex-1 bg-transparent text-[15px] outline-none placeholder:text-faint"
          />
          {q && (
            <IconButton label="Clear search" size="sm" onClick={() => setQ('')}>
              <X className="h-4 w-4" />
            </IconButton>
          )}
        </label>
      </div>

      {!searching ? (
        <BrowseGenres />
      ) : stations.isLoading && library.isLoading ? (
        <Spinner />
      ) : hits.length === 0 && tracks.length === 0 && artists.length === 0 ? (
        <Empty title={`No results for “${query}”`}>Try a genre, a playlist name or an artist.</Empty>
      ) : (
        <>
          <ListError list={list} />
          {hits.length > 0 && (
            <div className="mb-10 grid gap-6 lg:grid-cols-[minmax(0,2fr)_minmax(0,3fr)]">
              <div>
                <h2 className="mb-3 text-2xl font-bold">Top result</h2>
                <TopResult station={hits[0].station!} reason={hits[0].hit.reason} />
              </div>
              <div>
                <h2 className="mb-3 text-2xl font-bold">Tracks</h2>
                {tracks.length === 0 ? (
                  <p className="text-sm text-muted">No tracks match.</p>
                ) : (
                  <ul>
                    {tracks.slice(0, 4).map((t) => (
                      <Hit key={t.key} song={t} album mark={markOf(t.key)} pauses={pauses(t.key)} onPlay={onPlay} onMenu={onMenu} />
                    ))}
                  </ul>
                )}
              </div>
            </div>
          )}
          {hits.length > 1 && (
            <Section title="Stations">
              <CardGrid>
                {hits.slice(1).map(({ hit, station }) => (
                  <StationCard key={station!.id} station={station!} subtitle={REASONS[hit.reason]} />
                ))}
              </CardGrid>
            </Section>
          )}
          {hits.length === 0 && tracks.length > 0 && (
            <Section title="Tracks in your library">
              <p className="mb-3 text-sm text-muted">No station plays these yet: add a playlist that has them.</p>
              <ul className="grid gap-1 md:grid-cols-2">
                {tracks.slice(0, 20).map((t) => (
                  <Hit key={t.key} song={t} mark={markOf(t.key)} pauses={pauses(t.key)} onPlay={onPlay} onMenu={onMenu} />
                ))}
              </ul>
            </Section>
          )}
          {artists.length > 0 && (
            <Section title="Artists">
              <div className="flex flex-wrap gap-2">
                {artists.slice(0, 20).map((a) => (
                  <Link key={a.id} to={`/artist/${a.id}`} className="rounded-full bg-raised px-4 py-2 text-sm font-semibold hover:bg-line">
                    {a.name}
                  </Link>
                ))}
              </div>
            </Section>
          )}
        </>
      )}
    </div>
  );
}
