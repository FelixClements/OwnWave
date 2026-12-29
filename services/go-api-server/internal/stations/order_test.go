package stations

import (
	"fmt"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/stretchr/testify/require"

	"ownwave/api/internal/artists"
)

func q(id, artist string) queued {
	return queued{track: QueueTrack{ID: id, Title: id, Artist: &artist}}
}

func ids(items []queued) []string {
	out := make([]string, len(items))
	for i, it := range items {
		out[i] = it.track.ID
	}
	return out
}

func TestSpreadArtistsKeepsGapWhenPossible(t *testing.T) {
	in := []queued{q("a1", "A"), q("a2", "A"), q("b1", "B"), q("c1", "C"), q("d1", "D"), q("a3", "a ")}
	require.Equal(t, []string{"a1", "b1", "c1", "d1", "a2", "a3"}, ids(spreadArtists(in, 3)))
}

func TestSpreadArtistsFallsBackWhenPoolIsOneArtist(t *testing.T) {
	in := []queued{q("1", "A"), q("2", "A"), q("3", "A")}
	require.Equal(t, []string{"1", "2", "3"}, ids(spreadArtists(in, 3)))
}

func TestSpreadArtistsIgnoresMissingArtist(t *testing.T) {
	none := queued{track: QueueTrack{ID: "x", Title: "x"}}
	in := []queued{none, none, q("a", "A")}
	require.Len(t, spreadArtists(in, 3), 3)
}

func TestSpreadArtistsPlacesTheTightArtistInTime(t *testing.T) {
	// A greedy pass would play B..H first and then have only A left.
	in := []queued{q("b", "B"), q("c", "C"), q("d", "D"), q("e", "E"), q("f", "F"), q("g", "G"),
		q("a1", "A"), q("a2", "A"), q("a3", "A"), q("h", "H")}
	out := ids(spreadArtists(in, 3))
	var as []int
	for i, id := range out {
		if id[0] == 'a' {
			as = append(as, i)
		}
	}
	require.Len(t, as, 3)
	require.GreaterOrEqual(t, as[1]-as[0], 4, out)
	require.GreaterOrEqual(t, as[2]-as[1], 4, out)
}

func playedAt(id, artist string, at time.Time) queued {
	it := q(id, artist)
	it.lastPlayed = &at
	return it
}

func TestOrderQueueGivesEverySongATurn(t *testing.T) {
	now := time.Date(2026, 11, 5, 12, 0, 0, 0, time.UTC)
	ago := func(d time.Duration) time.Time { return now.Add(-d) }
	day := 24 * time.Hour
	items := []queued{
		playedAt("today-late", "A", ago(time.Hour)),
		playedAt("today-early", "B", ago(5*time.Hour)),
		playedAt("week-old", "C", ago(3*day)),
		playedAt("month-old", "D", ago(30*day)),
		q("never", "E"),
	}
	got := orderQueue(items, 24, now)
	order := make([]string, len(got))
	for i, tr := range got {
		order[i] = tr.ID
	}
	require.Equal(t, []string{"never", "month-old", "week-old", "today-early", "today-late"}, order)
}

func TestOrderQueueSameSongCountsAsPlayedThroughEitherEntry(t *testing.T) {
	now := time.Date(2026, 11, 5, 12, 0, 0, 0, time.UTC)
	dup := playedAt("played", "A", now.Add(-time.Hour))
	dup.track.Title = "song"
	fresh := q("unplayed", "A")
	fresh.track.Title = "Song"
	got := orderQueue([]queued{fresh, q("other", "B"), dup}, 24, now)
	require.Len(t, got, 2)
	require.Equal(t, "other", got[0].ID, "the song was played an hour ago, through its other entry")
	require.Equal(t, "unplayed", got[1].ID)
}

// similarSong is a similar song of an artist station crediting the artists.
func similarSong(id string, credits ...string) queued {
	it := q(id, strings.Join(credits, "; "))
	it.track.Similar = true
	for _, a := range credits {
		it.track.Artists = append(it.track.Artists, artists.Ref{ID: a, Name: a})
	}
	return it
}

