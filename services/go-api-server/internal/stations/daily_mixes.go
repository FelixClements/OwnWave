package stations

import (
	"cmp"
	"context"
	"crypto/sha256"
	"encoding/binary"
	"maps"
	"math/rand/v2"
	"slices"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"

	"ownwave/api/internal/artists"
	"ownwave/api/internal/playlists"
)

// A daily mix has songs of one genre: some the user likes (see liking), and
// some like those that they have not heard on OwnWave.
const (
	mixSongs = 50
	mixNew   = 20
	// maxMixes is how many mixes a user has, of the genres they like most.
	maxMixes = 6
	// mixNeeds is how many songs of a genre the user must like for a mix, and
	// mixKeeps how many for one that is there already, so that a genre near the
	// limit does not come and go.
	mixNeeds = 15
	mixKeeps = 12
	// mixByArtist is how many songs of a mix an artist has at most. With every
	// fourth, the most there can be, a mix would be about one artist.
	mixByArtist = 5
	// minMixSongs is the least a mix has. With fewer it would repeat soon.
	minMixSongs = 10

	mixName = " daily mix"
)

// mixMaker makes one user's mixes of one day.
type mixMaker struct {
	q      querier
	userID string
	day    time.Time
	liking liking
	lists  *neighbourLists
	infos  *songInfos
	// names are those of the songs that are on a mix of the day, so that no
	// other edit of one comes on another mix.
	names playlists.SongNames
	// hidden are the songs the user hid on the station or the mix of a genre.
	hidden map[string]map[string]bool
	// before are the mixes there were, by genre.
	before map[string]mixBefore
}

type mixBefore struct {
	songs  map[string]bool
	active bool
}

// likedGenre is a genre with the songs of it that a user likes.
type likedGenre struct {
	id, name string
	songs    []string
	points   float64
}

// dailyMixes chooses the user's mixes for the day, the genre they like most
// first. The same day gives the same mixes as long as the plays, the feedback
// and the library are the same.
func dailyMixes(ctx context.Context, q querier, userID string, day time.Time) ([]dailyStation, error) {
	m := &mixMaker{q: q, userID: userID, day: day, lists: newNeighbourLists(q), infos: newSongInfos(q), names: playlists.SongNames{}}
	var err error
	if m.liking, err = likingOf(ctx, q, userID, day); err != nil {
		return nil, err
	}
	liked := m.liking.liked()
	if len(liked) < mixKeeps {
		return nil, nil
	}
	if err := m.readBefore(ctx); err != nil {
		return nil, err
	}
	genres, err := m.likedGenres(ctx, liked)
	if err != nil {
		return nil, err
	}
	out := []dailyStation{}
	for _, g := range genres {
		if len(out) == maxMixes {
			break
		}
		songs, err := m.mix(ctx, g)
		if err != nil {
			return nil, err
		}
		if len(songs) > 0 {
			name := strings.TrimSpace(string([]rune(g.name)[:min(len([]rune(g.name)), maxNameLen-len(mixName))])) + mixName
			out = append(out, dailyStation{sort: dailyMix, genre: g.id, name: name, songs: songs})
		}
	}
	return out, nil
}

// readBefore reads the mixes there are and what the user hid on them, and on
// the genre stations: a song that does not belong on Techno does not belong on
// its mix.
func (m *mixMaker) readBefore(ctx context.Context) error {
	m.before, m.hidden = map[string]mixBefore{}, map[string]map[string]bool{}
	rows, err := m.q.Query(ctx, `
		SELECT daily_genre, daily_active, daily_songs::text[] FROM stations WHERE user_id = $1::uuid AND daily = $2
	`, m.userID, dailyMix)
	if err != nil {
		return err
	}
	var genre, song string
	var active bool
	var songs []string
	if _, err := pgx.ForEachRow(rows, []any{&genre, &active, &songs}, func() error {
		m.before[genre] = mixBefore{songs: setOf(songs), active: active}
		return nil
	}); err != nil {
		return err
	}
	rows, err = m.q.Query(ctx, `
		SELECT COALESCE(s.auto_genre, s.daily_genre), so.song_id::text
		FROM station_hidden_tracks h JOIN stations s ON s.id = h.station_id JOIN songs so ON so.track_id = h.track_id
		WHERE h.user_id = $1::uuid AND (s.auto_genre IS NOT NULL OR s.daily = $2)
	`, m.userID, dailyMix)
	if err != nil {
		return err
	}
	_, err = pgx.ForEachRow(rows, []any{&genre, &song}, func() error {
		if m.hidden[genre] == nil {
			m.hidden[genre] = map[string]bool{}
		}
		m.hidden[genre][song] = true
		return nil
	})
	return err
}

