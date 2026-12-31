package auth

import (
	"testing"

	"github.com/stretchr/testify/require"
)

func TestLogPathLeavesOutCredentials(t *testing.T) {
	for path, want := range map[string]string{
		"/api/cast/secret/stream/1":       "/api/cast/REDACTED/stream/1",
		"/api/cast/secret/tracks/1/cover": "/api/cast/REDACTED/tracks/1/cover",
		"/api/cast/secret":                "/api/cast/REDACTED",
		"/api/cast/secret/":               "/api/cast/REDACTED/",
		"/invite/secret":                  "/invite/REDACTED",
		"/api/stream/1":                   "/api/stream/1",
		"/api/me/cast-tokens":             "/api/me/cast-tokens",
		"/":                               "/",
	} {
		require.Equal(t, want, LogPath(path))
	}
}
