//go:build integration

package main

import (
	"fmt"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"testing"

	"github.com/stretchr/testify/require"

	"ownwave/api/internal/library"
	"ownwave/api/internal/testutil/testdb"
	"ownwave/api/internal/testutil/testffmpeg"
)

const noSuchID = "6f1b8c6e-6a43-4e4b-9b1e-2b3f8d1a0c55"

func (f *stationsFixture) releaseID(title string) string {
	f.t.Helper()
	return f.one(`SELECT id::text FROM releases WHERE title = $1`, title)
}

func (f *stationsFixture) release(user, title string) library.ReleasePage {
	f.t.Helper()
	u := f.user(user, false)
	id := f.releaseID(title)
	rec := f.call(f.h.GetRelease, u, http.MethodGet, "/api/releases/"+id, id, "")
	require.Equal(f.t, http.StatusOK, rec.Code, rec.Body.String())
	require.NotContains(f.t, rec.Body.String(), "/m", "file paths stay on the server")
	return decode[library.ReleasePage](f.t, rec)
}

func songIDs(songs []library.Track) []string {
	ids := []string{}
	for _, s := range songs {
		ids = append(ids, s.ID)
	}
	return ids
}

func discs(songs []library.Track) []int {
	out := []int{}
	for _, s := range songs {
		if s.DiscNumber == nil {
			out = append(out, 0)
		} else {
			out = append(out, *s.DiscNumber)
		}
	}
	return out
}

func TestReleaseWithTwoDiscs(t *testing.T) {
	f := newStationsFixture(t)
	song := func(path string, disc, number int) string {
		id := f.song(path, "Song "+path, "Virtua", "Double Album", number)
		f.exec(`UPDATE tracks SET disc_number = NULLIF($2, 0) WHERE id = $1::uuid`, id, disc)
		return id
	}
	d2t1 := song("a.flac", 2, 1)
	d1t2 := song("b.flac", 1, 2)
	d1b := song("z.flac", 1, 0) // no track number: last on its disc, by path
	d1a := song("y.flac", 1, 0)
	d1t1 := song("d.flac", 1, 1)
	d2t2 := song("c.flac", 2, 2)
	f.exec(`UPDATE releases SET album_artist = 'Virtua', is_compilation = FALSE`)
	f.runPipeline()

	page := f.release("listener", "Double Album")
	require.Equal(t, []string{d1t1, d1t2, d1a, d1b, d2t1, d2t2}, songIDs(page.Songs))
	require.Equal(t, []int{1, 1, 1, 1, 2, 2}, discs(page.Songs))
	require.Equal(t, "Double Album", page.Title)
	require.Equal(t, "Virtua", *page.AlbumArtist)
	require.False(t, page.IsCompilation)
	require.Equal(t, 6, page.SongCount)
	require.Equal(t, 1200.0, page.DurationSeconds)

	// The artist page lists the songs of a release in the same order.
	user := f.user("another", false)
	artist := decode[ArtistPage](t, f.call(f.h.GetArtist, user, http.MethodGet, "/", f.artistID("virtua"), ""))
	require.Len(t, artist.Releases, 1)
	require.Equal(t, songIDs(page.Songs), songIDs(artist.Releases[0].Songs))
	require.Equal(t, discs(page.Songs), discs(artist.Releases[0].Songs))
}

// Before the scan has read the disc numbers, the folders tell the discs apart.
func TestReleaseWithTwoDiscsBeforeTheRescan(t *testing.T) {
	f := newStationsFixture(t)
	d2t1 := f.song("Album/CD2/01 - C.flac", "C", "Virtua", "Double Album", 1)
	d1t1 := f.song("Album/CD1/01 - A.flac", "A", "Virtua", "Double Album", 1)
	d1t2 := f.song("Album/CD1/02 - B.flac", "B", "Virtua", "Double Album", 2)
	page := f.release("listener", "Double Album")
	require.Equal(t, []string{d1t1, d1t2, d2t1}, songIDs(page.Songs))
	require.Equal(t, []int{1, 1, 2}, discs(page.Songs))
}

