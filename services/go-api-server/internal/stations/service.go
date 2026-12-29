package stations

import (
	"context"
	"errors"
	"fmt"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"

	"ownwave/api/internal/artists"
	"ownwave/api/internal/auth"
)

// Service stores stations and works out their pools, queues and
// suggestions.
type Service struct {
	pool        *pgxpool.Pool
	recentHours int
	zone        *time.Location // see dayOf
}

// defaultRecentHours is the recent-play window when no option sets one.
const defaultRecentHours = 24

// Option configures a Service.
type Option func(*Service)

// WithRecentHours sets the recent-play window: songs played on a station
// within the last hours go to the end of its queue. Zero or less keeps the
// default of 24.
func WithRecentHours(hours int) Option {
	return func(s *Service) {
		if hours > 0 {
			s.recentHours = hours
		}
	}
}

func NewService(pool *pgxpool.Pool, opts ...Option) *Service {
	s := &Service{pool: pool, recentHours: defaultRecentHours, zone: time.UTC}
	for _, opt := range opts {
		opt(s)
	}
	return s
}

// stationColumns reads a station; an all-playlists station lists every
// playlist there is now, a style station names its style's genre, and a
// playlist station has changed when its playlist has.
const stationColumns = `
	s.id::text, ` + stationName + `, s.user_id IS NULL, s.auto_genre IS NOT NULL, s.all_playlists, s.genres, s.enhance,
	GREATEST(s.updated_at, (SELECT pp.updated_at FROM personal_playlists pp WHERE pp.id = s.personal_playlist_id)),
	CASE WHEN s.all_playlists
	     THEN COALESCE((SELECT array_agg(p.id::text ORDER BY p.id) FROM playlists p), '{}')
	     ELSE COALESCE((SELECT array_agg(sp.playlist_id::text ORDER BY sp.playlist_id)
	                    FROM station_playlists sp WHERE sp.station_id = s.id), '{}')
	END,
	COALESCE((SELECT sc.parent_id FROM ` + catalogSQL + ` sc WHERE sc.id = s.auto_genre), ''),
	COALESCE(s.artist_id::text, ''), COALESCE((SELECT ca.name FROM credited_artists ca WHERE ca.id = s.artist_id), ''),
	COALESCE(s.song_track_id::text, ''), COALESCE((SELECT so.song_id::text FROM songs so WHERE so.track_id = s.song_track_id), ''),
	COALESCE(s.song_title, ''), s.song_artist,
	COALESCE(s.daily, ''), s.daily_genre, COALESCE(to_char(s.daily_on, 'YYYY-MM-DD'), ''),
	COALESCE(s.personal_playlist_id::text, ''),
	COALESCE((SELECT pp.name FROM personal_playlists pp WHERE pp.id = s.personal_playlist_id), '')`

// stationName is the name of `stations s`: a playlist station goes by that of
// its playlist unless the user gave it one.
const stationName = `COALESCE((SELECT pp.name FROM personal_playlists pp WHERE pp.id = s.personal_playlist_id AND NOT s.own_name), s.name)`

// visibleTo is an SQL predicate on `stations s`: the station is the
// user's (at placeholder userArg) or shared, and not a hidden genre station.
// It holds for a daily station that is no longer made: a client that has its
// id plays on. listedFor leaves it out.
func visibleTo(userArg string) string {
	return `(s.user_id = ` + userArg + `::uuid OR s.user_id IS NULL) AND (s.auto_genre IS NULL OR s.auto_active)`
}

// listedFor is visibleTo for the stations the user is shown.
func listedFor(userArg string) string {
	return visibleTo(userArg) + ` AND (s.daily IS NULL OR s.daily_active)`
}

func scanStation(row pgx.Row) (Station, error) {
	var st Station
	var genre bool
	var artist artists.Ref
	var song SongRef
	var playlist PersonalPlaylistRef
	var songNow, daily, dailyGenre, dailyOn string
	err := row.Scan(&st.ID, &st.Name, &st.Shared, &genre, &st.AllPlaylists, &st.Genres, &st.Enhance, &st.UpdatedAt, &st.PlaylistIDs, &st.ParentGenre,
		&artist.ID, &artist.Name, &song.ID, &songNow, &song.Title, &song.Artist, &daily, &dailyGenre, &dailyOn,
		&playlist.ID, &playlist.Name)
	st.Kind = KindCustom
	st.MainGenres = []string{}
	if genre {
		st.Kind = KindGenre
	}
	similar := st.Enhance
	if artist.ID != "" {
		st.Artist, st.SimilarSongs = &artist, &similar
	}
	if playlist.ID != "" {
		st.PersonalPlaylist, st.SimilarSongs = &playlist, &similar
	}
	if song.ID != "" {
		if songNow != "" {
			song.ID, song.InLibrary = songNow, true
		}
		st.Song = &song
	}
	if daily != "" {
		st.MadeForYou = &MadeForYou{Type: madeForYouTypes[daily], Date: dailyOn}
		if dailyGenre != "" {
			st.Genres = []string{dailyGenre}
		}
	}
	return st, err
}

