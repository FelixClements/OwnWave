package stations

import (
	"context"
	"errors"
	"fmt"
	"slices"
	"strings"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"

	"ownwave/api/internal/artists"
	"ownwave/api/internal/auth"
	"ownwave/api/internal/playlists"
)

// Song stations (docs/adr/0013): a personal station that starts from one song
// and goes on with up to songStationSimilar songs like it. As artist stations
// they are custom stations to clients, marked by Station.Song.
//
// A station keeps the file the user picked and stands for the song this file
// is a copy of now. It also keeps its similar songs, which SyncSongStations
// brings in line with the library.
const (
	songStationSimilar = 50
	// songStationRounds: the songs on the song's list, and those on theirs.
	songStationRounds = 2

	aSongStation = "a song station"
)

// SongRef is the song a song station starts from.
type SongRef struct {
	// ID is the song's best copy, or the file it last was while the song is
	// not in the library.
	ID        string  `json:"id"`
	Title     string  `json:"title"`
	Artist    *string `json:"artist,omitempty"`
	InLibrary bool    `json:"in_library"`
}

// Why a song has no station. Clients show these texts as they are.
var (
	errNotInLibrary   = fmt.Errorf("%w: This song is not in the library.", ErrInvalid)
	errNotAnalysed    = fmt.Errorf("%w: This song has not been analysed yet. Try again after the library scan has finished.", ErrConflict)
	errAnalysisFailed = fmt.Errorf("%w: This song could not be analysed, so OwnWave cannot tell what sounds like it.", ErrConflict)
	errNothingSimilar = fmt.Errorf("%w: No other song in the library sounds like this one.", ErrConflict)

	errSongFixed = fmt.Errorf("%w: a station's song does not change; create another station", ErrInvalid)
)

// stationSongs is a FROM item with the songs of the song stations and daily
// stations `stations s`: song_id, and place, which is 0 for a song station's
// own song and then goes by similarity, or the song's place on a daily one. A
// song is there twice when two of its files are.
const stationSongs = `LATERAL (
	SELECT so.song_id, f.place FROM (
		SELECT s.song_track_id AS id, 0 AS place
		UNION ALL SELECT u.id, u.place FROM unnest(s.similar_ids || s.daily_songs) WITH ORDINALITY AS u(id, place)
	) f JOIN songs so ON so.track_id = f.id
) f`

// storedSongs is Definition.where for a song station and a daily one.
func (d Definition) storedSongs(args *sqlArgs) string {
	return `t.id IN (SELECT f.song_id FROM stations s CROSS JOIN ` + stationSongs + ` WHERE s.id = ` + args.add(d.StoredWith) + `::uuid)`
}

// countStored counts the songs of all the user's song stations and daily ones
// at once: a user can have hundreds.
func (s *Service) countStored(ctx context.Context, userID string) (map[string]int, error) {
	rows, err := s.pool.Query(ctx, `
		SELECT s.id::text, COUNT(DISTINCT t.id)
		FROM stations s CROSS JOIN `+stationSongs+` JOIN tracks t ON t.id = f.song_id
		WHERE s.user_id = $1::uuid AND (s.song_track_id IS NOT NULL OR s.daily IS NOT NULL)
		  AND `+notBanned("$1")+` AND `+notHidden("$1", "s.id")+`
		GROUP BY s.id
	`, userID)
	if err != nil {
		return nil, err
	}
	counts := map[string]int{}
	var id string
	var n int
	_, err = pgx.ForEachRow(rows, []any{&id, &n}, func() error { counts[id] = n; return nil })
	return counts, err
}

// goesOnFor is how long after a song could have ended a station still counts
// as going on: clients report a song while it plays, and not those the user
// skips after it.
const goesOnFor = 10 * time.Minute

// storedSongs returns the songs stored with a station, and the place of each.
func (s *Service) storedSongs(ctx context.Context, stationID string) (place map[string]int, songs []string, err error) {
	rows, err := s.pool.Query(ctx, `
		SELECT f.song_id::text, MIN(f.place) FROM stations s CROSS JOIN `+stationSongs+` WHERE s.id = $1::uuid GROUP BY 1
	`, stationID)
	if err != nil {
		return nil, nil, err
	}
	place, songs = map[string]int{}, []string{}
	var id string
	var at int
	_, err = pgx.ForEachRow(rows, []any{&id, &at}, func() error { place[id], songs = at, append(songs, id); return nil })
	return place, songs, err
}

