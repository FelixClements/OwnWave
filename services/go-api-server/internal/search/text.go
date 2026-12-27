package search

import (
	"strings"
	"unicode"

	"ownwave/api/internal/artists"
)

var (
	// quotes are what people type or tag for an apostrophe.
	quotes = strings.NewReplacer("’", "'", "‘", "'", "ʼ", "'", "′", "'", "`", "'", "´", "'")
	// letters are those that artists.Key keeps, as they are no letter with
	// an accent, but that people type without the stroke.
	letters = strings.NewReplacer("ø", "o", "ł", "l", "đ", "d", "ð", "d", "þ", "th", "æ", "ae", "œ", "oe", "ß", "ss", "ı", "i")
	// unspaced are scripts written without spaces between words.
	unspaced = []*unicode.RangeTable{unicode.Han, unicode.Hiragana, unicode.Katakana, unicode.Thai, unicode.Lao, unicode.Khmer, unicode.Myanmar}
)

// Text is a name to search in, taken apart. It depends on the name alone, so
// it can be kept for the next search.
type Text struct {
	Name string
	// Key is the name as search compares it, which also is what to sort by.
	Key     string
	written string // see spellings
	words   []string
}

// NewText prepares a name.
func NewText(name string) *Text {
	chunks := split(normal(name))
	t := &Text{Name: name}
	t.Key, t.written = spellings(chunks)
	for _, c := range chunks {
		t.words = append(t.words, c.parts...)
		if len(c.parts) > 1 {
			t.words = append(t.words, c.joined)
		}
		if c.tail != "" {
			t.words = append(t.words, c.tail)
		}
	}
	return t
}

// chunk is what stands between two spaces.
type chunk struct {
	// parts are its words: "ac" and "dc" of "AC/DC", "dont" of "Don't".
	parts []string
	// joined is the parts in one: "acdc". It is parts[0] when there is one.
	joined string
	// tail is what follows an apostrophe, such as "amour" in "L'Amour".
	tail string
}

// normal is a text without case and accents, by the rule for artist names,
// and without the other differences search does not care about.
func normal(text string) string {
	return letters.Replace(artists.Key(quotes.Replace(text)))
}

// split takes a normal text apart. A text without any letter or digit, such
// as "!!!", is made of its punctuation; elsewhere punctuation does not count,
// except that "&" and a "+" on its own are "and".
func split(text string) []chunk {
	var out []chunk
	if strings.IndexFunc(text, isWord) < 0 {
		for _, f := range strings.Fields(text) {
			out = append(out, chunk{parts: []string{f}, joined: f})
		}
		return out
	}
	if strings.Contains(text, "&") {
		text = strings.ReplaceAll(text, "&", " and ")
	}
	for _, f := range strings.Fields(text) {
		if f == "+" {
			f = "and"
		}
		if c := splitChunk(f); len(c.parts) > 0 {
			out = append(out, c)
		}
	}
	return out
}

func splitChunk(f string) chunk {
	if strings.IndexFunc(f, func(r rune) bool { return !isWord(r) }) < 0 {
		return chunk{parts: []string{f}, joined: f}
	}
	if strings.ContainsAny(f, "$!") {
		f = spellOut(f)
	}
	var c chunk
	if i := strings.LastIndexByte(f, '\''); i >= 0 {
		// Shorter ones are endings: 's, 'll.
		if tail := strings.TrimRightFunc(f[i+1:], notWord); len(tail) >= 3 && strings.IndexFunc(tail, notWord) < 0 {
			c.tail = tail
		}
		f = strings.ReplaceAll(f, "'", "")
	}
	c.parts = strings.FieldsFunc(f, notWord)
	c.joined = strings.Join(c.parts, "")
	return c
}

// spellOut reads the signs that stand for a letter: "P!nk" and "A$AP".
func spellOut(f string) string {
	runes := []rune(f)
	letter := func(i int) bool { return i >= 0 && i < len(runes) && unicode.IsLetter(runes[i]) }
	for i, r := range runes {
		switch {
		case r == '$' && (letter(i-1) || letter(i+1)):
			runes[i] = 's'
		case r == '!' && letter(i-1) && letter(i+1):
			runes[i] = 'i'
		}
	}
	return string(runes)
}

// isWord holds for what words are made of. Marks are vowels in scripts such
// as Thai; accents are gone by now.
func isWord(r rune) bool {
	return 'a' <= r && r <= 'z' || unicode.IsLetter(r) || unicode.IsDigit(r) || unicode.IsMark(r)
}

func notWord(r rune) bool { return !isWord(r) }

// spellings are a text's words with spaces between them: as they are apart,
// "ac dc live", and as they are written, "acdc live".
func spellings(chunks []chunk) (apart, written string) {
	var a, w strings.Builder
	for i, c := range chunks {
		if i > 0 {
			a.WriteByte(' ')
			w.WriteByte(' ')
		}
		a.WriteString(strings.Join(c.parts, " "))
		w.WriteString(c.joined)
	}
	return a.String(), w.String()
}
