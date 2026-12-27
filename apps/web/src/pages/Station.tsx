import { useState } from 'react';
import { Link, useNavigate, useParams } from 'react-router-dom';
import clsx from 'clsx';
import { Pencil, RefreshCw, Sparkle, Sparkles, Trash2 } from 'lucide-react';
import type { CreditedArtist, Station } from '@/api/types';
import { useAuth } from '@/lib/auth';
import { plural } from '@/lib/format';
import { useArtist, useDeleteStation, useHiddenTracks, useHideTrack, usePlaylists, useQueue, useSaveStation, useStation } from '@/lib/queries';
import { usePlayer } from '@/player/PlayerProvider';
import { stationSource, type PlayerSong } from '@/player/source';
import { useSongMenu } from '@/components/song-menu';
import { SongRow } from '@/components/songs';
import { ArtistLinks, HeroBody, HeroHeader, TrackList, stationCover, useArtColor, useStationGenreLabel } from '@/components/media';
import { StationEditor } from '@/components/StationEditor';
import { Art, Button, Empty, ErrorText, IconButton, PlayButton, Spinner } from '@/components/ui';

/** The station page lists this many of the queue, not the whole pool. */
const PREVIEW_TRACKS = 100;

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
  if (!station.data) return <Empty title="Station not found">It may have been deleted or hidden.</Empty>;
  const s = station.data;
  const active = player.station?.id === s.id;
  const genreStation = s.kind === 'genre';
  const canChange = !s.shared || !!user?.is_admin;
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
        kind={s.artist ? 'Your artist station' : s.parent_genre ? 'Style station' : genreStation ? 'Genre station' : s.shared ? 'Station' : 'Your station'}
        title={s.name}
        meta={
          <>
            {s.artist ? (
              <Link to={`/artist/${s.artist.id}`} className="font-semibold hover:underline">
                {s.artist.name}
              </Link>
            ) : genreStation ? (
              // The genre's page lists its style stations; a style links to its genre's.
              <Link to={`/genre/${s.parent_genre ?? s.genres[0]}`} className="font-semibold hover:underline">
                {genreLabel(s)}
              </Link>
            ) : (
              <span className="font-semibold">{genreLabel(s)}</span>
            )}
            <span className="mx-1.5">•</span>
            {plural(s.track_count, 'track')}
            {s.artist && (
              <>
                <span className="mx-1.5">•</span>
                {(s.artist_track_count ?? 0).toLocaleString()} by the artist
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
          {!active && (
            <IconButton label="Shuffle the preview" onClick={() => void preview.refetch()}>
              <RefreshCw className="h-5 w-5" />
            </IconButton>
          )}
          {canChange && s.artist && (
            <Button
              size="sm"
              variant={s.similar_songs ? 'primary' : 'ghost'}
              aria-pressed={!!s.similar_songs}
              loading={save.isPending}
              title={s.similar_songs ? 'Playing similar songs from your library too' : `Mix in songs from your library that sound like ${s.artist.name}`}
              onClick={() => save.mutate({ id: s.id, body: { similar_songs: !s.similar_songs } })}
            >
              <Sparkle className="h-4 w-4" /> Similar songs
            </Button>
          )}
          {canChange && !genreStation && !s.artist && (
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
              <IconButton label={genreStation ? 'Rename station' : 'Edit station'} onClick={() => setEditing(true)}>
                <Pencil className="h-5 w-5" />
              </IconButton>
              {/* Genre stations are hidden in Admin, not deleted. */}
              {!genreStation && (
                <IconButton
                  label="Delete station"
                  onClick={() => {
                    if (confirm(`Delete “${s.name}”${s.shared ? ' for everyone' : ''}?`)) del.mutate(s.id, { onSuccess: () => navigate('/stations') });
                  }}
                >
                  <Trash2 className="h-5 w-5" />
                </IconButton>
              )}
            </>
          )}
        </div>
        <ErrorText error={del.error ?? save.error ?? (player.error?.href === stationSource(s).href ? player.error.message : null)} />
        <h2 className="mb-2 mt-2 text-sm font-semibold text-muted">
          {active ? 'Now playing and up next' : 'Coming up when you press play (shuffled each time)'}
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
