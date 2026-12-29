package stations

import (
	"context"
	"fmt"
	"time"

	"github.com/jackc/pgx/v5"

	"ownwave/api/internal/artists"
	"ownwave/api/internal/library"
	"ownwave/api/internal/listening"
)

// What Home shows of stations (docs/adr/0015). The functions here say which
// stations and artists, and in what order. ByID then reads those that are shown.

// What a user listens to often is counted in songs they heard: a play counts
// for the song, and a skip against it. This is not their liking of the song,
// which says what they would like to hear again and needs every play they ever
// made.
const (
	// heardFor is how long a play or a skip counts.
	heardFor = 90 * 24 * time.Hour
	// maxPerSong is what one song counts at most, for or against, so that a song
	// on repeat makes no artist of its own. A banned song counts that much
	// against.
	maxPerSong = 3
	// oftenHeard is what an artist's songs count together when the user listens to
	// the artist often. It takes two songs at least.
	oftenHeard = 5
	// worthAStation is how many songs a suggested station plays at least. With
	// fewer, the page of a station says that it repeats quickly.
	worthAStation = 10
)

// noArtists are the names, by key, that stand in a credit for nobody. The scan
// has the same list for album artists (VARIOUS_ARTISTS in tags.py), and the
// ones in brackets are those of MusicBrainz.
var noArtists = []string{
	"various artists", "various", "va", "v.a.", "v/a", "unknown",
	"[unknown]", "[anonymous]", "[traditional]", "[no artist]", "[data]", "[dialogue]",
}

// heardSongs is a query for the songs of the user $1 with a play or a skip
// after $2, or a ban: song_id, and points as above.
//
// Plays are rows of listening_history. Every client adds one when a play
// counts, and newer ones report the same play to listens as well, so only the
// skips are read there: a skip ends before a play counts.
var heardSongs = `
	SELECT x.song_id, CASE WHEN bool_or(x.banned) THEN -` + fmt.Sprint(maxPerSong) + `
		ELSE GREATEST(-` + fmt.Sprint(maxPerSong) + `, LEAST(` + fmt.Sprint(maxPerSong) + `, SUM(x.n))) END::float8 AS points
	FROM (
		SELECT so.song_id, COUNT(*) AS n, FALSE AS banned
		FROM listening_history h JOIN songs so ON so.track_id = h.track_id
		WHERE h.user_id = $1::uuid AND h.played_at > $2 GROUP BY 1
		UNION ALL
		SELECT so.song_id, -COUNT(*), FALSE
		FROM listens l JOIN tracks t ON t.id = l.track_id JOIN songs so ON so.track_id = l.track_id
		WHERE l.user_id = $1::uuid AND l.started_at > $2 AND ` + listening.Skipped("l", "t") + ` GROUP BY 1
		UNION ALL
		SELECT so.song_id, 0, TRUE
		FROM track_feedback f JOIN songs so ON so.track_id = f.track_id
		WHERE f.user_id = $1::uuid AND f.feedback = 'ban'
	) x GROUP BY 1`

// ByID reads those of these stations that the user is shown in a list, with
// their counts. The others are not in the answer.
func (s *Service) ByID(ctx context.Context, userID string, ids []string) (map[string]Station, error) {
	rows, err := s.pool.Query(ctx, `
		SELECT `+stationColumns+` FROM stations s WHERE s.id = ANY($2::uuid[]) AND `+listedFor("$1"), userID, ids)
	if err != nil {
		return nil, err
	}
	list, err := pgx.CollectRows(rows, func(row pgx.CollectableRow) (Station, error) { return scanStation(row) })
	if err != nil {
		return nil, err
	}
	if err := s.fillIn(ctx, userID, list); err != nil {
		return nil, err
	}
	out := make(map[string]Station, len(list))
	for _, st := range list {
		out[st.ID] = st
	}
	return out, nil
}

func (s *Service) stationIDs(ctx context.Context, sql string, args ...any) ([]string, error) {
	rows, err := s.pool.Query(ctx, sql, args...)
	if err != nil {
		return nil, err
	}
	return pgx.CollectRows(rows, pgx.RowTo[string])
}

// DailyIDs are the daily stations the user is shown, in their order.
func (s *Service) DailyIDs(ctx context.Context, userID string) ([]string, error) {
	return s.stationIDs(ctx, `
		SELECT s.id::text FROM stations s WHERE s.user_id = $1::uuid AND s.daily_active ORDER BY s.daily_place, s.id
	`, userID)
}

// CustomIDs are the stations somebody made that the user can play: their own,
// then those admins made for everyone. In both the last used comes first,
// which is by the user's last play on it or by when it was made.
func (s *Service) CustomIDs(ctx context.Context, userID string) ([]string, error) {
	return s.stationIDs(ctx, `
		SELECT s.id::text FROM stations s LEFT JOIN (
			SELECT station_id, MAX(played_at) AS at FROM listening_history WHERE user_id = $1::uuid GROUP BY station_id
		) h ON h.station_id = s.id
		WHERE `+visibleTo("$1")+` AND s.auto_genre IS NULL AND s.daily IS NULL
		ORDER BY s.user_id IS NULL, GREATEST(s.created_at, h.at) DESC, s.id
	`, userID)
}

