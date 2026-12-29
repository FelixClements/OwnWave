// Package stations owns stations. There are six sorts.
//
// Custom stations are made by hand: admins make shared ones, everyone else
// personal ones. A custom station's pool is one or more synced Spotify
// playlists: their local matches and library picks, optionally limited to
// station genres (primary or secondary).
//
// Artist stations are personal too, at most one per user and artist: every
// song that credits the artist and, unless switched off, similar songs.
//
// Song stations are personal, at most one per user and song: the song and up
// to fifty songs that sound like it.
//
// Playlist stations are personal, at most one per personal playlist: its songs
// as they are now and, unless switched off, similar songs. They have nothing
// to do with the playlists of custom stations, which are the Spotify ones.
//
// Daily stations are personal too, and made by OwnWave: MakeDailyStations
// chooses their songs once a day from what the user likes. They are the daily
// mixes, of one genre each, and Rediscover. Nobody edits them.
//
// Genre stations are made by Refresh: one shared station per station genre
// (a genre or a style) with enough songs in the library. A genre station
// plays every song whose main genre is that genre, a style station every
// song with that style, evaluated live.
//
// Every station plays songs: of several copies of a song, its best copy
// (the songs view). Bans, likes, history and hides count for the whole song.
package stations

import (
	"errors"
	"fmt"
	"regexp"
	"sort"
	"strings"
	"time"

	"github.com/google/uuid"

	"ownwave/api/internal/artists"
)

// ErrInvalid wraps every station validation failure.
var ErrInvalid = errors.New("invalid station")

// ErrNotFound is returned for a station that does not exist or is not
// visible to the user.
var ErrNotFound = errors.New("station not found")

// ErrNoPlaylist is returned for a personal playlist that does not exist or is
// not the user's. It reads as the answer about such a playlist does.
var ErrNoPlaylist = errors.New("playlist not found")

// ErrForbidden is returned when the user may not change the station.
var ErrForbidden = errors.New("only admins change shared stations")

// ErrConflict is returned for a change that would clash with a genre
// station, e.g. a custom station that duplicates one.
var ErrConflict = errors.New("station conflict")

// Station kinds. An artist station is custom, with its artist set, a song
// station with its song set, a playlist station with its personal playlist set
// and a daily station with MadeForYou set.
const (
	KindCustom = "custom"
	KindGenre  = "genre"
)

const maxNameLen = 100

var genreIDPattern = regexp.MustCompile(`^[a-z][a-z0-9_]{0,39}$`)

// Definition is what a station plays.
type Definition struct {
	// Library: a genre station's pool, every song of the library whose main
	// genre (or, for a style, whose style) is in Genres. Playlists play no part.
	Library bool `json:"-"`
	// ArtistID: an artist station's pool, every song that credits this
	// artist. Playlists and genres play no part.
	ArtistID string `json:"-"`
	// PersonalPlaylistID: a playlist station's pool, the songs of this personal
	// playlist. The playlists and genres below play no part.
	PersonalPlaylistID string `json:"-"`
	// StoredWith: the pool of a song station or a daily one, which is stored
	// with the station of this id. Playlists and genres play no part.
	StoredWith string `json:"-"`
	// AllPlaylists: the pool is every playlist, including ones added
	// later; PlaylistIDs is then ignored.
	AllPlaylists bool     `json:"all_playlists"`
	PlaylistIDs  []string `json:"playlist_ids"`
	// Genres limits the pool to these station genres; empty means all.
	Genres []string `json:"genres"`
	// Enhance mixes in the playlists' library picks: songs from the
	// library that sound like them. On an artist or playlist station: similar
	// songs.
	Enhance bool `json:"enhance"`
}

// Station is a station as clients see it.
type Station struct {
	ID     string `json:"id"`
	Name   string `json:"name"`
	Shared bool   `json:"shared"`
	// Kind is KindCustom or KindGenre (style stations included).
	Kind string `json:"kind"`
	// ParentGenre is set on a style station: the genre its style belongs to.
	ParentGenre string `json:"parent_genre,omitempty"`
	// Artist is set on an artist station only, and PersonalPlaylist on a
	// playlist station only. These two have SimilarSongs and the counts of
	// their two sorts of songs, which add up to TrackCount.
	Artist             *artists.Ref         `json:"artist,omitempty"`
	PersonalPlaylist   *PersonalPlaylistRef `json:"personal_playlist,omitempty"`
	SimilarSongs       *bool                `json:"similar_songs,omitempty"`
	ArtistTrackCount   *int                 `json:"artist_track_count,omitempty"`
	PlaylistTrackCount *int                 `json:"playlist_track_count,omitempty"`
	SimilarTrackCount  *int                 `json:"similar_track_count,omitempty"`
	// Song is set on a song station only.
	Song *SongRef `json:"song,omitempty"`
	// MadeForYou is set on a daily station only. A mix's genres are then what it
	// has songs of, and Rediscover has none.
	MadeForYou *MadeForYou `json:"made_for_you,omitempty"`

	AllPlaylists bool `json:"all_playlists"`
	// PlaylistIDs are the playlists the station plays; for AllPlaylists
	// stations, every playlist right now.
	PlaylistIDs []string `json:"playlist_ids"`
	Genres      []string `json:"genres"`
	// MainGenres are, for a station of chosen playlists without genres, the
	// genres most of its songs have; it is listed under them. Empty otherwise.
	MainGenres []string `json:"main_genres"`
	// Enhance is the same as SimilarSongs where that is set, and always on for
	// a song station and a daily one.
	Enhance    bool `json:"enhance"`
	TrackCount int  `json:"track_count"`
	// UpdatedAt is when the station was last changed, or the playlist of a
	// playlist station.
	UpdatedAt time.Time `json:"updated_at"`
}

