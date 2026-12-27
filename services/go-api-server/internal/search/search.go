// Package search decides whether a name is what a user typed, and how well
// it fits. It knows nothing of songs or artists, and it reads no database:
// the caller looks at each text and combines what it saw.
//
// Case and accents do not matter, by the same rule as for artist names
// (artists.Key). On top of that search ignores punctuation, so it finds
// AC/DC as "acdc" and Don't Stop as "dont stop".
package search

import (
	"cmp"
	"math/bits"
	"strings"
	"unicode"
	"unicode/utf8"
)

// Rank is how well something matches. Lower is better.
type Rank int

const (
	// Exact: the name is what was typed.
	Exact Rank = iota
	// Start: the name starts with it.
	Start
	// WordStart: it stands further on in the name, or in a text that goes
	// with the name, from the start of a word.
	WordStart
	// Words: every word typed starts a word somewhere.
	Words
	// Typo: as Words, but for a typo.
	Typo
	// None: no match.
	None
)

const (
	// maxText and maxWords cap what is read of a query, in runes and words.
	// The rest is ignored.
	maxText  = 200
	maxWords = 16
	// minTypo is the least number of letters of a word that may have a typo,
	// typed or found, and minTypoStart that of one that may be unfinished as
	// well.
	minTypo      = 4
	minTypoStart = 5
	// maxTypoLetters caps the work on one word.
	maxTypoLetters = 32
)

// Query is what a user typed.
type Query struct {
	// Typos also accepts words that are slightly wrong.
	Typos bool

	apart, written string
	words          []word
	// joined are the words that were written as one, such as "ac/dc".
	joined []joined
	single bool // one chunk
}

type word struct {
	text string
	// letters is the word when it may have a typo, else nil.
	letters []rune
	last    bool
	inside  bool // of a script without spaces: it may start anywhere
}

type joined struct {
	text string
	mask uint32
}

// Parse reads a query. The last word may be unfinished.
func Parse(text string) *Query {
	if len(text) > maxText { // bytes, so there may be fewer runes
		n := 0
		for i := range text {
			if n++; n > maxText {
				text = text[:i]
				break
			}
		}
	}
	chunks := split(normal(text))
	q := &Query{single: len(chunks) == 1}
	q.apart, q.written = spellings(chunks)
	seen := map[string]int{}
	for _, c := range chunks {
		var mask uint32
		for _, p := range c.parts {
			if i, ok := seen[p]; ok { // typed twice
				mask |= 1 << i
				continue
			}
			if len(q.words) == maxWords {
				break
			}
			seen[p] = len(q.words)
			mask |= 1 << len(q.words)
			w := word{text: p}
			if r, _ := utf8.DecodeRuneInString(p); unicode.In(r, unspaced...) {
				w.inside = true
			}
			if n := utf8.RuneCountInString(p); n >= minTypo && n <= maxTypoLetters && strings.IndexFunc(p, func(r rune) bool { return !unicode.IsLetter(r) }) < 0 {
				w.letters = []rune(p)
			}
			q.words = append(q.words, w)
		}
		if len(c.parts) > 1 {
			q.joined = append(q.joined, joined{c.joined, mask})
		}
	}
	if n := len(q.words); n > 0 {
		q.words[n-1].last = true
	}
	return q
}

// Empty holds when there is nothing to search for.
func (q *Query) Empty() bool { return len(q.words) == 0 }

func (q *Query) all() uint32 { return 1<<len(q.words) - 1 }

// Look is what one text has of a query.
type Look struct {
	rank Rank // of the text as a name: Exact, Start, WordStart or None
	// The words typed that are a word of the text, start one, or do so but
	// for a typo.
	whole, starts, typos uint32
	edits                [maxWords]uint8
}

// Look compares a text with the query.
func (q *Query) Look(text *Text) Look {
	l := Look{rank: None}
	for _, w := range text.words {
		q.lookWord(&l, w)
	}
	if l.starts != q.all() || len(q.words) == 0 {
		return l // so the text cannot have them in a row either
	}
	l.rank = min(q.rank(text.Key), q.rank(text.written))
	if q.single {
		l.rank = min(l.rank, WordStart)
	}
	return l
}

func (q *Query) rank(name string) Rank {
	rank := None
	for _, typed := range [...]string{q.apart, q.written} {
		switch {
		case name == typed:
			return Exact
		case strings.HasPrefix(name, typed):
			rank = Start
		case rank == None && strings.Contains(name, " "+typed):
			rank = WordStart
		}
	}
	return rank
}

