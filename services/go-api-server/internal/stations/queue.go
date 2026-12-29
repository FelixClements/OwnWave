package stations

import (
	"context"
	"time"

	"ownwave/api/internal/artists"
	"ownwave/api/internal/library"
)

// QueuePageSize caps one queue response; the client refetches when it reaches
// the end. Songs played longest ago come first, so every song gets its turn.
const QueuePageSize = 200

// QueueTrack is one song of a station's queue, as clients see it.
type QueueTrack struct {
	ID                    string   `json:"id"`
	Title                 string   `json:"title"`
	Artist                *string  `json:"artist,omitempty"`
	Album                 *string  `json:"album,omitempty"`
	TrackNumber           *int     `json:"track_number,omitempty"`
	DurationSeconds       *float64 `json:"duration_seconds,omitempty"`
	SampleRate            *int     `json:"sample_rate,omitempty"`
	Channels              *int     `json:"channels,omitempty"`
	DiscNumber            *int     `json:"disc_number,omitempty"`
	Loudness              *float64 `json:"loudness,omitempty"`
	BPM                   float64  `json:"bpm"`
	Key                   string   `json:"key"`
	Energy                float64  `json:"energy"`
	Valence               float64  `json:"valence"`
	OutroStartSeconds     float64  `json:"outro_start_seconds"`
	IdealCrossfadeSeconds float64  `json:"ideal_crossfade_seconds"`
	IntroStartSeconds     float64  `json:"intro_start_seconds"`
	OutroEndSeconds       float64  `json:"outro_end_seconds"`
	Position              int      `json:"position"`
	Liked                 bool     `json:"liked"`
	// Artists are the credited artists in Artist.
	Artists   []artists.Ref `json:"artists,omitempty"`
	ReleaseID *string       `json:"release_id,omitempty"`
	// Similar marks a similar song of an artist or playlist station.
	Similar bool `json:"similar,omitempty"`
}

// Queue returns up to QueuePageSize songs of the station for the user: the
// station's pool (Definition.where) less the songs the user banned or hid
// on it, with likes flagged, in the order orderQueue describes, or
// orderArtistQueue for an artist station, orderPlaylistQueue for a playlist
// station, orderSongQueue for a song station and orderDailyQueue for a daily
// one. History, bans, likes and hides count for a whole song, through any of
// its copies.
// ErrNotFound unless the user may play the station.
func (s *Service) Queue(ctx context.Context, userID, stationID string) ([]QueueTrack, error) {
	st, err := s.visible(ctx, userID, stationID)
	if err != nil {
		return nil, err
	}
	if st.Song != nil {
		return s.songQueue(ctx, userID, st)
	}
	if st.MadeForYou != nil {
		return s.dailyQueue(ctx, userID, st)
	}
	def, args := st.Definition(), sqlArgs{userID, st.ID}
	items, err := s.readSongs(ctx, def.similar(&args), `h.station_id = $2::uuid`,
		notHidden("$1", "$2")+` AND `+def.where(&args), args)
	if err != nil {
		return nil, err
	}
	if st.Artist != nil {
		// The order keeps the credited artists apart, so it needs them first.
		if err := attachCredits(ctx, s.pool, items); err != nil {
			return nil, err
		}
		return orderArtistQueue(items, s.recentHours, time.Now()), nil
	}
	if st.PersonalPlaylist != nil {
		// As many as can be on the page: a playlist can have thousands.
		own, similar := playlistTurns(items, s.recentHours, time.Now())
		for _, list := range [][]queued{own, similar} {
			if err := attachCredits(ctx, s.pool, list); err != nil {
				return nil, err
			}
		}
		return orderPlaylistQueue(own, similar), nil
	}
	queue := orderQueue(items, s.recentHours, time.Now())
	return queue, artists.Attach(ctx, s.pool, queue, func(t *QueueTrack) (string, *[]artists.Ref) { return t.ID, &t.Artists })
}

// readSongs reads the songs `tracks t` for which where holds, less those user
// $1 banned, each with when the user last played it (listening_history, which
// stations only reads). similar says which of them are similar songs, and
// plays which rows h of the history count.
func (s *Service) readSongs(ctx context.Context, similar, plays, where string, args sqlArgs) ([]queued, error) {
	rows, err := s.pool.Query(ctx, `
		SELECT t.id::text, t.title, a.name, al.title, r.id::text, t.disc_number, t.track_number,
		       t.duration_seconds, t.sample_rate, t.channels,
		       COALESCE(af.bpm, 0), COALESCE(af.key, ''), COALESCE(af.energy, 0), COALESCE(af.valence, 0), af.loudness,
		       COALESCE(af.outro_start_seconds, 0), COALESCE(af.ideal_crossfade_seconds, 0),
		       COALESCE(af.intro_start_seconds, 0), COALESCE(af.outro_end_seconds, 0),
		       `+liked("$1")+`,
		       `+similar+`,
		       lp.last_played
		FROM tracks t
		LEFT JOIN audio_features af ON af.track_id = t.id
		LEFT JOIN artists a ON t.artist_id = a.id
		LEFT JOIN albums al ON t.album_id = al.id
		`+library.ReleaseJoin+`
		LEFT JOIN (
			SELECT hs.song_id AS song, MAX(h.played_at) AS last_played
			FROM listening_history h
			JOIN songs hs ON hs.track_id = h.track_id
			WHERE h.user_id = $1::uuid AND `+plays+`
			GROUP BY 1
		) lp ON lp.song = t.id
		WHERE `+notBanned("$1")+` AND `+where, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	var items []queued
	for rows.Next() {
		var it queued
		q := &it.track
		if err := rows.Scan(&q.ID, &q.Title, &q.Artist, &q.Album, &q.ReleaseID,
			&q.DiscNumber, &q.TrackNumber, &q.DurationSeconds, &q.SampleRate, &q.Channels,
			&q.BPM, &q.Key, &q.Energy, &q.Valence, &q.Loudness,
			&q.OutroStartSeconds, &q.IdealCrossfadeSeconds,
			&q.IntroStartSeconds, &q.OutroEndSeconds,
			&q.Liked, &q.Similar, &it.lastPlayed); err != nil {
			return nil, err
		}
		items = append(items, it)
	}
	return items, rows.Err()
}

type queued struct {
	track      QueueTrack
	lastPlayed *time.Time
}
