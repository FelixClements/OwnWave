import { keepPreviousData, useInfiniteQuery, useMutation, useQuery, useQueryClient, type QueryClient } from '@tanstack/react-query';
import { ApiError, api, call, callAs } from '@/api/client';
import type {
  AdminHealth,
  Artist,
  ArtistPage,
  ArtistRelease,
  Feedback,
  GenreReport,
  GenreStationSettings,
  Home,
  OutsideSource,
  PersonalPlaylist,
  Playlist,
  QueueTrack,
  ReleaseHit,
  ReleasePage,
  SavedRelease,
  ScanStatus,
  ScanSummary,
  SetupStatus,
  Station,
  StationRequest,
  StationSuggestion,
} from '@/api/types';
import { artistList, artistSource, personalPlaylistSource, playlistList, playlistSource, releaseList, releaseSource, type LoadSongs, type SongList, type Source } from '@/player/source';
import { without } from './home';
import type { PlaylistRequests } from './playlist-changes';

/** Query keys in one place so invalidations stay consistent. */
export const keys = {
  me: ['me'] as const,
  setup: ['setup'] as const,
  home: ['home'] as const,
  stations: ['stations'] as const,
  station: (id: string) => ['stations', id] as const,
  queue: (id: string) => ['queue', id] as const,
  hidden: (id: string) => ['hidden', id] as const,
  poolGenres: (ids: string[] | 'all') => ['poolGenres', ids === 'all' ? 'all' : [...ids].sort().join(',')] as const,
  artist: (id: string) => ['artists', id] as const,
  release: (id: string) => ['releases', id] as const,
  movedRelease: (id: string) => ['movedRelease', id] as const,
  savedReleases: ['savedReleases'] as const,
  followedArtists: ['followedArtists'] as const,
  suggestions: ['suggestions'] as const,
  browse: (node: string) => ['browse', node] as const,
  playlists: ['playlists'] as const,
  playlist: (id: string, items?: string) => ['playlists', id, items ?? 'all'] as const,
  personalPlaylists: ['personalPlaylists'] as const,
  personalPlaylist: (id: string) => ['personalPlaylist', id] as const,
  picks: (id: string) => ['playlists', id, 'picks'] as const,
  genres: ['genres'] as const,
  tracks: (q: string) => ['tracks', q] as const,
  track: (id: string) => ['track', id] as const,
  search: (q: string) => ['search', q] as const,
  stationSearch: (q: string) => ['stationSearch', q] as const,
  history: ['history'] as const,
  feedback: (f: Feedback) => ['feedback', f] as const,
  devices: ['devices'] as const,
  scans: ['scans'] as const,
  scan: (id: string) => ['scans', id] as const,
  health: ['health'] as const,
  genreReport: ['genreReport'] as const,
  users: ['users'] as const,
  genreStations: ['genreStations'] as const,
  genreOverview: ['genreOverview'] as const,
  genreReview: ['genreReview'] as const,
  genreReviewPage: (offset: number, limit: number) => ['genreReview', offset, limit] as const,
  genreDecision: (trackId: string) => ['genreDecision', trackId] as const,
  genreCorrections: ['genreCorrections'] as const,
  genreCorrectionSearch: (q: string) => ['genreCorrections', q] as const,
  pipeline: ['pipeline'] as const,
  outsideSources: ['outsideSources'] as const,
};

/** For what another tab or the phone may have changed: asked again whenever the user comes to the page, or back to the window. */
const LIVE = { refetchOnMount: 'always', refetchOnWindowFocus: 'always' } as const;

// --- home ----------------------------------------------------------------

const HOUR = 3_600_000;

/**
 * What Home shows. The last answer stays for the next visit, however long ago
 * that was. It is asked for again when the user comes to the page or back to
 * the window, and every hour while it is open: the daily stations change at
 * night.
 */
export const useHome = () =>
  useQuery({ queryKey: keys.home, queryFn: () => call(api.GET('/api/home')), gcTime: Infinity, refetchOnWindowFocus: true, refetchInterval: HOUR });

/**
 * Home has other cards now, or another order. When the user has been there, it
 * is asked for at once and not only when they come back, so that it does not
 * change before their eyes then. What only changes a card, such as a ban, is
 * left for the next visit: then `invalidateQueries` is enough.
 */
export const refreshHome = (qc: QueryClient) => void qc.invalidateQueries({ queryKey: keys.home, refetchType: 'all' });

/** Something was deleted: it goes from Home now, without waiting for the server. */
export const dropFromHome = (qc: QueryClient, type: 'station' | 'playlist' | 'personal_playlist', id: string) =>
  qc.setQueryData<Home>(keys.home, (home) => home && without(home, type, id));