// GenreIDs are the genre stations, without those of styles: first those of the
// genres the user listens to, the most heard first, and then the others by
// name, as List has them.
func (s *Service) GenreIDs(ctx context.Context, userID string, now time.Time) ([]string, error) {
	return s.stationIDs(ctx, `
		WITH heard AS (`+heardSongs+`)
		SELECT s.id::text FROM stations s
		JOIN `+catalogSQL+` sc ON sc.id = s.auto_genre AND sc.kind = '`+CatalogGenre+`'
		LEFT JOIN (
			SELECT g.genre, SUM(h.points) AS points
			FROM heard h JOIN track_station_genres g ON g.track_id = h.song_id AND g.is_primary GROUP BY 1
		) p ON p.genre = s.auto_genre
		WHERE `+visibleTo("$1")+`
		ORDER BY GREATEST(p.points, 0) DESC, lower(s.name), s.id
	`, userID, now.Add(-heardFor))
}

// ArtistToTry is an artist the user could start a station of.
type ArtistToTry struct {
	artists.Ref
	// Songs is how many songs credit the artist.
	Songs int
}

// ArtistsToTry returns up to n artists whom the user listens to often and has
// no station of, the most heard first. A song counts for each artist it
// credits, but shared between them. A station that would play next to nothing
// for the user is left out, and so is a name that stands for nobody.
func (s *Service) ArtistsToTry(ctx context.Context, userID string, now time.Time, n int) ([]ArtistToTry, error) {
	// OFFSET 0 keeps the inner query in one piece: the songs of a station are
	// then counted for one artist after the other, until there are n. The sum is
	// rounded, because the order in which thirds are added changes its last digit.
	rows, err := s.pool.Query(ctx, `
		WITH heard AS (`+heardSongs+`)
		SELECT often.id::text, often.name, (
			SELECT COUNT(*) FROM track_credits tc WHERE tc.artist_id = often.id AND `+library.BestCopy+`
		)::int
		FROM (
			SELECT a.id, a.name, ROUND(SUM(h.points)::numeric, 4) AS points
			FROM (
				SELECT tc.artist_id, h.points / COUNT(*) OVER (PARTITION BY h.song_id) AS points
				FROM heard h JOIN track_credits tc ON tc.track_id = h.song_id
			) h JOIN credited_artists a ON a.id = h.artist_id
			WHERE a.name_key <> ALL($3::text[])
			  AND NOT EXISTS (SELECT 1 FROM stations s WHERE s.artist_id = a.id AND s.user_id = $1::uuid)
			GROUP BY a.id
			HAVING ROUND(SUM(h.points)::numeric, 4) >= $4
			ORDER BY 3 DESC, a.id OFFSET 0
		) often
		WHERE (SELECT COUNT(*) FROM tracks t WHERE `+notBanned("$1")+` AND `+songsOfArtist("often.id", true)+`) >= $5
		ORDER BY often.points DESC, often.id LIMIT $6
	`, userID, now.Add(-heardFor), noArtists, oftenHeard, worthAStation, n)
	if err != nil {
		return nil, err
	}
	return pgx.CollectRows(rows, func(row pgx.CollectableRow) (ArtistToTry, error) {
		var a ArtistToTry
		return a, row.Scan(&a.ID, &a.Name, &a.Songs)
	})
}

// DailyArtists returns, for each of these daily stations of the user, up to n
// artists it has the most songs of.
func (s *Service) DailyArtists(ctx context.Context, userID string, ids []string, n int) (map[string][]artists.Ref, error) {
	rows, err := s.pool.Query(ctx, `
		SELECT x.station::text, a.id::text, a.name FROM (
			SELECT s.id AS station, tc.artist_id,
			       ROW_NUMBER() OVER (PARTITION BY s.id ORDER BY COUNT(*) DESC, MIN(f.place), tc.artist_id) AS place
			FROM stations s CROSS JOIN `+stationSongs+`
			JOIN tracks t ON t.id = f.song_id
			JOIN track_credits tc ON tc.track_id = t.id
			JOIN credited_artists ca ON ca.id = tc.artist_id AND ca.name_key <> ALL($3::text[])
			WHERE s.user_id = $1::uuid AND s.id = ANY($2::uuid[]) AND `+notBanned("$1")+` AND `+notHidden("$1", "s.id")+`
			GROUP BY s.id, tc.artist_id
		) x JOIN credited_artists a ON a.id = x.artist_id
		WHERE x.place <= $4 ORDER BY x.station, x.place
	`, userID, ids, noArtists, n)
	if err != nil {
		return nil, err
	}
	out := map[string][]artists.Ref{}
	var station string
	var a artists.Ref
	_, err = pgx.ForEachRow(rows, []any{&station, &a.ID, &a.Name}, func() error { out[station] = append(out[station], a); return nil })
	return out, err
}

// GenreNames are the names of all genres and styles by id.
func (s *Service) GenreNames(ctx context.Context) (map[string]string, error) {
	return s.genreNames(ctx)
}