// List returns the user's own stations and the shared ones (genre
// stations only while active), each with its current track count for the user:
// shared ones first, then the user's own, and then those OwnWave made for them,
// which are not theirs to change.
func (s *Service) List(ctx context.Context, userID string) ([]Station, error) {
	rows, err := s.pool.Query(ctx, `
		SELECT `+stationColumns+` FROM stations s
		WHERE `+listedFor("$1")+`
		ORDER BY s.user_id IS NOT NULL, s.daily IS NOT NULL, s.daily_place, lower(`+stationName+`), s.id
	`, userID)
	if err != nil {
		return nil, err
	}
	list, err := pgx.CollectRows(rows, func(row pgx.CollectableRow) (Station, error) { return scanStation(row) })
	if err != nil {
		return nil, err
	}
	return list, s.fillIn(ctx, userID, list)
}

// fillIn sets what is worked out for each station when it is read: its counts
// for the user and its main genres. It asks for all of it at once.
func (s *Service) fillIn(ctx context.Context, userID string, list []Station) error {
	var stored []string
	batch := &pgx.Batch{}
	for i := range list {
		st := &list[i]
		if st.Definition().StoredWith != "" {
			stored = append(stored, st.ID)
			continue
		}
		sql, args, scan := countTracksSQL(userID, st)
		batch.Queue(sql, args...).QueryRow(scan)
		if pool, args, ok := st.mainGenrePool(); ok {
			sql, args := mainGenresSQL(pool, args)
			batch.Queue(sql, args...).Query(func(rows pgx.Rows) (err error) {
				st.MainGenres, err = pgx.CollectRows(rows, pgx.RowTo[string])
				return err
			})
		}
	}
	if batch.Len() > 0 {
		if err := s.pool.SendBatch(ctx, batch).Close(); err != nil {
			return err
		}
	}
	if len(stored) == 0 {
		return nil
	}
	counts, err := s.countStored(ctx, userID, stored)
	for i := range list {
		if list[i].Definition().StoredWith != "" {
			list[i].TrackCount = counts[list[i].ID]
		}
	}
	return err
}

// A station of chosen playlists without genres has as main genres the
// genres that at least mainGenreShare of its songs have as their main genre,
// at most maxMainGenres, most songs first.
const (
	mainGenreShare = 0.2
	maxMainGenres  = 3
)

// mainGenres returns the station's main genres: genres, never styles, and
// the same for every user (bans and hides do not count).
func (s *Service) mainGenres(ctx context.Context, st Station) ([]string, error) {
	pool, args, ok := st.mainGenrePool()
	if !ok {
		return []string{}, nil
	}
	return s.poolMainGenres(ctx, pool, args)
}

// mainGenrePool is the pool to work out the station's main genres from, for
// mainGenresSQL. ok is false for a station that has none.
func (s Station) mainGenrePool() (pool string, args sqlArgs, ok bool) {
	if !s.ofPlaylists() || s.AllPlaylists || len(s.Genres) > 0 {
		return "", nil, false
	}
	pool = s.Definition().where(&args)
	return pool, args, true
}

// SongMainGenres returns the main genres of a set of songs, such as an
// artist's, by the rule stations use.
func (s *Service) SongMainGenres(ctx context.Context, songIDs []string) ([]string, error) {
	return s.poolMainGenres(ctx, `t.id = ANY($1::uuid[])`, sqlArgs{songIDs})
}

// poolMainGenres returns the main genres of the songs `tracks t` for which
// pool, a predicate with its args, holds.
func (s *Service) poolMainGenres(ctx context.Context, pool string, args sqlArgs) ([]string, error) {
	sql, args := mainGenresSQL(pool, args)
	rows, err := s.pool.Query(ctx, sql, args...)
	if err != nil {
		return nil, err
	}
	return pgx.CollectRows(rows, pgx.RowTo[string])
}

