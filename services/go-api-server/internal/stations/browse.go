package stations

import (
	"context"
	"errors"
	"fmt"
	"regexp"
	"sort"
	"strings"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
)

// ErrUnknownNode is returned for a browse node id that does not exist.
var ErrUnknownNode = errors.New("unknown browse node")

// BrowseItem is one entry of the media tree apps show (Android Auto's
// browse tree): either a folder to open or a station to play.
type BrowseItem struct {
	// ID is the node to request next (folders) or "station:<id>" (stations).
	ID         string `json:"id"`
	Title      string `json:"title"`
	Subtitle   string `json:"subtitle,omitempty"`
	Browsable  bool   `json:"browsable"`
	Playable   bool   `json:"playable"`
	StationID  string `json:"station_id,omitempty"`
	TrackCount int    `json:"track_count,omitempty"`
	// ArtworkURL is relative to the server and needs the user's credentials.
	ArtworkURL string `json:"artwork_url,omitempty"`
}

// BrowseNode is a folder of the tree with its children.
type BrowseNode struct {
	ID    string       `json:"id"`
	Title string       `json:"title"`
	Items []BrowseItem `json:"items"`
}

const recentLimit = 20

// Browse returns a node of the media tree:
//
//	root                  Stations, Recently played, Genres, Playlists
//	stations              every station the user can play, those made for them last
//	recent                stations by last play
//	genres                genres used by stations (or their styles) -> genre:<id>
//	playlists             playlists used by stations -> playlist:<id>
//	genre:<id>            stations with that genre, then those with one of its styles
//	playlist:<id>         stations playing that playlist
func (s *Service) Browse(ctx context.Context, userID, node string) (BrowseNode, error) {
	switch {
	case node == "" || node == "root":
		return BrowseNode{ID: "root", Title: "OwnWave", Items: []BrowseItem{
			{ID: "stations", Title: "Stations", Browsable: true},
			{ID: "recent", Title: "Recently played", Browsable: true},
			{ID: "genres", Title: "Genres", Browsable: true},
			{ID: "playlists", Title: "Playlists", Browsable: true},
		}}, nil
	case node == "stations":
		items, err := s.stationItems(ctx, userID, func(Station) bool { return true })
		return BrowseNode{ID: node, Title: "Stations", Items: items}, err
	case node == "recent":
		items, err := s.recentItems(ctx, userID)
		return BrowseNode{ID: node, Title: "Recently played", Items: items}, err
	case node == "genres":
		items, err := s.genreFolders(ctx, userID)
		return BrowseNode{ID: node, Title: "Genres", Items: items}, err
	case node == "playlists":
		items, err := s.playlistFolders(ctx, userID)
		return BrowseNode{ID: node, Title: "Playlists", Items: items}, err
	case strings.HasPrefix(node, "genre:"):
		return s.genreNode(ctx, userID, strings.TrimPrefix(node, "genre:"))
	case strings.HasPrefix(node, "playlist:"):
		id := strings.TrimPrefix(node, "playlist:")
		if _, err := uuid.Parse(id); err != nil {
			return BrowseNode{}, ErrUnknownNode
		}
		var name string
		err := s.pool.QueryRow(ctx, `SELECT name FROM playlists WHERE id = $1::uuid`, id).Scan(&name)
		if errors.Is(err, pgx.ErrNoRows) {
			return BrowseNode{}, ErrUnknownNode
		}
		if err != nil {
			return BrowseNode{}, err
		}
		items, err := s.stationItems(ctx, userID, func(st Station) bool { return contains(st.PlaylistIDs, id) })
		return BrowseNode{ID: node, Title: name, Items: items}, err
	}
	return BrowseNode{}, ErrUnknownNode
}

// genreNode lists a genre's stations: those with the genre first, then those
// with one of its styles in the styles' order (the genre page). A style's
// node lists the stations with that style.
func (s *Service) genreNode(ctx context.Context, userID, g string) (BrowseNode, error) {
	catalog, err := loadCatalog(ctx, s.pool)
	if err != nil {
		return BrowseNode{}, err
	}
	rank := map[string]int{} // g first, then its styles
	title := ""
	for _, e := range catalog {
		switch {
		case e.id == g:
			title, rank[g] = e.name, 0
		case e.parent == g:
			rank[e.id] = len(rank) + 1
		}
	}
	if title == "" {
		return BrowseNode{}, ErrUnknownNode
	}
	list, err := s.List(ctx, userID)
	if err != nil {
		return BrowseNode{}, err
	}
	names, err := s.genreNames(ctx)
	if err != nil {
		return BrowseNode{}, err
	}
	type ranked struct {
		item BrowseItem
		rank int
	}
	// The genre's own stations first, then custom stations with it as a
	// main genre, then the styles' stations.
	var found []ranked
	for _, st := range list {
		best := -1
		for _, sg := range st.ListedGenres() {
			r, ok := rank[sg]
			if !ok {
				continue
			}
			r *= 2
			if len(st.Genres) == 0 {
				r++
			}
			if best < 0 || r < best {
				best = r
			}
		}
		if best >= 0 {
			found = append(found, ranked{StationItem(st, names), best})
		}
	}
	sort.SliceStable(found, func(i, j int) bool { return found[i].rank < found[j].rank })
	items := make([]BrowseItem, 0, len(found))
	for _, f := range found {
		items = append(items, f.item)
	}
	return BrowseNode{ID: "genre:" + g, Title: title, Items: items}, nil
}

