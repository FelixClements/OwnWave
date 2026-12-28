package stations

import (
	"fmt"
	"math/rand/v2"
	"slices"
	"testing"
	"time"

	"github.com/stretchr/testify/require"

	"ownwave/api/internal/artists"
	"ownwave/api/internal/playlists"
)

func TestWalkRanksARound(t *testing.T) {
	lists := &neighbourLists{of: map[string][]near{
		"song": {{"a", 0.9}, {"b", 0.8}, {"c", 0.8}},
		"a":    {{"song", 0.9}, {"close", 0.95}, {"b", 0.9}, {"twice", 0.9}},
		"b":    {{"twice", 0.7}, {"far", 0.75}, {"tie-2", 0.7}, {"tie-1", 0.7}},
		"c":    {{"far", 0.75}},
		"far":  {{"further", 0.99}, {"a", 0.9}},
	}}
	w := newWalk("song")
	w.step(lists)
	require.Equal(t, []string{"a", "b", "c"}, w.found)
	w.step(lists)
	// close 0.855; twice 0.81 + 0.01 for b, not below its best way; far 0.6 + 0.01.
	require.Equal(t, []string{"a", "b", "c", "close", "twice", "far", "tie-1", "tie-2"}, w.found)
	w.step(lists)
	require.Equal(t, "further", w.found[8])
	w.step(lists)
	require.Len(t, w.found, 9)
	require.Empty(t, w.leads)
}

// However many songs lead to a song, it stays behind one that is closer by
// more than 0.05.
func TestWalkPutsNothingBeforeACloserSong(t *testing.T) {
	lists := &neighbourLists{of: map[string][]near{"song": {}}}
	for i := range 20 {
		id := fmt.Sprintf("lead-%02d", i)
		lists.of["song"] = append(lists.of["song"], near{id, 1})
		lists.of[id] = []near{{"often", 0.8}}
	}
	lists.of["lead-00"] = append(lists.of["lead-00"], near{"closer", 0.86}, near{"close", 0.84})
	w := newWalk("song")
	w.step(lists)
	w.step(lists)
	require.Equal(t, []string{"closer", "often", "close"}, w.found[20:])
}

func TestChoose(t *testing.T) {
	infos := &songInfos{of: map[string]songInfo{}}
	add := func(id, title string, by ...string) string {
		infos.of[id] = songInfo{name: playlists.NameSong(title, by[0]), artists: by}
		return id
	}
	song := add("song", "Song", "a")
	from := []string{
		add("edit", "Song (Extended Mix)", "a"), add("live", "Song (Live)", "a"), "deleted",
		add("live-again", "Song - Live", "a"), add("cover", "Song", "b"), add("same", "Song - Radio Edit", "b"),
	}
	require.Equal(t, []string{"live", "cover"}, infos.choose(from, 50, playlists.SongNames{}, song))

	// 11 songs with it: an artist has three of them at most, also as a guest.
	from = nil
	for i := range 8 {
		from = append(from, add(fmt.Sprint("a", i), fmt.Sprint("A ", i), fmt.Sprint("x", i), "a"))
	}
	for i := range 20 {
		from = append(from, add(fmt.Sprint("b", i), fmt.Sprint("B ", i), fmt.Sprint("y", i)))
	}
	got := infos.choose(from, 10, playlists.SongNames{}, song)
	require.Equal(t, append(slices.Clone(from[:2]), from[8:16]...), got)
}

func credited(id string, by ...string) queued {
	it := queued{track: QueueTrack{ID: id}}
	for _, a := range by {
		it.track.Artists = append(it.track.Artists, artists.Ref{ID: a, Name: a})
	}
	return it
}

