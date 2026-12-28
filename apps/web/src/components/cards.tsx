import type { Artist, PersonalPlaylist, ReleaseHit, SavedRelease } from '@/api/types';
import { plural } from '@/lib/format';
import { unreadPlaylist } from '@/lib/queries';
import type { SongList } from '@/player/source';
import { Card, artistCover, personalPlaylistCover, releaseCover } from './media';
import { useListPlay } from './songs';
import { Art } from './ui';

/** `songs`: what its play button plays (`useUnreadLists`). */
export function ArtistCard({ artist, songs }: { artist: Artist; songs: SongList }) {
  const play = useListPlay(songs);
  return (
    <Card
      to={`/artist/${artist.id}`}
      art={<Art src={artistCover(artist.id)} name={artist.name} rounded="full" className="aspect-square w-full shadow-lift" />}
      title={artist.name}
      subtitle={artist.song_count === undefined ? 'Artist' : artist.song_count ? plural(artist.song_count, 'song') : 'No songs right now'}
      playLabel={`Play songs by ${artist.name}`}
      {...play}
      onPlay={artist.song_count === 0 ? undefined : play.onPlay}
    />
  );
}

type Release = Omit<ReleaseHit, 'match_rank'> & Pick<SavedRelease, 'year'>;

export function ReleaseCard({ release, songs }: { release: Release; songs: SongList }) {
  return (
    <Card
      to={`/release/${release.id}`}
      art={<Art src={releaseCover(release.id)} name={release.title} className="aspect-square w-full shadow-lift" />}
      title={release.title}
      subtitle={releaseSubtitle(release)}
      playLabel={`Play ${release.title}`}
      {...useListPlay(songs)}
    />
  );
}

/** One of the user's own playlists. Without a version, as search gives it, it has no cover yet. */
export function PersonalPlaylistCard({ playlist }: { playlist: Pick<PersonalPlaylist, 'id' | 'name' | 'song_count'> & { version?: string } }) {
  return (
    <Card
      to={`/personal-playlist/${playlist.id}`}
      art={<Art src={personalPlaylistCover(playlist)} name={playlist.name} className="aspect-square w-full shadow-lift" />}
      title={playlist.name}
      subtitle={`Your playlist · ${plural(playlist.song_count, 'song')}`}
      playLabel={`Play ${playlist.name}`}
      {...useListPlay(unreadPlaylist(playlist))}
    />
  );
}

export const releaseSubtitle = (r: Release) => [r.album_artist, r.year, plural(r.song_count, 'song')].filter(Boolean).join(' · ');