// songQueue is Queue for a song station.
func (s *Service) songQueue(ctx context.Context, userID string, st Station) ([]QueueTrack, error) {
	place, songs, err := s.storedSongs(ctx, st.ID)
	if err != nil {
		return nil, err
	}
	items, err := s.readSongs(ctx, `FALSE`, `h.station_id = $2::uuid`,
		notHidden("$1", "$2")+` AND t.id = ANY($3::uuid[])`, sqlArgs{userID, st.ID, songs})
	if err != nil {
		return nil, err
	}
	if err := attachCredits(ctx, s.pool, items); err != nil {
		return nil, err
	}
	now := time.Now()
	var goesOn bool
	err = s.pool.QueryRow(ctx, `
		SELECT h.station_id IS NOT DISTINCT FROM $2::uuid
		       AND h.played_at + make_interval(secs => COALESCE(t.duration_seconds, 0)) > $3
		FROM listening_history h JOIN tracks t ON t.id = h.track_id
		WHERE h.user_id = $1::uuid ORDER BY h.played_at DESC, h.id LIMIT 1
	`, userID, st.ID, now.Add(-goesOnFor)).Scan(&goesOn)
	if err != nil && !errors.Is(err, pgx.ErrNoRows) {
		return nil, err
	}
	return orderSongQueue(items, st.Song.ID, place, goesOn, s.recentHours, now), nil
}

// attachCredits adds the credited artists, for an order that goes by them.
func attachCredits(ctx context.Context, q artists.Querier, items []queued) error {
	return artists.Attach(ctx, q, items, func(it *queued) (string, *[]artists.Ref) { return it.track.ID, &it.track.Artists })
}

// songsLike works out the similar songs of song stations for these songs.
// A song without a neighbour list is no key of the result.
func songsLike(ctx context.Context, q querier, songs []string) (map[string][]string, error) {
	lists, infos := newNeighbourLists(q), newSongInfos(q)
	walks := make([]*walk, len(songs))
	for i, id := range songs {
		walks[i] = newWalk(id)
	}
	for range songStationRounds {
		if err := stepAll(ctx, lists, walks); err != nil {
			return nil, err
		}
	}
	all := slices.Clone(songs)
	for _, w := range walks {
		all = append(all, w.found...)
	}
	if err := infos.load(ctx, all); err != nil {
		return nil, err
	}
	out := map[string][]string{}
	for i, id := range songs {
		if _, ok := lists.of[id]; ok {
			out[id] = infos.choose(walks[i].found, songStationSimilar, playlists.SongNames{}, id)
		}
	}
	return out, nil
}

// createForSong stores the user's station of a song, or returns the one they
// have as it is. It is personal, for admins too.
func (s *Service) createForSong(ctx context.Context, user auth.User, req Request) (Station, error) {
	if req.ArtistID != nil {
		return Station{}, fmt.Errorf("%w: a station starts from an artist or a song, not both", ErrInvalid)
	}
	if req.SimilarSongs != nil {
		return Station{}, errSimilarSongs
	}
	if err := req.refusePool(aSongStation); err != nil {
		return Station{}, err
	}
	track, err := uuid.Parse(*req.SongID)
	if err != nil {
		return Station{}, fmt.Errorf("%w: song_id must be a valid id", ErrInvalid)
	}
	name, err := req.givenName()
	if err != nil {
		return Station{}, err
	}
	var id string
	err = pgx.BeginFunc(ctx, s.pool, func(tx pgx.Tx) (err error) {
		id, err = songStation(ctx, tx, user.ID, track.String(), name)
		return err
	})
	if err != nil {
		return Station{}, err
	}
	return s.Get(ctx, user.ID, id)
}

