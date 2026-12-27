import { memo, useMemo, useState } from 'react';
import { Link, useParams } from 'react-router-dom';
import clsx from 'clsx';
import { ApiError } from '@/api/client';
import type { ArtistPage as Artist, ArtistRelease, Track } from '@/api/types';
import { formatDuration, plural } from '@/lib/format';
import { useArtist, useGenreNames, useSaveStation } from '@/lib/queries';
import { coverUrl, usePlayer } from '@/player/PlayerProvider';
import { stationSource, type SongList } from '@/player/source';
import { ArtistLinks, HeroBody, HeroHeader, artistCover, useArtColor } from '@/components/media';
import { ListButtons, ListError, SongNumber, SongRow, useSongList, type RowState } from '@/components/songs';
import { Art, Button, Empty, ErrorText, PlayButton, PlayGlyph, Spinner } from '@/components/ui';

/** How many releases, and how many songs of each, show before the buttons for more. */
const RELEASES = 5;
const SONGS = 3;

/** Starts the artist station; once the user has it, plays it and links to it. Next to it, plays the artist's own songs. */
function Actions({ artist, list }: { artist: Artist; list: SongList }) {
  const player = usePlayer();
  const save = useSaveStation();
  const station = artist.station;
  const active = !!station && player.station?.id === station.id;
  const songs = list.songs.length > 0 && <ListButtons list={list} what={`songs by ${artist.name}`} />;
  return (
    <div className="py-6">
      <div className="flex flex-wrap items-center gap-4">
        {station ? (
          <>
            <PlayButton
              playing={active && player.playing}
              label={active && player.playing ? 'Pause' : `Play ${station.name}`}
              onClick={() => (active ? player.toggle() : void player.playStation(station))}
            />
            <Link to={`/station/${station.id}`} className="text-sm font-semibold hover:underline">
              Go to your artist station
            </Link>
            {songs}
          </>
        ) : (
          <>
            <Button
              variant="primary"
              loading={save.isPending}
              onClick={() => save.mutate({ body: { artist_id: artist.id } }, { onSuccess: (s) => void player.playStation(s) })}
            >
              {!save.isPending && <PlayGlyph className="h-4 w-4" />} Start station
            </Button>
            <span className="text-[13px] text-muted">Plays {artist.name}
              {artist.similar_count !== 0 && ' and songs that sound similar'}
            </span>
            {songs}
          </>
        )}
      </div>
      <ErrorText error={save.error ?? (station && player.error?.href === stationSource(station).href ? player.error.message : null)} />
      <ListError list={list} />
    </div>
  );
}

const Row = memo(function Row({ song, n, ...state }: RowState & { song: Track; n: number }) {
  return (
    <SongRow
      as="li"
      song={{ ...song, key: song.id }}
      {...state}
      className="grid grid-cols-[1.5rem_minmax(0,1fr)_auto] items-center gap-4 px-3 py-2 text-sm"
    >
      <SongNumber n={n} {...state} />
      <span className="min-w-0">
        <span className={clsx('block truncate font-medium', state.mark && 'text-accent')}>{song.title}</span>
        <span className="block truncate text-[13px] text-muted">
          <ArtistLinks artists={song.artists} text={song.artist} />
        </span>
      </span>
      <span className="text-[13px] tabular-nums text-muted">{formatDuration(song.duration_seconds)}</span>
    </SongRow>
  );
});

function Release({ release, rows }: { release: ArtistRelease; rows: ReturnType<typeof useSongList> }) {
  const [all, setAll] = useState(false);
  const title = release.title ?? 'Songs without a release';
  const songs = all ? release.songs : release.songs.slice(0, SONGS);
  const more = release.songs.length - songs.length;
  return (
    <section className="mb-8" aria-label={title}>
      <div className="mb-2 flex items-center gap-3">
        <Art src={coverUrl(release.songs[0].id)} name={title} className="h-12 w-12" />
        <div className="min-w-0">
          <h2 className="truncate font-bold">{title}</h2>
          <p className="text-[13px] text-muted">{plural(release.songs.length, 'song')}</p>
        </div>
      </div>
      <ol>
        {songs.map((t, i) => (
          <Row key={t.id} song={t} n={i + 1} mark={rows.markOf(t.id)} pauses={rows.pauses(t.id)} onPlay={rows.onPlay} onMenu={rows.onMenu} />
        ))}
      </ol>
      {more > 0 && (
        <Button size="sm" variant="ghost" aria-label={`Show ${more} more of ${title}`} onClick={() => setAll(true)}>
          Show {more} more
        </Button>
      )}
    </section>
  );
}

function ArtistView({ artist }: { artist: Artist }) {
  const genreName = useGenreNames();
  const color = useArtColor(artistCover(artist.id), artist.name);
  const [all, setAll] = useState(false);
  // Every song of the artist, also those the page does not show yet.
  const list = useMemo<SongList>(
    () => ({
      source: { type: 'artist', id: artist.id, name: artist.name, href: `/artist/${artist.id}` },
      songs: artist.releases.flatMap((r) => r.songs.map((t) => ({ ...t, key: t.id }))),
    }),
    [artist],
  );
  const rows = useSongList(list);
  const releases = all ? artist.releases : artist.releases.slice(0, RELEASES);
  const more = artist.releases.length - releases.length;
  // The songs without a release come as one more group.
  const released = artist.releases.filter((r) => r.id).length;
  return (
    <>
      <HeroHeader
        color={color}
        art={<Art src={artistCover(artist.id)} name={artist.name} className="aspect-square w-full" />}
        kind="Artist"
        title={artist.name}
        meta={
          <>
            <span className="font-semibold">{plural(artist.song_count, 'song')}</span>
            {released > 0 && (
              <>
                <span className="mx-1.5">•</span>
                {plural(released, 'release')}
              </>
            )}
            {artist.main_genres.length > 0 && <span className="mx-1.5">•</span>}
            {artist.main_genres.map((g, i) => (
              <span key={g}>
                {i > 0 && ', '}
                <Link to={`/genre/${g}`} className="font-semibold hover:underline">
                  {genreName(g)}
                </Link>
              </span>
            ))}
          </>
        }
      />
      <HeroBody color={color}>
        {(artist.song_count > 0 || artist.station) && <Actions artist={artist} list={list} />}
        {releases.map((r) => (
          <Release key={r.id ?? 'none'} release={r} rows={rows} />
        ))}
        {more > 0 && (
          <Button onClick={() => setAll(true)}>
            Show {plural(more, 'more release')}
          </Button>
        )}
        {artist.releases.length === 0 && <Empty title="No songs right now">{artist.name} has no songs in the library right now.</Empty>}
      </HeroBody>
    </>
  );
}

/** An artist's page: their songs by release, and a station of them. */
export function ArtistPage() {
  const { id = '' } = useParams();
  const artist = useArtist(id);
  if (artist.isLoading) return <Spinner />;
  if (artist.data) return <ArtistView key={id} artist={artist.data} />;
  if (artist.error instanceof ApiError && [400, 404].includes(artist.error.status))
    return <Empty title="Artist not found">No song in the library credits them any more.</Empty>;
  return (
    <Empty title="Could not load this artist" action={<Button onClick={() => void artist.refetch()}>Try again</Button>}>
      {artist.error?.message}
    </Empty>
  );
}
