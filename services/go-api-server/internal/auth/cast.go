package auth

import (
	"context"
	"errors"
	"net/http"
	"strings"
	"time"

	"github.com/go-chi/chi/v5"
	"github.com/jackc/pgx/v5"
)

// castTTL is how long a cast token works. Use does not extend it. It has to
// outlast the songs that an app sends to the TV ahead of time.
const castTTL = 24 * time.Hour

// CastToken lets a TV or speaker fetch songs and covers, and nothing else.
type CastToken struct {
	Token     string    `json:"token"`
	ExpiresAt time.Time `json:"expires_at"`
}

// CreateCastToken makes a cast token for the session of sessionToken, and ends
// with it. Earlier ones go on working: the TV may still have songs with them.
func (s *Service) CreateCastToken(ctx context.Context, sessionToken string) (CastToken, error) {
	token, err := GenerateToken()
	if err != nil {
		return CastToken{}, err
	}
	c := CastToken{Token: token}
	err = s.pool.QueryRow(ctx, `
		INSERT INTO cast_tokens (token_hash, session_id, expires_at)
		SELECT $1, id, NOW() + make_interval(secs => $3)
		FROM sessions
		WHERE token_hash = $2 AND expires_at > NOW()
		RETURNING expires_at
	`, HashToken(token), HashToken(sessionToken), castTTL.Seconds()).Scan(&c.ExpiresAt)
	if errors.Is(err, pgx.ErrNoRows) {
		return CastToken{}, ErrUnauthorized
	}
	if err != nil {
		return CastToken{}, err
	}
	return c, nil
}

func (s *Service) userByCastToken(ctx context.Context, token string) (User, error) {
	var u User
	err := s.pool.QueryRow(ctx, `
		SELECT u.id::text, u.username, u.email, u.full_name, u.is_admin
		FROM cast_tokens c
		JOIN sessions s ON s.id = c.session_id
		JOIN users u ON u.id = s.user_id
		WHERE c.token_hash = $1 AND c.expires_at > NOW() AND s.expires_at > NOW()
	`, HashToken(token)).Scan(&u.ID, &u.Username, &u.Email, &u.FullName, &u.IsAdmin)
	if errors.Is(err, pgx.ErrNoRows) {
		return User{}, ErrUnauthorized
	}
	return u, err
}

// RequireCastToken admits requests with a cast token as the {token} of their
// path. A session's own token is not one.
func (s *Service) RequireCastToken(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		user, err := s.userByCastToken(r.Context(), chi.URLParam(r, "token"))
		if err != nil {
			WriteSessionError(w, r, err)
			return
		}
		next.ServeHTTP(w, r.WithContext(WithUser(r.Context(), user)))
	})
}

// LogPath is a request's path without the credentials that some paths hold:
// invite tokens and cast tokens.
func LogPath(path string) string {
	if strings.HasPrefix(path, "/invite/") {
		return "/invite/REDACTED"
	}
	if rest, ok := strings.CutPrefix(path, "/api/cast/"); ok {
		_, after, found := strings.Cut(rest, "/")
		if found {
			after = "/" + after
		}
		return "/api/cast/REDACTED" + after
	}
	return path
}
