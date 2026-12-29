package stations

import (
	"context"
	"errors"
	"fmt"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"

	"ownwave/api/internal/auth"
)

// Playlist stations (docs/adr/0013): a personal station of one of the user's
// own playlists, with similar songs by the rules of artist stations. As those
// they are custom stations to clients, marked by Station.PersonalPlaylist.
//
// Nothing of the playlist is stored with the station. Its songs, its similar
// songs and, until the user gives it another, its name are read when a client
// asks, so the station follows the playlist and a change to the playlist never
// waits for the station.
const (
	// playlistLeads is how many songs of the playlist lead to similar songs. A
	// playlist holds up to 10,000, and reading the neighbours of each took
	// longer than all the rest of the queue, for similar songs of the same kind.
	playlistLeads = 200

	aPlaylistStation = "a station of your own playlist"
)

// PersonalPlaylistRef is the playlist a playlist station plays.
type PersonalPlaylistRef struct {
	ID   string `json:"id"`
	Name string `json:"name"`
}

// Clients show these texts as they are.
var (
	errEmptyPlaylist = fmt.Errorf("%w: This playlist is empty. Add songs to it, then start its station.", ErrConflict)
	errPlaylistFixed = fmt.Errorf("%w: This station plays one of your own playlists. Only its name and similar songs change.", ErrInvalid)
)

// playlistSongs is a query for the songs of a personal playlist, each once:
// a playlist can have a song twice, or two copies of it.
func (d Definition) playlistSongs(args *sqlArgs) string {
	return `SELECT DISTINCT es.song_id AS track_id FROM personal_playlist_entries e JOIN songs es ON es.track_id = e.track_id
		WHERE e.playlist_id = ` + args.add(d.PersonalPlaylistID) + `::uuid`
}

// playlistLeadSongs is a query for the songs `own` of a playlist that lead to
// similar songs: the first by id. Ids are random, so they are a fair sample of
// a long playlist, and the same one until the playlist changes.
var playlistLeadSongs = `(SELECT track_id FROM own ORDER BY track_id LIMIT ` + fmt.Sprint(playlistLeads) + `)`

// createForPlaylist stores the station of one of the user's own playlists, or
// returns the one there is as it is. It is personal, for admins too.
func (s *Service) createForPlaylist(ctx context.Context, user auth.User, req Request) (Station, error) {
	if req.ArtistID != nil || req.SongID != nil {
		return Station{}, fmt.Errorf("%w: a station starts from an artist, a song or a playlist, not several", ErrInvalid)
	}
	if err := req.refusePool(aPlaylistStation); err != nil {
		return Station{}, err
	}
	playlist, err := uuid.Parse(*req.PersonalPlaylistID)
	if err != nil {
		return Station{}, fmt.Errorf("%w: personal_playlist_id must be a valid id", ErrInvalid)
	}
	name, err := req.givenName()
	if err != nil {
		return Station{}, err
	}
	// The unique index settles two requests at once, as for artist stations.
	// The user is locked before the playlist, as when a user is deleted.
	if _, err := s.pool.Exec(ctx, `
		WITH me AS MATERIALIZED (SELECT id FROM users WHERE id = $1::uuid FOR KEY SHARE)
		INSERT INTO stations (user_id, name, own_name, personal_playlist_id, enhance)
		SELECT me.id, COALESCE($3, p.name), COALESCE($3 <> p.name, FALSE), p.id, $4
		FROM me JOIN personal_playlists p ON p.user_id = me.id
		WHERE p.id = $2::uuid AND EXISTS (SELECT 1 FROM personal_playlist_entries e WHERE e.playlist_id = p.id)
		FOR KEY SHARE OF p
		ON CONFLICT (personal_playlist_id) WHERE personal_playlist_id IS NOT NULL DO NOTHING
	`, user.ID, playlist.String(), name, req.similarSongs(true)); err != nil {
		return Station{}, err
	}
	var id *string
	err = s.pool.QueryRow(ctx, `
		SELECT s.id::text FROM personal_playlists p LEFT JOIN stations s ON s.personal_playlist_id = p.id
		WHERE p.id = $2::uuid AND p.user_id = $1::uuid
	`, user.ID, playlist.String()).Scan(&id)
	if errors.Is(err, pgx.ErrNoRows) {
		return Station{}, ErrNoPlaylist
	}
	if err != nil {
		return Station{}, err
	}
	if id == nil {
		return Station{}, errEmptyPlaylist
	}
	return s.Get(ctx, user.ID, *id)
}

// updatePlaylistStation changes a playlist station's name and similar songs.
// Given the name of its playlist, it goes by that again.
func (s *Service) updatePlaylistStation(ctx context.Context, userID string, st Station, req Request) (Station, error) {
	// The editor of an app from before playlist stations offers playlists.
	if req.refusePool(aPlaylistStation) != nil {
		return Station{}, errPlaylistFixed
	}
	name, err := req.givenName()
	if err != nil {
		return Station{}, err
	}
	if _, err := s.pool.Exec(ctx, `
		UPDATE stations s SET name = COALESCE($2, s.name), own_name = COALESCE($2 <> p.name, s.own_name), enhance = $3, updated_at = NOW()
		FROM personal_playlists p WHERE s.id = $1::uuid AND p.id = s.personal_playlist_id
	`, st.ID, name, req.similarSongs(st.Enhance)); err != nil {
		return Station{}, err
	}
	return s.Get(ctx, userID, st.ID)
}
