import type { components } from './schema';

type S = components['schemas'];

export type User = S['User'];
export type Device = S['Device'];
export type Track = S['Track'];
export type QueueTrack = S['QueueTrack'];
export type HistoryEntry = S['HistoryEntry'];
export type Listen = S['Listen'];
export type Album = S['Album'];
export type Artist = S['Artist'];
export type CreditedArtist = S['CreditedArtist'];
export type ArtistPage = S['ArtistPage'];
export type ArtistRelease = S['ArtistRelease'];
export type ReleaseHit = S['ReleaseHit'];
export type ReleasePage = S['ReleasePage'];
export type SavedRelease = S['SavedRelease'];
export type FollowedArtist = S['FollowedArtist'];
export type Home = S['Home'];
export type HomeSection = S['HomeSection'];
export type HomeItem = S['HomeItem'];
export type Station = S['Station'];
export type StationSong = S['StationSong'];
export type StationPlaylist = S['StationPlaylist'];
export type StationRequest = S['StationRequest'];
export type PoolGenres = S['PoolGenres'];
export type StationSuggestion = S['StationSuggestion'];
export type GenreStation = S['GenreStation'];
export type GenreStationSettings = S['GenreStationSettings'];
export type StationChange = S['StationChange'];
export type PipelineRun = S['PipelineRun'];
export type PipelineStatus = S['PipelineStatus'];
export type BrowseItem = S['BrowseItem'];
export type BrowseNode = S['BrowseNode'];
export type SearchHit = S['SearchHit'];
export type Playlist = S['Playlist'];
export type PlaylistItem = S['PlaylistItem'];
export type PlaylistPage = { playlist: Pick<Playlist, 'id' | 'name'>; items: PlaylistItem[] };
export type PlaylistPick = S['PlaylistPick'];
export type PersonalPlaylist = S['PersonalPlaylist'];
export type PersonalPlaylistEntry = S['PersonalPlaylistEntry'];
export type PersonalPlaylistHit = S['PersonalPlaylistHit'];
export type PersonalPlaylistSongs = S['PersonalPlaylistSongs'];
export type HiddenTrack = S['HiddenTrack'];
export type GenreReviewSong = S['GenreReviewSong'];
export type GenreReviewGroup = S['GenreReviewGroup'];
export type GenreReviewPage = S['GenreReviewPage'];
export type GenreDecision = S['GenreDecision'];
export type GenreWhy = S['GenreWhy'];
export type GenreOverview = S['GenreOverview'];
export type GenreCatalogEntry = S['GenreCatalogEntry'];
export type GenreTestScore = S['GenreTestScore'];
export type GenreCorrection = S['GenreCorrection'];
export type GenreDistribution = S['GenreDistribution'];
export type OutsideSources = S['OutsideSources'];
export type OutsideSource = S['OutsideSource'];
export type OutsideSourceMatch = S['OutsideSourceMatch'];
export type OutsideGenreValue = S['OutsideGenreValue'];
export type Quality = S['Quality'];
export type Feedback = 'like' | 'ban';

// Shapes the analytics service owns (the spec types them as plain objects).
export type ScanState = 'pending' | 'running' | 'completed' | 'failed';
type ScanCounts = {
  total_files: number;
  imported: number;
  scanned: number;
  features: number;
  model_success: number;
  model_failed: number;
};
type ScanJob = {
  id: string;
  path: string;
  status: ScanState;
  error?: string | null;
  started_at?: string | null;
  finished_at?: string | null;
  created_at?: string | null;
  folders: { total: number; done: number; failed: number };
};
export type ScanStatus = ScanJob & { stats: ScanCounts & { failed_paths: { path: string; error: string }[] } };
export type ScanSummary = ScanJob & { stats: ScanCounts & { failed_files: number } };

export type SetupStatus = {
  setup_completed: boolean;
  has_users: boolean;
  /** The first account needs the token from the server log or OWNWAVE_SETUP_TOKEN. */
  setup_token_required?: boolean;
  /** Only for an admin, until setup is completed. */
  track_count?: number;
};
export type AdminHealth = Record<string, string>;
export type GenreReport = {
  tracks: number;
  audio_agreement: number | null;
  per_genre: Record<string, { tracks: number; agree: number; agreement: number }>;
  top_confusions: { tag: string; audio: string | null; tracks: number }[];
};
