//go:build integration

package main

import (
	"fmt"
	"net/http"
	"path/filepath"
	"sync"
	"testing"

	"github.com/stretchr/testify/require"

	"ownwave/api/internal/testutil/testdb"
	"ownwave/api/internal/testutil/testffmpeg"
)

func (s *session) savedIDs() []string {
	s.f.t.Helper()
	return listed(s.do(http.StatusOK, http.MethodGet, "/api/saved-releases", nil), "releases", "id")
}

func (s *session) followedIDs() []string {
	s.f.t.Helper()
	return listed(s.do(http.StatusOK, http.MethodGet, "/api/followed-artists", nil), "artists", "id")
}

func (s *session) follow(id string) {
	s.f.t.Helper()
	s.do(http.StatusNoContent, http.MethodPut, "/api/artists/"+id+"/followed", nil)
}

func (s *session) unfollow(id string) {
	s.f.t.Helper()
	s.do(http.StatusNoContent, http.MethodDelete, "/api/artists/"+id+"/followed", nil)
}

func TestSavedReleases(t *testing.T) {
	f := newStationsFixture(t)
	for _, title := range []string{"One", "Two", "Three"} {
		f.song(title+"-1.flac", title+" 1", "Virtua", title, 1)
		f.song(title+"-2.flac", title+" 2", "Virtua; Akraa", title, 2)
	}
	f.runPipeline()
	alice, bob, admin := f.signIn("alice", false), f.signIn("bob", false), f.signIn("admin", true)
	one, two, three := f.releaseID("One"), f.releaseID("Two"), f.releaseID("Three")
	isSaved := func(s *session, id string) any {
		return s.do(http.StatusOK, http.MethodGet, "/api/releases/"+id, nil)["saved"]
	}

	require.Equal(t, `{"releases":[]}`+"\n", alice.send(http.MethodGet, "/api/saved-releases", "").Body.String())
	require.Equal(t, false, isSaved(alice, one))
	alice.save(two)
	alice.save(one)
	alice.save(three)
	bob.save(two)
	require.Equal(t, []string{three, one, two}, alice.savedIDs(), "newest first")
	require.Equal(t, []string{two}, bob.savedIDs())
	require.Empty(t, admin.savedIDs(), "a save is private, for admins too")
	require.Equal(t, []any{true, false, false}, []any{isSaved(alice, one), isSaved(bob, one), isSaved(admin, one)})

	// Twice is fine, and changes nothing.
	before := alice.saved()
	alice.save(two)
	require.Equal(t, before, alice.saved())
	alice.unsave(one)
	alice.unsave(one)
	require.Equal(t, []string{three, two}, alice.savedIDs())
	require.Equal(t, false, isSaved(alice, one))
	alice.unsave(two)
	require.Equal(t, []string{two}, bob.savedIDs(), "each user has their own")
	alice.save(two)
	require.Equal(t, []string{two, three}, alice.savedIDs(), "a new save has a new date")

	// Saves of the same moment always come in the same order.
	alice.save(one)
	f.exec(`UPDATE saved_releases SET saved_at = '2026-01-02T03:04:05Z'`)
	require.Equal(t, sortedIDs(one, two, three), alice.savedIDs())

	for _, call := range []struct {
		method string
		id     string
		want   int
	}{
		{http.MethodPut, noSuchID, http.StatusNotFound},
		{http.MethodDelete, noSuchID, http.StatusNoContent},
		{http.MethodPut, "nope", http.StatusBadRequest},
		{http.MethodDelete, "nope", http.StatusBadRequest},
	} {
		alice.do(call.want, call.method, "/api/releases/"+call.id+"/saved", nil)
		alice.do(call.want, call.method, "/api/artists/"+call.id+"/followed", nil)
	}
	require.Len(t, alice.saved(), 3)
}

