// Package artists works out who a song credits (docs/adr/0009). A row in
// Python's artists table is a song's whole credit, such as "Virtua; Akraa";
// this package splits it into artists, identified by name.
//
// It is the only writer of credited_artists and track_credits (ADR 0005).
package artists

import (
	"regexp"
	"strings"
	"unicode/utf8"

	"golang.org/x/text/unicode/norm"
)

// unknownKey is the key of the scan's placeholder for a file without an
// artist tag. It names nobody.
const unknownKey = "unknown artist"

var (
	// featuring separates a guest: "A feat. B". "feat" and "ft" need their
	// dot, so Little Feat stays whole.
	featuring = regexp.MustCompile(`(?i)(?:^|,?\s+)(?:(?:feat|ft)\.\s*|featuring\s+)`)
	// bracketedGuest is a guest in brackets: "A (feat. B)".
	bracketedGuest = regexp.MustCompile(`(?i)[(\[]\s*((?:(?:feat|ft)\.|featuring\s)[^)\]]*)[)\]]`)
)

// Key is what makes two names one artist: the name without case, accents and
// extra spaces. Punctuation counts. It is the rule of name_key in the
// analytics service (musicbrainz.py), not the looser one playlists match by.
func Key(name string) string {
	if isASCII(name) { // most names; nothing to decompose
		return strings.Join(strings.Fields(strings.ToLower(name)), " ")
	}
	var b strings.Builder
	var it norm.Iter
	it.InitString(norm.NFKD, name)
	for !it.Done() {
		for _, r := range string(it.Next()) {
			if norm.NFKD.PropertiesString(string(r)).CCC() == 0 {
				b.WriteRune(r)
			}
		}
	}
	// ς is σ at the end of a word; lowering Σ never gives it.
	lower := strings.ReplaceAll(strings.ToLower(b.String()), "ς", "σ")
	return strings.Join(strings.Fields(lower), " ")
}

func isASCII(s string) bool {
	for i := 0; i < len(s); i++ {
		if s[i] >= utf8.RuneSelf {
			return false
		}
	}
	return true
}

// Split returns the names in a credit, in order and each artist once. It
// splits at ";" and at "feat.", "ft." and "featuring" only: "&", "/", "," and
// the like are part of names such as AC/DC and Earth, Wind & Fire.
func Split(credit string) []string {
	credit = bracketedGuest.ReplaceAllString(credit, ";$1 ")
	var names []string
	seen := map[string]bool{"": true, unknownKey: true}
	for _, part := range strings.Split(credit, ";") {
		for _, name := range featuring.Split(part, -1) {
			if key := Key(name); !seen[key] {
				seen[key] = true
				names = append(names, strings.Join(strings.Fields(name), " "))
			}
		}
	}
	return names
}
