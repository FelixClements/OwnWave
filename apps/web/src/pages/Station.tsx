import { useState } from 'react';
import { Link, useNavigate, useParams } from 'react-router-dom';
import clsx from 'clsx';
import { Pencil, RefreshCw, Sparkle, Sparkles, Trash2 } from 'lucide-react';
import type { CreditedArtist, Station, StationPlaylist, StationSong } from '@/api/types';
import { useAuth } from '@/lib/auth';
import { plural, quoted } from '@/lib/format';
import { isMissing, useArtist, useDeleteStation, useHiddenTracks, useHideTrack, usePersonalPlaylists, usePlaylists, useQueue, useSaveStation, useStation, useTrack } from '@/lib/queries';
import { usePlayer } from '@/player/PlayerProvider';
import { stationSource, type PlayerSong } from '@/player/source';
import { useSongMenu } from '@/components/song-menu';
import { SongRow } from '@/components/songs';
import { ArtistLinks, HeroBody, HeroHeader, TrackList, stationCover, useArtColor, useStationGenreLabel } from '@/components/media';
import { StationEditor } from '@/components/StationEditor';
import { Art, Button, Empty, ErrorText, IconButton, PlayButton, Spinner } from '@/components/ui';

/** The station page lists this many of the queue, not the whole pool. */
const PREVIEW_TRACKS = 100;
/** A song station with fewer songs than this repeats quickly. */
const FEW_SONGS = 10;

/** What the user took off this station, to bring back. */
function HiddenTracks({ station }: { station: Station }) {
  const stationId = station.id;
  const showMenu = useSongMenu();
  const hidden = useHiddenTracks(stationId);
  const restore = useHideTrack();
  const { track, playing } = usePlayer();
  if (!hidden.data?.length) return null;
  return (
    <details className="mt-8">
      <summary className="cursor-pointer text-sm font-semibold text-muted">Hidden on this station ({hidden.data.length})</summary>
      <ul className="mt-2">
        {hidden.data.map((t) => (
          <SongRow
            key={t.track_id}
            as="li"
            song={{ ...t, key: t.track_id }}
            mark={t.track_id !== track?.id ? undefined : playing ? 'playing' : 'paused'}
            pauses={false}
            onMenu={(_key, anchor) => showMenu({ title: t.title, song: { ...t, id: t.track_id }, from: stationSource(station), hidden: true }, anchor)}
            className="flex items-center gap-3 px-4 py-2 text-sm"
          >
            <span className="min-w-0 flex-1 truncate">
              <span className={clsx('font-medium', t.track_id === track?.id && 'text-accent')}>{t.title}</span>
              <span className="text-muted">
                {' '}
                · <ArtistLinks artists={t.artists} text={t.artist} />
              </span>
            </span>
            <Button size="sm" disabled={restore.isPending} onClick={() => restore.mutate({ stationId, trackId: t.track_id, restore: true })}>
              Bring back
            </Button>
          </SongRow>
        ))}
      </ul>
      <ErrorText error={restore.error} />
    </details>
  );
}

/** Why an artist station plays nothing: the artist's songs are gone, or the user took them all off. */
function EmptyArtistStation({ artist }: { artist: CreditedArtist }) {
  const page = useArtist(artist.id);
  if (page.isLoading) return <Spinner />;
  return page.data && page.data.song_count > 0 ? (
    <Empty title="No tracks left">You hid or banned every song of this station.</Empty>
  ) : (
    <Empty title="No tracks right now">{artist.name} has no songs in the library right now. The station plays again when they are back.</Empty>
  );
}

/** Why the station of a playlist plays nothing: the playlist is empty, or the user took all of its songs off. */
function EmptyPlaylistStation({ playlist }: { playlist: StationPlaylist }) {
  const list = usePersonalPlaylists({ fresh: true });
  if (list.isFetching) return <Spinner />;
  return list.data?.find((p) => p.id === playlist.id)?.song_count === 0 ? (
    <Empty title="No tracks right now">{playlist.name} is empty. Add songs to it, and this station plays them.</Empty>
  ) : (
    <Empty title="No tracks left">You hid or banned every song of this station.</Empty>
  );
}

/** The song a station starts from, linked to its release if it has one. */
function StartSong({ song }: { song: StationSong }) {
  const { data } = useTrack(song.in_library ? song.id : undefined);
  return (
    <>
      <span className="font-semibold">
        {data?.release_id ? (
          <Link to={`/release/${data.release_id}`} className="hover:underline">
            {song.title}
          </Link>
        ) : (
          song.title
        )}
      </span>
      {(data?.artists || song.artist) && (
        <>
          {' by '}
          <ArtistLinks artists={data?.artists} text={song.artist} />
        </>
      )}
      {song.in_library && ' and songs that sound like it'}
    </>
  );
}