// mainGenresSQL is the query of poolMainGenres.
func mainGenresSQL(pool string, args sqlArgs) (string, sqlArgs) {
	sql := `
		WITH pool AS (SELECT t.id FROM tracks t WHERE ` + pool + `)
		SELECT g.genre FROM pool p
		JOIN track_station_genres g ON g.track_id = p.id AND g.is_primary
		JOIN ` + catalogSQL + ` sc ON sc.id = g.genre AND sc.kind = '` + CatalogGenre + `'
		GROUP BY g.genre
		HAVING COUNT(DISTINCT p.id) >= ` + args.add(mainGenreShare) + `::float8 * (SELECT COUNT(*) FROM pool)
		ORDER BY COUNT(DISTINCT p.id) DESC, g.genre
		LIMIT ` + fmt.Sprint(maxMainGenres)
	return sql, args
}

// Get returns the station if the user may play it. A hidden genre station
// is not found.
func (s *Service) Get(ctx context.Context, userID, id string) (Station, error) {
	st, err := s.visible(ctx, userID, id)
	if err != nil {
		return st, err
	}
	if err = s.countTracks(ctx, userID, &st); err != nil {
		return st, err
	}
	st.MainGenres, err = s.mainGenres(ctx, st)
	return st, err
}

// visible reads the station if the user may play it, without its track
// count; ErrNotFound otherwise.
func (s *Service) visible(ctx context.Context, userID, id string) (Station, error) {
	st, err := scanStation(s.pool.QueryRow(ctx, `
		SELECT `+stationColumns+` FROM stations s
		WHERE s.id = $1::uuid AND `+visibleTo("$2"), id, userID))
	if errors.Is(err, pgx.ErrNoRows) {
		return st, ErrNotFound
	}
	return st, err
}

// countTracks counts the songs the station plays for the user (bans and
// hides excluded); for an artist or playlist station also the artist's or the
// playlist's, and the similar ones.
func (s *Service) countTracks(ctx context.Context, userID string, st *Station) error {
	sql, args, scan := countTracksSQL(userID, st)
	return scan(s.pool.QueryRow(ctx, sql, args...))
}

// countTracksSQL is the query of countTracks, and what puts its answer in the
// station.
func countTracksSQL(userID string, st *Station) (string, sqlArgs, func(pgx.Row) error) {
	def, args := st.Definition(), sqlArgs{userID, st.ID}
	sql := `
		SELECT COUNT(*), COUNT(*) FILTER (WHERE ` + def.similar(&args) + `) FROM tracks t
		WHERE ` + notBanned("$1") + ` AND ` + notHidden("$1", "$2") + ` AND ` + def.where(&args)
	return sql, args, func(row pgx.Row) error {
		var similar int
		err := row.Scan(&st.TrackCount, &similar)
		if err == nil && st.SimilarSongs != nil {
			own := st.TrackCount - similar
			st.SimilarTrackCount = &similar
			if st.Artist != nil {
				st.ArtistTrackCount = &own
			} else {
				st.PlaylistTrackCount = &own
			}
		}
		return err
	}
}

// checkExists returns ErrInvalid unless every playlist and genre exists.
func (s *Service) checkExists(ctx context.Context, q pgx.Tx, d Definition) error {
	var playlists, genres int
	if err := q.QueryRow(ctx, `
		SELECT (SELECT COUNT(*) FROM playlists WHERE id = ANY($1::uuid[])),
		       (SELECT COUNT(*) FROM station_genres WHERE is_station AND id = ANY($2::text[]))
	`, d.PlaylistIDs, d.Genres).Scan(&playlists, &genres); err != nil {
		return err
	}
	if playlists != len(d.PlaylistIDs) {
		return fmt.Errorf("%w: unknown playlist", ErrInvalid)
	}
	if genres != len(d.Genres) {
		return fmt.Errorf("%w: unknown genre", ErrInvalid)
	}
	return nil
}

func setPlaylists(ctx context.Context, tx pgx.Tx, stationID string, ids []string) error {
	if _, err := tx.Exec(ctx, `DELETE FROM station_playlists WHERE station_id = $1::uuid`, stationID); err != nil {
		return err
	}
	_, err := tx.Exec(ctx, `
		INSERT INTO station_playlists (station_id, playlist_id)
		SELECT $1::uuid, unnest($2::uuid[])
	`, stationID, ids)
	return err
}

