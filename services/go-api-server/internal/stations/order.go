package stations

import (
	"cmp"
	"math/rand/v2"
	"slices"
	"sort"
	"strings"
	"time"
)

// artistGap is how many other tracks must play before an artist repeats,
// when the pool allows it.
const artistGap = 3

// spreadArtists reorders items so the same artist does not play twice
// within gap tracks, keeping the given order as far as it can. At each
// position it takes the first remaining track whose artist is not among
// the last gap artists, except that an artist with just enough slots
// left to keep its spacing goes first. When no track qualifies (e.g. a
// one-artist pool) it takes the first remaining track. A track's whole
// artist text is its artist.
func spreadArtists(items []queued, gap int) []queued {
	return spread(nil, items, gap, 0, func(t QueueTrack) []string {
		if a := artistKey(t); a != "" {
			return []string{a}
		}
		return nil
	})
}

// spreadCredits is spreadArtists by the artists each track credits, so "A"
// and "A; B" are kept apart too. A track whose credit names nobody counts by
// its artist text.
func spreadCredits(items []queued, gap int) []queued {
	return spread(nil, items, gap, 0, creditsOf)
}

// creditsOf are the artists a track counts by in spreadCredits.
func creditsOf(t QueueTrack) []string {
	if len(t.Artists) == 0 {
		if a := artistKey(t); a != "" {
			return []string{a}
		}
	}
	ids := make([]string, len(t.Artists))
	for i, a := range t.Artists {
		ids[i] = a.ID
	}
	return ids
}

// spreadEvenly is spreadCredits for songs that play after those with the
// artists in before, of which the first n matter. Where artists cannot be kept
// artistGap songs apart, it keeps them all as far apart as it can, instead of
// letting an artist's songs pile up at the end.
//
// Several artists with as many songs as fit need their first place a little
// earlier than one alone, hence the tries.
func spreadEvenly(before [][]string, items []queued, n int) []queued {
	for gap := artistGap; gap > 0; gap-- {
		for early := range 2 * (artistGap + 1) {
			if out := spread(before, items, gap, early, creditsOf); apart(before, out[:min(n, len(out))], gap) {
				return out
			}
		}
	}
	return items
}

// apart reports whether every artist has gap other songs between two of theirs.
func apart(before [][]string, items []queued, gap int) bool {
	line := slices.Clone(before)
	for _, it := range items {
		names := creditsOf(it.track)
		if playedRecently(line[max(0, len(line)-gap):], names) {
			return false
		}
		line = append(line, names)
	}
	return true
}

// spread is spreadArtists with artistsOf telling a track's artists, after
// tracks with the artists in before. An artist whose songs only just fit goes
// first, early slots before they have to.
func spread(before [][]string, items []queued, gap, early int, artistsOf func(QueueTrack) []string) []queued {
	out := make([]queued, 0, len(items))
	rest := append([]queued(nil), items...)
	remaining := map[string]int{}
	for _, it := range rest {
		for _, a := range artistsOf(it.track) {
			remaining[a]++
		}
	}
	recent := slices.Clone(before[max(0, len(before)-gap):])
	for len(rest) > 0 {
		pick, found := 0, false
		for i, it := range rest {
			names := artistsOf(it.track)
			if playedRecently(recent, names) {
				continue
			}
			// c tracks spaced gap apart need (c-1)*(gap+1)+1 slots.
			if slices.ContainsFunc(names, func(a string) bool { return (remaining[a]-1)*(gap+1)+1+early >= len(rest) }) {
				pick, found = i, true
				break
			}
			if !found {
				pick, found = i, true
			}
		}
		it := rest[pick]
		rest = append(rest[:pick], rest[pick+1:]...)
		out = append(out, it)
		if names := artistsOf(it.track); len(names) > 0 {
			for _, a := range names {
				remaining[a]--
			}
			recent = append(recent, names)
			if len(recent) > gap {
				recent = recent[1:]
			}
		}
	}
	return out
}

func artistKey(t QueueTrack) string {
	if t.Artist == nil {
		return ""
	}
	return strings.ToLower(strings.TrimSpace(*t.Artist))
}

// playedRecently reports whether one of the recent tracks has one of the
// artists.
func playedRecently(recent [][]string, names []string) bool {
	for _, r := range recent {
		for _, a := range names {
			if slices.Contains(r, a) {
				return true
			}
		}
	}
	return false
}

// playedAgeGroup is the width of the age groups orderQueue shuffles within.
const playedAgeGroup = 7 * 24 * time.Hour