// songStation returns the id of the user's station of the song this file is
// a copy of, and stores the station first if there is none.
func songStation(ctx context.Context, tx pgx.Tx, userID, trackID string, name *string) (string, error) {
	// One at a time for each user, so two requests at once make one station.
	// No unique index can see to that: which files are one song changes.
	// Reports of plays do not wait for this lock, and it waits for no scan.
	if _, err := tx.Exec(ctx, `SELECT 1 FROM users WHERE id = $1::uuid FOR NO KEY UPDATE`, userID); err != nil {
		return "", err
	}
	// The oldest, when files that each had a station turned out to be one song.
	var id string
	err := tx.QueryRow(ctx, `
		SELECT s.id::text FROM stations s LEFT JOIN songs so ON so.track_id = s.song_track_id
		WHERE s.user_id = $1::uuid
		  AND (s.song_track_id = $2::uuid OR so.song_id = (SELECT song_id FROM songs WHERE track_id = $2::uuid))
		ORDER BY s.created_at, s.id LIMIT 1
	`, userID, trackID).Scan(&id)
	if err == nil || !errors.Is(err, pgx.ErrNoRows) {
		return id, err
	}

	var song string
	var listed, failed bool
	err = tx.QueryRow(ctx, `
		SELECT so.song_id::text, EXISTS (SELECT 1 FROM song_neighbour_lists l WHERE l.song_id = so.song_id),
		       EXISTS (SELECT 1 FROM track_analysis_failures f WHERE f.track_id = so.song_id AND f.kind = 'genre')
		FROM songs so WHERE so.track_id = $1::uuid
	`, trackID).Scan(&song, &listed, &failed)
	if errors.Is(err, pgx.ErrNoRows) {
		return "", errNotInLibrary
	}
	if err != nil {
		return "", err
	}
	infos := newSongInfos(tx)
	if err := infos.load(ctx, []string{trackID}); err != nil {
		return "", err
	}
	info, ok := infos.of[trackID]
	if !ok { // deleted since the last query
		return "", errNotInLibrary
	}

	// A station whose file was replaced by this one, before a pipeline run
	// has noticed.
	gone, err := songStations(ctx, tx, `s.user_id = $1::uuid AND so.song_id IS NULL`, userID)
	if err != nil {
		return "", err
	}
	for _, st := range gone {
		if playlists.SameRecording(st.lastKnown(), info.local(trackID)) {
			st.moveTo(trackID, info)
			return st.id, storeSongStations(ctx, tx, []*storedSongStation{st})
		}
	}

	if !listed {
		if failed {
			return "", errAnalysisFailed
		}
		return "", errNotAnalysed
	}
	similar, err := songsLike(ctx, tx, []string{song})
	if err != nil {
		return "", err
	}
	if len(similar[song]) == 0 {
		return "", errNothingSimilar
	}
	err = tx.QueryRow(ctx, `
		INSERT INTO stations (user_id, name, enhance, song_track_id, song_title, song_artist, song_seconds, similar_ids)
		VALUES ($1::uuid, COALESCE($2, NULLIF(btrim(left($4, $8)), ''), 'Song'), TRUE, $3::uuid, $4, NULLIF($5, ''), $6, $7::uuid[])
		RETURNING id::text
	`, userID, name, trackID, info.title, info.artist, info.seconds, similar[song], maxNameLen).Scan(&id)
	return id, err
}

// updateSongStation changes a song station's name. Enhance, the button apps
// from before song stations show, has nothing to switch.
func (s *Service) updateSongStation(ctx context.Context, userID string, st Station, name string, req Request) (Station, error) {
	if req.SimilarSongs != nil {
		return Station{}, errSimilarSongs
	}
	if err := req.refusePool(aSongStation); err != nil {
		return Station{}, err
	}
	if _, err := s.pool.Exec(ctx, `UPDATE stations SET name = $2, updated_at = NOW() WHERE id = $1::uuid`, st.ID, name); err != nil {
		return Station{}, err
	}
	return s.Get(ctx, userID, st.ID)
}

// storedSongStation is what a song station knows of its song.
type storedSongStation struct {
	id, trackID, title, artist string
	seconds                    *float64
	similar                    []string
	songID                     string // the song now, "" while it is not in the library
	changed                    bool
}

func songStations(ctx context.Context, q querier, where string, args ...any) ([]*storedSongStation, error) {
	rows, err := q.Query(ctx, `
		SELECT s.id::text, s.song_track_id::text, s.song_title, COALESCE(s.song_artist, ''), s.song_seconds,
		       s.similar_ids::text[], COALESCE(so.song_id::text, '')
		FROM stations s LEFT JOIN songs so ON so.track_id = s.song_track_id
		WHERE s.song_track_id IS NOT NULL AND `+where+` ORDER BY s.created_at, s.id
	`, args...)
	if err != nil {
		return nil, err
	}
	return pgx.CollectRows(rows, func(row pgx.CollectableRow) (*storedSongStation, error) {
		var st storedSongStation
		return &st, row.Scan(&st.id, &st.trackID, &st.title, &st.artist, &st.seconds, &st.similar, &st.songID)
	})
}

func (i songInfo) local(id string) playlists.LocalTrack {
	t := playlists.LocalTrack{ID: id, Title: i.title, Artist: i.artist}
	if i.seconds != nil {
		t.DurationSec = *i.seconds
	}
	return t
}