// Create stores a new custom station. Admins create shared stations, other
// users personal ones. With an artist, a song or a personal playlist it is a
// station of that: always personal, and the one the user already has if there
// is one.
func (s *Service) Create(ctx context.Context, user auth.User, req Request) (Station, error) {
	if req.PersonalPlaylistID != nil {
		return s.createForPlaylist(ctx, user, req)
	}
	if req.SongID != nil {
		return s.createForSong(ctx, user, req)
	}
	if req.ArtistID != nil {
		return s.createForArtist(ctx, user, req)
	}
	if req.SimilarSongs != nil {
		return Station{}, errSimilarSongs
	}
	if req.Name == nil {
		return Station{}, fmt.Errorf("%w: name is required", ErrInvalid)
	}
	name, err := validName(*req.Name)
	if err != nil {
		return Station{}, err
	}
	def, err := Definition{
		AllPlaylists: req.AllPlaylists != nil && *req.AllPlaylists,
		PlaylistIDs:  req.PlaylistIDs,
		Genres:       req.Genres,
		Enhance:      req.Enhance != nil && *req.Enhance,
	}.Normalize()
	if err != nil {
		return Station{}, err
	}
	owner := user.ID
	if user.IsAdmin {
		owner = ""
	}

	tx, err := s.pool.Begin(ctx)
	if err != nil {
		return Station{}, err
	}
	defer tx.Rollback(ctx)
	if err := s.checkExists(ctx, tx, def); err != nil {
		return Station{}, err
	}
	var id string
	if err := tx.QueryRow(ctx, `
		INSERT INTO stations (user_id, name, genres, all_playlists, enhance) VALUES (NULLIF($1, '')::uuid, $2, $3, $4, $5)
		RETURNING id::text
	`, owner, name, def.Genres, def.AllPlaylists, def.Enhance).Scan(&id); err != nil {
		return Station{}, err
	}
	if err := setPlaylists(ctx, tx, id, def.PlaylistIDs); err != nil {
		return Station{}, err
	}
	if err := tx.Commit(ctx); err != nil {
		return Station{}, err
	}
	return s.Get(ctx, user.ID, id)
}

// errSimilarSongs refuses the switch on a station that has none.
var errSimilarSongs = fmt.Errorf("%w: similar_songs is for artist stations", ErrInvalid)

// Update changes a custom station's name and/or definition. A genre
// station only changes its name, which the refresh then keeps, a song station
// too, and an artist or playlist station its name and similar songs. A daily
// station does not change.
func (s *Service) Update(ctx context.Context, user auth.User, id string, req Request) (Station, error) {
	st, err := s.changeable(ctx, user, id)
	if err != nil {
		return Station{}, err
	}
	name := st.Name
	if req.Name != nil {
		if name, err = validName(*req.Name); err != nil {
			return Station{}, err
		}
	}
	if req.ArtistID != nil {
		return Station{}, fmt.Errorf("%w: a station's artist does not change; create another station", ErrInvalid)
	}
	if req.SongID != nil {
		return Station{}, errSongFixed
	}
	if req.PersonalPlaylistID != nil {
		return Station{}, fmt.Errorf("%w: a station's playlist does not change; create another station", ErrInvalid)
	}
	if st.Artist != nil {
		return s.updateArtistStation(ctx, user.ID, st, name, req)
	}
	if st.PersonalPlaylist != nil {
		return s.updatePlaylistStation(ctx, user.ID, st, req)
	}
	if st.Song != nil {
		return s.updateSongStation(ctx, user.ID, st, name, req)
	}
	if req.SimilarSongs != nil {
		return Station{}, errSimilarSongs
	}
	if st.Kind == KindGenre {
		if req.AllPlaylists != nil || req.PlaylistIDs != nil || req.Genres != nil || req.Enhance != nil {
			return Station{}, fmt.Errorf("%w: a genre station only changes its name", ErrInvalid)
		}
		if req.Name != nil {
			if err := s.renameGenreStation(ctx, id, name); err != nil {
				return Station{}, err
			}
		}
		return s.Get(ctx, user.ID, id)
	}

	def := st.Definition()
	if req.AllPlaylists != nil {
		def.AllPlaylists = *req.AllPlaylists
	}
	if req.PlaylistIDs != nil {
		def.PlaylistIDs = req.PlaylistIDs
	}
	if req.Genres != nil {
		def.Genres = req.Genres
	}
	if req.Enhance != nil {
		def.Enhance = *req.Enhance
	}
	if def, err = def.Normalize(); err != nil {
		return Station{}, err
	}

	tx, err := s.pool.Begin(ctx)
	if err != nil {
		return Station{}, err
	}
	defer tx.Rollback(ctx)
	if err := s.checkExists(ctx, tx, def); err != nil {
		return Station{}, err
	}
	if _, err := tx.Exec(ctx, `
		UPDATE stations SET name = $2, genres = $3, all_playlists = $4, enhance = $5, updated_at = NOW() WHERE id = $1::uuid
	`, id, name, def.Genres, def.AllPlaylists, def.Enhance); err != nil {
		return Station{}, err
	}
	if err := setPlaylists(ctx, tx, id, def.PlaylistIDs); err != nil {
		return Station{}, err
	}
	if err := tx.Commit(ctx); err != nil {
		return Station{}, err
	}
	return s.Get(ctx, user.ID, id)
}

