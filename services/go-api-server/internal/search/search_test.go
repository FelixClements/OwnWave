package search

import (
	"strings"
	"testing"

	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"

	"ownwave/api/internal/artists"
)

// rank is how well a name on its own answers a query, typos included.
func rank(query, name string) Rank {
	q := Parse(query)
	q.Typos = true
	return q.Match(q.Look(NewText(name))).Rank
}

func TestRanks(t *testing.T) {
	for _, c := range []struct {
		query, name string
		want        Rank
	}{
		{"metallica", "Metallica", Exact},
		{"metal", "Metallica", Start},
		{"metal", "Heavy Metal", WordStart},
		{"heavy met", "The Heavy Metal Band", WordStart},
		{"metal heavy", "Heavy Metal", Words},
		{"allica", "Metallica", None}, // not the start of a word
		{"heavy wood", "Heavy Metal", None},

		// Case and accents, as for artist names.
		{"BEYONCE", "Beyoncé", Exact},
		{"beyoncé", "Beyonce", Exact},
		{"sigur ros", "Sigur Rós", Exact},
		{"trentemoller", "Trentemøller", Exact},
		{"mø", "MO", Exact},

		// Punctuation.
		{"dont stop", "Don't Stop", Exact},
		{"don’t stop", "Dont Stop", Exact},
		{"don't", "Don Toliver", None},
		{"amour", "L'Amour Toujours", WordStart},
		{"blink 182", "blink-182", Exact},
		{"blink-182", "Blink 182", Exact},
		{"blink182", "blink-182", Exact},
		{"acdc", "AC/DC", Exact},
		{"ac dc", "AC/DC", Exact},
		{"rem", "R.E.M.", Exact},
		{"aha", "a-ha", Exact},
		{"simon & garfunkel", "Simon and Garfunkel", Exact},
		{"earth wind and fire", "Earth, Wind & Fire", Exact},
		{"earth fire", "Earth, Wind & Fire", Words},
		{"florence and the machine", "Florence + the Machine", Exact},
		{"asap", "A$AP Rocky", Start},
		{"a$ap", "ASAP Rocky", Start},
		{"pink", "P!nk", Exact},
		{"p!nk", "P!nk", Exact},
		{"cox, carl!", "Carl Cox", Words},
		{"!!!", "!!!", Exact},
		{"!!!", "Help!!!", None},
		{"÷", "÷", Exact},

		// Numbers and short words.
		{"99", "99 Luftballons", Start},
		{"u2", "U2", Exact},
		{"u", "U2", Start},
		{"a", "Be a Star", WordStart},

		// Other scripts.
		{"мумий тролль", "Мумий Тролль", Exact},
		{"мум", "Мумий Тролль", Start},
		{"東京", "東京事変", Start},
		{"事変", "東京事変", WordStart}, // written without spaces
		{"방탄", "방탄소년단", Start},
		{"σας", "ΣΑΣ", Exact},

		// Typos.
		{"metalica", "Metallica", Typo},
		{"metalic", "Metallica", Typo}, // not finished yet
		{"mettalica", "Metallica", Typo},
		{"beatels", "The Beatles", Typo},
		{"nirvanna", "Nirvana", Typo},
		{"quen", "Queen", Typo},
		{"abby road", "Abbey Road", Typo},
		{"tchaikovski", "Tchaikovsky", Typo},
		{"chaikovsky", "Tchaikovsky", Typo},
		{"metalica one", "Metallica", None}, // every word counts
		{"abb", "Ab Ba", None},              // under 4 letters
		{"cot", "Cat", None},
		{"meta", "Metz", Typo},
		{"meta", "Metropolis", None},     // a short start is not guessed at
		{"metrolico", "Metallica", None}, // too far off
		{"2001", "2011", None},           // numbers are right or wrong
		{"blink183", "blink-182", None},
	} {
		assert.Equal(t, c.want, rank(c.query, c.name), "%q in %q", c.query, c.name)
	}
}

// Typos count only when they are asked for.
func TestTyposAreOptional(t *testing.T) {
	q := Parse("metalica")
	require.Equal(t, None, q.Match(q.Look(NewText("Metallica"))).Rank)
}