// --- stations -----------------------------------------------------------

export const useStations = () =>
  useQuery({ queryKey: keys.stations, queryFn: () => call(api.GET('/api/stations')).then((r) => r.stations) });

export const useStation = (id: string) =>
  useQuery({
    queryKey: keys.station(id),
    queryFn: () => call(api.GET('/api/stations/{id}', { params: { path: { id } } })),
  });

/** The station of an artist, if the user has one. The sidebar keeps the list. */
export const useArtistStation = (artistId: string) =>
  useQuery({
    queryKey: keys.stations,
    queryFn: () => call(api.GET('/api/stations')).then((r) => r.stations),
    refetchOnMount: false,
    select: (list: Station[]) => list.find((s) => s.artist?.id === artistId),
  }).data;

/** The station of one of the user's own playlists, if it has one. Another device can have made or deleted it. */
export const usePlaylistStation = (playlistId: string) =>
  useQuery({
    queryKey: keys.stations,
    queryFn: () => call(api.GET('/api/stations')).then((r) => r.stations),
    refetchOnMount: 'always',
    select: (list: Station[]) => list.find((s) => s.personal_playlist?.id === playlistId),
  });

/** The server reshuffles on every request: only refetch on purpose. */
export const useQueue = (id: string | null) =>
  useQuery({
    queryKey: keys.queue(id ?? ''),
    queryFn: () => call(api.GET('/api/stations/{id}/queue', { params: { path: { id: id! } } })).then((r) => r.queue),
    enabled: !!id,
    staleTime: Infinity,
    refetchOnWindowFocus: false,
  });

export const fetchQueue = (id: string): Promise<QueueTrack[]> =>
  call(api.GET('/api/stations/{id}/queue', { params: { path: { id } } })).then((r) => r.queue);

/** Genre counts of the picked playlists, or of every playlist ('all'). */
export const usePoolGenres = (playlistIds: string[] | 'all') =>
  useQuery({
    queryKey: keys.poolGenres(playlistIds),
    queryFn: () =>
      call(
        api.GET('/api/stations/genres', {
          params: { query: playlistIds === 'all' ? { all_playlists: true } : { playlist_ids: playlistIds.join(',') } },
        }),
      ),
    enabled: playlistIds === 'all' || playlistIds.length > 0,
    placeholderData: keepPreviousData,
  });

export const useSuggestions = (enabled: boolean) =>
  useQuery({
    queryKey: keys.suggestions,
    queryFn: () => call(api.GET('/api/admin/station-suggestions')),
    enabled,
  });

export function useInvalidateStations() {
  const qc = useQueryClient();
  return () => {
    refreshHome(qc);
    void qc.invalidateQueries({ queryKey: keys.stations });
    void qc.invalidateQueries({ queryKey: keys.suggestions });
    void qc.invalidateQueries({ queryKey: ['browse'] });
    void qc.invalidateQueries({ queryKey: keys.genreStations });
    void qc.invalidateQueries({ queryKey: ['stationSearch'] });
    // An artist's page has the user's station of them.
    void qc.invalidateQueries({ queryKey: ['artists'] });
  };
}

export function useSaveStation() {
  const invalidate = useInvalidateStations();
  const qc = useQueryClient();
  return useMutation({
    mutationFn: ({ id, body }: { id?: string; body: StationRequest }) =>
      id
        ? call(api.PUT('/api/stations/{id}', { params: { path: { id } }, body }))
        : call(api.POST('/api/stations', { body })),
    onSuccess: (station: Station) => {
      qc.setQueryData(keys.station(station.id), station);
      // The lists show it at once, and put it in its place when they have loaded again.
      qc.setQueryData<Station[]>(keys.stations, (list) => list && (list.some((s) => s.id === station.id) ? list.map((s) => (s.id === station.id ? station : s)) : [...list, station]));
      if (station.artist) qc.setQueryData<ArtistPage>(keys.artist(station.artist.id), (page) => page && { ...page, station });
      void qc.invalidateQueries({ queryKey: keys.queue(station.id) });
      invalidate();
    },
  });
}

export function useDeleteStation() {
  const invalidate = useInvalidateStations();
  const qc = useQueryClient();
  return useMutation({
    mutationFn: (id: string) => call(api.DELETE('/api/stations/{id}', { params: { path: { id } } })),
    onSuccess: (_d, id) => {
      qc.setQueriesData<ArtistPage>({ queryKey: ['artists'] }, (page) => (page?.station?.id === id ? { ...page, station: undefined } : page));
      dropFromHome(qc, 'station', id);
      invalidate();
    },
  });
}