func queueIDs(queue []QueueTrack) []string {
	out := make([]string, len(queue))
	for i, tr := range queue {
		out[i] = tr.ID
	}
	return out
}

func TestOrderArtistQueuePlaysTheArtistEverySecondSong(t *testing.T) {
	now := time.Date(2026, 12, 20, 12, 0, 0, 0, time.UTC)
	ago := func(it queued, d time.Duration) queued {
		at := now.Add(-d)
		it.lastPlayed = &at
		return it
	}
	day := 24 * time.Hour
	items := []queued{
		// The artist's songs take turns whatever their credit: the joint one
		// is not pulled forward to keep "Carl Cox" apart from itself.
		ago(q("own-today", "Carl Cox; Guest"), time.Hour),
		ago(q("own-month", "Carl Cox"), 30*day),
		q("own-never", "Carl Cox"),
		ago(similarSong("sim-today", "A"), 2*time.Hour),
		ago(similarSong("sim-earlier", "B"), 3*time.Hour),
		ago(similarSong("sim-week", "C"), 9*day),
		ago(similarSong("sim-month", "D"), 30*day),
		similarSong("sim-never", "E"),
	}
	require.Equal(t, []string{
		"own-never", "sim-never", "own-month", "sim-month", "own-today", "sim-week", "sim-earlier", "sim-today",
	}, queueIDs(orderArtistQueue(items, 24, now)))

	// Without similar songs, and with fewer of them than songs of the artist.
	require.Equal(t, []string{"own-never", "own-month", "own-today"}, queueIDs(orderArtistQueue(items[:3], 24, now)))
	require.Equal(t, []string{"own-never", "sim-today", "own-month", "own-today"}, queueIDs(orderArtistQueue(items[:4], 24, now)))
	require.Empty(t, orderArtistQueue(nil, 24, now))
}

func TestOrderArtistQueueKeepsSimilarArtistsApart(t *testing.T) {
	// Joint credits count for each artist: "X", "X; Y" and "Z; X" are all X.
	items := []queued{q("own", "Carl Cox"), similarSong("x1", "X"), similarSong("x2", "X", "Y"), similarSong("x3", "Z", "X")}
	for _, a := range []string{"a", "b", "c", "d", "e", "f"} {
		items = append(items, similarSong(a, strings.ToUpper(a)))
	}
	for range 50 {
		got := queueIDs(orderArtistQueue(items, 24, time.Now()))
		require.Len(t, got, len(items))
		last := -4
		for i, id := range got[1:] {
			if id[0] == 'x' {
				require.GreaterOrEqual(t, i-last, 4, got)
				last = i
			}
		}
	}
}

func TestOrderArtistQueueKeepsEveryEntry(t *testing.T) {
	a, b := q("a", "Carl Cox"), q("b", "Carl Cox")
	a.track.Title, b.track.Title = "Intro", "Intro" // on two releases, different lengths
	require.Len(t, orderArtistQueue([]queued{a, b}, 24, time.Now()), 2)
}

// An artist with more songs than fit on a page: the page after it starts
// with the songs that did not.
func TestOrderArtistQueueFillsPages(t *testing.T) {
	now := time.Date(2026, 12, 20, 12, 0, 0, 0, time.UTC)
	items := make([]queued, 0, 300)
	for i := range 150 {
		items = append(items, q(fmt.Sprintf("own-%d", i), "Carl Cox"), similarSong(fmt.Sprintf("sim-%d", i), fmt.Sprint(i)))
	}
	played := map[string]time.Time{}
	for page := range 3 {
		got := orderArtistQueue(items, 24, now)
		require.Len(t, got, QueuePageSize)
		var again []time.Time // when the artist's repeated songs last played
		for i, tr := range got {
			require.Equal(t, i, tr.Position)
			require.Equal(t, i%2 == 1, tr.Similar, "the artist plays every second song, page %d", page)
			if at, ok := played[tr.ID]; ok && !tr.Similar {
				again = append(again, at)
			} else if !ok {
				require.Empty(t, map[bool][]time.Time{false: again}[tr.Similar], "an unplayed song waits for no repeat")
			}
		}
		require.Len(t, again, []int{0, 50, 100}[page])
		require.True(t, slices.IsSortedFunc(again, time.Time.Compare), "least recent first")
		for _, tr := range got {
			now = now.Add(3 * time.Minute)
			played[tr.ID] = now
		}
		for i := range items {
			if at, ok := played[items[i].track.ID]; ok {
				items[i].lastPlayed = &at
			}
		}
	}
	require.Len(t, played, 300, "every song got its turn")
}

