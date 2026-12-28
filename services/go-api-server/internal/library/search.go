package library

import (
	"bytes"
	"cmp"
	"context"
	"slices"
	"strings"
	"sync"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgtype"

	"ownwave/api/internal/artists"
	"ownwave/api/internal/search"
)

const (
	// maxHits caps each list of a search.
	maxHits = 20
	// enoughSongs is how many songs that match without a typo make a search
	// leave typos alone: the user typed something real, and what only looks
	// like it is noise.
	enoughSongs = 5
)

// ReleaseHit is a release that answers a search.
type ReleaseHit struct {
	ID          string  `json:"id"`
	Title       string  `json:"title"`
	AlbumArtist *string `json:"album_artist,omitempty"`
	// SongCount counts the songs on the release, as its page does.
	SongCount int `json:"song_count"`
	MatchRank int `json:"match_rank"`
}

// PersonalPlaylistHit is one of the user's own personal playlists that
// answers a search.
type PersonalPlaylistHit struct {
	ID        string `json:"id"`
	Name      string `json:"name"`
	SongCount int    `json:"song_count"`
	MatchRank int    `json:"match_rank"`
}

// SearchResults are the best matches of each kind, best first.
type SearchResults struct {
	Tracks            []Track               `json:"tracks"`
	Albums            []Album               `json:"albums"`
	Artists           []Artist              `json:"artists"`
	Releases          []ReleaseHit          `json:"releases"`
	PersonalPlaylists []PersonalPlaylistHit `json:"personal_playlists"`
}

// Search finds songs, albums, artists, releases and the user's personal
// playlists by what a user typed, at most maxHits of each.
//
// A song is listed once, by its best copy, but its other copies count for
// finding it: it may be known from a release that only one of those is on.
// Songs the user banned are found too.
func (s *Service) Search(ctx context.Context, userID, query string) (SearchResults, error) {
	results := SearchResults{Tracks: []Track{}, Albums: []Album{}, Artists: []Artist{}, Releases: []ReleaseHit{}, PersonalPlaylists: []PersonalPlaylistHit{}}
	q := search.Parse(query)
	if q.Empty() {
		return results, nil
	}
	f, err := s.newFinder(ctx, q)
	if err != nil {
		return results, err
	}
	songs := f.songs()
	liked, err := s.likedSongs(ctx, userID)
	if err != nil {
		return results, err
	}
	for i := range songs {
		songs[i].liked = liked[songs[i].id]
	}
	if results.Tracks, err = s.hitTracks(ctx, userID, best(songs, maxHits)); err != nil {
		return results, err
	}
	for _, h := range best(f.albumHits(), maxHits) {
		results.Albums = append(results.Albums, Album{ID: h.id.String(), Title: h.name.Name})
	}
	for _, h := range best(f.releaseHits(), maxHits) {
		results.Releases = append(results.Releases, ReleaseHit{
			ID: h.id.String(), Title: h.name.Name, AlbumArtist: h.artist, SongCount: h.songs, MatchRank: int(h.match.Rank),
		})
	}
	found, err := s.artistHits(ctx, f)
	if err != nil {
		return results, err
	}
	for _, h := range best(found, maxHits) {
		rank := int(h.match.Rank)
		results.Artists = append(results.Artists, Artist{ID: h.id.String(), Name: h.name.Name, SongCount: h.songs, MatchRank: &rank})
	}
	if found, err = s.personalPlaylistHits(ctx, userID, q); err != nil {
		return results, err
	}
	for _, h := range best(found, maxHits) {
		results.PersonalPlaylists = append(results.PersonalPlaylists, PersonalPlaylistHit{
			ID: h.id.String(), Name: h.name.Name, SongCount: h.songs, MatchRank: int(h.match.Rank),
		})
	}
	return results, nil
}

// filterTracks is a page of the songs Search finds, all of them. What the
// user likes does not count for their order: a like between two pages would
// move songs from one to the other.
func (s *Service) filterTracks(ctx context.Context, userID string, limit, offset int, q *search.Query) ([]Track, error) {
	f, err := s.newFinder(ctx, q)
	if err != nil {
		return nil, err
	}
	songs := f.songs()
	songs = best(songs, len(songs))
	songs = songs[min(offset, len(songs)):]
	return s.hitTracks(ctx, userID, songs[:min(limit, len(songs))])
}