// A song whose best copy is on another release stays on this one, as this
// release's own file. That file is what plays and what links back here.
func TestReleaseListsItsOwnFiles(t *testing.T) {
	f := newStationsFixture(t)
	own := f.song("album/hit.mp3", "Hit", "Virtua", "Album", 1)
	f.exec(`UPDATE tracks SET sample_rate = 22050 WHERE id = $1::uuid`, own)
	best := f.song("best/hit.flac", "Hit", "Virtua", "Best Of", 7)
	ownBanned := f.song("album/dud.mp3", "Dud", "Virtua", "Album", 2)
	f.exec(`UPDATE tracks SET sample_rate = 22050 WHERE id = $1::uuid`, ownBanned)
	bestBanned := f.song("best/dud.flac", "Dud", "Virtua", "Best Of", 8)
	plain := f.song("album/plain.flac", "Plain", "Virtua", "Album", 3)
	f.runPipeline()
	require.Equal(t, best, f.one(`SELECT song_id::text FROM songs WHERE track_id = $1::uuid`, own))

	user := f.user("rater", false)
	f.exec(`INSERT INTO track_feedback (user_id, track_id, feedback) VALUES ($1::uuid, $2::uuid, 'like'), ($1::uuid, $3::uuid, 'ban')`,
		user.ID, best, bestBanned)
	id := f.releaseID("Album")
	page := decode[library.ReleasePage](t, f.call(f.h.GetRelease, user, http.MethodGet, "/", id, ""))
	require.Equal(t, []string{own, ownBanned, plain}, songIDs(page.Songs))
	for i, want := range []struct{ liked, banned bool }{{true, false}, {false, true}, {false, false}} {
		require.Equal(t, id, *page.Songs[i].ReleaseID)
		require.Equal(t, want.liked, *page.Songs[i].Liked, i)
		require.Equal(t, want.banned, *page.Songs[i].Banned, i)
		require.Equal(t, 200.0, *page.Songs[i].DurationSeconds)
		require.Len(t, page.Songs[i].Artists, 1)
	}

	// Another user's ratings are their own.
	for _, s := range f.release("listener", "Album").Songs {
		require.False(t, *s.Liked)
		require.False(t, *s.Banned)
	}
}

// Files of one song inside one release count once, and the best of them is
// the one listed: the song's best copy if it is here, else by the same rule.
func TestReleaseCountsASongOnce(t *testing.T) {
	f := newStationsFixture(t)
	file := func(path, title, release string, number, sampleRate, size int) string {
		id := f.song(path, title, "Virtua", release, number)
		f.exec(`UPDATE tracks SET sample_rate = $2, file_size = $3 WHERE id = $1::uuid`, id, sampleRate, size)
		return id
	}
	file("one.mp3", "One", "Album", 1, 22050, 900)
	bestHere := file("one.flac", "One", "Album", 1, 44100, 100)
	file("two.mp3", "Two", "Album", 2, 22050, 100)
	ownBest := file("two-big.mp3", "Two", "Album", 2, 22050, 200)
	file("two.flac", "Two", "Best Of", 5, 96000, 300)
	f.runPipeline()

	page := f.release("listener", "Album")
	require.Equal(t, []string{bestHere, ownBest}, songIDs(page.Songs))
	require.Equal(t, 2, page.SongCount)
	require.Equal(t, 400.0, page.DurationSeconds)
}

func TestReleaseCompilation(t *testing.T) {
	f := newStationsFixture(t)
	for i, artist := range []string{"Virtua", "Akraa", "Virtua; Akraa", "Someone"} {
		f.song(fmt.Sprintf("%d.flac", i), fmt.Sprintf("Song %d", i), artist, "Summer Hits", i+1)
	}
	f.exec(`UPDATE releases SET album_artist = 'Various Artists', is_compilation = TRUE`)
	f.runPipeline()

	page := f.release("listener", "Summer Hits")
	require.True(t, page.IsCompilation)
	require.Equal(t, "Various Artists", *page.AlbumArtist)
	require.Len(t, page.Songs, 4)
	var credits []string
	for _, s := range page.Songs {
		credits = append(credits, *s.Artist)
		require.NotEmpty(t, s.Artists)
	}
	require.Equal(t, []string{"Virtua", "Akraa", "Virtua; Akraa", "Someone"}, credits)
	require.Len(t, page.Songs[2].Artists, 2)
}