export const useHiddenTracks = (stationId: string) =>
  useQuery({
    queryKey: keys.hidden(stationId),
    queryFn: () => call(api.GET('/api/stations/{id}/hidden-tracks', { params: { path: { id: stationId } } })).then((r) => r.tracks),
  });

/** Hide a song on a station, or bring it back (`restore`). */
export function useHideTrack() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: ({ stationId, trackId, restore }: { stationId: string; trackId: string; restore?: boolean }) =>
      restore
        ? call(api.DELETE('/api/stations/{id}/hidden-tracks/{trackId}', { params: { path: { id: stationId, trackId } } }))
        : call(api.POST('/api/stations/{id}/hidden-tracks', { params: { path: { id: stationId } }, body: { track_id: trackId } })),
    onSettled: (_d, _e, { stationId }) => {
      void qc.invalidateQueries({ queryKey: keys.hidden(stationId) });
      void qc.invalidateQueries({ queryKey: keys.queue(stationId) });
      void qc.invalidateQueries({ queryKey: keys.stations });
      void qc.invalidateQueries({ queryKey: keys.home });
    },
  });
}

export function useDismissSuggestion() {
  const invalidate = useInvalidateStations();
  return useMutation({
    mutationFn: (s: StationSuggestion) =>
      call(api.POST('/api/admin/station-suggestions/dismiss', { body: { playlist_ids: s.playlist_ids } })),
    onSuccess: invalidate,
  });
}

export const useBrowse = (node: string) =>
  useQuery({ queryKey: keys.browse(node), queryFn: () => call(api.GET('/api/browse', { params: { query: { node } } })) });

// --- playlists ----------------------------------------------------------

export const usePlaylists = () =>
  useQuery({ queryKey: keys.playlists, queryFn: () => call(api.GET('/api/playlists')).then((r) => r.playlists) });

export const usePlaylist = (id: string, items?: 'matched' | 'missing') =>
  useQuery({
    queryKey: keys.playlist(id, items),
    queryFn: () => call(api.GET('/api/playlists/{id}', { params: { path: { id }, query: items ? { items } : {} } })),
  });

export const usePlaylistPicks = (id: string, enabled: boolean) =>
  useQuery({
    queryKey: keys.picks(id),
    enabled,
    queryFn: () => call(api.GET('/api/playlists/{id}/picks', { params: { path: { id } } })).then((r) => r.picks),
  });

export function useRemovePick() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: ({ playlistId, trackId }: { playlistId: string; trackId: string }) =>
      call(api.DELETE('/api/admin/playlists/{id}/picks/{trackId}', { params: { path: { id: playlistId, trackId } } })),
    onSuccess: () => {
      void qc.invalidateQueries({ queryKey: keys.playlists });
      void qc.invalidateQueries({ queryKey: keys.stations });
      void qc.invalidateQueries({ queryKey: keys.home });
    },
  });
}

/** Admin fixes on one playlist track: pick its local file, mark it missing, hand it back to the matcher, hide it. */
export function usePlaylistItemActions() {
  const qc = useQueryClient();
  const invalidate = () => {
    void qc.invalidateQueries({ queryKey: keys.playlists });
    void qc.invalidateQueries({ queryKey: keys.home });
    // Matches are shared by every playlist with the track; stations follow.
    void qc.invalidateQueries({ queryKey: keys.suggestions });
    void qc.invalidateQueries({ queryKey: keys.stations });
    void qc.invalidateQueries({ queryKey: ['browse'] });
    void qc.invalidateQueries({ queryKey: keys.genreStations });
  };
  type Item = { playlistId: string; spotifyTrackId: string };
  const path = ({ playlistId, spotifyTrackId }: Item) => ({ path: { id: playlistId, spotifyTrackId } });
  return {
    /** trackId null marks the track as having no local file (also clears a wrong match). */
    setMatch: useMutation({
      mutationFn: ({ trackId, ...item }: Item & { trackId: string | null }) =>
        call(api.PUT('/api/admin/playlists/{id}/items/{spotifyTrackId}/match', { params: path(item), body: { track_id: trackId } })),
      onSuccess: invalidate,
    }),
    resetMatch: useMutation({
      mutationFn: (item: Item) => call(api.DELETE('/api/admin/playlists/{id}/items/{spotifyTrackId}/match', { params: path(item) })),
      onSuccess: invalidate,
    }),
    setHidden: useMutation({
      mutationFn: ({ hidden, ...item }: Item & { hidden: boolean }) =>
        call(api.PUT('/api/admin/playlists/{id}/items/{spotifyTrackId}/hidden', { params: path(item), body: { hidden } })),
      onSuccess: invalidate,
    }),
  };
}

