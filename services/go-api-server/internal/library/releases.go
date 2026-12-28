package library

import (
	"cmp"
	"context"
	"errors"
	"path/filepath"
	"regexp"
	"slices"
	"strconv"

	"github.com/jackc/pgx/v5"
)

// IsRelease is an SQL predicate on releases r. The scan files songs without
// an album tag under "Unknown Album", which is no release.
const IsRelease = `(r.mb_release_id IS NOT NULL OR r.title <> 'Unknown Album')`

// ReleaseJoin is an SQL join from tracks t to its release r, if it has one.
const ReleaseJoin = `LEFT JOIN releases r ON r.id = t.release_id AND ` + IsRelease

// ReleasePage is a release with its songs (CONTEXT.md: Release).
type ReleasePage struct {
	ID            string  `json:"id"`
	Title         string  `json:"title"`
	AlbumArtist   *string `json:"album_artist,omitempty"`
	IsCompilation bool    `json:"is_compilation"`
	SongCount     int     `json:"song_count"`
	// DurationSeconds is the length of all songs together.
	DurationSeconds float64 `json:"duration_seconds"`
	Songs           []Track `json:"songs"`
}

// GetRelease returns a release with its songs for the user; ErrNotFound for
// an unknown id.
//
// The songs are the release's own files, also where the best copy of a song
// is on another release: the file listed is the one that plays, and its
// release is this one. Of several files of one song here, the best is
// listed: the song's best copy if it is among them, else the one the copy
// grouping would choose (findCopies in playlists).
func (s *Service) GetRelease(ctx context.Context, userID, id string) (ReleasePage, error) {
	page := ReleasePage{}
	err := s.pool.QueryRow(ctx, `
		SELECT r.id::text, r.title, r.album_artist, r.is_compilation FROM releases r WHERE r.id = $1::uuid AND `+IsRelease,
		id).Scan(&page.ID, &page.Title, &page.AlbumArtist, &page.IsCompilation)
	if errors.Is(err, pgx.ErrNoRows) {
		return page, ErrNotFound
	}
	if err != nil {
		return page, err
	}
	page.Songs, err = QueryTracks(ctx, s.pool, userID, `
		WHERE t.id IN (
			SELECT DISTINCT ON (s.song_id) f.id
			FROM tracks f JOIN songs s ON s.track_id = f.id
			WHERE f.release_id = $1::uuid
			ORDER BY s.song_id, s.best_copy DESC, COALESCE(f.sample_rate, 0) DESC, COALESCE(f.file_size, 0) DESC, f.id
		)
	`, id)
	if err != nil {
		return page, err
	}
	sortByDisc(page.Songs)
	page.SongCount = len(page.Songs)
	for _, song := range page.Songs {
		if song.DurationSeconds != nil {
			page.DurationSeconds += *song.DurationSeconds
		}
	}
	return page, nil
}

// ReleaseCoverCandidates returns up to limit of the release's files, in a
// stable order, to take cover art from; ErrNotFound for an unknown id.
func (s *Service) ReleaseCoverCandidates(ctx context.Context, id string, limit int) ([]string, error) {
	var ids []string
	err := s.pool.QueryRow(ctx, `
		SELECT ARRAY(SELECT t.id::text FROM tracks t WHERE t.release_id = r.id ORDER BY t.path LIMIT $2)
		FROM releases r WHERE r.id = $1::uuid AND `+IsRelease, id, limit).Scan(&ids)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil, ErrNotFound
	}
	return ids, err
}

var (
	// discFolder finds the disc in a folder name, such as "CD1",
	// "Disc 2 - Live" or "Album [CD2]".
	discFolder = regexp.MustCompile(`(?i)(?:^|[^\pL])(?:cd|dis[ck])[ ._-]*(\d{1,2})(?:\D|$)`)
	// discFile finds the disc and the track number at the start of a file
	// name, such as "1-02 Song" or "102 Song".
	discFile = regexp.MustCompile(`^(?:(\d{1,2})[-.](\d{2})|(\d)(\d{2}))(?:\D|$)`)
)

// sortByDisc puts the songs of one release in order: by disc, then track
// number, then path.
//
// A song without a disc tag, as all are until a scan has read it, takes the
// disc its folder or file name gives. When that leaves some discs unknown,
// those songs are on the first; when it leaves all unknown they stay so. So
// clients can group the songs by DiscNumber as they come.
func sortByDisc(songs []Track) {
	known := false
	for i := range songs {
		if songs[i].DiscNumber == nil {
			songs[i].DiscNumber = discInPath(songs[i])
		}
		known = known || songs[i].DiscNumber != nil
	}
	if known {
		for i := range songs {
			if songs[i].DiscNumber == nil {
				first := 1
				songs[i].DiscNumber = &first
			}
		}
	}
	slices.SortStableFunc(songs, func(a, b Track) int {
		return cmp.Or(compareNumbers(a.DiscNumber, b.DiscNumber), compareNumbers(a.TrackNumber, b.TrackNumber),
			cmp.Compare(a.Path, b.Path))
	})
}

// compareNumbers orders by number, unknown ones last.
func compareNumbers(a, b *int) int {
	switch {
	case a == nil && b == nil:
		return 0
	case a == nil:
		return 1
	case b == nil:
		return -1
	}
	return cmp.Compare(*a, *b)
}

// discInPath returns the disc the song's folder or file name gives, nil for
// none. A file name counts only if it also has the song's track number, so
// "7-11" and "101 Dalmatians" are not taken for one.
func discInPath(song Track) *int {
	dir, file := filepath.Split(song.Path)
	if m := discFolder.FindStringSubmatch(filepath.Base(dir)); m != nil {
		return discNumber(m[1])
	}
	if m := discFile.FindStringSubmatch(file); m != nil && song.TrackNumber != nil {
		if n, _ := strconv.Atoi(m[2] + m[4]); n == *song.TrackNumber {
			return discNumber(m[1] + m[3])
		}
	}
	return nil
}

func discNumber(digits string) *int {
	if n, err := strconv.Atoi(digits); err == nil && n > 0 {
		return &n
	}
	return nil
}
