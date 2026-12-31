//go:build integration

package main

import (
	"bytes"
	"context"
	"encoding/json"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/stretchr/testify/require"

	"ownwave/api/internal/auth"
	"ownwave/api/internal/testutil/testdb"
)

// TestCastToken goes through the router: what counts is which paths a token
// opens, and that nothing else does.
func TestCastToken(t *testing.T) {
	pool := testdb.NewPool(t)
	ctx := context.Background()
	music := t.TempDir()
	song := filepath.Join(music, "song.flac")
	require.NoError(t, os.WriteFile(song, []byte("fLaC and the rest"), 0o644))
	h := NewHandler(pool, Config{MusicDir: music, FFmpegPath: "false"})
	router := newRouter(h, "")
	var trackID string
	require.NoError(t, pool.QueryRow(ctx, `INSERT INTO tracks (path, title) VALUES ($1, 'Song') RETURNING id::text`, song).Scan(&trackID))
	user, err := h.auth.CreateUser(ctx, "alice", "password123")
	require.NoError(t, err)

	do := func(method, path, bearer string, header ...string) *httptest.ResponseRecorder {
		req := httptest.NewRequest(method, path, nil)
		if bearer != "" {
			req.Header.Set("Authorization", "Bearer "+bearer)
		}
		for i := 0; i < len(header); i += 2 {
			req.Header.Set(header[i], header[i+1])
		}
		rec := httptest.NewRecorder()
		router.ServeHTTP(rec, req)
		return rec
	}
	signIn := func() (string, auth.Device) {
		token, _, device, err := h.auth.LoginDevice(ctx, "alice", "password123", "Pixel")
		require.NoError(t, err)
		return token, device
	}
	cast := func(bearer string) string {
		rec := do(http.MethodPost, "/api/me/cast-tokens", bearer)
		require.Equal(t, http.StatusCreated, rec.Code, rec.Body.String())
		require.Equal(t, "no-store", rec.Header().Get("Cache-Control"))
		var got auth.CastToken
		require.NoError(t, json.Unmarshal(rec.Body.Bytes(), &got))
		require.WithinDuration(t, time.Now().Add(24*time.Hour), got.ExpiresAt, time.Minute)
		return got.Token
	}
	stream := func(token string) string { return "/api/cast/" + token + "/stream/" + trackID }

	device, info := signIn()
	require.Equal(t, http.StatusUnauthorized, do(http.MethodPost, "/api/me/cast-tokens", "").Code)
	token := cast(device)

	// It opens the song, also a part of it, and its cover.
	rec := do(http.MethodGet, stream(token)+"?quality=original", "")
	require.Equal(t, http.StatusOK, rec.Code)
	require.Equal(t, "fLaC and the rest", rec.Body.String())
	rec = do(http.MethodGet, stream(token)+"?quality=original", "", "Range", "bytes=5-7")
	require.Equal(t, http.StatusPartialContent, rec.Code)
	require.Equal(t, "and", rec.Body.String())
	require.NotEqual(t, http.StatusUnauthorized, do(http.MethodGet, "/api/cast/"+token+"/tracks/"+trackID+"/cover", "").Code)
	require.Equal(t, http.StatusNotFound, do(http.MethodGet, "/api/cast/"+token+"/stream/"+uuid.NewString(), "").Code)

	// It opens nothing else, and is no session.
	for _, path := range []string{"/api/me", "/api/tracks", "/api/stream/" + trackID, "/api/tracks/" + trackID + "/cover"} {
		require.Equal(t, http.StatusUnauthorized, do(http.MethodGet, path, token).Code, path)
	}
	require.Equal(t, http.StatusUnauthorized, do(http.MethodPost, "/api/me/cast-tokens", token).Code)
	require.Equal(t, http.StatusNotFound, do(http.MethodGet, "/api/cast/"+token+"/me", "").Code)

	// A session's token is no cast token, and neither is one that was made up.
	require.Equal(t, http.StatusUnauthorized, do(http.MethodGet, stream(device), "").Code)
	require.Equal(t, http.StatusUnauthorized, do(http.MethodGet, stream("made-up"), device).Code)

	// A new one leaves the one before alone, and use does not extend it.
	second := cast(device)
	require.Equal(t, http.StatusOK, do(http.MethodGet, stream(token), "").Code)
	_, err = pool.Exec(ctx, `UPDATE cast_tokens SET expires_at = NOW() - INTERVAL '1 second' WHERE token_hash = $1`, auth.HashToken(token))
	require.NoError(t, err)
	require.Equal(t, http.StatusUnauthorized, do(http.MethodGet, stream(token), "").Code)
	require.Equal(t, http.StatusOK, do(http.MethodGet, stream(second), "").Code)
	purged, err := h.auth.PurgeExpired(ctx)
	require.NoError(t, err)
	require.EqualValues(t, 1, purged)

	// It ends with its device, and only with that one.
	other, _ := signIn()
	third := cast(other)
	require.NoError(t, h.auth.RevokeDevice(ctx, user.ID, info.ID))
	require.Equal(t, http.StatusUnauthorized, do(http.MethodGet, stream(second), "").Code)
	require.Equal(t, http.StatusOK, do(http.MethodGet, stream(third), "").Code)
	require.Equal(t, http.StatusOK, do(http.MethodPost, "/api/logout", other).Code)
	require.Equal(t, http.StatusUnauthorized, do(http.MethodGet, stream(third), "").Code)

	// A session that has run out takes its tokens along, before it is purged.
	last, _ := signIn()
	fourth := cast(last)
	_, err = pool.Exec(ctx, `UPDATE sessions SET expires_at = NOW() - INTERVAL '1 second'`)
	require.NoError(t, err)
	require.Equal(t, http.StatusUnauthorized, do(http.MethodGet, stream(fourth), "").Code)

	// The access log does not show it.
	var log bytes.Buffer
	before := slog.Default()
	slog.SetDefault(slog.New(slog.NewTextHandler(&log, nil)))
	defer slog.SetDefault(before)
	do(http.MethodGet, stream(fourth), "")
	require.Contains(t, log.String(), "/api/cast/REDACTED/stream/"+trackID)
	require.False(t, strings.Contains(log.String(), fourth))
}
