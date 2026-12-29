import type { ReactNode } from 'react';
import type { Artist, PersonalPlaylist, Playlist, ReleaseHit, SavedRelease } from '@/api/types';
import { plural } from '@/lib/format';
import { unreadPlaylist } from '@/lib/queries';
import type { SongList } from '@/player/source';
import { Card, artistCover, personalPlaylistCover, playlistCover, releaseCover, type CardProps } from './media';
import { useListPlay } from './songs';
import { Art } from './ui';

/** How it looks, unless it is a card. */
export type Look = { as?: (props: CardProps) => ReactNode };

/** `songs`: what its play button plays (`useUnreadLists`). */
export function ArtistCard({ artist, songs, as: As = Card }: Look & { artist: Artist; songs: SongList }) {
  const play = useListPlay(songs);
  return (
    <As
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

const withSongs = (what: string, count?: number) => (count === undefined ? what : `${what} · ${plural(count, 'song')}`);

/** A Spotify playlist to play. The Playlists page has another card, about its sync. */
export function SpotifyPlaylistCard({ playlist, songs, as: As = Card }: Look & { playlist: Pick<Playlist, 'id' | 'name' | 'has_cover'> & { song_count?: number }; songs: SongList }) {
  return (
    <As
      to={`/playlist/${playlist.id}`}
      art={<Art src={playlistCover(playlist)} name={playlist.name} className="aspect-square w-full shadow-lift" />}
      title={playlist.name}
      subtitle={withSongs('Spotify playlist', playlist.song_count)}
      playLabel={`Play ${playlist.name}`}
      {...useListPlay(songs)}
    />
  );
}

type Release = Pick<ReleaseHit, 'id' | 'title' | 'album_artist'> & Pick<SavedRelease, 'year'> & { song_count?: number };

export function ReleaseCard({ release, songs, as: As = Card }: Look & { release: Release; songs: SongList }) {
  return (
    <As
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
export function PersonalPlaylistCard({ playlist, as: As = Card }: Look & { playlist: Pick<PersonalPlaylist, 'id' | 'name'> & { song_count?: number; version?: string } }) {
  return (
    <As
      to={`/personal-playlist/${playlist.id}`}
      art={<Art src={personalPlaylistCover(playlist)} name={playlist.name} className="aspect-square w-full shadow-lift" />}
      title={playlist.name}
      subtitle={withSongs('Your playlist', playlist.song_count)}
      playLabel={`Play ${playlist.name}`}
      {...useListPlay(unreadPlaylist(playlist))}
    />
  );
}

export const releaseSubtitle = (r: Release) => [r.album_artist, r.year, r.song_count !== undefined && plural(r.song_count, 'song')].filter(Boolean).join(' · ');