func contains(list []string, v string) bool {
	for _, x := range list {
		if x == v {
			return true
		}
	}
	return false
}

func (s *Service) genreNames(ctx context.Context) (map[string]string, error) {
	rows, err := s.pool.Query(ctx, `SELECT id, name FROM station_genres`)
	if err != nil {
		return nil, err
	}
	out := map[string]string{}
	var id, name string
	_, err = pgx.ForEachRow(rows, []any{&id, &name}, func() error { out[id] = name; return nil })
	return out, err
}

// StationItem turns a station into a playable browse item.
func StationItem(st Station, genreNames map[string]string) BrowseItem {
	var genres []string
	for _, g := range st.Genres {
		if n, ok := genreNames[g]; ok {
			genres = append(genres, n)
		} else {
			genres = append(genres, g)
		}
	}
	sub := fmt.Sprintf("%d tracks", st.TrackCount)
	if len(genres) > 0 {
		sub += " · " + strings.Join(genres, ", ")
	}
	return BrowseItem{
		ID: "station:" + st.ID, Title: st.Name, Subtitle: sub, Playable: true,
		StationID: st.ID, TrackCount: st.TrackCount, ArtworkURL: "/api/stations/" + st.ID + "/cover",
	}
}

func (s *Service) stationItems(ctx context.Context, userID string, keep func(Station) bool) ([]BrowseItem, error) {
	list, err := s.List(ctx, userID)
	if err != nil {
		return nil, err
	}
	names, err := s.genreNames(ctx)
	if err != nil {
		return nil, err
	}
	items := []BrowseItem{}
	for _, st := range list {
		if keep(st) {
			items = append(items, StationItem(st, names))
		}
	}
	return items, nil
}

func (s *Service) recentItems(ctx context.Context, userID string) ([]BrowseItem, error) {
	rows, err := s.pool.Query(ctx, `
		SELECT station_id::text FROM listening_history
		WHERE user_id = $1::uuid AND station_id IS NOT NULL
		GROUP BY station_id ORDER BY MAX(played_at) DESC LIMIT $2
	`, userID, recentLimit)
	if err != nil {
		return nil, err
	}
	order, err := pgx.CollectRows(rows, pgx.RowTo[string])
	if err != nil {
		return nil, err
	}
	rank := map[string]int{}
	for i, id := range order {
		rank[id] = i
	}
	items, err := s.stationItems(ctx, userID, func(st Station) bool { _, ok := rank[st.ID]; return ok })
	sort.SliceStable(items, func(i, j int) bool { return rank[items[i].StationID] < rank[items[j].StationID] })
	return items, err
}

func (s *Service) genreFolders(ctx context.Context, userID string) ([]BrowseItem, error) {
	list, err := s.List(ctx, userID)
	if err != nil {
		return nil, err
	}
	catalog, err := loadCatalog(ctx, s.pool)
	if err != nil {
		return nil, err
	}
	genreOf := map[string]string{} // genre or style -> its genre
	for _, e := range catalog {
		genreOf[e.id] = e.id
		if e.parent != "" {
			genreOf[e.id] = e.parent
		}
	}
	// A station counts once per genre, however many of its styles it has.
	stationsPer := map[string]int{}
	for _, st := range list {
		seen := map[string]bool{}
		for _, g := range st.ListedGenres() {
			if top, ok := genreOf[g]; ok && !seen[top] {
				seen[top] = true
				stationsPer[top]++
			}
		}
	}
	items := []BrowseItem{}
	for _, e := range catalog {
		if n := stationsPer[e.id]; n > 0 && e.isStation && e.kind == CatalogGenre {
			items = append(items, BrowseItem{ID: "genre:" + e.id, Title: e.name, Subtitle: plural(n, "station"), Browsable: true})
		}
	}
	return items, nil
}