// orderQueue dedupes by title+artist, then orders songs so every one gets a
// turn: never played on this station first, then played longest ago, then
// (after everything else) those played within recentHours, least recent
// first. Never-played songs and each week-wide age group are shuffled, so
// repeat listens still vary. It then spaces out artists and truncates to a page.
func orderQueue(items []queued, recentHours int, now time.Time) []QueueTrack {
	// Two entries with one title+artist play as one: it counts as played
	// when either was, so the other cannot bring it back early.
	first := make(map[string]int, len(items))
	unique := make([]queued, 0, len(items))
	for _, it := range items {
		artist := ""
		if it.track.Artist != nil {
			artist = *it.track.Artist
		}
		key := strings.ToLower(strings.TrimSpace(it.track.Title) + "|" + strings.TrimSpace(artist))
		if i, seen := first[key]; seen {
			if p := it.lastPlayed; p != nil && (unique[i].lastPlayed == nil || p.After(*unique[i].lastPlayed)) {
				unique[i].lastPlayed = p
			}
			continue
		}
		first[key] = len(unique)
		unique = append(unique, it)
	}
	return queuePage(spreadArtists(byTurn(unique, recentHours, now), artistGap))
}

// orderArtistQueue orders an artist station: it starts with the artist, who
// then plays every second song until their songs run out. The artist's songs
// and the similar ones each take turns as in orderQueue, and the similar
// songs keep their artists apart among themselves. It drops no entry with the
// title and artist of another: the station plays every song that credits the
// artist, and as many as it counts.
func orderArtistQueue(items []queued, recentHours int, now time.Time) []QueueTrack {
	own, similar := splitSimilar(items)
	own = byTurn(own, recentHours, now)
	similar = spreadCredits(byTurn(similar, recentHours, now), artistGap)

	ordered := make([]queued, 0, len(items))
	for len(own) > 0 && len(similar) > 0 {
		ordered = append(ordered, own[0], similar[0])
		own, similar = own[1:], similar[1:]
	}
	return queuePage(append(append(ordered, own...), similar...))
}

func splitSimilar(items []queued) (own, similar []queued) {
	for _, it := range items {
		if it.track.Similar {
			similar = append(similar, it)
		} else {
			own = append(own, it)
		}
	}
	return own, similar
}

// playlistTurns returns the songs of a playlist station that can be on the next
// page, those of the playlist and the similar ones each by turn.
func playlistTurns(items []queued, recentHours int, now time.Time) (own, similar []queued) {
	own, similar = splitSimilar(items)
	page := func(list []queued) []queued {
		list = byTurn(list, recentHours, now)
		return list[:min(len(list), QueuePageSize)]
	}
	return page(own), page(similar)
}

// orderPlaylistQueue orders a playlist station, given what playlistTurns
// returns with the credited artists: a song of the playlist and a similar one
// in turns, starting with the playlist, until one of them runs out.
//
// Unlike an artist station's, the two sorts have artists in common. So the
// playlist's songs are spread out first, and in between goes the first similar
// song whose artists are not among the artistGap songs before or after it, or
// failing that among fewer.
func orderPlaylistQueue(own, similar []queued) []QueueTrack {
	own, similar = spreadEvenly(nil, own, len(own)), spreadEvenly(nil, similar, len(similar))
	line := make([]queued, min(len(own)+len(similar), QueuePageSize))
	names := make([][]string, len(line)) // the artists of each song in line
	// The i-th song of its sort goes here. Behind the last turn come the songs
	// of the sort that is left.
	turns := min(len(own), len(similar))
	place := func(i, second int) int {
		if i < turns {
			return 2*i + second
		}
		return i + turns
	}
	for i, it := range own {
		if at := place(i, 0); at < len(line) {
			line[at], names[at] = it, creditsOf(it.track)
		}
	}
	credits := make([][]string, len(similar))
	for i, it := range similar {
		credits[i] = creditsOf(it.track)
	}
	for i := range len(similar) {
		at := place(i, 1)
		if at >= len(line) {
			break
		}
		pick := 0
		for gap := artistGap; gap > 0; gap-- {
			near := names[max(0, at-gap):min(len(line), at+gap+1)]
			if j := slices.IndexFunc(credits, func(c []string) bool { return !playedRecently(near, c) }); j >= 0 {
				pick = j
				break
			}
		}
		line[at], names[at] = similar[pick], credits[pick]
		similar, credits = slices.Delete(similar, pick, pick+1), slices.Delete(credits, pick, pick+1)
	}
	return queuePage(line)
}