func (st *storedSongStation) lastKnown() playlists.LocalTrack {
	return songInfo{title: st.title, artist: st.artist, seconds: st.seconds}.local(st.trackID)
}

// moveTo makes the station one of this file, as it is tagged now.
func (st *storedSongStation) moveTo(trackID string, info songInfo) {
	same := st.trackID == trackID && st.title == info.title && st.artist == info.artist &&
		(st.seconds == nil) == (info.seconds == nil) && (st.seconds == nil || *st.seconds == *info.seconds)
	if !same {
		st.trackID, st.title, st.artist, st.seconds, st.changed = trackID, info.title, info.artist, info.seconds, true
	}
}

// storeSongStations writes the stations that changed. It passes over one that
// is being changed or deleted at this moment, for the next run: so it waits
// for nobody.
func storeSongStations(ctx context.Context, q querier, list []*storedSongStation) error {
	var ids, tracks, titles, artists, similar []string
	var seconds []*float64
	for _, st := range list {
		if st.changed {
			ids, tracks, titles, artists = append(ids, st.id), append(tracks, st.trackID), append(titles, st.title), append(artists, st.artist)
			seconds, similar = append(seconds, st.seconds), append(similar, "{"+strings.Join(st.similar, ",")+"}")
		}
	}
	if len(ids) == 0 {
		return nil
	}
	rows, err := q.Query(ctx, `
		WITH free AS MATERIALIZED (
			SELECT id FROM stations WHERE id = ANY($1::uuid[]) FOR NO KEY UPDATE SKIP LOCKED
		)
		UPDATE stations s
		SET song_track_id = v.track_id, song_title = v.title, song_artist = NULLIF(v.artist, ''), song_seconds = v.seconds,
		    similar_ids = v.similar_ids::uuid[]
		FROM unnest($1::uuid[], $2::uuid[], $3::text[], $4::text[], $5::float8[], $6::text[])
		     AS v(id, track_id, title, artist, seconds, similar_ids) JOIN free ON free.id = v.id
		WHERE s.id = v.id
	`, ids, tracks, titles, artists, seconds, similar)
	if err != nil {
		return err
	}
	rows.Close()
	return rows.Err()
}

// SyncSongStations brings the song stations in line with the library, and
// returns how many changed. Run it after the neighbour lists were updated.
//
// A station whose file is gone goes over to a file with the same recording,
// if there is one: that is how a song returns to the library. While there is
// none, the station keeps the songs it has. It also keeps them while its song
// has no neighbour list, as during a new analysis, or one with nothing on it.
func (s *Service) SyncSongStations(ctx context.Context) (int, error) {
	list, err := songStations(ctx, s.pool, `TRUE`)
	if err != nil || len(list) == 0 {
		return 0, err
	}
	if err := s.findReplacedSongs(ctx, list); err != nil {
		return 0, err
	}
	infos := newSongInfos(s.pool)
	var tracks, songs []string
	for _, st := range list {
		if st.songID != "" {
			tracks, songs = append(tracks, st.trackID), append(songs, st.songID)
		}
	}
	if err := infos.load(ctx, tracks); err != nil {
		return 0, err
	}
	slices.Sort(songs)
	similar, err := songsLike(ctx, s.pool, slices.Compact(songs))
	if err != nil {
		return 0, err
	}
	n := 0
	for _, st := range list {
		if info, ok := infos.of[st.trackID]; ok {
			st.moveTo(st.trackID, info)
		}
		if ids := similar[st.songID]; len(ids) > 0 && !slices.Equal(ids, st.similar) {
			st.similar, st.changed = ids, true
		}
		if st.changed {
			n++
		}
	}
	return n, storeSongStations(ctx, s.pool, list)
}

// findReplacedSongs moves the stations whose file is gone to a file with the
// same recording, the one with the nearest length.
func (s *Service) findReplacedSongs(ctx context.Context, list []*storedSongStation) error {
	gone := slices.DeleteFunc(slices.Clone(list), func(st *storedSongStation) bool { return st.songID != "" })
	if len(gone) == 0 {
		return nil
	}
	last := make([]playlists.LocalTrack, len(gone))
	for i, st := range gone {
		last[i] = st.lastKnown()
	}
	found, err := playlists.FindRecordings(ctx, s.pool, last)
	if err != nil {
		return err
	}
	for i, st := range gone {
		if f, ok := found[i]; ok {
			st.moveTo(f.ID, songInfo{title: f.Title, artist: f.Artist, seconds: &f.DurationSec})
			st.songID = f.SongID
		}
	}
	return nil
}
