import type { Artist, ReleaseHit } from '@/api/types';
import { plural } from '@/lib/format';
import type { SongList } from '@/player/source';
import { Card, artistCover, releaseCover } from './media';
import { useListPlay } from './songs';
import { Art } from './ui';

/** `songs`: what its play button plays (`useUnreadLists`). */
export function ArtistCard({ artist, songs }: { artist: Artist; songs: SongList }) {
  return (
    <Card
      to={`/artist/${artist.id}`}
      art={<Art src={artistCover(artist.id)} name={artist.name} rounded="full" className="aspect-square w-full shadow-lift" />}
      title={artist.name}
      subtitle={artist.song_count === undefined ? 'Artist' : plural(artist.song_count, 'song')}
      playLabel={`Play songs by ${artist.name}`}
      {...useListPlay(songs)}
    />
  );
}

export function ReleaseCard({ release, songs }: { release: ReleaseHit; songs: SongList }) {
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

export const releaseSubtitle = (r: ReleaseHit) => [r.album_artist, plural(r.song_count, 'song')].filter(Boolean).join(' · ');