// The words may be spread over the name and what goes with it, but only the
// name itself can be what was typed.
func TestMatchOverSeveralTexts(t *testing.T) {
	match := func(query string, texts ...string) Rank {
		q := Parse(query)
		q.Typos = true
		looks := make([]Look, len(texts))
		for i, text := range texts {
			looks[i] = q.Look(NewText(text))
		}
		return q.Match(looks[0], looks[1:]...).Rank
	}
	song := []string{"One More Time", "Daft Punk", "Discovery"}
	require.Equal(t, Words, match("daft one more", song...))
	require.Equal(t, Words, match("one more daft", song...))
	require.Equal(t, WordStart, match("daft punk", song...), "the artist, not the name")
	require.Equal(t, WordStart, match("disco", song...))
	require.Equal(t, Typo, match("daft pnuk discovery", song...))
	require.Equal(t, None, match("daft punk homework", song...))
}

func TestCloserMatchesCompare(t *testing.T) {
	best := func(query string, names ...string) string {
		q := Parse(query)
		q.Typos = true
		best, m := "", Match{Rank: None}
		for _, name := range names {
			if n := q.Match(q.Look(NewText(name))); n.Compare(m) < 0 {
				best, m = name, n
			}
		}
		return best
	}
	require.Equal(t, "Tchaikovsky", best("tchaikovski", "Tchaikovskaja", "Tchaikovsky"), "fewer typos")
	require.Equal(t, "Metal", best("metal", "Heavy Metal", "Metallica", "Metal"))
}

// "feat" or "&" between two artists says that the song credits both.
func TestJointCredits(t *testing.T) {
	q := Parse("virtua & akraa")
	require.True(t, q.AsksJoint())
	require.Equal(t, None, q.Match(q.Look(NewText("Song")), q.Look(NewText("Virtua; Akraa"))).Rank)
	require.Equal(t, Words, q.Match(q.Look(NewText("Song")), q.Look(NewText("Virtua; Akraa")), q.Joint()).Rank)
	for _, alone := range []string{"feat", "and", "virtua"} {
		require.False(t, Parse(alone).AsksJoint(), alone)
	}
}

func TestOddInput(t *testing.T) {
	for _, empty := range []string{"", " ", "\t\n"} {
		require.True(t, Parse(empty).Empty(), "%q", empty)
	}
	for _, odd := range []string{"%", "_", `\`, "'", `"`, "\x00", "\xff\xfe", "--", "%%%"} {
		q := Parse(odd)
		q.Typos = true
		require.False(t, q.Empty(), "%q", odd)
		require.Equal(t, None, q.Match(q.Look(NewText("Metallica")), q.Look(NewText("Don't"))).Rank, "%q", odd)
	}
	require.Equal(t, None, rank("met%ica", "Metallica"))
	require.Equal(t, Exact, rank("metallica\x00", "Metallica"))
	require.Equal(t, Exact, rank("100%", "100%"))

	// Long text is cut, not refused.
	long := strings.Repeat("metallica ", 100_000)
	q := Parse(long)
	require.LessOrEqual(t, len(q.words), maxWords)
	require.Equal(t, Words, rank(long, "Metallica"))
	require.Equal(t, None, rank(strings.Repeat("x", 1_000_000), "Metallica"))
	require.Equal(t, None, rank("metallica", strings.Repeat("x", 100_000)))
}

// Two names that are one artist are also the same to search: search may only
// ignore more than artists.Key does, never less.
func TestSearchFollowsTheArtistKey(t *testing.T) {
	for _, name := range []string{
		"Beyoncé", "AC/DC", "Earth, Wind & Fire", "Мумий Тролль", "ΣΑΣ", "ＡＢＣ", "  Amélie   LENS ", "!!!", "P!nk", "東京事変",
		"방탄소년단", "Guns N’ Roses", "İstanbul", "Straße", "Ø [Phase]", "ガガ", "ไทย", "½", "Ünï©ödé",
	} {
		key := artists.Key(name)
		require.Equal(t, normal(name), normal(key), name)
		require.Equal(t, Exact, rank(name, key), name)
		require.Equal(t, Exact, rank(key, name), name)
	}
}