/** One song, as a list has it. */
export const useTrack = (id: string | undefined) =>
  useQuery({
    queryKey: keys.track(id ?? ''),
    queryFn: () => call(api.GET('/api/tracks/{id}', { params: { path: { id: id! } } })),
    enabled: !!id,
  });

/** Library tracks matching a query, for picking a playlist track's file by hand. */
export const useTrackPicker = (q: string) =>
  useQuery({
    queryKey: [...keys.tracks(q), 'picker'],
    queryFn: () => call(api.GET('/api/tracks', { params: { query: { limit: 20, offset: 0, q } } })).then((r) => r.tracks),
    enabled: q.trim().length > 1,
    placeholderData: keepPreviousData,
  });

export function usePlaylistActions() {
  const qc = useQueryClient();
  const invalidate = () => {
    void qc.invalidateQueries({ queryKey: keys.playlists });
    refreshHome(qc);
    // A playlist change refreshes the genre stations on the server.
    void qc.invalidateQueries({ queryKey: keys.suggestions });
    void qc.invalidateQueries({ queryKey: keys.stations });
    void qc.invalidateQueries({ queryKey: ['browse'] });
    void qc.invalidateQueries({ queryKey: keys.genreStations });
    void qc.invalidateQueries({ queryKey: keys.pipeline });
  };
  return {
    add: useMutation({ mutationFn: (url: string) => call(api.POST('/api/admin/playlists', { body: { url } })), onSuccess: invalidate }),
    sync: useMutation({
      mutationFn: (id: string) => call(api.POST('/api/admin/playlists/{id}/sync', { params: { path: { id } } })),
      onSuccess: invalidate,
    }),
    remove: useMutation({
      mutationFn: (id: string) => call(api.DELETE('/api/admin/playlists/{id}', { params: { path: { id } } })),
      onSuccess: (_d, id) => {
        dropFromHome(qc, 'playlist', id);
        invalidate();
      },
    }),
  };
}

// --- personal playlists -------------------------------------------------

/** The user's own playlists, the last used first. */
export const usePersonalPlaylists = ({
  enabled = true,
  fresh,
  live,
}: {
  enabled?: boolean;
  /** Ask again, however new the last answer is. */
  fresh?: boolean;
  /** That, and when the user comes back to the window. */
  live?: boolean;
} = {}) =>
  useQuery({
    queryKey: keys.personalPlaylists,
    queryFn: () => call(api.GET('/api/personal-playlists')).then((r) => r.playlists),
    enabled,
    refetchOnMount: fresh ? 'always' : true,
    ...(live && LIVE),
  });

export const createPersonalPlaylist = (name: string): Promise<PersonalPlaylist> => call(api.POST('/api/personal-playlists', { body: { name } }));

/** What can be asked of the server for one of them. `PlaylistChanges` says when. */
export function playlistRequests(id: string): PlaylistRequests {
  const path = { id };
  return {
    read: (offset, limit) => call(api.GET('/api/personal-playlists/{id}', { params: { path, query: { limit, offset } } })),
    add: (body) => call(api.POST('/api/personal-playlists/{id}/entries', { params: { path }, body })),
    remove: (entry_ids) => call(api.POST('/api/personal-playlists/{id}/entries/remove', { params: { path }, body: { entry_ids } })),
    move: (entryId, body) => call(api.PUT('/api/personal-playlists/{id}/entries/{entryId}/position', { params: { path: { id, entryId } }, body })),
    rename: (name) => call(api.PUT('/api/personal-playlists/{id}', { params: { path }, body: { name } })),
    delete: () => call(api.DELETE('/api/personal-playlists/{id}', { params: { path } })),
  };
}

// --- saved releases and followed artists ---------------------------------
// Pages take them from `your-music`, with the changes that are on their way.

const readSavedReleases = () => call(api.GET('/api/saved-releases')).then((r) => r.releases);

/** The releases the user saved, newest first. */
export const useSavedReleaseList = () => useQuery({ queryKey: keys.savedReleases, queryFn: readSavedReleases, ...LIVE });

/** The artists the user follows, newest first. */
export const useFollowedArtistList = () =>
  useQuery({ queryKey: keys.followedArtists, queryFn: () => call(api.GET('/api/followed-artists')).then((r) => r.artists), ...LIVE });

const sendSaved = (id: string, on: boolean) => {
  const params = { params: { path: { id } } };
  return on ? call(api.PUT('/api/releases/{id}/saved', params)) : call(api.DELETE('/api/releases/{id}/saved', params));
};

export const isMissing = (e: unknown) => e instanceof ApiError && [400, 404].includes(e.status);

