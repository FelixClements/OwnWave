package stations

import (
	"cmp"
	"context"
	"slices"

	"github.com/jackc/pgx/v5"

	"ownwave/api/internal/playlists"
)

// Similar songs are found by walking the songs' neighbour lists (ADR 0007):
// first the songs a song's own list has, then those on the lists of these,
// and so on. Only the lists are read, no embeddings (docs/adr/0013).
const (
	// foundAgain is what each further song that leads to a song adds to its
	// score, up to maxFoundAgain songs: at most 0.05, so that no song comes
	// before one that is clearly closer.
	foundAgain    = 0.01
	maxFoundAgain = 5
	// maxLeads bounds how many songs of a round lead on to the next, the best
	// first. A song station never has that many.
	maxLeads = 100
)

// near is an entry of a neighbour list.
type near struct {
	id         string
	similarity float64
}

// querier is a pool or a transaction.
type querier interface {
	Query(ctx context.Context, sql string, args ...any) (pgx.Rows, error)
}

// neighbourLists are the first similarPerSong entries of songs' neighbour
// lists, the nearest first, read when first asked for. A song without a list
// is not a key; one whose list has nothing in it is.
type neighbourLists struct {
	q    querier
	read map[string]bool
	of   map[string][]near
}

func newNeighbourLists(q querier) *neighbourLists {
	return &neighbourLists{q: q, read: map[string]bool{}, of: map[string][]near{}}
}

func (l *neighbourLists) load(ctx context.Context, songs []string) error {
	var missing []string
	for _, id := range songs {
		if !l.read[id] {
			l.read[id] = true
			missing = append(missing, id)
		}
	}
	if len(missing) == 0 {
		return nil
	}
	// As on an artist station, a neighbour that was deleted or became a copy
	// since the lists were last updated is skipped.
	rows, err := l.q.Query(ctx, `
		SELECT l.song_id::text, n.neighbour_id::text, n.similarity
		FROM song_neighbour_lists l LEFT JOIN LATERAL (
			SELECT sn.neighbour_id, sn.similarity FROM (
				SELECT neighbour_id, similarity FROM song_neighbours WHERE song_id = l.song_id
				ORDER BY similarity DESC, neighbour_id LIMIT $2
			) sn
			JOIN tracks t ON t.id = sn.neighbour_id
			WHERE NOT EXISTS (SELECT 1 FROM track_copies c WHERE c.track_id = sn.neighbour_id)
		) n ON TRUE
		WHERE l.song_id = ANY($1::uuid[])
	`, missing, similarPerSong)
	if err != nil {
		return err
	}
	var song string
	var id *string
	var similarity *float64
	_, err = pgx.ForEachRow(rows, []any{&song, &id, &similarity}, func() error {
		list := l.of[song]
		if id != nil {
			list = append(list, near{*id, *similarity})
		}
		l.of[song] = list
		return nil
	})
	return err
}

// walk finds the songs like one song, round by round.
type walk struct {
	seen  map[string]bool
	leads []near // the songs that lead to the next round, with their score
	found []string
}

func newWalk(song string) *walk {
	return &walk{seen: map[string]bool{song: true}, leads: []near{{song, 1}}}
}

// step does one round, for which lists has the lists of the leads. A song
// found in it scores the product of the similarities on the best way to it,
// and a little more when several songs lead to it. All songs of a round come
// after those of the rounds before, so the result does not depend on how
// many rounds follow, nor, with the ids to settle ties, on anything but the
// lists.
func (w *walk) step(lists *neighbourLists) {
	best, ways := map[string]float64{}, map[string]int{}
	for _, lead := range w.leads {
		for _, n := range lists.of[lead.id] {
			if !w.seen[n.id] {
				best[n.id] = max(best[n.id], lead.similarity*n.similarity)
				ways[n.id]++
			}
		}
	}
	round := make([]near, 0, len(best))
	for id, similarity := range best {
		w.seen[id] = true
		round = append(round, near{id, similarity + foundAgain*float64(min(ways[id]-1, maxFoundAgain))})
	}
	slices.SortFunc(round, func(a, b near) int {
		return cmp.Or(cmp.Compare(b.similarity, a.similarity), cmp.Compare(a.id, b.id))
	})
	for _, n := range round {
		w.found = append(w.found, n.id)
	}
	w.leads = round[:min(len(round), maxLeads)]
}

// stepAll does one round of all the walks.
func stepAll(ctx context.Context, lists *neighbourLists, walks []*walk) error {
	var leads []string
	for _, w := range walks {
		for _, n := range w.leads {
			leads = append(leads, n.id)
		}
	}
	if err := lists.load(ctx, leads); err != nil {
		return err
	}
	for _, w := range walks {
		w.step(lists)
	}
	return nil
}

// songInfo is what choosing between songs takes.
type songInfo struct {
	title, artist string
	seconds       *float64
	name          playlists.SongName
	artists       []string // the credited ones by id, or else the artist text
}

// songInfos are read when first asked for. A song that is not in the library
// is no key.
type songInfos struct {
	q  querier
	of map[string]songInfo
}

func newSongInfos(q querier) *songInfos { return &songInfos{q: q, of: map[string]songInfo{}} }

func (s *songInfos) load(ctx context.Context, songs []string) error {
	var missing []string
	for _, id := range songs {
		if _, ok := s.of[id]; !ok {
			missing = append(missing, id)
		}
	}
	if len(missing) == 0 {
		return nil
	}
	rows, err := s.q.Query(ctx, `
		SELECT t.id::text, t.title, COALESCE(a.name, ''), t.duration_seconds,
		       ARRAY(SELECT tc.artist_id::text FROM track_credits tc WHERE tc.track_id = t.id)
		FROM tracks t LEFT JOIN artists a ON a.id = t.artist_id
		WHERE t.id = ANY($1::uuid[])
	`, missing)
	if err != nil {
		return err
	}
	var id string
	var info songInfo
	_, err = pgx.ForEachRow(rows, []any{&id, &info.title, &info.artist, &info.seconds, &info.artists}, func() error {
		info.name = playlists.NameSong(info.title, info.artist)
		if len(info.artists) == 0 {
			if by := artistKey(QueueTrack{Artist: &info.artist}); by != "" {
				info.artists = []string{by}
			}
		}
		s.of[id] = info
		return nil
	})
	return err
}

// choose takes up to n songs in the given order, to go with the songs in
// taken. It passes over a song that goes by one of the names, those of the
// songs taken included (another edit of it, mostly), and over one by an artist
// who has every fourth song already: with more, the artist's songs could not
// be kept apart.
func (s *songInfos) choose(from []string, n int, names playlists.SongNames, taken ...string) []string {
	return s.chooseWith(everyFourth(n+len(taken)), from, n, names, taken...)
}

// everyFourth is how many of n songs an artist can have with artistGap others
// between two of theirs.
func everyFourth(n int) int { return (n + artistGap) / (artistGap + 1) }

// chooseWith is choose for at most so many songs by each artist.
func (s *songInfos) chooseWith(most int, from []string, n int, names playlists.SongNames, taken ...string) []string {
	by := map[string]int{}
	add := func(info songInfo) {
		names.Add(info.name)
		for _, a := range info.artists {
			by[a]++
		}
	}
	for _, id := range taken {
		add(s.of[id])
	}
	out := []string{}
	for _, id := range from {
		if len(out) == n {
			break
		}
		info, ok := s.of[id]
		if !ok || names.Has(info.name) || slices.ContainsFunc(info.artists, func(a string) bool { return by[a] >= most }) {
			continue
		}
		add(info)
		out = append(out, id)
	}
	return out
}
