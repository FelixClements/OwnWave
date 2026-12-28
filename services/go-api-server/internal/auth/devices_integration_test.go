//go:build integration

package auth_test

import (
	"context"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"

	"github.com/stretchr/testify/require"

	"ownwave/api/internal/auth"
)

func TestDeviceTokensLoginListSlideAndRevoke(t *testing.T) {
	pool := setupAuthDB(t)
	svc := auth.NewService(pool, auth.WithSetupToken(testSetupToken))
	ctx := context.Background()
	_, _, err := svc.Register(ctx, "alice", "password123", "", testSetupToken)
	require.NoError(t, err)

	_, _, _, err = svc.LoginDevice(ctx, "alice", "wrong-password", "Pixel")
	require.ErrorIs(t, err, auth.ErrInvalidCredentials)
	_, _, _, err = svc.LoginDevice(ctx, "nobody", "password123", "Pixel")
	require.ErrorIs(t, err, auth.ErrInvalidCredentials)

	token, user, device, err := svc.LoginDevice(ctx, "alice", "password123", "  Pixel   8  ")
	require.NoError(t, err)
	require.Equal(t, "alice", user.Username)
	require.Empty(t, user.PasswordHash)
	require.Equal(t, "Pixel 8", device.Name)
	require.WithinDuration(t, time.Now().Add(365*24*time.Hour), device.ExpiresAt, time.Minute)

	// The token authenticates as a Bearer header.
	req := httptest.NewRequest("GET", "/api/me", nil)
	req.Header.Set("Authorization", "Bearer "+token)
	got, err := svc.UserFromRequest(req)
	require.NoError(t, err)
	require.Equal(t, user.ID, got.ID)

	// Use slides the expiry once the last use is over an hour old.
	_, err = pool.Exec(ctx, `UPDATE sessions SET expires_at = NOW() + INTERVAL '1 day', last_used_at = NOW() - INTERVAL '2 hours' WHERE id = $1::uuid`, device.ID)
	require.NoError(t, err)
	_, err = svc.UserFromRequest(req)
	require.NoError(t, err)
	var expires time.Time
	require.NoError(t, pool.QueryRow(ctx, `SELECT expires_at FROM sessions WHERE id = $1::uuid`, device.ID).Scan(&expires))
	require.WithinDuration(t, time.Now().Add(365*24*time.Hour), expires, time.Minute)

	// Web sessions are not devices and never slide.
	webToken, _, err := svc.Login(ctx, "alice", "password123")
	require.NoError(t, err)
	devices, err := svc.ListDevices(ctx, user.ID, token)
	require.NoError(t, err)
	require.Len(t, devices, 1)
	require.True(t, devices[0].Current)
	devices, err = svc.ListDevices(ctx, user.ID, webToken)
	require.NoError(t, err)
	require.False(t, devices[0].Current)

	// Another user cannot revoke it; the owner can, and the token stops working.
	other, err := svc.CreateUser(ctx, "bob", "password123")
	require.NoError(t, err)
	require.ErrorIs(t, svc.RevokeDevice(ctx, other.ID, device.ID), auth.ErrDeviceNotFound)
	require.NoError(t, svc.RevokeDevice(ctx, user.ID, device.ID))
	_, err = svc.UserFromRequest(req)
	require.ErrorIs(t, err, auth.ErrUnauthorized)
	require.ErrorIs(t, svc.RevokeDevice(ctx, user.ID, device.ID), auth.ErrDeviceNotFound)
}

// A session that has run out is no session, although its row may still be
// there. So the answer is a 401, not an error of the server.
func TestAnExpiredSessionIsSignedOut(t *testing.T) {
	pool := setupAuthDB(t)
	svc := auth.NewService(pool, auth.WithSetupToken(testSetupToken))
	token, _, err := svc.Register(context.Background(), "alice", "password123", "", testSetupToken)
	require.NoError(t, err)
	get := func(token string) int {
		rec := httptest.NewRecorder()
		svc.RequireUser(http.HandlerFunc(func(http.ResponseWriter, *http.Request) {})).ServeHTTP(rec, requestWithBearer(token))
		return rec.Code
	}
	require.Equal(t, http.StatusOK, get(token))
	require.Equal(t, http.StatusUnauthorized, get("made-up"))
	_, err = pool.Exec(context.Background(), `UPDATE sessions SET expires_at = NOW() - INTERVAL '1 second'`)
	require.NoError(t, err)
	require.Equal(t, http.StatusUnauthorized, get(token))
}