/**
 * A scan makes a release again, with another id, when its files are tagged
 * anew. The songs keep theirs, and a save its date, so they tell what became
 * of a release that is shown or in a list. Null when nothing does.
 */
async function movedRelease(qc: QueryClient, id: string): Promise<string | null> {
  const songs = qc.getQueryData<ReleasePage>(keys.release(id))?.songs ?? [];
  const artist = songs.find((s) => s.artists?.length)?.artists?.[0];
  if (artist) {
    const files = new Set(songs.map((s) => s.id));
    const { releases } = await call(api.GET('/api/artists/{id}', { params: { path: { id: artist.id } } })).catch((e: unknown) => {
      if (isMissing(e)) return { releases: [] };
      throw e;
    });
    const moved = (r: ArtistRelease) => r.songs.filter((s) => files.has(s.id)).length;
    const now = releases.filter((r) => r.id && r.id !== id && moved(r)).sort((x, y) => moved(y) - moved(x))[0];
    if (now?.id) return now.id;
  }
  const save = qc.getQueryData<SavedRelease[]>(keys.savedReleases)?.find((r) => r.id === id);
  if (!save) return null;
  return (await readSavedReleases()).find((r) => r.id !== id && r.saved_at === save.saved_at)?.id ?? null;
}

/** Where a release is now that is `gone` from its address. */
export function useMovedRelease(id: string, gone: boolean) {
  const qc = useQueryClient();
  return useQuery({ queryKey: keys.movedRelease(id), queryFn: () => movedRelease(qc, id), enabled: gone });
}

/** Saves a release or takes it off, also when it has moved since its page was loaded. */
export const saveRelease = (qc: QueryClient, id: string, on: boolean): Promise<unknown> =>
  sendSaved(id, on).catch(async (e: unknown) => {
    const now = isMissing(e) && (await movedRelease(qc, id));
    if (!now) throw e;
    return sendSaved(now, on);
  });

export const followArtist = (id: string, on: boolean): Promise<unknown> => {
  const params = { params: { path: { id } } };
  return on ? call(api.PUT('/api/artists/{id}/followed', params)) : call(api.DELETE('/api/artists/{id}/followed', params));
};

// --- genres -------------------------------------------------------------

export const useGenres = () =>
  useQuery({ queryKey: keys.genres, queryFn: () => call(api.GET('/api/genres')), staleTime: 5 * 60_000, retry: 1 });

/** Station genre id -> display name (falls back to the id). */
export function useGenreNames(): (id: string) => string {
  const { data } = useGenres();
  const names = new Map((data?.genres ?? []).map((g) => [g.genre, g.name]));
  return (id) => names.get(id) ?? id.replace(/_/g, ' ');
}

// --- library ------------------------------------------------------------

const PAGE = 100;

/** A list of songs the server gives in pages, for the page that shows it and for the player's queue. */
export type SongPages = { queryKey: readonly unknown[]; load: LoadSongs };

export const useSongPages = ({ queryKey, load }: SongPages) =>
  useInfiniteQuery({
    queryKey,
    initialPageParam: 0,
    queryFn: ({ pageParam }) => load(pageParam, PAGE),
    getNextPageParam: (last, pages) => (last.more ? pages.reduce((n, p) => n + p.rows.length, 0) : undefined),
  });

/** The library by title, or the songs that match a text. */
export const trackPages = (q: string): SongPages => ({
  queryKey: keys.tracks(q),
  load: (offset, limit) =>
    call(api.GET('/api/tracks', { params: { query: { limit, offset, q: q || undefined } } })).then(({ tracks }) => ({
      rows: tracks.map((t) => ({ ...t, key: t.id })),
      more: tracks.length === limit,
    })),
});

/** The user's plays, newest first: a song is in it once per play. */
export const historyPages: SongPages = {
  queryKey: keys.history,
  load: (offset, limit) =>
    call(api.GET('/api/history', { params: { query: { limit, offset } } })).then(({ history = [], total = 0 }) => ({
      rows: history.map(({ track_id, artist, album, ...h }) => ({
        ...h,
        id: track_id,
        key: `${track_id} ${h.played_at}`,
        artist: artist ?? undefined,
        album: album ?? undefined,
      })),
      more: history.length > 0 && offset + history.length < total,
    })),
};

export const feedbackPages = (feedback: Feedback): SongPages => ({
  queryKey: keys.feedback(feedback),
  load: (offset, limit) =>
    call(api.GET('/api/feedback', { params: { query: { feedback, limit, offset } } })).then(({ tracks, total = 0 }) => ({
      rows: tracks.map((t) => ({ ...t, key: t.id })),
      more: tracks.length > 0 && offset + tracks.length < total,
    })),
});