// ListedGenres are the genres (or styles) the station is listed under when
// browsing: its genres, or else its main genres. A daily station is listed
// under none: genre pages have what everyone can play and what a user made.
func (s Station) ListedGenres() []string {
	if s.MadeForYou != nil {
		return nil
	}
	if len(s.Genres) > 0 {
		return s.Genres
	}
	return s.MainGenres
}

// ofPlaylists reports whether the station plays the songs of Spotify
// playlists. The others are genre stations, daily ones and those a user started
// from one thing: an artist, a song or a playlist of their own.
func (s Station) ofPlaylists() bool {
	return s.Kind == KindCustom && s.Artist == nil && s.Song == nil && s.PersonalPlaylist == nil && s.MadeForYou == nil
}

// Definition returns what the station plays.
func (s Station) Definition() Definition {
	d := Definition{Library: s.Kind == KindGenre, AllPlaylists: s.AllPlaylists, PlaylistIDs: s.PlaylistIDs, Genres: s.Genres, Enhance: s.Enhance}
	if s.Artist != nil {
		d.ArtistID = s.Artist.ID
	}
	if s.PersonalPlaylist != nil {
		d.PersonalPlaylistID = s.PersonalPlaylist.ID
	}
	if s.Song != nil || s.MadeForYou != nil {
		d.StoredWith = s.ID
	}
	return d
}

// Request is the create/update body. On update, nil fields keep their
// current value. A genre or song station only changes its name, an artist or
// playlist station its name and SimilarSongs.
type Request struct {
	Name         *string  `json:"name"`
	AllPlaylists *bool    `json:"all_playlists"`
	PlaylistIDs  []string `json:"playlist_ids"`
	Genres       []string `json:"genres"`
	Enhance      *bool    `json:"enhance"`
	// ArtistID creates an artist station.
	ArtistID     *string `json:"artist_id"`
	SimilarSongs *bool   `json:"similar_songs"`
	// SongID creates a song station, from any copy of the song.
	SongID *string `json:"song_id"`
	// PersonalPlaylistID creates a playlist station.
	PersonalPlaylistID *string `json:"personal_playlist_id"`
}

// refusePool refuses playlists and genres, which a station of this sort is not
// combined with.
func (r Request) refusePool(sort string) error {
	if len(r.PlaylistIDs) > 0 || len(r.Genres) > 0 || (r.AllPlaylists != nil && *r.AllPlaylists) {
		return fmt.Errorf("%w: %s has no playlists or genres", ErrInvalid, sort)
	}
	return nil
}

// givenName is the name in the request, nil for none.
func (r Request) givenName() (*string, error) {
	if r.Name == nil {
		return nil, nil
	}
	name, err := validName(*r.Name)
	return &name, err
}

// Normalize trims, dedupes and sorts the definition of a station of Spotify playlists and
// checks its shape.
// Whether the playlists and genres exist is checked against the database.
func (d Definition) Normalize() (Definition, error) {
	out := Definition{AllPlaylists: d.AllPlaylists, PlaylistIDs: []string{}, Enhance: d.Enhance}
	seen := map[string]bool{}
	for _, id := range d.PlaylistIDs {
		if d.AllPlaylists {
			break
		}
		u, err := uuid.Parse(strings.TrimSpace(id))
		if err != nil {
			return out, fmt.Errorf("%w: playlist_ids must be valid ids", ErrInvalid)
		}
		if s := u.String(); !seen[s] {
			seen[s] = true
			out.PlaylistIDs = append(out.PlaylistIDs, s)
		}
	}
	if len(out.PlaylistIDs) == 0 && !out.AllPlaylists {
		return out, fmt.Errorf("%w: pick at least one playlist", ErrInvalid)
	}
	out.Genres = []string{}
	for _, g := range d.Genres {
		g = strings.TrimSpace(g)
		if !genreIDPattern.MatchString(g) {
			return out, fmt.Errorf("%w: unknown genre %q", ErrInvalid, g)
		}
		if !seen["genre:"+g] {
			seen["genre:"+g] = true
			out.Genres = append(out.Genres, g)
		}
	}
	sort.Strings(out.PlaylistIDs)
	sort.Strings(out.Genres)
	return out, nil
}

// PoolKey identifies a playlist pool: its sorted ids joined by commas.
func PoolKey(playlistIDs []string) string {
	ids := append([]string(nil), playlistIDs...)
	sort.Strings(ids)
	return strings.Join(ids, ",")
}

func validName(name string) (string, error) {
	name = strings.TrimSpace(name)
	if name == "" {
		return "", fmt.Errorf("%w: name is required", ErrInvalid)
	}
	if len([]rune(name)) > maxNameLen {
		return "", fmt.Errorf("%w: name is longer than %d characters", ErrInvalid, maxNameLen)
	}
	return name, nil
}
