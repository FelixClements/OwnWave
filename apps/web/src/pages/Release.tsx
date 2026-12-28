import { Fragment, useMemo, type ReactNode } from 'react';
import { Navigate, useParams } from 'react-router-dom';
import { ListPlus } from 'lucide-react';
import type { ReleasePage as Release } from '@/api/types';
import { discsOf } from '@/lib/discs';
import { formatDuration, plural } from '@/lib/format';
import { isMissing, useMovedRelease, useRelease } from '@/lib/queries';
import { usePlayer } from '@/player/PlayerProvider';
import { releaseList } from '@/player/source';
import { ArtistLinks, HeroBody, HeroHeader, releaseCover, useArtColor } from '@/components/media';
import { useAddToPlaylist } from '@/components/personal-playlists';
import { ListButtons, ListError, NumberedSong, useSongList } from '@/components/songs';
import { Art, Button, Empty, Spinner } from '@/components/ui';
import { SwitchButton, useSaved } from '@/components/your-music';

function ReleaseView({ release }: { release: Release }) {
  const { banned } = usePlayer();
  const addToPlaylist = useAddToPlaylist();
  const saved = useSaved(release);
  const color = useArtColor(releaseCover(release.id), release.title);
  const list = useMemo(() => releaseList(release), [release]);
  const discs = useMemo(() => discsOf(release.songs), [release]);
  const rows = useSongList(list);
  // The API gives the album artist as text. Someone a song credits has a page.
  const name = release.album_artist;
  const artist = name && release.songs.flatMap((s) => s.artists ?? []).find((a) => a.name.toLowerCase() === name.toLowerCase());
  const meta: ReactNode[] = [
    (name || release.is_compilation) && (
      <span className="font-semibold">
        <ArtistLinks artists={artist ? [artist] : undefined} text={name || 'Various artists'} />
      </span>
    ),
    plural(release.song_count, 'song'),
    release.duration_seconds > 0 && formatDuration(release.duration_seconds),
  ].filter(Boolean);
  return (
    <>
      <HeroHeader
        color={color}
        art={<Art src={releaseCover(release.id)} name={release.title} className="aspect-square w-full" />}
        kind={release.is_compilation ? 'Compilation' : 'Release'}
        title={release.title}
        meta={meta.map((part, i) => (
          <Fragment key={i}>
            {i > 0 && <span className="mx-1.5">•</span>}
            {part}
          </Fragment>
        ))}
      />
      <HeroBody color={color}>
        {list.songs.length === 0 ? (
          <Empty title="No songs right now">This release has no songs in the library right now.</Empty>
        ) : (
          <>
            <div className="flex flex-wrap items-center gap-4 py-6">
              <ListButtons list={list} what={release.title} primary />
              <SwitchButton on={saved.on} onPress={saved.press} label={`Save ${release.title}`} words={['Save', 'Saved']} />
              <Button aria-label={`Add ${release.title} to a playlist`} onClick={() => addToPlaylist({ name: release.title, songs: list.songs })}>
                <ListPlus className="h-4 w-4" aria-hidden /> Add to playlist
              </Button>
            </div>
            <ListError list={list} />
            {discs.map((disc) => {
              const songs = (
                <ol>
                  {disc.songs.map(({ song, n }) => (
                    <NumberedSong
                      key={song.id}
                      song={song}
                      n={n}
                      banned={banned(song)}
                      mark={rows.markOf(song.id)}
                      pauses={rows.pauses(song.id)}
                      onPlay={rows.onPlay}
                      onMenu={rows.onMenu}
                    />
                  ))}
                </ol>
              );
              return discs.length === 1 ? (
                <Fragment key={disc.number}>{songs}</Fragment>
              ) : (
                <section key={disc.number} className="mb-8" aria-label={`Disc ${disc.number}`}>
                  <h2 className="mb-2 px-3 font-bold">Disc {disc.number}</h2>
                  {songs}
                </section>
              );
            })}
          </>
        )}
      </HeroBody>
    </>
  );
}

/** A release's page: its songs by disc. */
export function ReleasePage() {
  const { id = '' } = useParams();
  const release = useRelease(id);
  // First: a release that a scan has removed can still be here from an earlier visit.
  const gone = isMissing(release.error);
  const moved = useMovedRelease(id, gone);
  if (release.isLoading || moved.isLoading) return <Spinner />;
  if (gone && moved.data) return <Navigate to={`/release/${moved.data}`} replace />;
  if (gone) return <Empty title="Release not found">It is not in the library any more, or a scan has filed its songs anew. Search for it to find it again.</Empty>;
  if (release.data) return <ReleaseView key={id} release={release.data} />;
  return (
    <Empty title="Could not load this release" action={<Button onClick={() => void release.refetch()}>Try again</Button>}>
      {release.error?.message}
    </Empty>
  );
}