// The list has what a card shows, and agrees with the release's page.
func TestSavedReleaseCard(t *testing.T) {
	f := newStationsFixture(t)
	file := func(path, title, release string, rate int, year any) {
		id := f.song(path, title, "Virtua", release, 0)
		f.exec(`UPDATE tracks SET sample_rate = $2 WHERE id = $1::uuid`, id, rate)
		if year != nil {
			album := f.one(`INSERT INTO albums (title, year) VALUES ($1, $2::int) RETURNING id::text`, path, year)
			f.exec(`UPDATE tracks SET album_id = $2::uuid WHERE id = $1::uuid`, id, album)
		}
	}
	// Two files of one song here, and a better copy of the other elsewhere.
	file("one.mp3", "One", "Album", 22050, 2001)
	file("one.flac", "One", "Album", 44100, 20031231)
	file("two.mp3", "Two", "Album", 22050, nil)
	file("two.flac", "Two", "Best Of", 96000, 0)
	file("u.flac", "Loose", "Unknown Album", 44100, nil)
	f.exec(`UPDATE releases SET album_artist = 'Virtua' WHERE title = 'Album'`)
	f.runPipeline()
	alice := f.signIn("alice", false)
	album, bestOf := f.releaseID("Album"), f.releaseID("Best Of")
	alice.save(bestOf)
	alice.save(album)
	// Songs without an album tag are no release.
	alice.do(http.StatusNotFound, http.MethodPut, "/api/releases/"+f.releaseID("Unknown Album")+"/saved", nil)

	list := alice.saved()
	require.Len(t, list, 2)
	for _, card := range list {
		page := alice.do(http.StatusOK, http.MethodGet, "/api/releases/"+card["id"].(string), nil)
		require.Equal(t, page["song_count"], card["song_count"])
		require.Contains(t, card, "saved_at")
		delete(card, "saved_at")
	}
	require.Equal(t, fields{"id": album, "title": "Album", "album_artist": "Virtua", "year": 2003.0, "song_count": 2.0}, list[0])
	require.Equal(t, fields{"id": bestOf, "title": "Best Of", "song_count": 1.0}, list[1], "a year of 0 is none")
}

func TestFollowedArtists(t *testing.T) {
	f := newStationsFixture(t)
	f.song("1.flac", "One", "Virtua", "Album", 1)
	f.song("2.flac", "Two", "Virtua; Akraa", "Album", 2)
	copied := f.song("2.mp3", "Two", "Virtua; Akraa", "Best Of", 2)
	f.exec(`UPDATE tracks SET sample_rate = 22050 WHERE id = $1::uuid`, copied)
	f.song("3.flac", "Three", "Someone", "Album", 3)
	f.runPipeline()
	alice, bob, admin := f.signIn("alice", false), f.signIn("bob", false), f.signIn("admin", true)
	virtua, akraa, someone := f.artistID("virtua"), f.artistID("akraa"), f.artistID("someone")
	follows := func(s *session, id string) any {
		return s.do(http.StatusOK, http.MethodGet, "/api/artists/"+id, nil)["followed"]
	}

	require.Equal(t, `{"artists":[]}`+"\n", alice.send(http.MethodGet, "/api/followed-artists", "").Body.String())
	alice.follow(akraa)
	alice.follow(virtua)
	alice.follow(someone)
	bob.follow(akraa)
	require.Equal(t, []string{someone, virtua, akraa}, alice.followedIDs(), "newest first")
	require.Equal(t, []string{akraa}, bob.followedIDs())
	require.Empty(t, admin.followedIDs(), "a follow is private, for admins too")
	require.Equal(t, []any{true, false, false}, []any{follows(alice, virtua), follows(bob, virtua), follows(admin, virtua)})

	for _, a := range alice.do(http.StatusOK, http.MethodGet, "/api/followed-artists", nil)["artists"].([]any) {
		card := a.(map[string]any)
		page := alice.do(http.StatusOK, http.MethodGet, "/api/artists/"+card["id"].(string), nil)
		require.Equal(t, page["name"], card["name"])
		require.Equal(t, page["song_count"], card["song_count"], "a copy counts once")
		require.Contains(t, card, "followed_at")
	}

	list := func() string { return alice.send(http.MethodGet, "/api/followed-artists", "").Body.String() }
	before := list()
	alice.follow(akraa)
	require.Equal(t, before, list(), "twice is fine")
	alice.unfollow(virtua)
	alice.unfollow(virtua)
	alice.unfollow(akraa)
	require.Equal(t, []string{someone}, alice.followedIDs())
	require.Equal(t, []string{akraa}, bob.followedIDs(), "each user has their own")
	require.Equal(t, false, follows(alice, virtua))

	alice.follow(virtua)
	alice.follow(akraa)
	f.exec(`UPDATE followed_artists SET followed_at = '2026-01-02T03:04:05Z'`)
	require.Equal(t, sortedIDs(virtua, akraa, someone), alice.followedIDs())
}

