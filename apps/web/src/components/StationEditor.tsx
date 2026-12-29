import { useEffect, useState } from 'react';
import { useNavigate } from 'react-router-dom';
import { Sparkle, Sparkles } from 'lucide-react';
import type { Artist, ArtistPage, Station, StationRequest } from '@/api/types';
import { useDebounced } from '@/lib/debounce';
import { plural, quoted } from '@/lib/format';
import { useArtist, usePlaylists, usePoolGenres, useSaveStation, useSearch } from '@/lib/queries';
import { artistCover } from './media';
import { Switch } from './settings-ui';
import { Art, Button, Chip, ErrorText, Input, Modal, Spinner, Tabs } from './ui';

/** An artist with fewer songs repeats quickly without similar songs. */
const FEW_SONGS = 10;

function ArtistCard({ artist }: { artist: Artist }) {
  return (
    <>
      <Art src={artistCover(artist.id)} name={artist.name} className="h-11 w-11" />
      <span className="min-w-0 flex-1">
        <span className="block truncate font-medium">{artist.name}</span>
        {artist.song_count != null && <span className="block text-[12px] text-muted">{plural(artist.song_count, 'song')} in your library</span>}
      </span>
    </>
  );
}

/** Picks one artist of the library: a search, then the artist with "Change". */
function ArtistPicker({ artist, onChange }: { artist: Artist | null; onChange: (a: Artist | null) => void }) {
  const [q, setQ] = useState('');
  const query = useDebounced(q.trim());
  const results = useSearch(artist ? '' : query);
  if (artist) {
    return (
      <div>
        <div className="mb-1.5 text-[13px] font-semibold">Artist</div>
        <div className="flex items-center gap-3 rounded-md bg-card px-3 py-2.5">
          <ArtistCard artist={artist} />
          {/* Takes the focus over from the result that was picked. */}
          <Button size="sm" variant="ghost" aria-label="Change artist" autoFocus onClick={() => (setQ(''), onChange(null))}>
            Change
          </Button>
        </div>
      </div>
    );
  }
  const artists = results.data?.artists ?? [];
  return (
    <div>
      <Input label="Artist" value={q} onChange={(e) => setQ(e.target.value)} autoFocus autoComplete="off" placeholder="Search artists in your library" />
      {query.length > 1 && (
        <div className="mt-2">
          <ErrorText error={results.error} />
          {results.isLoading ? (
            <Spinner />
          ) : artists.length ? (
            <ul aria-label="Artists found" className="max-h-60 overflow-y-auto">
              {artists.map((a) => (
                <li key={a.id}>
                  <button
                    type="button"
                    onClick={() => onChange(a)}
                    className="flex w-full items-center gap-3 rounded-md px-3 py-2 text-left hover:bg-card focus-visible:bg-card focus-visible:outline focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-accent"
                  >
                    <ArtistCard artist={a} />
                  </button>
                </li>
              ))}
            </ul>
          ) : (
            !results.error && <p className="text-sm text-muted">No artist matches “{query}”.</p>
          )}
        </div>
      )}
    </div>
  );
}

function SimilarSwitch({ name, checked, onChange }: { name: string; checked: boolean; onChange: (v: boolean) => void }) {
  return (
    <div className="flex items-center gap-3">
      <div className="min-w-0 flex-1">
        <div className="flex items-center gap-1.5 font-medium">
          <Sparkle className="h-4 w-4" aria-hidden /> Similar songs
        </div>
        <div className="text-[12px] text-muted">Mix in songs from your library that sound like {name}</div>
      </div>
      <Switch label="Similar songs" checked={checked} onChange={onChange} />
    </div>
  );
}