func TestReleaseUnknown(t *testing.T) {
	f := newStationsFixture(t)
	user := f.user("listener", false)
	f.song("loose.flac", "Loose", "Virtua", "Unknown Album", 0)
	for name, handler := range map[string]http.HandlerFunc{"page": f.h.GetRelease, "cover": f.h.GetReleaseCover} {
		get := func(id string) int { return f.call(handler, user, http.MethodGet, "/", id, "").Code }
		require.Equal(t, http.StatusNotFound, get(noSuchID), name)
		require.Equal(t, http.StatusBadRequest, get("nope"), name)
		// Where the scan files the songs without an album tag.
		require.Equal(t, http.StatusNotFound, get(f.releaseID("Unknown Album")), name)
	}
}

func TestReleaseCover(t *testing.T) {
	f := newStationsFixture(t)
	user := f.user("listener", false)
	f.song("a", "One", "Virtua", "Album", 1)
	f.song("b", "Two", "Akraa", "Album", 2)
	f.song("c", "Three", "Akraa", "Other", 1)
	_, music := useFakeCovers(f)
	cover := func(title string) *httptest.ResponseRecorder {
		return f.call(f.h.GetReleaseCover, user, http.MethodGet, "/", f.releaseID(title), "")
	}

	rec := cover("Album")
	require.Equal(t, http.StatusNoContent, rec.Code, "no song has art")
	require.Equal(t, "private, max-age=86400", rec.Header().Get("Cache-Control"))

	retag(t, filepath.Join(music, "b"), "cover")
	rec = cover("Album")
	require.Equal(t, http.StatusOK, rec.Code)
	require.Equal(t, "image/jpeg", rec.Header().Get("Content-Type"))
	require.Equal(t, "private, max-age=3600", rec.Header().Get("Cache-Control"))
	require.Equal(t, testffmpeg.JPEG, rec.Body.String())
	require.Equal(t, http.StatusNoContent, cover("Other").Code, "the art of another release")
}

// Release covers count towards the same limit as the other covers.
func TestReleaseCoverSharesTheCoverRateLimit(t *testing.T) {
	f := newStationsFixture(t)
	_, err := f.h.auth.CreateUser(f.ctx, "listener", "correct horse battery")
	require.NoError(t, err)
	token, _, _, err := f.h.auth.LoginDevice(f.ctx, "listener", "correct horse battery", "phone")
	require.NoError(t, err)
	router := newRouter(f.h, "")
	get := func(path string) int {
		req := httptest.NewRequest(http.MethodGet, path, nil)
		req.Header.Set("Authorization", "Bearer "+token)
		rec := httptest.NewRecorder()
		router.ServeHTTP(rec, req)
		return rec.Code
	}
	require.Equal(t, http.StatusNotFound, get("/api/releases/"+noSuchID))
	for i := 0; i < 150; i++ {
		require.Equal(t, http.StatusBadRequest, get("/api/artists/nope/cover"))
		require.Equal(t, http.StatusBadRequest, get("/api/releases/nope/cover"))
	}
	require.Equal(t, http.StatusTooManyRequests, get("/api/releases/nope/cover"))
}

// Migration 042 leaves the disc unknown until the next scan, and its down
// migration takes the column away again.
func TestDiscNumberMigration(t *testing.T) {
	pool, migrateTo := testdb.NewPoolAt(t, 41)
	_, err := pool.Exec(t.Context(), `INSERT INTO tracks (path, title, tags_version) VALUES ('/m/a.flac', 'A', 1)`)
	require.NoError(t, err)
	columns := func() (n int) {
		require.NoError(t, pool.QueryRow(t.Context(), `SELECT COUNT(*) FROM information_schema.columns
			WHERE table_name = 'tracks' AND column_name = 'disc_number'`).Scan(&n))
		return n
	}
	for range 2 {
		require.Zero(t, columns())
		migrateTo(42)
		require.Equal(t, 1, columns())
		var unknown bool
		require.NoError(t, pool.QueryRow(t.Context(), `SELECT disc_number IS NULL AND tags_version = 1 FROM tracks`).Scan(&unknown))
		require.True(t, unknown)
		migrateTo(41)
	}
}