/** A personal playlist for the player. One that was deleted while it plays ends there. */
export const personalPages = (id: string): SongPages => ({
  queryKey: keys.personalPlaylist(id),
  load: (offset, limit) =>
    playlistRequests(id)
      .read(offset, limit)
      .then(({ playlist, entries }) => ({
        rows: entries.map((e) => ({ ...e.track, key: e.id })),
        more: entries.length > 0 && offset + entries.length < playlist.song_count,
      }))
      .catch((e: unknown) => {
        if (e instanceof ApiError && e.status === 404 && offset > 0) return { rows: [], more: false };
        throw e;
      }),
});

/** The pages with this query key, as a stored queue remembers them. */
export function songPages(key: readonly unknown[]): SongPages | undefined {
  const [name, of] = key;
  if (name === 'tracks' && typeof of === 'string') return trackPages(of);
  if (name === 'feedback' && (of === 'like' || of === 'ban')) return feedbackPages(of);
  if (name === 'history') return historyPages;
  if (name === 'personalPlaylist' && typeof of === 'string') return personalPages(of);
  return undefined;
}

const artistQuery = (id: string) => ({
  queryKey: keys.artist(id),
  queryFn: () => call(api.GET('/api/artists/{id}', { params: { path: { id } } })),
});
/** The songs of a Spotify playlist that are in the library, and not the others. */
const playlistQuery = (id: string) => ({
  queryKey: keys.playlist(id, 'matched'),
  queryFn: () => call(api.GET('/api/playlists/{id}', { params: { path: { id }, query: { items: 'matched' } } })),
});
const releaseQuery = (id: string) => ({
  queryKey: keys.release(id),
  queryFn: () => call(api.GET('/api/releases/{id}', { params: { path: { id } } })),
});

/** An artist with their songs by release, and the user's station of them. `live`: whether they follow them can change elsewhere. */
export const useArtist = (id: string | undefined, live?: boolean) => useQuery({ ...artistQuery(id ?? ''), enabled: !!id, ...(live && LIVE) });

/** A release with its songs in order. */
export const useRelease = (id: string) => useQuery({ ...releaseQuery(id), ...LIVE });

/** All songs of a personal playlist, for the player to read when it is played. */
export function unreadPlaylist(p: Pick<PersonalPlaylist, 'id' | 'name'>): SongList {
  const { queryKey: key, load } = personalPages(p.id);
  return { source: personalPlaylistSource(p), songs: [], rest: { offset: 0, load, key } };
}

/**
 * The songs of an artist, a release or a Spotify playlist that a card shows,
 * for the player. They are read when the list is played.
 */
export function useUnreadLists() {
  const qc = useQueryClient();
  const unread = (source: Source, read: () => Promise<SongList>): SongList => ({
    source,
    songs: [],
    rest: { offset: 0, load: async () => ({ rows: [...(await read()).songs], more: false }) },
  });
  return {
    artistSongs: (a: Pick<Artist, 'id' | 'name'>) => unread(artistSource(a), () => qc.fetchQuery(artistQuery(a.id)).then(artistList)),
    playlistSongs: (p: Pick<Playlist, 'id' | 'name'>) => unread(playlistSource(p), () => qc.fetchQuery(playlistQuery(p.id)).then(playlistList)),
    releaseSongs: (r: Pick<ReleaseHit, 'id' | 'title'>) => unread(releaseSource(r), () => qc.fetchQuery(releaseQuery(r.id)).then(releaseList)),
  };
}

export const useSearch = (q: string) =>
  useQuery({
    queryKey: keys.search(q),
    queryFn: () => call(api.GET('/api/search', { params: { query: { q } } })),
    enabled: q.trim().length > 1,
    placeholderData: keepPreviousData,
  });

export const useStationSearch = (q: string) =>
  useQuery({
    queryKey: keys.stationSearch(q),
    queryFn: () => call(api.GET('/api/search/stations', { params: { query: { q } } })),
    enabled: q.trim().length > 1,
    placeholderData: keepPreviousData,
  });

export function useFeedback() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: ({ id, feedback, remove }: { id: string; feedback: Feedback; remove?: boolean }) =>
      remove
        ? call(api.DELETE('/api/tracks/{id}/feedback', { params: { path: { id } }, body: { feedback } }))
        : call(api.POST('/api/tracks/{id}/feedback', { params: { path: { id } }, body: { feedback } })),
    onSettled: (_d, _e, { feedback }) => {
      void qc.invalidateQueries({ queryKey: keys.feedback(feedback) });
      void qc.invalidateQueries({ queryKey: keys.home });
    },
  });
}