// hitTracks reads the songs that were found, in their order.
func (s *Service) hitTracks(ctx context.Context, userID string, hits []hit) ([]Track, error) {
	ids := make([]string, len(hits))
	ranks := make(map[string]int, len(hits))
	for i, h := range hits {
		ids[i] = h.id.String()
		ranks[ids[i]] = int(h.match.Rank)
	}
	tracks, err := QueryTracks(ctx, s.pool, userID, `WHERE t.id = ANY($1::uuid[]) ORDER BY array_position($1::uuid[], t.id)`, ids)
	for i := range tracks {
		rank := ranks[tracks[i].ID]
		tracks[i].MatchRank = &rank
	}
	return tracks, err
}

// likedSongs are the songs the user liked, through any of their copies. They
// are read apart from the songs, as in AttachTaste.
func (s *Service) likedSongs(ctx context.Context, userID string) (map[pgtype.UUID]bool, error) {
	liked := map[pgtype.UUID]bool{}
	var id pgtype.UUID
	err := s.each(ctx, `
		SELECT s.song_id FROM track_feedback f JOIN songs s ON s.track_id = f.track_id
		WHERE f.user_id = $1::uuid AND f.feedback = 'like'
	`, []any{userID}, []any{&id}, func() { liked[id] = true })
	return liked, err
}

// hit is something that was found.
type hit struct {
	id     pgtype.UUID
	name   *search.Text
	match  search.Match
	liked  bool
	songs  int
	artist *string // of a release
}

// best returns the first n hits: by match, then what the user liked, then by
// how many of the words are there as a whole, then those with the most songs,
// then by name. No two hits are equal, so pages never overlap.
func best(hits []hit, n int) []hit {
	unliked := func(a, b hit) int { // the liked one first
		switch {
		case a.liked == b.liked:
			return 0
		case a.liked:
			return -1
		}
		return 1
	}
	slices.SortFunc(hits, func(a, b hit) int {
		if c := cmp.Or(a.match.Compare(b.match), unliked(a, b), a.match.CompareWhole(b.match), b.songs-a.songs); c != 0 {
			return c
		}
		return cmp.Or(strings.Compare(a.name.Key, b.name.Key), bytes.Compare(a.id.Bytes[:], b.id.Bytes[:]))
	})
	return hits[:min(n, len(hits))]
}

// name is a name in the library and what it has of the query.
type name struct {
	*search.Text
	look search.Look
}

// release is a release as search reads it.
type release struct {
	id     pgtype.UUID
	title  *name
	artist *name // nil for none
}

// file is a library file. song is the best copy of its song, which may be the
// file itself. What it lacks is nil.
type file struct {
	id, song      pgtype.UUID
	title         *name
	credit, album *name
	release       *release
}

// finder looks for a query in every name of the library. The library is
// small enough to read for each search. So the names have no second copy or
// index that could fall behind, and artists.Key stays the one rule for what
// makes two of them the same (issue #179).
type finder struct {
	q     *search.Query
	texts *textCache
	// names are all names, in blocks so that each stays in its place.
	names [][]name
	files []file
	// copies are the files that are not their song's best copy, by song.
	copies   map[pgtype.UUID][]*file
	albums   map[pgtype.UUID]*name
	releases map[pgtype.UUID]*release
}