/** How many tracks a station of the artist would play, and whether they repeat quickly. */
function ArtistStationSize({ artist, similarSongs }: { artist: ArtistPage; similarSongs: boolean }) {
  const own = artist.song_count;
  const similar = artist.similar_count ?? 0;
  return (
    <div className="space-y-2 text-[13px]" role="status">
      <p className="text-muted">
        {similarSongs && similar > 0
          ? `Plays ${plural(own + similar, 'track')}: ${own.toLocaleString()} by ${artist.name} and ${similar.toLocaleString()} similar.`
          : `Plays ${plural(own, 'track')} by ${artist.name}.${similarSongs ? ' No similar songs are known yet.' : ''}`}
      </p>
      {!similarSongs && own < FEW_SONGS && (
        <p className="text-amber-300">
          Only {plural(own, 'song')}: this station will repeat quickly.{similar > 0 && ' Turn on similar songs for more variety.'}
        </p>
      )}
    </div>
  );
}

/**
 * Create or edit a station: a name, the playlists it draws from (picked
 * ones, or every playlist including ones added later), and optionally the
 * genres it keeps (counts are for those playlists), and Enhance, which mixes
 * in library songs that sound like the playlists. A genre station keeps
 * itself up to date, so only its name changes here.
 *
 * A new station can also be one artist's: the user has at most one of each,
 * so picking an artist they have opens that station. Afterwards only its name
 * and similar songs change.
 *
 * A song station starts from the menu of a song. Only its name changes here.
 * One of the user's own playlist starts from the page of the playlist; its name
 * and similar songs change here.
 */
