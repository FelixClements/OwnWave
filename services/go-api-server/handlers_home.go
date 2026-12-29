package main

import (
	"errors"
	"log/slog"
	"net/http"
	"time"

	"ownwave/api/internal/home"
)

// GetHome returns what the Home page shows the user.
func (h *Handler) GetHome(w http.ResponseWriter, r *http.Request) {
	user, ok := h.currentUser(w, r)
	if !ok {
		return
	}
	page, err := h.home.Get(r.Context(), user.ID, time.Now())
	switch {
	case err == nil:
		writeJSON(w, http.StatusOK, page)
	case r.Context().Err() != nil:
		// The client has gone, and nobody reads the answer.
		w.WriteHeader(http.StatusServiceUnavailable)
	case errors.Is(err, home.ErrUnavailable):
		slog.Error("home", "error", err, "path", r.URL.Path, "method", r.Method)
		http.Error(w, "the server cannot reach its database right now; try again", http.StatusServiceUnavailable)
	default:
		writeInternalError(w, r, "home", err)
	}
}