func (q *Query) lookWord(l *Look, text string) {
	for i := range q.words {
		w, bit := &q.words[i], uint32(1)<<i
		switch {
		case strings.HasPrefix(text, w.text):
			l.starts |= bit
			if len(text) == len(w.text) {
				l.whole |= bit
			}
		case w.inside && strings.Contains(text, w.text):
			l.starts |= bit
		case q.Typos && w.letters != nil && l.starts&bit == 0:
			if n := w.typos(text); n > 0 && (l.typos&bit == 0 || n < l.edits[i]) {
				l.typos |= bit
				l.edits[i] = n
			}
		}
	}
	for _, j := range q.joined {
		if strings.HasPrefix(text, j.text) {
			l.starts |= j.mask
			if len(text) == len(j.text) {
				l.whole |= j.mask
			}
		}
	}
}

// Match is how well something matches as a whole.
type Match struct {
	Rank  Rank
	edits int // letters that are wrong
	whole int // words typed that were found as a whole word
}

// Match combines looks at the texts of one thing: its name and what goes
// with it, such as a song's title and its artist. Every word typed must be in
// one of them.
func (q *Query) Match(name Look, more ...Look) Match {
	m, starts, whole, typos := Match{Rank: name.rank}, name.starts, name.whole, name.typos
	for i := range more {
		if more[i].rank < None {
			m.Rank = min(m.Rank, WordStart)
		}
		starts, whole, typos = starts|more[i].starts, whole|more[i].whole, typos|more[i].typos
	}
	m.whole = bits.OnesCount32(whole)
	switch all := q.all(); {
	case all == 0:
		return Match{Rank: None}
	case m.Rank < None:
		return m
	case starts == all:
		m.Rank = Words
		return m
	case starts|typos != all:
		return Match{Rank: None}
	}
	m.Rank = Typo
	for i := range q.words {
		if bit := uint32(1) << i; starts&bit == 0 {
			least := name.edits[i]
			for j := range more {
				if e := more[j].edits[i]; e > 0 && (least == 0 || e < least) {
					least = e
				}
			}
			m.edits += int(least)
		}
	}
	return m
}

// Compare orders matches, better ones first: by rank and by how much is
// wrong. Matches that are equal here may differ in Whole.
func (m Match) Compare(o Match) int {
	return cmp.Or(cmp.Compare(m.Rank, o.Rank), cmp.Compare(m.edits, o.edits))
}

// CompareWhole puts more words found as a whole word first.
func (m Match) CompareWhole(o Match) int { return cmp.Compare(o.whole, m.whole) }

// joining are the words that people put between the artists of a song.
var joining = map[string]bool{"and": true, "feat": true, "ft": true, "featuring": true}

// Joint is a look that has those words, for something several artists are
// credited on, however its texts put it. AsksJoint tells whether it matters.
func (q *Query) Joint() Look {
	l := Look{rank: None}
	for i, w := range q.words {
		if joining[w.text] {
			l.starts |= 1 << i
		}
	}
	return l
}

// AsksJoint holds when the query has such a word next to another one.
func (q *Query) AsksJoint() bool {
	n := bits.OnesCount32(q.Joint().starts)
	return n > 0 && n < len(q.words)
}

// typos returns how many letters are wrong in the word for text to be it: a
// letter left out, added or replaced, or two swapped. It returns 0 for too
// many: more than one, or two in a word of 8 letters.
//
// The last word may be the start of text. Its last letter must be right then:
// otherwise the word before that letter would do, and find far too much.
func (w *word) typos(text string) uint8 {
	n, most := len(w.letters), 1
	if n >= 2*minTypo {
		most = 2
	}
	start := w.last && n >= minTypoStart
	size := utf8.RuneCountInString(text)
	if size < minTypo || size < n-most || !start && size > n+most {
		return 0
	}
	// Row i compares the first i letters of text; three rows are enough.
	var rows [3][maxTypoLetters + 1]uint8
	before, last, row := &rows[0], &rows[1], &rows[2]
	for j := 0; j <= n; j++ {
		last[j] = uint8(j)
	}
	best, i, leastBefore := uint8(most+1), 0, 0
	var previous rune
	for _, r := range text {
		i++
		row[0] = uint8(i)
		least := row[0]
		for j := 1; j <= n; j++ {
			wrong := uint8(1)
			if w.letters[j-1] == r {
				wrong = 0
			}
			d := min(last[j]+1, row[j-1]+1, last[j-1]+wrong)
			if i > 1 && j > 1 && w.letters[j-1] == previous && w.letters[j-2] == r {
				d = min(d, before[j-2]+1)
			}
			row[j] = d
			least = min(least, d)
		}
		if i == size || start && w.letters[n-1] == r {
			best = min(best, row[n])
		}
		if int(least) > most && leastBefore > most {
			break // it only gets worse
		}
		leastBefore = int(least)
		before, last, row = last, row, before
		previous = r
	}
	if int(best) > most {
		return 0
	}
	return best
}