// A followed artist outlives their songs, for those who follow them only.
func TestFollowedArtistLosesAndRegainsSongs(t *testing.T) {
	f := newStationsFixture(t)
	f.song("1.flac", "One", "Virtua", "Album", 1)
	f.song("2.flac", "Two", "Akraa", "Album", 2)
	f.song("3.flac", "Three", "Someone", "Album", 3)
	f.runPipeline()
	_, music := useFakeCovers(f)
	alice, bob, admin := f.signIn("alice", false), f.signIn("bob", false), f.signIn("admin", true)
	virtua, akraa := f.artistID("virtua"), f.artistID("akraa")
	alice.follow(virtua)
	alice.follow(akraa)
	bob.follow(akraa)
	followed := alice.do(http.StatusOK, http.MethodGet, "/api/followed-artists", nil)

	// Akraa's song is tagged with another name now: that is another artist.
	f.exec(`UPDATE artists SET name = 'DJ Akraa' WHERE name = 'Akraa'`)
	f.exec(`DELETE FROM tracks WHERE title = 'One'`)
	f.runPipeline()
	page := "/api/artists/" + virtua
	require.Equal(t, []string{akraa, virtua}, alice.followedIDs())
	for _, a := range alice.do(http.StatusOK, http.MethodGet, "/api/followed-artists", nil)["artists"].([]any) {
		require.EqualValues(t, 0, a.(map[string]any)["song_count"])
	}
	require.JSONEq(t, `{"id":"`+virtua+`","name":"Virtua","song_count":0,"main_genres":[],"releases":[],"similar_count":0,"followed":true}`,
		alice.send(http.MethodGet, page, "").Body.String())
	alice.do(http.StatusNoContent, http.MethodGet, page+"/cover", nil)
	require.Equal(t, false, alice.do(http.StatusOK, http.MethodGet, "/api/artists/"+f.artistID("dj akraa"), nil)["followed"])

	// To others the artist does not exist, or they would learn of the follow.
	for _, s := range []*session{bob, admin} {
		gone, unknown := s.send(http.MethodGet, page, ""), s.send(http.MethodGet, "/api/artists/"+noSuchID, "")
		require.Equal(t, http.StatusNotFound, gone.Code)
		require.Equal(t, unknown.Body.String(), gone.Body.String())
		s.do(http.StatusNotFound, http.MethodGet, page+"/cover", nil)
		s.do(http.StatusNotFound, http.MethodPut, page+"/followed", nil)
	}
	for _, s := range []*session{alice, bob, admin} {
		require.Equal(t, []string{"DJ Akraa", "Someone"}, listed(s.do(http.StatusOK, http.MethodGet, "/api/artists", nil), "artists", "name"))
		require.Empty(t, s.do(http.StatusOK, http.MethodGet, "/api/search?q=virtua", nil)["artists"])
	}
	alice.follow(virtua) // twice is fine for them as well

	// The songs return, and with them the artist.
	f.song("new.flac", "One", "Virtua", "Album", 1)
	f.exec(`UPDATE artists SET name = 'Akraa' WHERE name = 'DJ Akraa'`)
	f.runPipeline()
	require.Equal(t, followed, alice.do(http.StatusOK, http.MethodGet, "/api/followed-artists", nil))
	f.exec(`UPDATE tracks SET path = $1 WHERE path = '/m/new.flac'`, filepath.Join(music, "new.flac"))
	retag(t, filepath.Join(music, "new.flac"), "cover")
	require.Equal(t, testffmpeg.JPEG, alice.send(http.MethodGet, page+"/cover", "").Body.String())
	bob.do(http.StatusOK, http.MethodGet, page, nil)

	// Without songs, the artist goes when the last one stops following.
	f.exec(`DELETE FROM tracks WHERE title <> 'Three'`)
	alice.unfollow(akraa)
	f.runPipeline()
	require.Equal(t, akraa, f.artistID("akraa"))
	alice.do(http.StatusNotFound, http.MethodGet, "/api/artists/"+akraa, nil)
	bob.unfollow(akraa)
	alice.unfollow(virtua)
	alice.do(http.StatusNotFound, http.MethodGet, page, nil)
	f.runPipeline()
	require.Equal(t, "Someone", f.one(`SELECT string_agg(name, ',') FROM credited_artists`))
	alice.unfollow(virtua)
}

func TestSavesAndFollowsNeedASignIn(t *testing.T) {
	f := newStationsFixture(t)
	s := f.signIn("alice", false)
	s.token = "nobody"
	for _, call := range [][2]string{
		{http.MethodGet, "/api/saved-releases"}, {http.MethodGet, "/api/followed-artists"},
		{http.MethodPut, "/api/releases/" + noSuchID + "/saved"}, {http.MethodDelete, "/api/releases/" + noSuchID + "/saved"},
		{http.MethodPut, "/api/artists/" + noSuchID + "/followed"}, {http.MethodDelete, "/api/artists/" + noSuchID + "/followed"},
	} {
		s.do(http.StatusUnauthorized, call[0], call[1], nil)
	}
}