/** What is not as one would expect of a song station: it plays on without its song, or has few others. */
function SongStationNotes({ song, tracks }: { song: StationSong; tracks: number }) {
  return (
    <>
      {!song.in_library && tracks > 0 && (
        <p className="mb-4 text-sm text-muted">{quoted(song.title)} is not in the library right now. The station plays on with songs that sound like it.</p>
      )}
      {tracks > 0 && tracks < FEW_SONGS && (
        <p className="mb-4 text-sm text-amber-300">
          Only {plural(tracks, 'song')}: few songs in your library sound like this one, so the station repeats quickly.
        </p>
      )}
    </>
  );
}

export function StationPage() {
  const { id = '' } = useParams();
  const { user } = useAuth();
  const station = useStation(id);
  const player = usePlayer();
  const preview = useQueue(player.station?.id === id ? null : id);
  const { data: playlists = [] } = usePlaylists();
  const genreLabel = useStationGenreLabel();
  const color = useArtColor(stationCover(id), station.data?.name ?? id);
  const del = useDeleteStation();
  const save = useSaveStation();
  const hide = useHideTrack();
  const navigate = useNavigate();
  const [editing, setEditing] = useState(false);

  if (station.isLoading) return <Spinner />;
  // One that was deleted can still be here from an earlier visit.
  if (!station.data || isMissing(station.error)) return <Empty title="Station not found">It may have been deleted or hidden.</Empty>;
  const s = station.data;
  const active = player.station?.id === s.id;
  const genreStation = s.kind === 'genre';
  /** It plays one thing, and similar songs if the user wants them. */
  const one = s.artist?.name ?? s.personal_playlist?.name;
  // Nobody changes a daily station.
  const canChange = !s.made_for_you && (!s.shared || !!user?.is_admin);
  // An all-playlists station lists every playlist: say so instead.
  const names = s.all_playlists ? [] : s.playlist_ids.map((pid) => playlists.find((p) => p.id === pid)).filter(Boolean);
  // While it is still loading, the player has the songs of what played before.
  const loading = active ? player.loading : preview.isLoading;
  const tracks = !active ? (preview.data ?? []) : loading ? [] : [...(player.track ? [player.track] : []), ...player.queued, ...player.upcoming];
  // Not counting what the user queued from elsewhere.
  const shown = Math.min(tracks.filter((t) => !('queued' in t)).length, PREVIEW_TRACKS);

  return (
    <>
      <HeroHeader
        color={color}
        art={<Art src={stationCover(s.id)} name={s.name} className="aspect-square w-full" />}
        kind={s.made_for_you ? 'Made for you' : s.artist ? 'Your artist station' : s.song ? 'Your song station' : s.personal_playlist ? 'Your playlist station' : s.parent_genre ? 'Style station' : genreStation ? 'Genre station' : s.shared ? 'Station' : 'Your station'}
        title={s.name}
        meta={
          <>
            {s.artist ? (
              <Link to={`/artist/${s.artist.id}`} className="font-semibold hover:underline">
                {s.artist.name}
              </Link>
            ) : s.song ? (
              <StartSong song={s.song} />
            ) : s.personal_playlist ? (
              <Link to={`/personal-playlist/${s.personal_playlist.id}`} className="font-semibold hover:underline">
                {s.personal_playlist.name}
              </Link>
            ) : genreStation ? (
              // The genre's page lists its style stations; a style links to its genre's.
              <Link to={`/genre/${s.parent_genre ?? s.genres[0]}`} className="font-semibold hover:underline">
                {genreLabel(s)}
              </Link>
            ) : (
              <span className="font-semibold">{s.made_for_you ? 'New every day' : genreLabel(s)}</span>
            )}
            <span className="mx-1.5">•</span>
            {plural(s.track_count, 'track')}
            {one !== undefined && (
              <>
                <span className="mx-1.5">•</span>
                {s.artist ? `${(s.artist_track_count ?? 0).toLocaleString()} by the artist` : `${(s.playlist_track_count ?? 0).toLocaleString()} from the playlist`}
                {s.similar_songs && `, ${(s.similar_track_count ?? 0).toLocaleString()} similar`}
              </>
            )}
            {(s.all_playlists || genreStation) && (
              <>
                <span className="mx-1.5">•</span>
                <span>{genreStation ? 'from your whole library' : 'from every playlist'}</span>
              </>
            )}
            {names.length > 0 && (
              <>
                <span className="mx-1.5">•</span>
                from{' '}
                {names.map((p, i) => (
                  <span key={p!.id}>
                    {i > 0 && ', '}
                    <Link to={`/playlist/${p!.id}`} className="font-semibold hover:underline">
                      {p!.name}
                    </Link>
                  </span>
                ))}
              </>
            )}
          </>
        }
      />
      <HeroBody color={color}>
        <div className="flex items-center gap-4 py-6">
          <PlayButton
            playing={active && player.playing}
            label={active && player.playing ? 'Pause' : `Play ${s.name}`}
            onClick={() => (active ? player.toggle() : void player.playStation(s, preview.data))}
          />
          {/* A song station starts with its song, and then those most like it. */}
          {!active && !s.song && (
            <IconButton label="Shuffle the preview" onClick={() => void preview.refetch()}>
              <RefreshCw className="h-5 w-5" />
            </IconButton>
          )}
          {canChange && one !== undefined && (
            <Button
              size="sm"
              variant={s.similar_songs ? 'primary' : 'ghost'}
              aria-pressed={!!s.similar_songs}
              loading={save.isPending}
              title={s.similar_songs ? 'Playing similar songs from your library too' : `Mix in songs from your library that sound like ${one}`}
              onClick={() => save.mutate({ id: s.id, body: { similar_songs: !s.similar_songs } })}
            >
              <Sparkle className="h-4 w-4" /> Similar songs
            </Button>
          )}
          {canChange && !genreStation && one === undefined && !s.song && (
            <Button
              size="sm"
              variant={s.enhance ? 'primary' : 'ghost'}
              aria-pressed={s.enhance}
              loading={save.isPending}
              title={s.enhance ? 'Playing similar songs from your library too' : 'Mix in songs from your library that sound like this station'}
              onClick={() => save.mutate({ id: s.id, body: { enhance: !s.enhance } })}
            >
              <Sparkles className="h-4 w-4" /> {s.enhance ? 'Enhanced' : 'Enhance'}
            </Button>
          )}
          {canChange && (
            <>
              <IconButton label={genreStation || s.song ? 'Rename station' : 'Edit station'} onClick={() => setEditing(true)}>
                <Pencil className="h-5 w-5" />
              </IconButton>
              {/* Genre stations are hidden in Admin, not deleted. */}
              {!genreStation && (
                <IconButton
                  label="Delete station"
                  onClick={() => {
                    if (confirm(`Delete “${s.name}”${s.shared ? ' for everyone' : ''}?${s.personal_playlist ? ' The playlist stays.' : ''}`)) del.mutate(s.id, { onSuccess: () => navigate('/stations') });
                  }}
                >
                  <Trash2 className="h-5 w-5" />
                </IconButton>
              )}
            </>
          )}
        </div>
        <ErrorText error={del.error ?? save.error ?? (player.error?.href === stationSource(s).href ? player.error.message : null)} />
        {s.song && <SongStationNotes song={s.song} tracks={s.track_count} />}
        <h2 className="mb-2 mt-2 text-sm font-semibold text-muted">
          {active ? 'Now playing and up next' : s.song ? 'Coming up when you press play' : 'Coming up when you press play (shuffled each time)'}
          {shown > 0 && shown < s.track_count && (
            <span className="font-normal">
              {' '}
              · showing {shown} of {plural(s.track_count, 'track')}
            </span>
          )}
        </h2>
        {loading ? (
          <Spinner />
        ) : (
          <TrackList
            tracks={tracks.slice(0, PREVIEW_TRACKS)}
            source={stationSource(s)}
            onHide={(t) => (active ? player.hide(t as PlayerSong) : hide.mutate({ stationId: s.id, trackId: t.id }))}
            empty={
              s.artist ? (
                <EmptyArtistStation artist={s.artist} />
              ) : s.personal_playlist ? (
                <EmptyPlaylistStation playlist={s.personal_playlist} />
              ) : s.song ? (
                <Empty title="No tracks right now">
                  {s.song.in_library
                    ? 'You hid or banned every song of this station.'
                    : `Neither ${quoted(s.song.title)} nor a song that sounds like it is in the library right now. The station plays again when they are back.`}
                </Empty>
              ) : (
                <Empty title="No tracks yet">
                  {genreStation
                    ? 'No song in your library has this main genre right now. Rescan, or check the genres in Admin.'
                    : "None of this station's playlist tracks are in your library with these genres. Rescan, or widen the genres."}
                </Empty>
              )
            }
          />
        )}
        <ErrorText error={hide.error} />
        <HiddenTracks station={s} />
      </HeroBody>
      <StationEditor open={editing} onClose={() => setEditing(false)} station={s} />
    </>
  );
}
