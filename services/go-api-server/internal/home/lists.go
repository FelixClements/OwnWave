package home

import (
	"context"
	"time"

	"github.com/jackc/pgx/v5"

	"ownwave/api/internal/library"
	"ownwave/api/internal/listening"
)

const (
	// jumpBackFor is how far Jump back in looks back. What is in
	// jumpBackFirst fills it for whoever listens a lot, and those are the users
	// for whom reading all of it takes long.
	jumpBackFor   = 365 * 24 * time.Hour
	jumpBackFirst = 30 * 24 * time.Hour
	// newFor is how long a release is new.
	newFor = 30 * 24 * time.Hour
	// mostSongs is the share of the library's songs above which being new says
	// nothing: after a first scan, all of them are.
	mostSongs = 0.5
	// moreSongs is from how many songs a release comes before the smaller ones.
	moreSongs = 3
)

// bannedSongs is a query for the ids of the songs the user $1 banned. A list
// plays without them.
const bannedSongs = `SELECT so.song_id FROM track_feedback f JOIN songs so ON so.track_id = f.track_id
	WHERE f.user_id = $1::uuid AND f.feedback = 'ban'`

// source is something the user played songs from.
type source struct{ sort, id string }

// jumpBackIn is what the user started last: stations, releases, playlists and
// artists, each once.
//
// A listen counts when the song was heard long enough for a play, so opening
// something by mistake, or only skipping on it, does not. Queued songs report
// what they were queued from, and similar ones "similar", which nobody starts.
// Liked songs, the library and a search have no id. Daily stations are left
// out: all of them are in the next section.
func (p *page) jumpBackIn(ctx context.Context) ([]Item, error) {
	items, err := p.playedSince(ctx, p.now.Add(-jumpBackFirst))
	if err == nil && len(items) < maxJumpBackIn {
		items, err = p.playedSince(ctx, p.now.Add(-jumpBackFor))
	}
	if err != nil {
		return nil, err
	}
	p.jumped = map[string]bool{}
	for _, item := range items {
		if item.Station != nil {
			p.jumped[item.ID] = true
		}
	}
	return items, nil
}

// playedSince is Jump back in from the listens after this moment.
func (p *page) playedSince(ctx context.Context, since time.Time) ([]Item, error) {
	sources, err := p.lastSources(ctx, since)
	if err != nil {
		return nil, err
	}
	return fill(sources, maxJumpBackIn, func(sources []source) ([]Item, error) {
		ids := map[string][]string{}
		for _, s := range sources {
			ids[s.sort] = append(ids[s.sort], s.id)
		}
		found, err := p.lists(ctx, ids)
		if err != nil {
			return nil, err
		}
		played, err := p.stationItems(ctx, ids[ItemStation], len(ids[ItemStation]))
		if err != nil {
			return nil, err
		}
		for _, item := range played {
			if item.Station.MadeForYou == nil {
				found[source{ItemStation, item.ID}] = item
			}
		}
		var items []Item
		for _, s := range sources {
			if item, ok := found[s]; ok {
				items = append(items, item)
			}
		}
		return items, nil
	})
}

// lastSources returns what the user played from after this moment, the last
// first, each once. A client says what that was and nobody checked it, so any of
// them may be gone, or not for the user to see.
//
// A release gets another id when a scan makes it again. The song that was heard
// is then on the new one.
func (p *page) lastSources(ctx context.Context, since time.Time) ([]source, error) {
	rows, err := p.pool.Query(ctx, `
		SELECT l.from_type, (CASE WHEN l.from_type = '`+ItemRelease+`' THEN COALESCE(r.id, t.release_id) ELSE l.from_id END)::text
		FROM listens l JOIN tracks t ON t.id = l.track_id
		LEFT JOIN releases r ON r.id = l.from_id AND l.from_type = '`+ItemRelease+`'
		WHERE l.user_id = $1::uuid AND l.started_at > $2 AND l.from_id IS NOT NULL AND `+listening.Counted("l", "t")+`
		  AND l.from_type IN ('`+ItemStation+`', '`+ItemRelease+`', '`+ItemPlaylist+`', '`+ItemPersonalPlaylist+`', '`+ItemArtist+`')
		  AND (l.from_type <> '`+ItemRelease+`' OR COALESCE(r.id, t.release_id) IS NOT NULL)
		GROUP BY 1, 2
		ORDER BY MAX(l.started_at) DESC, 1, 2
	`, p.userID, since)
	if err != nil {
		return nil, err
	}
	return pgx.CollectRows(rows, func(row pgx.CollectableRow) (source, error) {
		var s source
		return s, row.Scan(&s.sort, &s.id)
	})
}

