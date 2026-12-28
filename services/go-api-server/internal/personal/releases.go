package personal

import (
	"context"
	"errors"
	"slices"
	"time"

	"github.com/jackc/pgx/v5"

	"ownwave/api/internal/library"
)

// ErrReleaseNotFound is a release that is not there.
var ErrReleaseNotFound = errors.New("release not found")

// SavedRelease is a release the user saved.
type SavedRelease struct {
	ID          string  `json:"id"`
	Title       string  `json:"title"`
	AlbumArtist *string `json:"album_artist,omitempty"`
	// Year is the latest one in the date tags of its songs: a release cannot
	// be older than what is on it.
	Year *int `json:"year,omitempty"`
	// SongCount is that of the release's page.
	SongCount int       `json:"song_count"`
	SavedAt   time.Time `json:"saved_at"`
}

// currentReleases are SQL CTEs that say which release each save is on now, as
// current (id, user_id, release_id, saved_at, current_id). filter picks the saves s.
//
// The scan makes a release again, under another id, when its files gain a
// MusicBrainz id or their folder or title changes (get_or_create_release in
// the analytics service). It moves the files over one by one and then deletes
// the old release. While that is there, the save is on it. Then it is, in this
// order, on
//  1. the release that has most of its files, which kept their ids,
//  2. the release the scan would call the same one, when its files had left
//     the library and came back as new ones,
//  3. a release that is newer than the save and has its title and album
//     artist: files that were tagged and moved at once are new files too.
//
// Else current_id is NULL: its songs are not in the library. A save with a
// MusicBrainz id does not take the last way, or it would go to another edition.
//
// Every reader works this out, so a list is right at any moment of a scan.
// SyncReleases stores it afterwards.
func currentReleases(filter string) string {
	return `
	saves AS MATERIALIZED (
		SELECT s.*, r.id AS there FROM saved_releases s LEFT JOIN releases r ON r.id = s.release_id ` + filter + `
	), moved AS (
		SELECT DISTINCT ON (v.id) v.id, v.release_id FROM (
			SELECT s.id, r.id AS release_id, r.title = s.title AS same_title, COUNT(*) AS files
			FROM saves s CROSS JOIN LATERAL unnest(s.track_ids) AS f(id)
			JOIN tracks t ON t.id = f.id JOIN releases r ON r.id = t.release_id AND ` + library.IsRelease + `
			WHERE s.there IS NULL GROUP BY s.id, r.id, same_title
		) v ORDER BY v.id, v.files DESC, v.same_title DESC, v.release_id
	), returned AS (
		SELECT DISTINCT ON (v.id) v.id, v.release_id FROM (
			SELECT s.id, r.id AS release_id, 1 AS way, r.created_at
			FROM saves s JOIN releases r ON r.mb_release_id = s.mb_release_id
			WHERE s.there IS NULL
			UNION ALL
			SELECT s.id, r.id, 2, r.created_at
			FROM saves s JOIN releases r ON r.folder = s.folder AND r.title = s.title
			WHERE s.there IS NULL AND s.mb_release_id IS NULL
			UNION ALL
			SELECT s.id, r.id, 3, r.created_at
			FROM saves s JOIN releases r ON lower(r.title) = lower(s.title) AND lower(r.album_artist) = lower(s.album_artist)
			WHERE s.there IS NULL AND s.mb_release_id IS NULL AND r.created_at > s.saved_at AND ` + library.IsRelease + `
		) v ORDER BY v.id, v.way, v.created_at DESC, v.release_id
	), current AS (
		SELECT s.id, s.user_id, s.release_id, s.saved_at, COALESCE(s.there, m.release_id, b.release_id) AS current_id
		FROM saves s LEFT JOIN moved m ON m.id = s.id LEFT JOIN returned b ON b.id = s.id
	)`
}

// ofUser is the filter for the saves of user $1.
const ofUser = `WHERE s.user_id = $1::uuid`

// SavedReleases returns the releases the user saved, newest first. One whose
// songs have all left the library is not among them: there is nothing to open
// or play. It is there again, in its old place, when they return.
func (s *Service) SavedReleases(ctx context.Context, userID string) ([]SavedRelease, error) {
	rows, err := s.pool.Query(ctx, `WITH `+currentReleases(ofUser)+`
		SELECT r.id::text, r.title, r.album_artist,
		       MAX(CASE WHEN al.year BETWEEN 1000 AND 9999 THEN al.year
		                WHEN al.year BETWEEN 10000101 AND 99991231 THEN al.year / 10000 END), -- a tag like 20240131
		       COUNT(DISTINCT songs.song_id)::int, n.saved_at
		FROM (
			-- Two saves are on one release when a scan merged theirs.
			SELECT current_id, MIN(saved_at) AS saved_at FROM current GROUP BY current_id
		) n
		JOIN releases r ON r.id = n.current_id
		JOIN tracks t ON t.release_id = r.id
		JOIN songs ON songs.track_id = t.id
		LEFT JOIN albums al ON al.id = t.album_id
		GROUP BY r.id, n.saved_at
		ORDER BY n.saved_at DESC, r.id
	`, userID)
	if err != nil {
		return nil, err
	}
	return pgx.CollectRows(rows, func(row pgx.CollectableRow) (SavedRelease, error) {
		var r SavedRelease
		err := row.Scan(&r.ID, &r.Title, &r.AlbumArtist, &r.Year, &r.SongCount, &r.SavedAt)
		return r, err
	})
}

