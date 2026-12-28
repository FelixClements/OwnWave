package stations

import (
	"fmt"
	"slices"
	"testing"
	"time"

	"github.com/stretchr/testify/require"

	"ownwave/api/internal/artists"
)

// A day starts at 4 in the morning where the listeners are, also on the days
// that have 23 or 25 hours.
func TestDayOf(t *testing.T) {
	paris, err := time.LoadLocation("Europe/Paris")
	require.NoError(t, err)
	utc := func(s string) time.Time {
		at, err := time.Parse("2006-01-02 15:04", s)
		require.NoError(t, err)
		return at
	}
	for _, tc := range []struct {
		zone     *time.Location
		now, day string
		start    string
	}{
		{nil, "2026-06-10 03:59", "2026-06-09", "2026-06-09 04:00"},
		{nil, "2026-06-10 04:00", "2026-06-10", "2026-06-10 04:00"},
		{nil, "2026-06-10 23:59", "2026-06-10", "2026-06-10 04:00"},
		{paris, "2026-06-10 01:59", "2026-06-09", "2026-06-09 02:00"},
		{paris, "2026-06-10 02:00", "2026-06-10", "2026-06-10 02:00"},
		{paris, "2026-06-09 23:00", "2026-06-09", "2026-06-09 02:00"}, // 1 at night
		{paris, "2026-03-29 02:00", "2026-03-29", "2026-03-29 02:00"}, // summer time began
		{paris, "2026-03-29 01:59", "2026-03-28", "2026-03-28 03:00"},
		{paris, "2026-10-25 02:59", "2026-10-24", "2026-10-24 02:00"}, // it ended
		{paris, "2026-10-25 03:00", "2026-10-25", "2026-10-25 03:00"},
	} {
		s := NewService(nil, WithTimeZone(tc.zone))
		got := s.dayOf(utc(tc.now))
		require.Equal(t, tc.day, got.Format(time.DateOnly), tc.now)
		require.True(t, got.Equal(utc(tc.start)), "%s: %s", tc.now, got)
	}
}

func TestCoverMaxAge(t *testing.T) {
	s := NewService(nil)
	now := time.Date(2026, 6, 10, 23, 0, 0, 0, time.UTC)
	mix := func(date string) Station { return Station{MadeForYou: &MadeForYou{Date: date}} }
	require.Equal(t, 24*time.Hour, s.CoverMaxAge(Station{}, now))
	require.Equal(t, 5*time.Hour, s.CoverMaxAge(mix("2026-06-10"), now), "until the next ones are made")
	require.Equal(t, time.Minute, s.CoverMaxAge(mix("2026-06-09"), now), "they can come at any moment")
}

func TestTakeTurns(t *testing.T) {
	list := func(prefix string, n int) []string {
		out := []string{}
		for i := range n {
			out = append(out, fmt.Sprint(prefix, i))
		}
		return out
	}
	require.Equal(t, []string{"l0", "l1", "n0", "l2", "n1"}, takeTurns(list("l", 3), list("n", 2)))
	for _, n := range [][2]int{{30, 20}, {50, 0}, {0, 3}, {0, 0}, {13, 8}, {40, 1}, {2, 2}} {
		liked, fresh := list("l", n[0]), list("n", n[1])
		got := takeTurns(liked, fresh)
		require.Len(t, got, n[0]+n[1])
		// Each keeps its own order.
		require.Equal(t, liked, slices.DeleteFunc(slices.Clone(got), func(id string) bool { return id[0] == 'n' }))
		require.Equal(t, fresh, slices.DeleteFunc(slices.Clone(got), func(id string) bool { return id[0] == 'l' }))
	}
}

// infosOf has songs that are named after their artists: "ab1" is by a and b.
func infosOf(songs []string) *songInfos {
	s := newSongInfos(nil)
	for _, id := range songs {
		info := songInfo{}
		for _, r := range id {
			if r >= 'a' && r <= 'z' {
				info.artists = append(info.artists, string(r))
			}
		}
		s.of[id] = info
	}
	return s
}

func TestApart(t *testing.T) {
	for name, tc := range map[string]struct {
		songs []string
		want  int
	}{
		"apart already":           {[]string{"a1", "b1", "c1", "d1", "a2"}, 5},
		"can be put apart":        {[]string{"a1", "a2", "b1", "c1", "d1", "e1", "f1"}, 7},
		"some must go":            {[]string{"a1", "a2", "a3", "b1", "c1", "d1"}, 5},
		"a joint credit is both":  {[]string{"ab1", "a1", "b1", "c1", "d1"}, 3},
		"by one artist":           {[]string{"a1", "a2", "a3"}, 1},
		"none":                    {nil, 0},
		"by three artists in all": {[]string{"a1", "b1", "c1", "a2", "b2", "c2"}, 3},
	} {
		got := infosOf(tc.songs).apart(tc.songs)
		require.Len(t, got, tc.want, "%s: %v", name, got)
		line := make([]queued, len(got))
		for i, id := range got {
			line[i] = q(id, "")
			for _, a := range infosOf(got).of[id].artists {
				line[i].track.Artists = append(line[i].track.Artists, artists.Ref{ID: a})
			}
		}
		require.Equal(t, -1, firstClash(line, artistGap), "%s: %v", name, got)
	}
	in := []string{"a1", "b1", "c1", "d1", "a2"}
	require.Equal(t, in, infosOf(in).apart(in), "an order that is right stays")
}

// The songs of a daily station play in its order. When some are gone and an
// artist would come too soon, songs move, and none is lost.
func TestOrderDailyQueue(t *testing.T) {
	now := time.Date(2026, 6, 10, 12, 0, 0, 0, time.UTC)
	place := map[string]int{"a": 1, "b": 2, "c": 3, "d": 4, "e": 5, "f": 6}
	song := func(id, artist string, heard time.Duration) queued {
		it := q(id, artist)
		if heard > 0 {
			at := now.Add(-heard)
			it.lastPlayed = &at
		}
		return it
	}
	got := orderDailyQueue([]queued{song("c", "3", 0), song("a", "1", time.Hour), song("e", "5", 0), song("b", "2", 2*time.Hour), song("d", "4", 0)}, place, 24, now)
	require.Equal(t, []string{"c", "d", "e", "b", "a"}, queueIDs(got))

	got = orderDailyQueue([]queued{song("a", "1", 0), song("c", "1", 0), song("d", "4", 0), song("e", "5", 0), song("f", "6", 0)}, place, 24, now)
	require.Equal(t, "a", got[0].ID)
	require.Equal(t, "c", got[4].ID)
}