func (s *Service) playlistFolders(ctx context.Context, userID string) ([]BrowseItem, error) {
	list, err := s.List(ctx, userID)
	if err != nil {
		return nil, err
	}
	stationsPer := map[string]int{}
	for _, st := range list {
		for _, p := range st.PlaylistIDs {
			stationsPer[p]++
		}
	}
	rows, err := s.pool.Query(ctx, `SELECT id::text, name FROM playlists ORDER BY lower(name)`)
	if err != nil {
		return nil, err
	}
	items := []BrowseItem{}
	var id, name string
	_, err = pgx.ForEachRow(rows, []any{&id, &name}, func() error {
		if n := stationsPer[id]; n > 0 {
			items = append(items, BrowseItem{
				ID: "playlist:" + id, Title: name, Subtitle: plural(n, "station"), Browsable: true,
				ArtworkURL: "/api/playlists/" + id + "/cover",
			})
		}
		return nil
	})
	return items, err
}

func plural(n int, word string) string {
	if n == 1 {
		return "1 " + word
	}
	return fmt.Sprintf("%d %ss", n, word)
}

// SearchHit is a station that answers a spoken or typed query.
type SearchHit struct {
	BrowseItem
	// Reason says what matched: station, genre, playlist or artist.
	Reason string `json:"reason"`
}

// voiceNoise strips the words around a voice request ("play techno radio on OwnWave").
var voiceNoise = regexp.MustCompile(`(?i)^\s*(play|start|put on|listen to)\s+|\s+(on|in|from)\s+ownwave\s*$|\s+(station|radio|music|mix)\s*$`)

// CleanQuery reduces a voice request to what to play.
func CleanQuery(q string) string {
	q = strings.TrimSpace(q)
	for {
		next := strings.TrimSpace(voiceNoise.ReplaceAllString(q, ""))
		if next == q {
			return q
		}
		q = next
	}
}

const maxSearchHits = 10

// Search finds stations to play for a query, best first: stations by
// name, then stations with a matching genre or playlist, then stations
// holding the most tracks of a matching artist.
func (s *Service) Search(ctx context.Context, userID, query string) ([]SearchHit, error) {
	q := strings.ToLower(CleanQuery(query))
	if q == "" {
		return []SearchHit{}, nil
	}
	list, err := s.List(ctx, userID)
	if err != nil {
		return nil, err
	}
	names, err := s.genreNames(ctx)
	if err != nil {
		return nil, err
	}

	type scored struct {
		hit   SearchHit
		score float64
	}
	best := map[string]scored{}
	add := func(st Station, reason string, score float64) {
		if cur, ok := best[st.ID]; !ok || score > cur.score {
			best[st.ID] = scored{SearchHit{StationItem(st, names), reason}, score}
		}
	}

	asked := strings.TrimPrefix(q, "my ") // "play my daily mix"
	matchingGenres := map[string]bool{}
	// "Rediscover" has "disco" in it, which nobody means who says or types it.
	rediscovers := strings.HasPrefix(strings.ToLower(rediscoverName), asked)
	for id, name := range names {
		if n := strings.ToLower(name); strings.Contains(n, q) || (strings.Contains(q, n) && !rediscovers) || strings.ReplaceAll(id, "_", " ") == q {
			matchingGenres[id] = true
		}
	}
	rows, err := s.pool.Query(ctx, `SELECT id::text FROM playlists WHERE lower(name) LIKE '%' || $1 || '%'`, q)
	if err != nil {
		return nil, err
	}
	playlistIDs, err := pgx.CollectRows(rows, pgx.RowTo[string])
	if err != nil {
		return nil, err
	}

	for _, st := range list {
		name := strings.ToLower(st.Name)
		if st.MadeForYou != nil {
			if len(st.Genres) == 0 { // Rediscover
				// Said in full it is meant. Else the others come first, and only the
				// start of the name finds it, as "disco" is something else.
				if name == asked {
					add(st, "station", 90)
				} else if strings.HasPrefix(name, asked) {
					add(st, "station", 5)
				}
				continue
			}
			// A mix's name has a genre in it, for which people mean the genre's own
			// station. So "daily" must be said, or the others come first.
			if strings.Contains(asked, "daily") && strings.Contains(name, asked) {
				add(st, "station", 90)
			} else if strings.Contains(name, q) {
				add(st, "station", 5)
			}
			continue
		}
		switch {
		case st.Song != nil:
			// A song's title can hold any word. So it must be said in full, or
			// every other station that fits comes first.
			if name == q {
				add(st, "station", 90)
			} else if strings.Contains(name, q) {
				add(st, "station", 5)
			}
		case name == q:
			add(st, "station", 100)
		case strings.Contains(name, q):
			add(st, "station", 80)
		}
		for _, g := range st.Genres {
			if matchingGenres[g] {
				// Prefer stations that are only that genre.
				add(st, "genre", 60-float64(len(st.Genres)))
			}
		}
		for _, g := range st.MainGenres {
			if matchingGenres[g] {
				// Below a playlist match: the genre is only what most songs have.
				add(st, "genre", 40)
			}
		}
		for _, p := range playlistIDs {
			if contains(st.PlaylistIDs, p) {
				add(st, "playlist", 50)
			}
		}
	}

	others := 0
	for _, st := range list {
		if _, found := best[st.ID]; found && st.Definition().StoredWith == "" {
			others++
		}
	}
	if others < maxSearchHits {
		if err := s.addArtistHits(ctx, userID, q, list, func(st Station, share float64) { add(st, "artist", 10+30*share) }); err != nil {
			return nil, err
		}
	}

	// Of two with the same name and score, the shared one comes first, as in
	// the list: a user's own playlist can have the name of a genre.
	out := make([]scored, 0, len(best))
	for _, st := range list {
		if v, ok := best[st.ID]; ok {
			out = append(out, v)
		}
	}
	sort.SliceStable(out, func(i, j int) bool {
		if out[i].score != out[j].score {
			return out[i].score > out[j].score
		}
		return out[i].hit.Title < out[j].hit.Title
	})
	hits := []SearchHit{}
	for i := 0; i < len(out) && i < maxSearchHits; i++ {
		hits = append(hits, out[i].hit)
	}
	return hits, nil
}

