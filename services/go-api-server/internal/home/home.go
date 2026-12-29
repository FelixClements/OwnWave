// Package home puts together what the Home page shows one user
// (docs/adr/0015), so that the web player and the Android app show the same.
//
// It only reads, and owns no table (ADR 0005).
package home

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"time"

	"github.com/jackc/pgx/v5/pgxpool"

	"ownwave/api/internal/artists"
	"ownwave/api/internal/personal"
	"ownwave/api/internal/stations"
)

// ErrUnavailable is returned when the database does not answer.
var ErrUnavailable = errors.New("the database does not answer")

// The types of the sections, in their order on the page. To clients a type is
// plain text: they skip a section or an item of a type they do not know.
const (
	JumpBackIn    = "jump_back_in"
	MadeForYou    = "made_for_you"
	YourStations  = "your_stations"
	StationsToTry = "stations_to_try"
	NewInLibrary  = "new_in_library"
	GenreStations = "genre_stations"
)

// How many items a section has at most. Cards come in rows of 2, 3, 4, 5 or 6.
// Stations are the largest part of the page: what need not be one is in the two
// sections of 6, and one of those has mostly stations. Made for you has room
// for all daily stations there are, and more.
const (
	maxJumpBackIn    = 6
	maxMadeForYou    = 12
	maxYourStations  = 12
	maxStationsToTry = 6
	maxNewInLibrary  = 6
	maxGenreStations = 12
)

const (
	// artistsOfDaily is how many artists a daily station names.
	artistsOfDaily = 3
	// patience is how long to wait for the database when something failed, to
	// tell whether it is there.
	patience = 2 * time.Second
)

// The types of the items. The first five are the from_type of a listen too.
const (
	ItemStation          = "station"
	ItemRelease          = "release"
	ItemPlaylist         = "playlist"
	ItemPersonalPlaylist = "personal_playlist"
	ItemArtist           = "artist"
	// ItemTryArtistStation is an artist the user could start a station of.
	ItemTryArtistStation = "try_artist_station"
)

// Home is what the page shows.
type Home struct {
	// NewUser says that the user has not played or liked anything yet.
	NewUser  bool      `json:"new_user"`
	Sections []Section `json:"sections"`
}

// Section is a row of cards.
type Section struct {
	Type  string `json:"type"`
	Title string `json:"title"`
	Items []Item `json:"items"`
}

// Item is a card. ID is that of what Type names. The other fields are there
// where they have something to say.
type Item struct {
	Type  string `json:"type"`
	ID    string `json:"id"`
	Title string `json:"title"`
	// Station is set on every station.
	Station *stations.Station `json:"station,omitempty"`
	// Genre is that of a genre station, a style station or a daily mix.
	Genre *stations.Genre `json:"genre,omitempty"`
	// Artists are, on a daily station, some of those it has songs of.
	Artists []artists.Ref `json:"artists,omitempty"`
	// AlbumArtist is a release's.
	AlbumArtist *string `json:"album_artist,omitempty"`
	// SongCount is that of the page of a list or an artist.
	SongCount *int `json:"song_count,omitempty"`
	// HasCover is a Spotify playlist's, Version a personal one's.
	HasCover *bool  `json:"has_cover,omitempty"`
	Version  string `json:"version,omitempty"`
}

// Service makes Homes.
type Service struct {
	pool     *pgxpool.Pool
	stations *stations.Service
	personal *personal.Service
}

func NewService(pool *pgxpool.Pool, st *stations.Service, p *personal.Service) *Service {
	return &Service{pool: pool, stations: st, personal: p}
}

// Get returns the user's Home at this moment. An empty section is left out, and
// so is one that fails, which is logged.
//
// The sections are made one after the other: the whole page takes less time
// than a user notices, and a few requests at once would otherwise take all
// connections of the pool. Each query stands alone, so that one that fails
// spoils nothing for the next.
func (s *Service) Get(ctx context.Context, userID string, now time.Time) (Home, error) {
	p := &page{Service: s, userID: userID, now: now, known: map[string]*stations.Station{}}
	home := Home{Sections: []Section{}}
	var failed []error
	// attempt reports whether to go on after a part of the page.
	attempt := func(part string, err error) error {
		if err == nil {
			return nil
		}
		if ctx.Err() != nil {
			return ctx.Err()
		}
		if s.away(ctx) {
			return fmt.Errorf("%w: %w", ErrUnavailable, err)
		}
		slog.Error("home: a part is left out", "part", part, "error", err)
		failed = append(failed, fmt.Errorf("%s: %w", part, err))
		return nil
	}
	parts := []struct {
		sort, title string
		items       func(context.Context) ([]Item, error)
	}{
		{JumpBackIn, "Jump back in", p.jumpBackIn},
		{MadeForYou, "Made for you", p.madeForYou},
		{YourStations, "Your stations", p.yourStations},
		{StationsToTry, "Stations to try", p.stationsToTry},
		{NewInLibrary, "New in your library", p.newInLibrary},
		{GenreStations, "Genre stations", p.genreStations},
	}
	for _, part := range parts {
		items, err := part.items(ctx)
		if stop := attempt(part.sort, err); stop != nil {
			return Home{}, stop
		}
		if err == nil && len(items) > 0 {
			home.Sections = append(home.Sections, Section{Type: part.sort, Title: part.title, Items: items})
		}
	}
	if len(failed) == len(parts) {
		return Home{}, errors.Join(failed...)
	}
	var err error
	home.NewUser, err = s.newUser(ctx, userID)
	return home, attempt("new_user", err)
}

