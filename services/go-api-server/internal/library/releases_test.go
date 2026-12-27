package library

import (
	"testing"

	"github.com/stretchr/testify/require"
)

func TestSortByDisc(t *testing.T) {
	type song struct {
		path         string
		disc, number int // 0 is unknown
	}
	for name, c := range map[string]struct {
		songs []song // in the order they should come out
		discs []int
	}{
		"tagged discs": {
			songs: []song{{"/m/z.flac", 1, 1}, {"/m/y.flac", 1, 2}, {"/m/b.flac", 2, 1}, {"/m/a.flac", 2, 2}},
			discs: []int{1, 1, 2, 2},
		},
		"disc 10 after disc 9": {
			songs: []song{{"/m/z.flac", 9, 1}, {"/m/a.flac", 10, 1}},
			discs: []int{9, 10},
		},
		"no discs known": {
			songs: []song{{"/m/b.flac", 0, 1}, {"/m/a.flac", 0, 2}, {"/m/c.flac", 0, 0}, {"/m/d.flac", 0, 0}},
			discs: []int{0, 0, 0, 0},
		},
		// A release that Picard found in one folder per artist: the folders
		// say nothing about discs, the numbers do say the order.
		"folders that are not discs": {
			songs: []song{{"/m/Z - Album/01 - A.flac", 0, 1}, {"/m/A - Album/02 - B.flac", 0, 2}, {"/m/B - Album/03 - C.flac", 0, 3}},
			discs: []int{0, 0, 0},
		},
		"CD1 and CD2 folders": {
			songs: []song{{"/m/Album/CD1/01.flac", 0, 1}, {"/m/Album/CD1/02.flac", 0, 2}, {"/m/Album/CD2/01.flac", 0, 1}, {"/m/Album/CD2/02.flac", 0, 2}},
			discs: []int{1, 1, 2, 2},
		},
		"other disc folder names": {
			songs: []song{
				{"/m/Album/Disc 1 - Studio/01.flac", 0, 1}, {"/m/Artist - Album [CD2]/01.flac", 0, 1},
				{"/m/Album/disk_03/01.flac", 0, 1}, {"/m/Album (Disc 10)/01.flac", 0, 1},
			},
			discs: []int{1, 2, 3, 10},
		},
		"numbers that name no disc": {
			songs: []song{{"/m/ACD2/01.flac", 0, 1}, {"/m/Now 125/02.flac", 0, 2}, {"/m/CD 1999/03.flac", 0, 3}, {"/m/CD0/04.flac", 0, 4}, {"/m/CD1/Album/05.flac", 0, 5}},
			discs: []int{0, 0, 0, 0, 0},
		},
		"disc in the file name": {
			songs: []song{{"/m/Album/1-01 Z.flac", 0, 1}, {"/m/Album/1-02 A.flac", 0, 2}, {"/m/Album/201 Y.flac", 0, 1}, {"/m/Album/2.02 B.flac", 0, 2}},
			discs: []int{1, 1, 2, 2},
		},
		"file names that only look like it": {
			songs: []song{{"/m/Album/10.15 Saturday Night.flac", 0, 1}, {"/m/Album/7-11.flac", 0, 3}, {"/m/Album/101 Dalmatians.flac", 0, 4}, {"/m/Album/101.flac", 0, 101}},
			discs: []int{0, 0, 0, 0},
		},
		// Repeated numbers without a disc anywhere stay next to each other.
		"repeated track numbers": {
			songs: []song{{"/m/Album/01 A.flac", 0, 1}, {"/m/Album/01 M.flac", 0, 1}, {"/m/Album/02 B.flac", 0, 2}, {"/m/Album/02 C.flac", 0, 2}},
			discs: []int{0, 0, 0, 0},
		},
		// Where some files name their disc, the others are on the first, so
		// that clients can group by the number.
		"some discs unknown": {
			songs: []song{{"/m/Album/01.flac", 1, 1}, {"/m/Album/02.flac", 0, 2}, {"/m/Album/03.flac", 1, 3}, {"/m/Album/Disc 2/01.flac", 0, 1}},
			discs: []int{1, 1, 1, 2},
		},
		"a tag beats the folder": {
			songs: []song{{"/m/Album/CD2/01.flac", 1, 1}, {"/m/Album/CD1/01.flac", 2, 1}},
			discs: []int{1, 2},
		},
		// Vinyl rips number their tracks A1, B2: the scan stores no number,
		// and the file names give the order.
		"vinyl sides": {
			songs: []song{{"/m/Album/A1 Z.flac", 0, 0}, {"/m/Album/A2 A.flac", 0, 0}, {"/m/Album/B1 B.flac", 0, 0}},
			discs: []int{0, 0, 0},
		},
	} {
		t.Run(name, func(t *testing.T) {
			ref := func(n int) *int {
				if n == 0 {
					return nil
				}
				return &n
			}
			var tracks []Track
			var want []string
			for _, s := range c.songs {
				want = append(want, s.path)
				tracks = append([]Track{{Path: s.path, DiscNumber: ref(s.disc), TrackNumber: ref(s.number)}}, tracks...)
			}
			sortByDisc(tracks)
			var paths []string
			var discs []int
			for _, s := range tracks {
				paths = append(paths, s.Path)
				n := 0
				if s.DiscNumber != nil {
					n = *s.DiscNumber
				}
				discs = append(discs, n)
			}
			require.Equal(t, want, paths)
			require.Equal(t, c.discs, discs)
		})
	}
}
