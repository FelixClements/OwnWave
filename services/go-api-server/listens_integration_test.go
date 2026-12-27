//go:build integration

package main

import (
	"fmt"
	"net/http"
	"strings"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/stretchr/testify/require"

	"ownwave/api/internal/auth"
)

func TestRecordListens(t *testing.T) {
	f := newStationsFixture(t)
	alice, bob := f.user("alice", false), f.user("bob", false)
	track := f.one(`INSERT INTO tracks (path, title) VALUES ('/m/song.flac', 'Song') RETURNING id::text`)
	started := time.Now().Add(-time.Hour).Format(time.RFC3339)
	item := func(id, trackID string) string {
		return fmt.Sprintf(`{"id":%q,"track_id":%q,"started_at":%q,"seconds_heard":12.5,"end_reason":"next","from_type":"liked","from_id":null}`, id, trackID, started)
	}
	batch := func(items ...string) string { return `{"listens":[` + strings.Join(items, ",") + `]}` }
	count := func() string { return f.one(`SELECT COUNT(*)::text FROM listens`) }
	many := func(n int) string {
		items := make([]string, n)
		for i := range items {
			items[i] = item(uuid.NewString(), track)
		}
		return batch(items...)
	}

	// What is not a report of 1 to 100 listens is refused as a whole.
	for name, body := range map[string]string{
		"no body":       "",
		"not JSON":      "listens",
		"no listens":    `{}`,
		"empty":         batch(),
		"too many":      many(101),
		"a wrong type":  batch(item(uuid.NewString(), track), `{"id":7}`),
		"not an object": batch(item(uuid.NewString(), track), `"x"`),
	} {
		rec := f.call(f.h.RecordListens, alice, http.MethodPost, "/", "", body)
		require.Equal(t, http.StatusBadRequest, rec.Code, "%s: %s", name, rec.Body.String())
		require.Equal(t, "0", count(), name)
	}

	// The rest is stored around what cannot be, and both users get the same
	// answer for one id.
	id := uuid.NewString()
	body := batch(
		item(id, track),
		item(uuid.NewString(), uuid.NewString()), // a song that is gone
		// What a browser makes of NaN: no number, and not 0 seconds.
		`{"id":"`+uuid.NewString()+`","track_id":"`+track+`","started_at":"`+started+`","seconds_heard":null,"end_reason":"next","from_type":"liked"}`,
	)
	for i, report := range []struct {
		user auth.User
		want string
	}{{alice, "1"}, {alice, "1"}, {bob, "2"}} {
		rec := f.call(f.h.RecordListens, report.user, http.MethodPost, "/", "", body)
		require.Equal(t, http.StatusNoContent, rec.Code, rec.Body.String())
		require.Empty(t, rec.Body.String())
		require.Equal(t, report.want, count(), "report %d", i)
	}

	rec := f.call(f.h.RecordListens, alice, http.MethodPost, "/", "", many(100))
	require.Equal(t, http.StatusNoContent, rec.Code, rec.Body.String())
	require.Equal(t, "102", count())
}