func TestSpreadEvenly(t *testing.T) {
	// After a song by a, their next one waits.
	before := [][]string{{"z"}, {"a"}}
	items := []queued{credited("1", "a"), credited("2", "b", "a"), credited("3", "c"), credited("4", "d"), credited("5", "e"), credited("6", "f"), credited("7", "g"), credited("8", "h")}
	got := spreadEvenly(before, items, 10)
	require.True(t, apart(before, got, 3), ids(got))
	require.Equal(t, []string{"3", "4", "5", "1"}, ids(got)[:4])

	// Half of the songs are by one artist: every second one.
	items = nil
	for i := range 5 {
		items = append(items, credited(fmt.Sprint("a", i), "a"), credited(fmt.Sprint("o", i), fmt.Sprint(i)))
	}
	got = spreadEvenly(nil, items, 10)
	require.True(t, apart(nil, got, 1), ids(got))
	require.Len(t, got, 10)

	// Three artists with a third of the songs each, which one after the other
	// would not fit.
	items = nil
	for _, a := range []string{"a", "b", "c"} {
		for i := range 5 {
			items = append(items, credited(fmt.Sprint(a, i), a))
		}
	}
	for i := range 4 {
		items = append(items, credited(fmt.Sprint("o", i), fmt.Sprint(i)))
	}
	got = spreadEvenly(nil, items, len(items))
	require.True(t, apart(nil, got, 3), ids(got))

	// Five other songs are enough when only the first six matter.
	items = nil
	for i := range 5 {
		items = append(items, credited(fmt.Sprint("a", i), "a"), credited(fmt.Sprint("o", i), fmt.Sprint(i)))
	}
	items = append(items, credited("p", "p"))
	require.False(t, apart(nil, spreadEvenly(nil, items, 11), 3))
	require.True(t, apart(nil, spreadEvenly(nil, items, 6)[:6], 3))

	// All of them.
	require.Equal(t, []string{"1", "2"}, ids(spreadEvenly(before, []queued{credited("1", "a"), credited("2", "a")}, 2)))
	require.Empty(t, spreadEvenly(nil, nil, 2))

	// Songs without an artist are nobody's.
	require.Equal(t, []string{"1", "2"}, ids(spreadEvenly(nil, []queued{credited("1"), credited("2")}, 2)))
}

func TestOrderSongQueue(t *testing.T) {
	now := time.Now()
	place := map[string]int{"song": 0}
	base := []queued{credited("song", "s")}
	for i := range 10 {
		id := fmt.Sprint("n", i)
		place[id] = i + 1
		base = append(base, credited(id, id))
	}
	// heard is the queue after these songs were heard, so many minutes ago.
	heard := func(goesOn bool, minutes map[string]int) []string {
		items := slices.Clone(base)
		rand.Shuffle(len(items), func(i, j int) { items[i], items[j] = items[j], items[i] })
		for i := range items {
			if m, ok := minutes[items[i].track.ID]; ok {
				at := now.Add(-time.Duration(m) * time.Minute)
				items[i].lastPlayed = &at
			}
		}
		var out []string
		for i, q := range orderSongQueue(items, "song", place, goesOn, 24, now) {
			require.Equal(t, i, q.Position)
			out = append(out, q.ID)
		}
		require.Len(t, out, len(items))
		return out
	}
	inOrder := []string{"song", "n0", "n1", "n2", "n3", "n4", "n5", "n6", "n7", "n8", "n9"}
	require.Equal(t, inOrder, heard(false, nil))
	require.Equal(t, inOrder, heard(true, nil))

	const day = 24 * 60
	old := map[string]int{"song": 9 * day, "n1": 2 * day, "n2": 10 * day}
	require.Equal(t, []string{"song", "n0", "n3", "n4", "n5", "n6", "n7", "n8", "n9", "n2", "n1"}, heard(false, old))

	// Four songs after its own: whoever asks starts it again.
	few := map[string]int{"song": 15, "n0": 12, "n1": 9, "n2": 6, "n3": 3}
	require.Equal(t, []string{"song", "n4", "n5", "n6", "n7", "n8", "n9", "n0", "n1", "n2", "n3"}, heard(true, few))
	// Five: it goes on, and the song waits until those before it were heard.
	few["n4"] = 1
	require.Equal(t, []string{"n5", "n6", "n7", "n8", "n9", "song", "n0", "n1", "n2", "n3", "n4"}, heard(true, few))
	require.Equal(t, "song", heard(false, few)[0], "after something else it starts")
	// Skipped at the start, it was not reported. Its turn is as if it was.
	delete(few, "song")
	require.Equal(t, []string{"n5", "n6", "n7", "n8", "n9"}, heard(true, few)[:5])
	require.Less(t, slices.Index(heard(true, few), "song"), 7)

	// Without its song, it is the others by turn.
	base = base[1:]
	require.Equal(t, inOrder[1:], heard(false, nil))
	require.Equal(t, []string{"n5", "n6", "n7", "n8", "n9", "n0", "n1", "n2", "n3", "n4"}, heard(true, few))
}