// Delete removes a custom station the user may change. Genre stations are
// not deleted (the next refresh would bring them back): exclude the genre.
func (s *Service) Delete(ctx context.Context, user auth.User, id string) error {
	st, err := s.changeable(ctx, user, id)
	if err != nil {
		return err
	}
	if st.Kind == KindGenre {
		return fmt.Errorf("%w: genre stations are not deleted; exclude the genre in Admin instead", ErrConflict)
	}
	_, err = s.pool.Exec(ctx, `DELETE FROM stations WHERE id = $1::uuid`, id)
	return err
}

func (s *Service) changeable(ctx context.Context, user auth.User, id string) (Station, error) {
	st, err := s.Get(ctx, user.ID, id)
	if err != nil {
		return st, err
	}
	if st.Shared && !user.IsAdmin {
		return st, ErrForbidden
	}
	if st.MadeForYou != nil {
		return st, errMadeForYou
	}
	return st, nil
}

// UsedBy returns the names of the stations that list a playlist by id.
// All-playlists stations hold on to no single playlist.
func (s *Service) UsedBy(ctx context.Context, playlistID string) ([]string, error) {
	rows, err := s.pool.Query(ctx, `
		SELECT s.name FROM stations s JOIN station_playlists sp ON sp.station_id = s.id
		WHERE sp.playlist_id = $1::uuid ORDER BY lower(s.name)
	`, playlistID)
	if err != nil {
		return nil, err
	}
	return pgx.CollectRows(rows, pgx.RowTo[string])
}

// Genre is a station genre as the analytics service defines it.
type Genre struct {
	ID   string `json:"id"`
	Name string `json:"name"`
}

// GenreCount is how many tracks of a pool carry a station genre.
type GenreCount struct {
	Genre
	Tracks int `json:"tracks"`
}

// PoolGenres is the genre breakdown of a playlist pool.
type PoolGenres struct {
	Tracks int          `json:"tracks"` // the playlists' matched tracks, without library picks
	Genres []GenreCount `json:"genres"` // most tracks first; a track counts once per genre
}

// GenreCounts breaks a playlist pool down by station genre, so a client
// can show what each genre filter would play. allPlaylists counts every
// playlist and ignores playlistIDs.
func (s *Service) GenreCounts(ctx context.Context, playlistIDs []string, allPlaylists bool) (PoolGenres, error) {
	def, err := Definition{PlaylistIDs: playlistIDs, AllPlaylists: allPlaylists}.Normalize()
	if err != nil {
		return PoolGenres{}, err
	}
	data, err := s.loadPools(ctx)
	if err != nil {
		return PoolGenres{}, err
	}
	ids := def.PlaylistIDs
	if def.AllPlaylists {
		ids = data.allPlaylistIDs()
	}
	tracks := data.poolTracks(ids)
	out := PoolGenres{Tracks: len(tracks), Genres: []GenreCount{}}
	for _, g := range data.genres {
		if n := data.countGenre(tracks, g.ID); n > 0 {
			out.Genres = append(out.Genres, GenreCount{Genre: g, Tracks: n})
		}
	}
	sortGenreCounts(out.Genres)
	return out, nil
}

// Dismiss hides a single-playlist suggestion (genre "" is the all-genres
// one) for good.
func (s *Service) Dismiss(ctx context.Context, playlistIDs []string, genre string) error {
	def, err := Definition{PlaylistIDs: playlistIDs}.Normalize()
	if err != nil {
		return err
	}
	if len(def.PlaylistIDs) != 1 {
		return fmt.Errorf("%w: suggestions are for one playlist", ErrInvalid)
	}
	if genre != "" && !genreIDPattern.MatchString(genre) {
		return fmt.Errorf("%w: unknown genre %q", ErrInvalid, genre)
	}
	_, err = s.pool.Exec(ctx, `
		INSERT INTO station_suggestion_dismissals (pool_key, genre, dismissed_at) VALUES ($1, $2, $3)
		ON CONFLICT (pool_key, genre) DO NOTHING
	`, PoolKey(def.PlaylistIDs), genre, time.Now())
	return err
}