// Saved reports whether the user saved the release.
func (s *Service) Saved(ctx context.Context, userID, releaseID string) (saved bool, err error) {
	err = s.pool.QueryRow(ctx, `WITH `+currentReleases(ofUser)+`
		SELECT EXISTS (SELECT 1 FROM current WHERE current_id = $2::uuid)
	`, userID, releaseID).Scan(&saved)
	return saved, err
}

// Save saves the release, from now on or since the user first did.
func (s *Service) Save(ctx context.Context, userID, releaseID string) error {
	var found bool
	if err := s.pool.QueryRow(ctx, `
		WITH release AS MATERIALIZED (
			SELECT r.* FROM releases r WHERE r.id = $2::uuid AND `+library.IsRelease+`
		), saved AS (
			INSERT INTO saved_releases (user_id, release_id, track_ids, mb_release_id, folder, title, album_artist)
			SELECT $1::uuid, r.id, ARRAY(SELECT t.id FROM tracks t WHERE t.release_id = r.id ORDER BY t.id),
			       r.mb_release_id, r.folder, r.title, r.album_artist
			FROM release r
			ON CONFLICT (user_id, release_id) DO NOTHING
		)
		SELECT EXISTS (SELECT FROM release)
	`, userID, releaseID).Scan(&found); err != nil {
		return err
	}
	if !found {
		return ErrReleaseNotFound
	}
	return nil
}

// Unsave takes a save off. That there is none is fine. The release need not
// be in the library any more: a save goes by the release it is on, and by one
// it was on before, which a device may still show.
func (s *Service) Unsave(ctx context.Context, userID, releaseID string) error {
	_, err := s.pool.Exec(ctx, `WITH `+currentReleases(ofUser)+`
		DELETE FROM saved_releases d USING current c
		WHERE d.id = c.id AND (
			d.release_id = $2::uuid OR c.current_id = $2::uuid
			OR $2::uuid = ANY(d.former_ids) AND NOT EXISTS (SELECT 1 FROM releases r WHERE r.id = $2::uuid)
		)
	`, userID, releaseID)
	return err
}

// move is a save that goes to another release, together with the user's other
// saves that are on it then.
type move struct {
	ID        string `json:"id"`
	userID    string
	ReleaseID string    `json:"release_id"`
	SavedAt   time.Time `json:"saved_at"`
	FormerIDs []string  `json:"former_ids"`
	all       []string  // the ids of all those saves
}