func setOf(ids []string) map[string]bool {
	set := make(map[string]bool, len(ids))
	for _, id := range ids {
		set[id] = true
	}
	return set
}

// likedGenres groups the songs by their genre and returns the genres with
// enough of them, the one the user likes most first. A song nobody is sure
// about has no genre.
func (m *mixMaker) likedGenres(ctx context.Context, liked []string) ([]likedGenre, error) {
	rows, err := m.q.Query(ctx, `
		SELECT g.genre, c.name, g.track_id::text
		FROM track_station_genres g JOIN `+catalogSQL+` c ON c.id = g.genre AND c.kind = '`+CatalogGenre+`'
		WHERE g.is_primary AND g.track_id = ANY($1::uuid[]) ORDER BY g.genre, g.track_id
	`, liked)
	if err != nil {
		return nil, err
	}
	var all []likedGenre
	var id, name, song string
	if _, err := pgx.ForEachRow(rows, []any{&id, &name, &song}, func() error {
		if m.hidden[id][song] {
			return nil
		}
		if len(all) == 0 || all[len(all)-1].id != id {
			all = append(all, likedGenre{id: id, name: name})
		}
		g := &all[len(all)-1]
		g.songs, g.points = append(g.songs, song), g.points+m.liking.points[song]
		return nil
	}); err != nil {
		return nil, err
	}
	all = slices.DeleteFunc(all, func(g likedGenre) bool {
		needs := mixNeeds
		if m.before[g.id].active {
			needs = mixKeeps
		}
		return len(g.songs) < needs
	})
	slices.SortStableFunc(all, func(a, b likedGenre) int { return cmp.Compare(b.points, a.points) })
	return all, nil
}

// mix chooses the songs of a genre's mix, in the order they play. It returns
// none when there are too few for one.
//
// At most two in three of the songs the user likes are on it, so that others
// have their turn the next day, and it has at most two new songs for three
// that they like. When there are fewer new songs, more they like take their
// place, as far as the first rule allows.
func (m *mixMaker) mix(ctx context.Context, g likedGenre) ([]string, error) {
	if err := m.infos.load(ctx, g.songs); err != nil {
		return nil, err
	}
	names := maps.Clone(m.names)
	order := m.drawn(g)
	most := max((2*len(g.songs)+2)/3, minMixSongs)
	liked := m.infos.chooseWith(mixByArtist, order, min(mixSongs-mixNew, most), names)
	fresh, err := m.newSongs(ctx, g.id, liked, min(mixNew, len(liked)*mixNew/(mixSongs-mixNew)), names)
	if err != nil {
		return nil, err
	}
	for _, id := range fresh {
		names.Add(m.infos.of[id].name)
	}
	if more := min(mixSongs-len(liked)-len(fresh), most-len(liked)); more > 0 {
		rest := slices.DeleteFunc(order, func(id string) bool { return slices.Contains(liked, id) })
		liked = append(liked, m.infos.chooseWith(mixByArtist, rest, more, names, append(slices.Clone(liked), fresh...)...)...)
	}
	songs := m.infos.apart(takeTurns(liked, fresh))
	if len(songs) < minMixSongs {
		return nil, nil
	}
	m.names = names
	return songs, nil
}