// newFinder reads the names and matches them. Reading each table on its own
// takes half the time of joining them: a name is on many files.
func (s *Service) newFinder(ctx context.Context, q *search.Query) (*finder, error) {
	f := &finder{q: q, texts: &s.texts, copies: map[pgtype.UUID][]*file{}, albums: map[pgtype.UUID]*name{}, releases: map[pgtype.UUID]*release{}}
	credits := map[pgtype.UUID]*name{}
	var id, song, creditID, albumID, releaseID pgtype.UUID
	var title, artist pgtype.DriverBytes // read without a copy
	for _, read := range []struct {
		sql  string
		into []any
		add  func()
	}{
		{`SELECT id, name FROM artists`, []any{&id, &title}, func() { credits[id] = f.name(title) }},
		{`SELECT id, title FROM albums`, []any{&id, &title}, func() { f.albums[id] = f.name(title) }},
		{`SELECT r.id, r.title, r.album_artist FROM releases r WHERE ` + IsRelease, []any{&id, &title, &artist}, func() {
			r := &release{id: id, title: f.name(title)}
			if artist != nil {
				r.artist = f.name(artist)
			}
			f.releases[id] = r
		}},
		{`SELECT t.id, COALESCE(c.copy_of, t.id), t.title, t.artist_id, t.album_id, t.release_id
			FROM tracks t LEFT JOIN track_copies c ON c.track_id = t.id`,
			[]any{&id, &song, &title, &creditID, &albumID, &releaseID}, func() {
				f.files = append(f.files, file{id: id, song: song, title: f.name(title),
					credit: credits[creditID], album: f.albums[albumID], release: f.releases[releaseID]})
			}},
	} {
		if err := s.each(ctx, read.sql, nil, read.into, read.add); err != nil {
			return nil, err
		}
	}
	for i := range f.files {
		if c := &f.files[i]; c.id != c.song {
			f.copies[c.song] = append(f.copies[c.song], c)
		}
	}
	f.look()
	return f, nil
}

// each calls add for every row, read into into.
func (s *Service) each(ctx context.Context, sql string, args, into []any, add func()) error {
	rows, err := s.pool.Query(ctx, sql, args...)
	if err != nil {
		return err
	}
	_, err = pgx.ForEachRow(rows, into, func() error { add(); return nil })
	return err
}

// name adds a name to look at.
func (f *finder) name(s []byte) *name {
	last := len(f.names) - 1
	if last < 0 || len(f.names[last]) == cap(f.names[last]) {
		f.names = append(f.names, make([]name, 0, 4096))
		last++
	}
	f.names[last] = append(f.names[last], name{Text: f.texts.get(s)})
	return &f.names[last][len(f.names[last])-1]
}

func (f *finder) look() {
	for _, names := range f.names {
		for i := range names {
			names[i].look = f.q.Look(names[i].Text)
		}
	}
}

// songs finds songs by title, artists and release. When few match, it turns
// typos on, for what is looked for next as well.
func (f *finder) songs() []hit {
	hits := f.matchSongs()
	if len(hits) < enoughSongs {
		f.q.Typos = true
		f.look()
		hits = f.matchSongs()
	}
	return hits
}

func (f *finder) matchSongs() []hit {
	var hits []hit
	var more []search.Look
	asksJoint, joint := f.q.AsksJoint(), f.q.Joint()
	for i := range f.files {
		song := &f.files[i]
		if song.id != song.song {
			continue
		}
		more = song.addLooks(more[:0])
		for _, c := range f.copies[song.id] {
			more = c.addLooks(append(more, c.title.look))
		}
		m := f.q.Match(song.title.look, more...)
		if m.Rank == search.None && asksJoint {
			if m = f.q.Match(song.title.look, append(more, joint)...); m.Rank != search.None && !song.joint() {
				continue
			}
		}
		if m.Rank != search.None {
			hits = append(hits, hit{id: song.id, name: song.title.Text, match: m})
		}
	}
	return hits
}

// addLooks adds what goes with a file's title.
func (f *file) addLooks(looks []search.Look) []search.Look {
	if f.credit != nil {
		looks = append(looks, f.credit.look)
	}
	if f.album != nil {
		looks = append(looks, f.album.look)
	}
	if f.release != nil {
		looks = append(looks, f.release.title.look)
	}
	return looks
}

// joint holds for a song with several artists.
func (f *file) joint() bool {
	return f.credit != nil && len(artists.Split(f.credit.Name)) > 1 || len(artists.Split(f.title.Name)) > 1
}

// albumHits finds albums by title.
func (f *finder) albumHits() []hit {
	var hits []hit
	for id, title := range f.albums {
		if m := f.q.Match(title.look); m.Rank != search.None {
			hits = append(hits, hit{id: id, name: title.Text, match: m})
		}
	}
	return hits
}