// SyncReleases brings the saves in line with the library, and returns how
// many went to another release. Run it after a scan. It stores where each save
// is now, and which files its release has, so that the next scan can take the
// release apart as well.
//
// It also decides about a release of which only a part went elsewhere: the
// save goes along when more than half of its files are on one other release,
// and otherwise stays. A scan can be at work meanwhile, and files only ever
// go over once in it, so more than half is right at any moment.
//
// The lock on the table keeps out other writers, so none of them can take off
// a save that is just being moved. It is taken first, and nothing here waits
// for anything after it: not for a scan, and not for the deletion of a user,
// which waits for this table with the user in hand.
func (s *Service) SyncReleases(ctx context.Context) (int, error) {
	moves := []move{}
	err := pgx.BeginFunc(ctx, s.pool, func(tx pgx.Tx) error {
		if _, err := tx.Exec(ctx, `LOCK TABLE saved_releases IN SHARE ROW EXCLUSIVE MODE`); err != nil {
			return err
		}
		// Postgres expects far too many rows here, and would compile the query
		// for 1 s that then runs for 50 ms.
		if _, err := tx.Exec(ctx, `SET LOCAL jit = off`); err != nil {
			return err
		}
		rows, err := tx.Query(ctx, `WITH `+currentReleases(``)+`, files AS (
				SELECT s.id, t.release_id, COUNT(*) AS files, SUM(COUNT(*)) OVER (PARTITION BY s.id) AS total
				FROM saves s CROSS JOIN LATERAL unnest(s.track_ids) AS f(id) JOIN tracks t ON t.id = f.id
				WHERE s.there IS NOT NULL GROUP BY s.id, t.release_id
			), dest AS (
				SELECT c.id, c.user_id, c.release_id, COALESCE(most.release_id, c.current_id) AS dest
				FROM current c LEFT JOIN (
					SELECT f.id, f.release_id FROM files f JOIN releases r ON r.id = f.release_id AND `+library.IsRelease+`
					WHERE f.files * 2 > f.total
				) most ON most.id = c.id
			)
			SELECT MIN(d.id::text), d.user_id::text, d.dest::text, MIN(s.saved_at), array_agg(DISTINCT d.id::text),
			       COALESCE(array_agg(DISTINCT f.id::text) FILTER (WHERE f.id <> d.dest), '{}')
			FROM dest d JOIN saves s ON s.id = d.id CROSS JOIN LATERAL unnest(s.former_ids || s.release_id) AS f(id)
			WHERE d.dest IS NOT NULL
			GROUP BY d.user_id, d.dest HAVING bool_or(d.dest <> d.release_id)
		`)
		if err != nil {
			return err
		}
		if moves, err = pgx.CollectRows(rows, func(row pgx.CollectableRow) (move, error) {
			var m move
			err := row.Scan(&m.ID, &m.userID, &m.ReleaseID, &m.SavedAt, &m.all, &m.FormerIDs)
			return m, err
		}); err != nil {
			return err
		}
		if moves, err = storeMoves(ctx, tx, moves); err != nil {
			return err
		}
		// Files that went elsewhere still count as the save's, for the decision
		// above, until it moves.
		_, err = tx.Exec(ctx, `
			WITH files AS (
				SELECT s.id, t.id AS track_id FROM saved_releases s JOIN tracks t ON t.release_id = s.release_id
				UNION
				SELECT s.id, t.id FROM saved_releases s CROSS JOIN LATERAL unnest(s.track_ids) AS f(id) JOIN tracks t ON t.id = f.id
			), fresh AS (
				SELECT id, array_agg(track_id ORDER BY track_id) AS track_ids FROM files GROUP BY id
			)
			UPDATE saved_releases s
			SET track_ids = f.track_ids, mb_release_id = r.mb_release_id, folder = r.folder, title = r.title, album_artist = r.album_artist
			FROM fresh f, releases r
			WHERE f.id = s.id AND r.id = s.release_id
			  AND (s.track_ids, s.mb_release_id, s.folder, s.title, s.album_artist)
			      IS DISTINCT FROM (f.track_ids, r.mb_release_id, r.folder, r.title, r.album_artist)
		`)
		return err
	})
	return len(moves), err
}

// storeMoves writes the moves and returns them. Saves that are now on one
// release become one.
func storeMoves(ctx context.Context, tx pgx.Tx, moves []move) ([]move, error) {
	if len(moves) == 0 {
		return moves, nil
	}
	// Postgres checks the user of a row again when a transaction changes the
	// row twice, and would wait there for the deletion of the user. With the
	// lock the check never waits; a user who is just being deleted is left out.
	var users []string
	for _, m := range moves {
		users = append(users, m.userID)
	}
	rows, err := tx.Query(ctx, `SELECT id::text FROM users WHERE id = ANY($1::uuid[]) FOR KEY SHARE SKIP LOCKED`, users)
	if err != nil {
		return nil, err
	}
	if users, err = pgx.CollectRows(rows, pgx.RowTo[string]); err != nil {
		return nil, err
	}
	moves = slices.DeleteFunc(moves, func(m move) bool { return !slices.Contains(users, m.userID) })

	var kept, dropped []string
	for _, m := range moves {
		kept = append(kept, m.ID)
		dropped = append(dropped, slices.DeleteFunc(m.all, func(id string) bool { return id == m.ID })...)
	}
	if _, err := tx.Exec(ctx, `DELETE FROM saved_releases WHERE id = ANY($1::uuid[])`, dropped); err != nil {
		return nil, err
	}
	// One save may go to where another one is just leaving. Out of the way
	// first: a user has at most one save on a release at any moment.
	if _, err := tx.Exec(ctx, `UPDATE saved_releases SET release_id = uuid_generate_v4() WHERE id = ANY($1::uuid[])`, kept); err != nil {
		return nil, err
	}
	_, err = tx.Exec(ctx, `
		UPDATE saved_releases s
		SET release_id = m.release_id, saved_at = m.saved_at, former_ids = m.former_ids, track_ids = '{}'
		FROM jsonb_to_recordset($1::jsonb) AS m(id UUID, release_id UUID, saved_at TIMESTAMPTZ, former_ids UUID[])
		WHERE s.id = m.id
	`, moves)
	return moves, err
}