export function StationEditor({
  open,
  onClose,
  station,
  initial,
  onSaved,
}: {
  open: boolean;
  onClose: () => void;
  /** The station to edit; without it the editor creates one. */
  station?: Station;
  /** Prefill for a new station of playlists. */
  initial?: { name?: string; playlist_ids?: string[]; genres?: string[]; all_playlists?: boolean; enhance?: boolean };
  onSaved?: (s: Station) => void;
}) {
  const { data: playlists = [] } = usePlaylists();
  const save = useSaveStation();
  const [name, setName] = useState('');
  const [playlistIds, setPlaylistIds] = useState<string[]>([]);
  const [allPlaylists, setAllPlaylists] = useState(false);
  const [genres, setGenres] = useState<string[]>([]);
  const [enhance, setEnhance] = useState(false);
  const [from, setFrom] = useState<'playlists' | 'artist'>('playlists');
  const [artist, setArtist] = useState<Artist | null>(null);
  const [nameEdited, setNameEdited] = useState(false);
  const [similarSongs, setSimilarSongs] = useState(true);
  const navigate = useNavigate();
  const genreStation = station?.kind === 'genre';
  /** Everything else about it is fixed. */
  const nameOnly = genreStation || !!station?.song;
  /** Plays one thing, and similar songs if the user wants them. */
  const one = station?.artist?.name ?? station?.personal_playlist?.name;
  const newArtistStation = !station && from === 'artist';
  const artistPage = useArtist(open && newArtistStation ? artist?.id : undefined);
  const existing = newArtistStation ? artistPage.data?.station : undefined;
  const pool = usePoolGenres(nameOnly || one !== undefined || newArtistStation ? [] : allPlaylists ? 'all' : playlistIds);

  useEffect(() => {
    if (!open) return;
    const values = station ?? initial;
    setName(values?.name ?? '');
    setAllPlaylists(values?.all_playlists ?? false);
    setPlaylistIds(values?.all_playlists ? [] : (values?.playlist_ids ?? []));
    setGenres(values?.genres ?? []);
    setEnhance(values?.enhance ?? false);
    setFrom('playlists');
    setArtist(null);
    setNameEdited(false);
    setSimilarSongs(station?.similar_songs ?? true);
    save.reset();
  }, [open, station?.id]);

  const toggle = (list: string[], id: string) => (list.includes(id) ? list.filter((x) => x !== id) : [...list, id]);
  const poolGenres = pool.data?.genres ?? [];
  // A track in two picked genres counts twice here: an upper bound.
  const plays = genres.length
    ? Math.min(pool.data?.tracks ?? 0, poolGenres.filter((g) => genres.includes(g.id)).reduce((n, g) => n + g.tracks, 0))
    : (pool.data?.tracks ?? 0);
  const hasPool = allPlaylists || playlistIds.length > 0;
  // A new artist station is called after the artist until the user types a name.
  const shownName = newArtistStation && !nameEdited ? (artist?.name ?? '') : name;
  const named = !!shownName.trim();
  const canSave = newArtistStation ? !!existing || (!!artist && !artistPage.isLoading && named) : named && (nameOnly || one !== undefined || hasPool);
  const body: StationRequest = newArtistStation
    ? // Without a name the server takes the artist's, cut to the longest name it allows.
      { artist_id: artist?.id, similar_songs: similarSongs, ...(nameEdited && { name: name.trim() }) }
    : station?.artist
      ? { name: name.trim(), similar_songs: similarSongs }
      : station?.personal_playlist
        ? // Its name follows the playlist's until the user gives it one.
          { ...(name.trim() !== station.name && { name: name.trim() }), similar_songs: similarSongs }
      : nameOnly
        ? { name: name.trim() }
        : allPlaylists
          ? { name: name.trim(), all_playlists: true, playlist_ids: [], genres, enhance }
          : { name: name.trim(), all_playlists: false, playlist_ids: playlistIds, genres, enhance };

  /** Another choice: a name left empty is filled in again. */
  const refillName = () => {
    if (!name.trim()) setNameEdited(false);
    save.reset();
  };

  const done = (s: Station) => {
    if (onSaved) onSaved(s);
    // The answer may be a station the user already had: show which one it is.
    else if (newArtistStation) navigate(`/station/${s.id}`);
    onClose();
  };
  const submit = () => (existing ? done(existing) : save.mutate({ id: station?.id, body }, { onSuccess: done }));

  return (
    <Modal
      title={station ? 'Edit station' : 'New station'}
      open={open}
      onClose={onClose}
      wide
      footer={
        <>
          <Button variant="ghost" onClick={onClose}>
            Cancel
          </Button>
          <Button variant="primary" onClick={submit} disabled={!canSave} loading={save.isPending}>
            {station ? 'Save' : existing ? 'Open station' : 'Create station'}
          </Button>
        </>
      }
    >
      <form
        className="space-y-6"
        onSubmit={(e) => {
          e.preventDefault();
          if (canSave) submit();
        }}
      >
        {!station && !initial && (
          <div className="inline-block rounded-full bg-card p-1">
            <Tabs
              label="What the station plays"
              value={from}
              onChange={(v) => (setFrom(v), refillName())}
              tabs={[
                { id: 'playlists', label: 'Playlists' },
                { id: 'artist', label: 'Artist' },
              ]}
            />
          </div>
        )}
        {newArtistStation && <ArtistPicker artist={artist} onChange={(a) => (setArtist(a), refillName())} />}
        {existing && (
          <p className="text-sm text-muted" role="status">
            You already have a station of {artist?.name}
            {existing.name !== artist?.name && `: “${existing.name}”`}.
          </p>
        )}
        {(!newArtistStation || (artist && !artistPage.isLoading && !existing)) && (
          <Input
            label="Name"
            value={shownName}
            onChange={(e) => (setName(e.target.value), setNameEdited(true))}
            maxLength={100}
            autoFocus={!newArtistStation}
            required
            placeholder="Late night techno"
          />
        )}

        {newArtistStation ? (
          artist &&
          !existing &&
          (artistPage.isLoading ? (
            <Spinner />
          ) : (
            <>
              <SimilarSwitch name={artist.name} checked={similarSongs} onChange={setSimilarSongs} />
              {artistPage.data && <ArtistStationSize artist={artistPage.data} similarSongs={similarSongs} />}
              <ErrorText error={artistPage.error} />
            </>
          ))
        ) : one !== undefined ? (
          <>
            <SimilarSwitch name={one} checked={similarSongs} onChange={setSimilarSongs} />
            {station?.personal_playlist && (
              <p className="text-sm text-muted">
                This station plays your playlist {quoted(one)} as it is now. It goes by the name of the playlist until you give it another.
              </p>
            )}
          </>
        ) : station?.song ? (
          <p className="text-sm text-muted">
            This station plays {quoted(station.song.title)} and songs from your library that sound like it. Only its name changes. For another song, choose
            “Start station” in the menu of that song.
          </p>
        ) : genreStation ? (
          <p className="text-sm text-muted">
            A genre station plays every song in your library with this main genre and keeps itself up to date, so only its name changes. Admins can hide it
            or give it back its genre's name on the Admin page.
          </p>
        ) : (
          <>
            <fieldset>
              <legend className="mb-2 text-[13px] font-semibold">Playlists</legend>
              {playlists.length > 0 && (
                <label className="mb-1 flex cursor-pointer items-center gap-3 rounded-md px-3 py-2 hover:bg-card">
                  <input
                    type="checkbox"
                    checked={allPlaylists}
                    onChange={() => setAllPlaylists(!allPlaylists)}
                    className="h-4 w-4 accent-[#2dd4bf]"
                  />
                  <span className="min-w-0 flex-1">
                    <span className="block font-medium">All playlists</span>
                    <span className="block text-[12px] text-muted">Including ones added later</span>
                  </span>
                </label>
              )}
              {playlists.length === 0 ? (
                <p className="text-sm text-muted">No playlists yet. An admin adds Spotify playlists on the Playlists page.</p>
              ) : allPlaylists ? null : (
                <div className="grid max-h-60 gap-1 overflow-y-auto sm:grid-cols-2">
                  {playlists.map((p) => (
                    <label key={p.id} className="flex cursor-pointer items-center gap-3 rounded-md px-3 py-2 hover:bg-card">
                      <input
                        type="checkbox"
                        checked={playlistIds.includes(p.id)}
                        onChange={() => setPlaylistIds(toggle(playlistIds, p.id))}
                        className="h-4 w-4 accent-[#2dd4bf]"
                      />
                      <span className="min-w-0 flex-1">
                        <span className="block truncate font-medium">{p.name}</span>
                        <span className="block text-[12px] text-muted">
                          {p.matched_count} of {p.track_count} in your library
                        </span>
                      </span>
                    </label>
                  ))}
                </div>
              )}
            </fieldset>

            {hasPool && (
              <fieldset>
                <legend className="mb-2 text-[13px] font-semibold">
                  Genres <span className="font-normal text-muted">· none picked plays every genre</span>
                </legend>
                {pool.data && poolGenres.length === 0 ? (
                  <p className="text-sm text-muted">No genre-scored tracks in these playlists yet.</p>
                ) : (
                  <div className="flex flex-wrap gap-2">
                    {poolGenres.map((g) => (
                      <Chip key={g.id} selected={genres.includes(g.id)} onClick={() => setGenres(toggle(genres, g.id))}>
                        {g.name} <span className="tabular-nums opacity-60">{g.tracks}</span>
                      </Chip>
                    ))}
                  </div>
                )}
                <p className="mt-3 text-[13px] text-muted">
                  Plays {genres.length ? 'up to ' : ''}
                  {plural(plays, 'track')} of {plural(pool.data?.tracks ?? 0, 'track')}
                  {enhance ? ', plus similar songs from your library' : ''}.
                </p>
              </fieldset>
            )}

            {hasPool && (
              <label className="flex cursor-pointer items-center gap-3 rounded-md px-3 py-2 hover:bg-card">
                <input type="checkbox" checked={enhance} onChange={() => setEnhance(!enhance)} className="h-4 w-4 accent-[#2dd4bf]" />
                <span className="min-w-0 flex-1">
                  <span className="flex items-center gap-1.5 font-medium">
                    <Sparkles className="h-4 w-4" /> Enhance
                  </span>
                  <span className="block text-[12px] text-muted">Mix in songs from your library that sound like these playlists</span>
                </span>
              </label>
            )}
          </>
        )}
        <ErrorText error={save.error} />
      </form>
    </Modal>
  );
}