// releaseHits finds releases with songs by title and album artist.
func (f *finder) releaseHits() []hit {
	songs := map[*release]map[pgtype.UUID]bool{}
	for i := range f.files {
		file := &f.files[i]
		if r := file.release; r != nil && f.matchRelease(r).Rank != search.None {
			if songs[r] == nil {
				songs[r] = map[pgtype.UUID]bool{}
			}
			songs[r][file.song] = true
		}
	}
	var hits []hit
	for r, on := range songs {
		h := hit{id: r.id, name: r.title.Text, match: f.matchRelease(r), songs: len(on)}
		if r.artist != nil {
			h.artist = &r.artist.Name
		}
		hits = append(hits, h)
	}
	return hits
}

func (f *finder) matchRelease(r *release) search.Match {
	if r.artist == nil {
		return f.q.Match(r.title.look)
	}
	return f.q.Match(r.title.look, r.artist.look)
}

// artistHits finds artists with songs by name.
func (s *Service) artistHits(ctx context.Context, f *finder) ([]hit, error) {
	found := map[pgtype.UUID]hit{}
	var ids []pgtype.UUID
	var id pgtype.UUID
	var title pgtype.DriverBytes
	if err := s.each(ctx, `SELECT id, name FROM credited_artists`, nil, []any{&id, &title}, func() {
		text := f.texts.get(title)
		if m := f.q.Match(f.q.Look(text)); m.Rank != search.None {
			found[id] = hit{id: id, name: text, match: m}
			ids = append(ids, id)
		}
	}); err != nil || len(ids) == 0 {
		return nil, err
	}
	var hits []hit
	var songs int
	err := s.each(ctx, `
		SELECT tc.artist_id, COUNT(*)::int FROM track_credits tc WHERE tc.artist_id = ANY($1::uuid[]) AND `+BestCopy+`
		GROUP BY tc.artist_id
	`, []any{ids}, []any{&id, &songs}, func() {
		h := found[id]
		h.songs = songs
		hits = append(hits, h)
	})
	return hits, err
}

// personalPlaylistHits finds the user's personal playlists by name. The names
// stay out of the text cache, which is shared by all users.
func (s *Service) personalPlaylistHits(ctx context.Context, userID string, q *search.Query) ([]hit, error) {
	found := map[pgtype.UUID]hit{}
	var ids []pgtype.UUID
	var id pgtype.UUID
	var title string
	if err := s.each(ctx, `SELECT id, name FROM personal_playlists WHERE user_id = $1::uuid`, []any{userID}, []any{&id, &title}, func() {
		text := search.NewText(title)
		if m := q.Match(q.Look(text)); m.Rank != search.None {
			found[id] = hit{id: id, name: text, match: m}
			ids = append(ids, id)
		}
	}); err != nil || len(ids) == 0 {
		return nil, err
	}
	var hits []hit
	var songs int
	err := s.each(ctx, `
		SELECT p.id, (SELECT COUNT(*) FROM personal_playlist_entries e WHERE e.playlist_id = p.id)::int
		FROM personal_playlists p WHERE p.id = ANY($1::uuid[])
	`, []any{ids}, []any{&id, &songs}, func() {
		h := found[id]
		h.songs = songs
		hits = append(hits, h)
	})
	return hits, err
}

// textCache keeps the names of the library prepared for search, which takes
// longer than searching them. A prepared name depends on nothing but the
// name, so an entry is never out of date.
type textCache struct {
	mu    sync.Mutex
	texts map[string]*search.Text
}

// maxTexts caps the cache. It starts over when it is full, which gets rid of
// names that left the library. A large library of 50,000 songs has some
// 100,000 names.
const maxTexts = 200_000

func (c *textCache) get(name []byte) *search.Text {
	c.mu.Lock()
	defer c.mu.Unlock()
	t := c.texts[string(name)]
	if t == nil {
		if c.texts == nil || len(c.texts) >= maxTexts {
			c.texts = map[string]*search.Text{}
		}
		t = search.NewText(string(name))
		c.texts[t.Name] = t
	}
	return t
}