func playlistQueue(items []queued, now time.Time) []QueueTrack {
	return orderPlaylistQueue(playlistTurns(items, 24, now))
}

func TestOrderPlaylistQueueTakesTurns(t *testing.T) {
	now := time.Date(2026, 12, 20, 12, 0, 0, 0, time.UTC)
	items := []queued{
		playedAt("own-today", "A", now.Add(-time.Hour)), q("own-never", "B"), playedAt("own-month", "C", now.AddDate(0, -1, 0)),
		similarSong("sim-never", "D"),
	}
	month := playedAt("sim-month", "E", now.AddDate(0, -1, 0))
	month.track.Similar = true
	items = append(items, month)
	require.Equal(t, []string{"own-never", "sim-never", "own-month", "sim-month", "own-today"}, queueIDs(playlistQueue(items, now)))
	require.Equal(t, []string{"sim-never", "sim-month"}, queueIDs(playlistQueue(items[3:], now)), "every song of the playlist is banned")
	require.Empty(t, playlistQueue(nil, now))
}

// An artist is often both on the playlist and among the similar songs. They
// are kept apart over both, as far as that goes.
func TestOrderPlaylistQueueKeepsArtistsApart(t *testing.T) {
	var items []queued
	for i := range 12 {
		a := string(rune('A' + i))
		items = append(items, credited("own-"+a, a), similarSong("sim-"+a, a))
	}
	for range 50 {
		got := playlistQueue(items, time.Now())
		require.Len(t, got, 24)
		for i, tr := range got {
			require.Equal(t, i%2 == 1, tr.Similar)
			for j := max(0, i-artistGap); j < i && i < 16; j++ {
				require.False(t, strings.HasSuffix(got[j].ID, tr.ID[3:]), "%v", queueIDs(got))
			}
		}
	}

	// A playlist of one artist, whose songs are among the similar ones too.
	items = nil
	for i := range 20 {
		items = append(items, credited(fmt.Sprint("own-", i), "A"), similarSong(fmt.Sprint("sim-", i), []string{"A", "B", "C", "D"}[i%4]))
	}
	got := queueIDs(playlistQueue(items, time.Now()))
	slices.Sort(got)
	require.Len(t, slices.Compact(got), 40, "every song once")
}

// A long playlist: each page goes on with the songs that had no turn yet.
func TestOrderPlaylistQueueFillsPages(t *testing.T) {
	now := time.Date(2026, 12, 20, 12, 0, 0, 0, time.UTC)
	items := make([]queued, 0, 5000)
	for i := range 4500 {
		items = append(items, credited(fmt.Sprint("own-", i), fmt.Sprint(i%700)))
	}
	// Five pages play 500 of these. The last one chooses from the next 200 by
	// turn, and with fewer unheard ones left than that it could play one again to
	// keep an artist apart.
	for i := range 600 {
		items = append(items, similarSong(fmt.Sprint("sim-", i), fmt.Sprint(i%90)))
	}
	heard := map[string]bool{}
	for page := range 5 {
		began := time.Now()
		got := playlistQueue(items, now)
		require.Less(t, time.Since(began), time.Second)
		require.Len(t, got, QueuePageSize)
		for i, tr := range got {
			require.Equal(t, i, tr.Position)
			require.Equal(t, i%2 == 1, tr.Similar)
			require.False(t, heard[tr.ID], "page %d", page)
			heard[tr.ID] = true
			now = now.Add(3 * time.Minute)
		}
		at := now
		for i := range items {
			if heard[items[i].track.ID] && items[i].lastPlayed == nil {
				items[i].lastPlayed = &at
			}
		}
	}
}