// orderSongQueue orders a song station. The song opens it when it is started.
// The rest follows by turn: first what the user has not heard on it, the
// nearest to the song first (place), and then as in orderQueue. goesOn is
// whether the station was the last thing the user heard, just now.
//
// Clients ask for the queue in the same way to start a station and to go on
// with it. It goes on when also half of its songs were heard since its own
// song: a client asks for more near the end of a page. Then the song takes
// its turn like the others. A user who starts the station again before that
// hears the song first; and a client that only went on, because the user had
// skipped most songs, leaves it out as one of the last it played.
func orderSongQueue(items []queued, song string, place map[string]int, goesOn bool, recentHours int, now time.Time) []QueueTrack {
	cutoff := now.Add(-time.Duration(recentHours) * time.Hour)
	recent := func(it queued) bool { return it.lastPlayed != nil && !it.lastPlayed.Before(cutoff) }
	items = slices.Clone(items)
	first := slices.IndexFunc(items, func(it queued) bool { return it.track.ID == song })
	if first >= 0 {
		since, earliest := 0, now
		for _, it := range items {
			if recent(it) {
				if it.lastPlayed.Before(earliest) {
					earliest = *it.lastPlayed
				}
				if !recent(items[first]) || it.lastPlayed.After(*items[first].lastPlayed) {
					since++
				}
			}
		}
		if !goesOn || since*2 < len(items)-1 {
			opening := items[first]
			rest := songsByTurn(slices.Delete(items, first, first+1), place, recentHours, now)
			return queuePage(append([]queued{opening}, spreadEvenly([][]string{creditsOf(opening.track)}, rest, len(rest))...))
		}
		// It opened the station and was skipped before that counts as a play.
		if !recent(items[first]) {
			items[first].lastPlayed = &earliest
		}
	}
	return queuePage(spreadEvenly(nil, songsByTurn(items, place, recentHours, now), len(items)))
}

// orderDailyQueue orders a daily station: first what the user has not heard on
// it since it was made, in its own order (place), and then the rest, the song
// from longest ago first. The order was made to keep artists apart, so the
// songs are only moved when some are gone and that no longer holds.
func orderDailyQueue(items []queued, place map[string]int, recentHours int, now time.Time) []QueueTrack {
	items = songsByTurn(items, place, recentHours, now)
	if firstClash(items, artistGap) >= 0 {
		items = spreadEvenly(nil, items, len(items))
	}
	return queuePage(items)
}

// songsByTurn is byTurn with the songs the user has not heard by their place.
func songsByTurn(items []queued, place map[string]int, recentHours int, now time.Time) []queued {
	var never, heard []queued
	for _, it := range items {
		if it.lastPlayed == nil {
			never = append(never, it)
		} else {
			heard = append(heard, it)
		}
	}
	slices.SortFunc(never, func(a, b queued) int { return cmp.Compare(place[a.track.ID], place[b.track.ID]) })
	return append(never, byTurn(heard, recentHours, now)...)
}

// byTurn orders songs by whose turn it is, as orderQueue describes.
func byTurn(items []queued, recentHours int, now time.Time) []queued {
	cutoff := now.Add(-time.Duration(recentHours) * time.Hour)
	var never, recent []queued
	played := map[int64][]queued{}
	for _, it := range items {
		switch {
		case it.lastPlayed == nil:
			never = append(never, it)
		case it.lastPlayed.Before(cutoff):
			age := int64(now.Sub(*it.lastPlayed) / playedAgeGroup)
			played[age] = append(played[age], it)
		default:
			recent = append(recent, it)
		}
	}
	shuffle := func(list []queued) {
		rand.Shuffle(len(list), func(i, j int) { list[i], list[j] = list[j], list[i] })
	}
	shuffle(never)
	ages := make([]int64, 0, len(played))
	for age := range played {
		ages = append(ages, age)
	}
	sort.Slice(ages, func(i, j int) bool { return ages[i] > ages[j] })
	fresh := never
	for _, age := range ages {
		shuffle(played[age])
		fresh = append(fresh, played[age]...)
	}
	sort.SliceStable(recent, func(i, j int) bool { return recent[i].lastPlayed.Before(*recent[j].lastPlayed) })
	return append(fresh, recent...)
}

// queuePage numbers the first QueuePageSize songs.
func queuePage(ordered []queued) []QueueTrack {
	if len(ordered) > QueuePageSize {
		ordered = ordered[:QueuePageSize]
	}
	queue := make([]QueueTrack, len(ordered))
	for i, it := range ordered {
		queue[i] = it.track
		queue[i].Position = i
	}
	return queue
}
