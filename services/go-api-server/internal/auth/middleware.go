package auth

import (
	"errors"
	"log/slog"
	"net/http"
)

func (s *Service) RequireUser(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		user, err := s.UserFromRequest(r)
		if err != nil {
			WriteSessionError(w, r, err)
			return
		}
		next.ServeHTTP(w, r.WithContext(WithUser(r.Context(), user)))
	})
}

func (s *Service) RequireAdmin(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		user, err := s.UserFromRequest(r)
		if err != nil {
			WriteSessionError(w, r, err)
			return
		}
		if !user.IsAdmin {
			http.Error(w, "forbidden", http.StatusForbidden)
			return
		}
		next.ServeHTTP(w, r.WithContext(WithUser(r.Context(), user)))
	})
}

// WriteSessionError answers a request whose user UserFromRequest did not
// find: 401 when they are not signed in, 503 when that could not be checked.
// The second is logged, unless the client has gone.
func WriteSessionError(w http.ResponseWriter, r *http.Request, err error) {
	if errors.Is(err, ErrUnauthorized) {
		http.Error(w, "unauthorized", http.StatusUnauthorized)
		return
	}
	if r.Context().Err() == nil {
		slog.Error("check session", "error", err, "path", LogPath(r.URL.Path), "method", r.Method)
	}
	http.Error(w, "the server cannot check your session right now; try again", http.StatusServiceUnavailable)
}