// addArtistHits reports, for each station, the share of its tracks by
// artists whose name matches q.
func (s *Service) addArtistHits(ctx context.Context, userID, q string, list []Station, add func(Station, float64)) error {
	for _, st := range list {
		// A song station is for its song, a playlist station for the playlist, a
		// mix for its genre and Rediscover for the user, whoever is on it.
		if st.TrackCount == 0 || st.PersonalPlaylist != nil || st.Definition().StoredWith != "" {
			continue
		}
		args := sqlArgs{userID, q}
		var n int
		err := s.pool.QueryRow(ctx, `
			SELECT COUNT(*) FROM tracks t JOIN artists a ON a.id = t.artist_id
			WHERE lower(a.name) LIKE '%' || $2 || '%' AND `+notBanned("$1")+` AND `+st.Definition().where(&args), args...).Scan(&n)
		if err != nil {
			return err
		}
		if n > 0 {
			add(st, float64(n)/float64(st.TrackCount))
		}
	}
	return nil
}

// CoverCandidates returns up to limit track ids of a station, one per
// album, in a stable order, to take the station's cover art from. An artist
// station's are the artist's songs, not the similar ones, and a song
// station's the files of its song. A daily station's go by the order of its
// songs, so that its cover changes with them.
func (s *Service) CoverCandidates(ctx context.Context, userID string, st Station, limit int) ([]string, error) {
	if st.Song != nil {
		rows, err := s.pool.Query(ctx, `
			SELECT track_id::text FROM songs WHERE song_id = $1::uuid ORDER BY best_copy DESC, track_id LIMIT $2
		`, st.Song.ID, limit)
		if err != nil {
			return nil, err
		}
		return pgx.CollectRows(rows, pgx.RowTo[string])
	}
	if st.MadeForYou != nil {
		rows, err := s.pool.Query(ctx, `
			SELECT t.id::text FROM stations s CROSS JOIN `+stationSongs+` JOIN tracks t ON t.id = f.song_id
			WHERE s.id = $2::uuid AND `+notBanned("$1")+` AND `+notHidden("$1", "$2")+`
			GROUP BY t.id ORDER BY MIN(f.place) LIMIT $3
		`, userID, st.ID, limit)
		if err != nil {
			return nil, err
		}
		return pgx.CollectRows(rows, pgx.RowTo[string])
	}
	def := st.Definition()
	if def.ArtistID != "" {
		def.Enhance = false
	}
	args := sqlArgs{userID}
	rows, err := s.pool.Query(ctx, `
		SELECT id FROM (
			SELECT DISTINCT ON (COALESCE(t.album_id::text, t.id::text)) t.id::text AS id, t.album_id
			FROM tracks t WHERE `+notBanned("$1")+` AND `+def.where(&args)+`
			ORDER BY COALESCE(t.album_id::text, t.id::text), t.id
		) x ORDER BY md5(id) LIMIT `+fmt.Sprint(limit), args...)
	if err != nil {
		return nil, err
	}
	return pgx.CollectRows(rows, pgx.RowTo[string])
}