// away reports that the database does not answer. A query that it refused is
// another matter.
func (s *Service) away(ctx context.Context) bool {
	ctx, cancel := context.WithTimeout(ctx, patience)
	defer cancel()
	return s.pool.Ping(ctx) != nil
}

func (s *Service) newUser(ctx context.Context, userID string) (isNew bool, err error) {
	err = s.pool.QueryRow(ctx, `
		SELECT NOT EXISTS (SELECT 1 FROM listens WHERE user_id = $1::uuid)
		   AND NOT EXISTS (SELECT 1 FROM listening_history WHERE user_id = $1::uuid)
		   AND NOT EXISTS (SELECT 1 FROM track_feedback WHERE user_id = $1::uuid AND feedback = 'like')
	`, userID).Scan(&isNew)
	return isNew, err
}

// page is one Home while it is made.
type page struct {
	*Service
	userID string
	now    time.Time
	// known are the stations that were read, nil for one the user is not shown. A
	// station can be in two sections.
	known  map[string]*stations.Station
	genres map[string]string
	// jumped are the stations in Jump back in.
	jumped map[string]bool
}

// stationItems turns the first n of these stations that play anything into
// items. It reads no more of them than it needs.
func (p *page) stationItems(ctx context.Context, ids []string, n int) ([]Item, error) {
	return fill(ids, n, func(ids []string) ([]Item, error) {
		if err := p.read(ctx, ids); err != nil {
			return nil, err
		}
		var items []Item
		for _, id := range ids {
			if st := p.known[id]; st != nil && st.TrackCount > 0 {
				items = append(items, p.stationItem(st))
			}
		}
		return items, nil
	})
}

// read reads the stations that are not known yet.
func (p *page) read(ctx context.Context, ids []string) error {
	if p.genres == nil {
		genres, err := p.stations.GenreNames(ctx)
		if err != nil {
			return err
		}
		p.genres = genres
	}
	var missing []string
	for _, id := range ids {
		if _, ok := p.known[id]; !ok {
			missing = append(missing, id)
		}
	}
	if len(missing) == 0 {
		return nil
	}
	found, err := p.stations.ByID(ctx, p.userID, missing)
	if err != nil {
		return err
	}
	for _, id := range missing {
		p.known[id] = nil
		if st, ok := found[id]; ok {
			p.known[id] = &st
		}
	}
	return nil
}

func (p *page) stationItem(st *stations.Station) Item {
	item := Item{Type: ItemStation, ID: st.ID, Title: st.Name, Station: st}
	if (st.Kind == stations.KindGenre || st.MadeForYou != nil) && len(st.Genres) > 0 {
		item.Genre = &stations.Genre{ID: st.Genres[0], Name: p.genres[st.Genres[0]]}
	}
	return item
}

// fill makes n items of the first candidates for which there is one. It asks
// for n of them, which mostly does it, and then for twice as many each time.
func fill[T any](candidates []T, n int, load func([]T) ([]Item, error)) ([]Item, error) {
	var items []Item
	for ask := n; len(items) < n && len(candidates) > 0; ask *= 2 {
		next := min(ask, len(candidates))
		more, err := load(candidates[:next])
		if err != nil {
			return nil, err
		}
		items, candidates = append(items, more...), candidates[next:]
	}
	return items[:min(n, len(items))], nil
}

func (p *page) madeForYou(ctx context.Context) ([]Item, error) {
	ids, err := p.stations.DailyIDs(ctx, p.userID)
	if err != nil {
		return nil, err
	}
	items, err := p.stationItems(ctx, ids, maxMadeForYou)
	if err != nil {
		return nil, err
	}
	by, err := p.stations.DailyArtists(ctx, p.userID, ids, artistsOfDaily)
	if err != nil {
		return nil, err
	}
	for i := range items {
		items[i].Artists = by[items[i].ID]
	}
	return items, nil
}

// yourStations are the stations that somebody made. When there are more than
// fit, those that are in Jump back in make room.
func (p *page) yourStations(ctx context.Context) ([]Item, error) {
	ids, err := p.stations.CustomIDs(ctx, p.userID)
	if err != nil {
		return nil, err
	}
	if len(ids) > maxYourStations {
		var first, last []string
		for _, id := range ids {
			if p.jumped[id] {
				last = append(last, id)
			} else {
				first = append(first, id)
			}
		}
		ids = append(first, last...)
	}
	return p.stationItems(ctx, ids, maxYourStations)
}

func (p *page) stationsToTry(ctx context.Context) ([]Item, error) {
	found, err := p.stations.ArtistsToTry(ctx, p.userID, p.now, maxStationsToTry)
	if err != nil {
		return nil, err
	}
	var items []Item
	for _, a := range found {
		items = append(items, Item{Type: ItemTryArtistStation, ID: a.ID, Title: a.Name, SongCount: &a.Songs})
	}
	return items, nil
}

func (p *page) genreStations(ctx context.Context) ([]Item, error) {
	ids, err := p.stations.GenreIDs(ctx, p.userID, p.now)
	if err != nil {
		return nil, err
	}
	return p.stationItems(ctx, ids, maxGenreStations)
}
