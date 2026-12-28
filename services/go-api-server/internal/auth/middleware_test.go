package auth

import (
	"bytes"
	"context"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"testing"

	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/stretchr/testify/require"
)

func TestRequireUserRejectsMissingToken(t *testing.T) {
	s := &Service{}
	called := false
	handler := s.RequireUser(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		called = true
	}))

	req := httptest.NewRequest(http.MethodGet, "/", nil)
	rec := httptest.NewRecorder()
	handler.ServeHTTP(rec, req)

	require.Equal(t, http.StatusUnauthorized, rec.Code)
	require.False(t, called)
}

func TestRequireAdminRejectsMissingToken(t *testing.T) {
	s := &Service{}
	handler := s.RequireAdmin(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {}))

	req := httptest.NewRequest(http.MethodGet, "/", nil)
	rec := httptest.NewRecorder()
	handler.ServeHTTP(rec, req)

	require.Equal(t, http.StatusUnauthorized, rec.Code)
}

func TestUserFromContext(t *testing.T) {
	req := httptest.NewRequest(http.MethodGet, "/", nil)
	user := User{ID: "1", Username: "admin", IsAdmin: true}
	ctx := WithUser(req.Context(), user)
	got, ok := UserFromContext(ctx)
	require.True(t, ok)
	require.Equal(t, user.ID, got.ID)
}

// A database that cannot be reached says nothing about the session: the
// caller must not be told they are signed out, and is not let in either.
func TestSessionCheckWithoutADatabaseIsNoSignOut(t *testing.T) {
	pool, err := pgxpool.New(context.Background(), "postgres://nobody@127.0.0.1:1/none?sslmode=disable&connect_timeout=2")
	require.NoError(t, err)
	t.Cleanup(pool.Close)
	s := NewService(pool)
	var logged bytes.Buffer
	before := slog.Default()
	slog.SetDefault(slog.New(slog.NewTextHandler(&logged, nil)))
	t.Cleanup(func() { slog.SetDefault(before) })

	gone, cancel := context.WithCancel(context.Background())
	cancel()
	for name, guard := range map[string]func(http.Handler) http.Handler{"user": s.RequireUser, "admin": s.RequireAdmin} {
		called := false
		handler := guard(http.HandlerFunc(func(http.ResponseWriter, *http.Request) { called = true }))
		for _, auth := range []func(*http.Request){
			func(r *http.Request) { r.Header.Set("Authorization", "Bearer some-token") },
			func(r *http.Request) { r.AddCookie(&http.Cookie{Name: SessionCookieName, Value: "some-token"}) },
		} {
			logged.Reset()
			req := httptest.NewRequest(http.MethodGet, "/api/me", nil)
			auth(req)
			rec := httptest.NewRecorder()
			handler.ServeHTTP(rec, req)
			require.Equal(t, http.StatusServiceUnavailable, rec.Code, name)
			require.NotContains(t, rec.Body.String(), "127.0.0.1", "what failed stays on the server")
			require.Contains(t, logged.String(), "check session")
			require.NotContains(t, logged.String(), "some-token")

			// A client that has gone is no fault of the server.
			logged.Reset()
			rec = httptest.NewRecorder()
			handler.ServeHTTP(rec, req.WithContext(gone))
			require.Equal(t, http.StatusServiceUnavailable, rec.Code, name)
			require.Empty(t, logged.String(), name)
		}
		// Without a token there is nothing to look up.
		rec := httptest.NewRecorder()
		handler.ServeHTTP(rec, httptest.NewRequest(http.MethodGet, "/api/me", nil))
		require.Equal(t, http.StatusUnauthorized, rec.Code, name)
		require.False(t, called, name)
	}
}