// drawn returns the songs the user likes in an order drawn for the day: one
// they like twice as much is twice as likely to come before another. The songs
// of the mix before come last.
func (m *mixMaker) drawn(g likedGenre) []string {
	seed := sha256.Sum256([]byte(m.userID + "|" + g.id + "|" + m.day.Format(time.DateOnly)))
	random := rand.New(rand.NewPCG(binary.BigEndian.Uint64(seed[:8]), binary.BigEndian.Uint64(seed[8:16])))
	key := make(map[string]float64, len(g.songs))
	for _, id := range g.songs { // sorted, so the same each time
		key[id] = random.ExpFloat64() / m.liking.points[id]
	}
	order := slices.Clone(g.songs)
	slices.SortStableFunc(order, func(a, b string) int { return cmp.Compare(key[a], key[b]) })
	return m.rested(g.id, order)
}

// rested moves the songs of the genre's mix before to the end.
func (m *mixMaker) rested(genre string, songs []string) []string {
	before := m.before[genre].songs
	out := make([]string, 0, len(songs))
	for _, again := range []bool{false, true} {
		for _, id := range songs {
			if before[id] == again {
				out = append(out, id)
			}
		}
	}
	return out
}

// newSongs returns up to n songs of the genre that are like the liked ones and
// that the user does not know: they never heard, liked or banned the song or
// another edit of it.
func (m *mixMaker) newSongs(ctx context.Context, genre string, liked []string, n int, names playlists.SongNames) ([]string, error) {
	if n == 0 {
		return nil, nil
	}
	w := &walk{seen: setOf(liked)}
	for _, id := range liked {
		w.leads = append(w.leads, near{id, 1})
	}
	for range songStationRounds {
		if err := stepAll(ctx, m.lists, []*walk{w}); err != nil {
			return nil, err
		}
	}
	rows, err := m.q.Query(ctx, `
		SELECT track_id::text FROM track_station_genres WHERE is_primary AND genre = $1 AND track_id = ANY($2::uuid[])
	`, genre, w.found)
	if err != nil {
		return nil, err
	}
	of, err := pgx.CollectRows(rows, pgx.RowTo[string])
	if err != nil {
		return nil, err
	}
	fits := setOf(of)
	found := slices.DeleteFunc(slices.Clone(w.found), func(id string) bool {
		return !fits[id] || m.liking.known[id] || m.hidden[genre][id]
	})
	if err := m.infos.load(ctx, found); err != nil {
		return nil, err
	}
	taken, err := namesLeftOut(ctx, m.q, m.liking.known, found)
	if err != nil {
		return nil, err
	}
	for key, by := range names {
		taken[key] = append(taken[key], by...)
	}
	return m.infos.chooseWith(mixByArtist, m.rested(genre, found), n, taken, liked...), nil
}

// takeTurns puts the new songs evenly between the liked ones, which start.
func takeTurns(liked, fresh []string) []string {
	n, ofFresh := len(liked)+len(fresh), len(fresh)
	out := make([]string, 0, n)
	for i := range n {
		if (i+1)*ofFresh/n > i*ofFresh/n {
			out, fresh = append(out, fresh[0]), fresh[1:]
		} else {
			out, liked = append(out, liked[0]), liked[1:]
		}
	}
	return out
}

// apart keeps the songs in their order as far as it can with every artist at
// most once in four songs. When that cannot be, songs of the artists who are
// in the way are left out.
func (s *songInfos) apart(songs []string) []string {
	line := make([]queued, len(songs))
	for i, id := range songs {
		line[i].track.ID = id
		for _, a := range s.of[id].artists {
			line[i].track.Artists = append(line[i].track.Artists, artists.Ref{ID: a})
		}
	}
	for {
		line = spreadEvenly(nil, line, len(line))
		clash := firstClash(line, artistGap)
		if clash < 0 {
			break
		}
		line = slices.Delete(line, clash, clash+1)
	}
	out := make([]string, len(line))
	for i, it := range line {
		out[i] = it.track.ID
	}
	return out
}

// firstClash is the place of the first song with an artist of one of the gap
// songs before it, or -1.
func firstClash(line []queued, gap int) int {
	recent := [][]string{}
	for i, it := range line {
		names := creditsOf(it.track)
		if playedRecently(recent, names) {
			return i
		}
		if recent = append(recent, names); len(recent) > gap {
			recent = recent[1:]
		}
	}
	return -1
}