// Two devices of one user do the same or the opposite at the same moment.
func TestSaveAndFollowOnTwoDevicesAtOnce(t *testing.T) {
	f := newStationsFixture(t)
	f.song("1.flac", "One", "Virtua", "Album", 1)
	f.runPipeline()
	alice := f.signIn("alice", false)
	for _, path := range []string{"/api/releases/" + f.releaseID("Album") + "/saved", "/api/artists/" + f.artistID("virtua") + "/followed"} {
		for _, methods := range [][]string{{http.MethodPut}, {http.MethodDelete}, {http.MethodPut, http.MethodDelete}} {
			for range 10 {
				codes := make([]int, 6)
				var wg sync.WaitGroup
				for i := range codes {
					wg.Go(func() { codes[i] = alice.send(methods[i%len(methods)], path, "").Code })
				}
				wg.Wait()
				for _, code := range codes {
					require.Equal(t, http.StatusNoContent, code, "%v %s", methods, path)
				}
				n := len(alice.savedIDs()) + len(alice.followedIDs())
				switch {
				case len(methods) == 2:
					require.LessOrEqual(t, n, 1)
				case methods[0] == http.MethodPut:
					require.Equal(t, 1, n)
				default:
					require.Zero(t, n)
				}
			}
		}
		alice.do(http.StatusNoContent, http.MethodDelete, path, nil)
	}
}

func TestDeletingAUserDeletesTheirSavesAndFollows(t *testing.T) {
	f := newStationsFixture(t)
	f.song("1.flac", "One", "Virtua", "Album", 1)
	f.song("2.flac", "Two", "Akraa", "Other", 1)
	f.runPipeline()
	alice, bob, admin := f.signIn("alice", false), f.signIn("bob", false), f.signIn("admin", true)
	album, virtua := f.releaseID("Album"), f.artistID("virtua")
	for _, s := range []*session{alice, bob} {
		s.save(album)
		s.follow(virtua)
	}
	admin.do(http.StatusNoContent, http.MethodDelete, "/api/admin/users/"+alice.user.ID, nil)
	require.Equal(t, "1 1", f.one(`SELECT concat_ws(' ', (SELECT COUNT(*) FROM saved_releases), (SELECT COUNT(*) FROM followed_artists))`))
	require.Equal(t, []string{album}, bob.savedIDs())
	require.Equal(t, []string{virtua}, bob.followedIDs())
}

func TestSavedReleasesMigration(t *testing.T) {
	pool, migrateTo := testdb.NewPoolAt(t, 43)
	tables := func() (n int) {
		require.NoError(t, pool.QueryRow(t.Context(), `
			SELECT COUNT(*) FROM information_schema.tables WHERE table_name IN ('saved_releases', 'followed_artists')`).Scan(&n))
		return n
	}
	for range 2 {
		require.Zero(t, tables())
		migrateTo(44)
		require.Equal(t, 2, tables())
		migrateTo(43)
	}
}

// What a release was once is no longer it when that is there again: taking
// it off must not take the release that has its songs now.
func TestUnsaveGoesByTheReleaseThatIsThere(t *testing.T) {
	f := newStationsFixture(t)
	for i := range 4 {
		f.song(fmt.Sprintf("%d.flac", i), fmt.Sprintf("Song %d", i), "Virtua", "Album", i+1)
	}
	f.runPipeline()
	alice := f.signIn("alice", false)
	old := f.releaseID("Album")
	alice.save(old)
	f.exec(`INSERT INTO releases (folder, title) VALUES ('/m', 'Most')`)
	f.exec(`UPDATE tracks SET release_id = (SELECT id FROM releases WHERE title = 'Most') WHERE title <> 'Song 0'`)
	f.runPipeline()
	most := f.releaseID("Most")
	require.Equal(t, []string{most}, alice.savedIDs())
	alice.unsave(old)
	require.Equal(t, []string{most}, alice.savedIDs(), "the old one is still there, and is not saved")
	alice.save(old)
	require.Equal(t, []string{old, most}, alice.savedIDs())
	f.runPipeline()
	require.Equal(t, []string{old, most}, alice.savedIDs())
}