// lists returns the items for these ids of releases, playlists and artists, by
// type. One that is gone, is not the user's or has no song to play is not among
// them. The number of songs is that of the page.
func (p *page) lists(ctx context.Context, ids map[string][]string) (map[source]Item, error) {
	found := map[source]Item{}
	if len(ids[ItemRelease])+len(ids[ItemPlaylist])+len(ids[ItemPersonalPlaylist])+len(ids[ItemArtist]) == 0 {
		return found, nil
	}
	versions := map[string]string{}
	if own := ids[ItemPersonalPlaylist]; len(own) > 0 {
		playlists, err := p.personal.ByID(ctx, p.userID, own)
		if err != nil {
			return nil, err
		}
		for _, l := range playlists {
			versions[l.ID] = l.Version
		}
	}
	// count counts the songs of a list: song_id, once for each time it is there.
	count := func(songs string) string {
		return `CROSS JOIN LATERAL (
			SELECT COUNT(*)::int AS songs, COUNT(*) FILTER (WHERE x.song_id NOT IN (SELECT song_id FROM banned)) AS playable
			FROM (` + songs + `) x
		) n`
	}
	rows, err := p.pool.Query(ctx, `
		WITH banned AS MATERIALIZED (`+bannedSongs+`)
		SELECT '`+ItemRelease+`', r.id::text, r.title, r.album_artist, NULL::boolean, n.songs
		FROM releases r `+count(`SELECT DISTINCT so.song_id FROM tracks t JOIN songs so ON so.track_id = t.id WHERE t.release_id = r.id`)+`
		WHERE r.id = ANY($2::uuid[]) AND `+library.IsRelease+` AND n.playable > 0
		UNION ALL
		SELECT '`+ItemPlaylist+`', pl.id::text, pl.name, NULL, pl.cover_image IS NOT NULL, n.songs
		FROM playlists pl `+count(`SELECT so.song_id FROM playlist_items pi
			JOIN spotify_track_matches m ON m.spotify_track_id = pi.spotify_track_id JOIN songs so ON so.track_id = m.track_id
			WHERE pi.playlist_id = pl.id AND NOT pi.hidden`)+`
		WHERE pl.id = ANY($3::uuid[]) AND n.playable > 0
		UNION ALL
		SELECT '`+ItemPersonalPlaylist+`', pp.id::text, pp.name, NULL, NULL, n.songs
		FROM personal_playlists pp `+count(`SELECT so.song_id FROM personal_playlist_entries e
			JOIN songs so ON so.track_id = e.track_id WHERE e.playlist_id = pp.id`)+`
		WHERE pp.id = ANY($4::uuid[]) AND pp.user_id = $1::uuid AND n.playable > 0
		UNION ALL
		SELECT '`+ItemArtist+`', a.id::text, a.name, NULL, NULL, n.songs
		FROM credited_artists a `+count(`SELECT tc.track_id AS song_id FROM track_credits tc
			WHERE tc.artist_id = a.id AND `+library.BestCopy)+`
		WHERE a.id = ANY($5::uuid[]) AND n.playable > 0
	`, p.userID, ids[ItemRelease], ids[ItemPlaylist], ids[ItemPersonalPlaylist], ids[ItemArtist])
	if err != nil {
		return nil, err
	}
	var item Item
	_, err = pgx.ForEachRow(rows, []any{&item.Type, &item.ID, &item.Title, &item.AlbumArtist, &item.HasCover, &item.SongCount}, func() error {
		if item.Type == ItemPersonalPlaylist {
			version, ok := versions[item.ID]
			if !ok { // it was deleted in between
				return nil
			}
			item.Version = version
		} else {
			item.Version = ""
		}
		found[source{item.Type, item.ID}] = item
		return nil
	})
	return found, err
}

// newInLibrary is the releases that came in the last 30 days: those with three
// songs or more before the smaller ones, among them those with a new song by an
// artist the user follows first, and then the latest.
//
// A release came when half of its songs were there. So one song that is added to
// an old release, or whose file is replaced, does not make it new, and an album
// that follows a song of it does. The date of a song on a release is that of its
// first file there. A file keeps its date when it is moved or tagged again (ADR
// 0005), which the release does not.
func (p *page) newInLibrary(ctx context.Context) ([]Item, error) {
	rows, err := p.pool.Query(ctx, `
		WITH banned AS MATERIALIZED (`+bannedSongs+`), files AS MATERIALIZED (
			SELECT t.id, t.release_id, t.created_at AS at, so.song_id FROM tracks t JOIN songs so ON so.track_id = t.id
		), library AS (
			SELECT COUNT(*) FILTER (WHERE s.at > $2) > $3::float8 * COUNT(*) AS all_new
			FROM (SELECT MIN(at) AS at FROM files GROUP BY song_id) s
		), added AS (
			SELECT s.release_id, PERCENTILE_DISC(0.5) WITHIN GROUP (ORDER BY s.at) AS at, COUNT(*) AS songs
			FROM (
				SELECT release_id, MIN(at) AS at FROM files
				WHERE release_id IN (SELECT release_id FROM files WHERE at > $2) GROUP BY release_id, song_id
			) s GROUP BY s.release_id
		)
		SELECT r.id::text FROM added a JOIN releases r ON r.id = a.release_id AND `+library.IsRelease+`
		WHERE a.at > $2 AND NOT (SELECT all_new FROM library)
		  AND EXISTS (SELECT 1 FROM files f WHERE f.release_id = r.id AND f.song_id NOT IN (SELECT song_id FROM banned))
		ORDER BY a.songs >= $5 DESC, EXISTS (
			SELECT 1 FROM files f JOIN track_credits tc ON tc.track_id = f.id
			JOIN followed_artists fa ON fa.artist_id = tc.artist_id AND fa.user_id = $1::uuid
			WHERE f.release_id = r.id AND f.at > $2
		) DESC, a.at DESC, r.id LIMIT $4
	`, p.userID, p.now.Add(-newFor), mostSongs, maxNewInLibrary, moreSongs)
	if err != nil {
		return nil, err
	}
	ids, err := pgx.CollectRows(rows, pgx.RowTo[string])
	if err != nil {
		return nil, err
	}
	found, err := p.lists(ctx, map[string][]string{ItemRelease: ids})
	if err != nil {
		return nil, err
	}
	var items []Item
	for _, id := range ids {
		if item, ok := found[source{ItemRelease, id}]; ok {
			items = append(items, item)
		}
	}
	return items, nil
}
