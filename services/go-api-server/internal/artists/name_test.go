package artists

import (
	"testing"

	"github.com/stretchr/testify/require"
)

func TestSplitOnlyAtSemicolonsAndGuests(t *testing.T) {
	for credit, want := range map[string][]string{
		"Virtua; Akraa":               {"Virtua", "Akraa"},
		"Virtua;Akraa ; Third":        {"Virtua", "Akraa", "Third"},
		"Oxia feat. Miss Kittin":      {"Oxia", "Miss Kittin"},
		"Oxia Ft. Miss Kittin":        {"Oxia", "Miss Kittin"},
		"Oxia FEATURING Miss Kittin":  {"Oxia", "Miss Kittin"},
		"Oxia, feat. Miss Kittin":     {"Oxia", "Miss Kittin"},
		"Oxia (feat. Miss Kittin)":    {"Oxia", "Miss Kittin"},
		"Oxia [featuring A]; B":       {"Oxia", "A", "B"},
		"A; feat. B":                  {"A", "B"},
		"A feat. B ft. C":             {"A", "B", "C"},
		"Beyoncé; BEYONCE":            {"Beyoncé"},
		"  Amelie   Lens ":            {"Amelie Lens"},
		"AC/DC":                       {"AC/DC"},
		"KI/KI":                       {"KI/KI"},
		"Earth, Wind & Fire":          {"Earth, Wind & Fire"},
		"Simon and Garfunkel":         {"Simon and Garfunkel"},
		"Above & Beyond vs. Andy":     {"Above & Beyond vs. Andy"},
		"Sound x Vision with Friends": {"Sound x Vision with Friends"},
		"Little Feat":                 {"Little Feat"},
		"Little Feat & Friends":       {"Little Feat & Friends"},
		"Defeat. The":                 {"Defeat. The"},
		"Artists Featuring":           {"Artists Featuring"},
		"!!!":                         {"!!!"},
		"Unknown Artist":              nil,
		"unknown artist; Oxia":        {"Oxia"},
		" ; ":                         nil,
		"":                            nil,
	} {
		require.Equal(t, want, Split(credit), credit)
	}
}

func TestKeyIgnoresCaseAccentsAndSpacesOnly(t *testing.T) {
	for name, want := range map[string]string{
		"Beyoncé":            "beyonce",
		"Beyonce\u0301":      "beyonce",
		"beyonce":            "beyonce",
		"  Amélie   LENS ":   "amelie lens",
		"AC/DC":              "ac/dc",
		"ac dc":              "ac dc",
		"!!!":                "!!!",
		"P!nk":               "p!nk",
		"Earth, Wind & Fire": "earth, wind & fire",
		"Мумий Тролль":       "мумии тролль",
		"ＡＢＣ":                "abc",
		"ΣΑΣ":                Key("Σας"),
	} {
		require.Equal(t, want, Key(name), name)
	}
}

// Plain ASCII takes a short cut in Key; the rule is the same as for a name
// with an accent.
func TestKeyOfASCIINames(t *testing.T) {
	for c := byte(0); c < 0x80; c++ {
		name := " A" + string(c) + string(c) + "z"
		require.Equal(t, Key(name)+"e", Key(name+"é"), "%q", name)
	}
}