// --- account ------------------------------------------------------------

export const useDevices = () =>
  useQuery({ queryKey: keys.devices, queryFn: () => call(api.GET('/api/me/devices')).then((r) => r.devices) });

export function useRevokeDevice() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: (id: string) => call(api.DELETE('/api/me/devices/{id}', { params: { path: { id } } })),
    onSuccess: () => void qc.invalidateQueries({ queryKey: keys.devices }),
  });
}

// --- setup and admin ----------------------------------------------------

export const useSetupStatus = () =>
  useQuery({ queryKey: keys.setup, queryFn: () => callAs<SetupStatus>(api.GET('/api/setup/status')) });

export const isScanFinished = (s: ScanStatus['status']) => s === 'completed' || s === 'failed';

export const useScans = (enabled = true) =>
  useQuery({
    queryKey: keys.scans,
    queryFn: () => call(api.GET('/api/admin/scans')).then((r) => ((r as { jobs?: ScanSummary[] }).jobs ?? [])),
    enabled,
    refetchInterval: (q) => (q.state.data?.some((j) => !isScanFinished(j.status)) ? 3000 : false),
  });

export const useScan = (id: string | null) =>
  useQuery({
    queryKey: keys.scan(id ?? ''),
    queryFn: () => callAs<ScanStatus>(api.GET('/api/admin/scan/{id}', { params: { path: { id: id! } } })),
    enabled: !!id,
    refetchInterval: (q) => (q.state.data && isScanFinished(q.state.data.status) ? false : 1500),
  });

export function useStartScan() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: (force: boolean) =>
      callAs<{ job_id: string; status: string }>(api.POST('/api/admin/scan', { body: { force } })),
    onSuccess: () => void qc.invalidateQueries({ queryKey: keys.scans }),
  });
}

export const useHealth = () =>
  useQuery({ queryKey: keys.health, queryFn: () => callAs<AdminHealth>(api.GET('/api/admin/health')) });

export const useGenreReport = (enabled: boolean) =>
  useQuery({
    queryKey: keys.genreReport,
    queryFn: () => callAs<GenreReport>(api.GET('/api/admin/genres/report')),
    enabled,
  });

// --- outside genre sources (admin) ------------------------------------

export const useOutsideSources = () =>
  useQuery({
    queryKey: keys.outsideSources,
    queryFn: () => call(api.GET('/api/admin/outside-sources')),
    // Poll while a fetch is queued or running, so the counts move.
    refetchInterval: (q) => (q.state.data?.sources.some((s) => s.running || s.queued) ? 5000 : false),
  });

type SourceId = OutsideSource['source'];

/** Save a source's switch and/or key. `enabled: null` goes back to env; `key: null` removes the page key. */
export function useUpdateOutsideSource() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: (body: { source: SourceId; enabled?: boolean | null; key?: string | null }) =>
      call(api.POST('/api/admin/outside-sources/settings', { body })),
    onSettled: () => void qc.invalidateQueries({ queryKey: keys.outsideSources }),
  });
}

/** One cheap real request to the source, with the typed key (not saved) or the key in use. */
export const useTestOutsideSource = () =>
  useMutation({
    mutationFn: (body: { source: SourceId; key?: string | null }) => call(api.POST('/api/admin/outside-sources/test', { body })),
  });

export function useRefetchOutsideGenres() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: () => call(api.POST('/api/admin/outside-genres/refetch')),
    onSuccess: () => void qc.invalidateQueries({ queryKey: keys.outsideSources }),
  });
}

export const useUsers = () =>
  useQuery({ queryKey: keys.users, queryFn: () => call(api.GET('/api/admin/users')).then((r) => r.users ?? []) });

// --- genre stations and the pipeline (admin) ----------------------------

export const useGenreStations = () =>
  useQuery({ queryKey: keys.genreStations, queryFn: () => call(api.GET('/api/admin/genre-stations')) });

/** After a settings change the server refreshes: stations may appear or go. */
function useGenreStationsSaved() {
  const qc = useQueryClient();
  return (settings: GenreStationSettings) => {
    qc.setQueryData(keys.genreStations, settings);
    refreshHome(qc);
    void qc.invalidateQueries({ queryKey: keys.stations });
    void qc.invalidateQueries({ queryKey: keys.suggestions });
    void qc.invalidateQueries({ queryKey: ['browse'] });
    void qc.invalidateQueries({ queryKey: keys.pipeline });
  };
}

export function useSetGenreStations() {
  const onSuccess = useGenreStationsSaved();
  return useMutation({
    mutationFn: (enabled: boolean) => call(api.PUT('/api/admin/genre-stations', { body: { enabled } })),
    onSuccess,
  });
}

