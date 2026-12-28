//go:build integration

package auth_test

import (
	"context"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"

	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/stretchr/testify/require"

	"ownwave/api/internal/auth"
	"ownwave/api/internal/testutil/testdb"
)

// testSetupToken stands in for OWNWAVE_SETUP_TOKEN.
const testSetupToken = "test-setup-token-0123456789"

func setupAuthDB(t *testing.T) *pgxpool.Pool { return testdb.NewPool(t) }

func TestFirstUserIsAdminThenInviteOnly(t *testing.T) {
	pool := setupAuthDB(t)
	svc := auth.NewService(pool, auth.WithSetupToken(testSetupToken))
	ctx := context.Background()

	_, _, err := svc.Register(ctx, "alice", "password123", "", testSetupToken)
	require.NoError(t, err)

	users, err := svc.ListUsers(ctx)
	require.NoError(t, err)
	require.Len(t, users, 1)
	require.True(t, users[0].IsAdmin)

	// Once an account exists the setup token opens nothing.
	_, _, err = svc.Register(ctx, "bob", "password123", "", testSetupToken)
	require.ErrorIs(t, err, auth.ErrRegistrationClosed)

	rawInvite, _, err := svc.CreateInvite(ctx, users[0].ID, nil, 24*time.Hour)
	require.NoError(t, err)

	_, invited, err := svc.Register(ctx, "bob", "password123", rawInvite, "")
	require.NoError(t, err)
	require.False(t, invited.IsAdmin)

	_, _, err = svc.Register(ctx, "carol", "password123", rawInvite, "")
	require.ErrorIs(t, err, auth.ErrInvalidInvite)
}

func TestFirstAccountNeedsSetupToken(t *testing.T) {
	pool := setupAuthDB(t)
	svc := auth.NewService(pool, auth.WithSetupToken(testSetupToken))
	ctx := context.Background()

	for name, given := range map[string]string{"missing": "", "wrong": "not-the-token", "prefix": testSetupToken[:10]} {
		_, _, err := svc.Register(ctx, "alice", "password123", "", given)
		require.ErrorIs(t, err, auth.ErrInvalidSetupToken, name)
	}
	// An invite token is no substitute while no account exists.
	_, _, err := svc.Register(ctx, "alice", "password123", testSetupToken, "")
	require.ErrorIs(t, err, auth.ErrInvalidSetupToken)

	users, err := svc.ListUsers(ctx)
	require.NoError(t, err)
	require.Empty(t, users)

	// Surrounding whitespace from a copy-paste is ignored.
	_, admin, err := svc.Register(ctx, "alice", "password123", "", " "+testSetupToken+"\n")
	require.NoError(t, err)
	require.True(t, admin.IsAdmin)
}

func TestFirstAccountWithoutConfiguredSetupTokenIsRefused(t *testing.T) {
	pool := setupAuthDB(t)
	svc := auth.NewService(pool)
	ctx := context.Background()

	_, _, err := svc.Register(ctx, "alice", "password123", "", "")
	require.ErrorIs(t, err, auth.ErrInvalidSetupToken)
}

func TestInviteUsernameMismatchDoesNotBurnInvite(t *testing.T) {
	pool := setupAuthDB(t)
	svc := auth.NewService(pool, auth.WithSetupToken(testSetupToken))
	ctx := context.Background()

	_, admin, err := svc.Register(ctx, "alice", "password123", "", testSetupToken)
	require.NoError(t, err)

	preset := "bob"
	rawInvite, _, err := svc.CreateInvite(ctx, admin.ID, &preset, 24*time.Hour)
	require.NoError(t, err)

	_, _, err = svc.Register(ctx, "not-bob", "password123", rawInvite, "")
	require.ErrorIs(t, err, auth.ErrInvalidInvite)

	_, invited, err := svc.Register(ctx, "bob", "password123", rawInvite, "")
	require.NoError(t, err)
	require.Equal(t, "bob", invited.Username)
}

func TestChangePasswordRevokesOtherSessions(t *testing.T) {
	pool := setupAuthDB(t)
	svc := auth.NewService(pool, auth.WithSetupToken(testSetupToken))
	ctx := context.Background()

	token1, user, err := svc.Register(ctx, "alice", "password123", "", testSetupToken)
	require.NoError(t, err)

	token2, _, err := svc.Login(ctx, "alice", "password123")
	require.NoError(t, err)

	loaded, err := svc.UserFromRequest(requestWithBearer(token1))
	require.NoError(t, err)
	require.Equal(t, user.ID, loaded.ID)

	newToken, err := svc.ChangePassword(ctx, loaded, "password123", "password456")
	require.NoError(t, err)
	require.NotEmpty(t, newToken)

	_, err = svc.UserFromRequest(requestWithBearer(token1))
	require.ErrorIs(t, err, auth.ErrUnauthorized)
	_, err = svc.UserFromRequest(requestWithBearer(token2))
	require.ErrorIs(t, err, auth.ErrUnauthorized)
	_, err = svc.UserFromRequest(requestWithBearer(newToken))
	require.NoError(t, err)
}

func TestPurgeExpired(t *testing.T) {
	pool := setupAuthDB(t)
	svc := auth.NewService(pool, auth.WithSetupToken(testSetupToken))
	ctx := context.Background()

	_, admin, err := svc.Register(ctx, "alice", "password123", "", testSetupToken)
	require.NoError(t, err)

	// Insert expired session
	_, err = pool.Exec(ctx, `
		INSERT INTO sessions (user_id, token_hash, expires_at)
		VALUES ($1::uuid, 'expired-token-hash', NOW() - INTERVAL '1 day')
	`, admin.ID)
	require.NoError(t, err)

	// Insert expired invite
	_, err = pool.Exec(ctx, `
		INSERT INTO user_invites (token_hash, created_by, expires_at)
		VALUES ('expired-invite-hash', $1::uuid, NOW() - INTERVAL '1 day')
	`, admin.ID)
	require.NoError(t, err)

	purged, err := svc.PurgeExpired(ctx)
	require.NoError(t, err)
	require.Equal(t, int64(2), purged)

	// Running again should purge 0
	purgedAgain, err := svc.PurgeExpired(ctx)
	require.NoError(t, err)
	require.Equal(t, int64(0), purgedAgain)
}

func requestWithBearer(token string) *http.Request {
	req := httptest.NewRequest(http.MethodGet, "/", nil)
	req.Header.Set("Authorization", "Bearer "+token)
	return req
}

func TestRequireAdminRejectsNonAdminSession(t *testing.T) {
	pool := setupAuthDB(t)
	svc := auth.NewService(pool, auth.WithSetupToken(testSetupToken))
	ctx := context.Background()

	adminToken, admin, err := svc.Register(ctx, "alice", "password123", "", testSetupToken)
	require.NoError(t, err)
	invite, _, err := svc.CreateInvite(ctx, admin.ID, nil, time.Hour)
	require.NoError(t, err)
	userToken, _, err := svc.Register(ctx, "bob", "password123", invite, "")
	require.NoError(t, err)

	handler := svc.RequireAdmin(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusOK)
	}))
	status := func(token string) int {
		req := httptest.NewRequest(http.MethodGet, "/admin", nil)
		req.Header.Set("Authorization", "Bearer "+token)
		rec := httptest.NewRecorder()
		handler.ServeHTTP(rec, req)
		return rec.Code
	}

	require.Equal(t, http.StatusForbidden, status(userToken))
	require.Equal(t, http.StatusOK, status(adminToken))
}
