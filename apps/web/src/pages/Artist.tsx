import { useId, useMemo, useState } from 'react';
import { Link, useNavigate, useParams } from 'react-router-dom';
import type { ArtistPage as Artist, ArtistRelease } from '@/api/types';
import { plural, quoted } from '@/lib/format';
import { isMissing, useArtist, useGenreNames, useSaveStation } from '@/lib/queries';
import { coverUrl, usePlayer } from '@/player/PlayerProvider';
import { artistList, stationSource, type SongList } from '@/player/source';
import { HeroBody, HeroHeader, artistCover, useArtColor } from '@/components/media';
import { ListButtons, ListError, NumberedSong, useSongList } from '@/components/songs';
import { Art, Button, Empty, ErrorText, Modal, PlayButton, PlayGlyph, Spinner } from '@/components/ui';
import { SwitchButton, useFollowed } from '@/components/your-music';

/** How many releases, and how many songs of each, show before the buttons for more. */
const RELEASES = 5;
const SONGS = 3;

/**
 * Follows the artist. One without songs is only there for who follows them or
 * has their station: without either their page is gone, and they cannot be
 * followed again. So this asks first then, and goes to the artists that are left.
 */
function Follow({ artist, describedBy }: { artist: Artist; describedBy: string }) {
  const { on, press } = useFollowed(artist);
  const [asking, setAsking] = useState(false);
  const navigate = useNavigate();
  const last = on && artist.song_count === 0 && !artist.station;
  return (
    <>
      <SwitchButton on={on} onPress={last ? () => setAsking(true) : press} label={`Follow ${artist.name}`} words={['Follow', 'Following']} describedBy={describedBy} />
      {asking && (
        <Modal
          title={`Unfollow ${quoted(artist.name)}?`}
          open
          onClose={() => setAsking(false)}
          footer={
            <>
              <Button data-first onClick={() => setAsking(false)}>
                Cancel
              </Button>
              <Button
                variant="danger"
                onClick={() => {
                  press();
                  navigate('/library?tab=artists', { replace: true });
                }}
              >
                Unfollow
              </Button>
            </>
          }
        >
          <p>They have no songs in the library right now, so this page goes too. You can follow them again once they have songs here.</p>
        </Modal>
      )}
    </>
  );
}

/** Starts the artist station; once the user has it, plays it and links to it. Next to it, follows the artist and plays their own songs. */
function Actions({ artist, list }: { artist: Artist; list: SongList }) {
  const player = usePlayer();
  const save = useSaveStation();
  const station = artist.station;
  const active = !!station && player.station?.id === station.id;
  const songs = list.songs.length > 0 && <ListButtons list={list} what={`songs by ${artist.name}`} />;
  const about = useId();
  const follow = <Follow artist={artist} describedBy={about} />;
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
            {follow}
            <Link to={`/station/${station.id}`} className="text-sm font-semibold hover:underline">
              Go to your artist station
            </Link>
            {songs}
          </>
        ) : artist.song_count === 0 ? (
          follow
        ) : (
          <>
            <Button
              variant="primary"
              loading={save.isPending}
              onClick={() => save.mutate({ body: { artist_id: artist.id } }, { onSuccess: (s) => void player.playStation(s) })}
            >
              {!save.isPending && <PlayGlyph className="h-4 w-4" />} Start station
            </Button>
            {follow}
            <span className="min-w-0 break-words text-[13px] text-muted">Plays {artist.name}
              {artist.similar_count !== 0 && ' and songs that sound similar'}
            </span>
            {songs}
          </>
        )}
      </div>
      <p id={about} className="mt-3 text-[13px] text-muted">
        Following is for new songs by them in this library. Nothing outside it is looked up.
      </p>
      <ErrorText error={save.error ?? (station && player.error?.href === stationSource(station).href ? player.error.message : null)} />
      <ListError list={list} />
    </div>
  );
}

function Release({ release, rows }: { release: ArtistRelease; rows: ReturnType<typeof useSongList> }) {
  const [all, setAll] = useState(false);
  const title = release.title ?? 'Songs without a release';
  const { banned } = usePlayer();
  const songs = all ? release.songs : release.songs.slice(0, SONGS);
  const more = release.songs.length - songs.length;
  return (
    <section className="mb-8" aria-label={title}>
      <div className="mb-2 flex items-center gap-3">
        <Art src={coverUrl(release.songs[0].id)} name={title} className="h-12 w-12" />
        <div className="min-w-0">
          <h2 className="truncate font-bold">
            {release.id ? (
              <Link to={`/release/${release.id}`} className="rounded-sm hover:underline focus-visible:underline focus-visible:outline focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-accent">
                {title}
              </Link>
            ) : (
              title
            )}
          </h2>
          <p className="text-[13px] text-muted">{plural(release.songs.length, 'song')}</p>
        </div>
      </div>
      <ol>
        {songs.map((t, i) => (
          <NumberedSong key={t.id} song={t} n={i + 1} banned={banned(t)} mark={rows.markOf(t.id)} pauses={rows.pauses(t.id)} onPlay={rows.onPlay} onMenu={rows.onMenu} />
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
  const list = useMemo(() => artistList(artist), [artist]);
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
        <Actions artist={artist} list={list} />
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
  const artist = useArtist(id, true);
  if (artist.isLoading) return <Spinner />;
  // First: an artist who is gone can still be here from an earlier visit.
  if (isMissing(artist.error)) return <Empty title="Artist not found">No song in the library credits them any more.</Empty>;
  if (artist.data) return <ArtistView key={id} artist={artist.data} />;
  return (
    <Empty title="Could not load this artist" action={<Button onClick={() => void artist.refetch()}>Try again</Button>}>
      {artist.error?.message}
    </Empty>
  );
}