export function useUpdateGenreStation() {
  const onSuccess = useGenreStationsSaved();
  const qc = useQueryClient();
  return useMutation({
    mutationFn: ({ genre, ...body }: { genre: string; name?: string; excluded?: boolean }) =>
      call(api.PUT('/api/admin/genre-stations/{genre}', { params: { path: { genre } }, body })),
    onSuccess: (settings, { genre }) => {
      onSuccess(settings);
      const id = settings.genres.find((g) => g.genre === genre)?.station_id;
      if (id) void qc.invalidateQueries({ queryKey: keys.station(id) });
    },
  });
}

export const useGenreOverview = () => useQuery({ queryKey: keys.genreOverview, queryFn: () => call(api.GET('/api/admin/genre-overview')) });

/** One page of the review queue: `limit` release groups from `offset`. */
export const useGenreReview = (offset = 0, enabled = true, limit = 20) =>
  useQuery({
    queryKey: keys.genreReviewPage(offset, limit),
    queryFn: () => call(api.GET('/api/admin/genre-review', { params: { query: { offset, limit } } })),
    placeholderData: keepPreviousData,
    enabled,
  });

/** How the genre engine decided one song, with its "why" breakdown. */
export const useGenreDecision = (trackId: string, enabled: boolean) =>
  useQuery({
    queryKey: keys.genreDecision(trackId),
    queryFn: () => call(api.GET('/api/admin/tracks/{id}/genre-decision', { params: { path: { id: trackId } } })),
    enabled,
    retry: false,
  });

export const useGenreCorrections = (q = '') =>
  useQuery({
    queryKey: keys.genreCorrectionSearch(q),
    queryFn: () => call(api.GET('/api/admin/genre-corrections', { params: { query: q ? { q } : {} } })).then((r) => r.corrections),
    placeholderData: keepPreviousData,
  });

export type GenreCorrectionBody = { track_id?: string; release_id?: string; artist?: string; genre: string; style?: string };

/**
 * Saves or removes (undoes) a correction. Each one queues a rescore in the
 * worker, so genres, the queue and stations change a little later.
 */
export function useGenreCorrectionActions() {
  const qc = useQueryClient();
  const done = () => {
    for (const key of [keys.genreCorrections, keys.genreReview, keys.genreOverview]) void qc.invalidateQueries({ queryKey: key });
    setTimeout(() => {
      for (const key of [keys.genreReview, keys.genreOverview, ['genreDecision'], keys.genres, keys.genreStations, keys.stations, keys.home])
        void qc.invalidateQueries({ queryKey: key });
    }, 5000);
  };
  return {
    save: useMutation({
      mutationFn: (body: GenreCorrectionBody) => call(api.POST('/api/admin/genre-corrections', { body })),
      onSuccess: done,
    }),
    remove: useMutation({
      mutationFn: (id: string) => call(api.DELETE('/api/admin/genre-corrections/{id}', { params: { path: { id } } })),
      onSuccess: done,
    }),
  };
}

/** Fetch one release's outside genres again (the worker rescores when they bring new ones). */
export const useRefetchReleaseGenres = () =>
  useMutation({
    mutationFn: (releaseId: string) => call(api.POST('/api/admin/releases/{id}/outside-genres/refetch', { params: { path: { id: releaseId } } })),
  });

export const usePipeline = () =>
  useQuery({ queryKey: keys.pipeline, queryFn: () => call(api.GET('/api/admin/pipeline')), refetchInterval: 30_000 });

export function useRefreshPipeline() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: () => call(api.POST('/api/admin/pipeline/refresh')),
    onSuccess: () => {
      for (const key of [keys.pipeline, keys.genreStations, keys.stations, keys.suggestions, keys.playlists, keys.home, ['browse']])
        void qc.invalidateQueries({ queryKey: key });
    },
  });
}

// --- people and profile (settings) -------------------------------------

export function useUpdateProfile() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: (body: { full_name: string; email: string }) => call(api.PUT('/api/me/profile', { body })),
    onSuccess: () => void qc.invalidateQueries({ queryKey: keys.me }),
  });
}

export function useSetAdmin() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: ({ id, is_admin }: { id: string; is_admin: boolean }) =>
      call(api.PUT('/api/admin/users/{id}', { params: { path: { id } }, body: { is_admin } })),
    onSuccess: () => void qc.invalidateQueries({ queryKey: keys.users }),
  });
}

export function useDeleteUser() {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: (id: string) => call(api.DELETE('/api/admin/users/{id}', { params: { path: { id } } })),
    onSuccess: () => void qc.invalidateQueries({ queryKey: keys.users }),
  });
}
