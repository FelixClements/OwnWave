package main

import (
	"errors"
	"net/http"

	"ownwave/api/internal/library"
	"ownwave/api/internal/stations"
)

// ArtistPage is what an artist's page shows.
type ArtistPage struct {
	library.Artist
	// MainGenres are the genres at least 20% of the artist's songs have, at
	// most three, most songs first.
	MainGenres []string          `json:"main_genres"`
	Releases   []library.Release `json:"releases"`
	// SimilarCount is how many similar songs a station of the artist plays.
	SimilarCount int `json:"similar_count"`
	// Station is the user's station of the artist, if they have one.
	Station *stations.Station `json:"station,omitempty"`
	// Followed says whether the user follows the artist.
	Followed bool `json:"followed"`
}

func (h *Handler) ListArtists(w http.ResponseWriter, r *http.Request) {
	artists, err := h.library.ListArtists(r.Context())
	if err != nil {
		writeInternalError(w, r, "list artists", err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]interface{}{"artists": artists})
}

// GetArtist returns an artist with their songs by release, and the user's
// station of them.
func (h *Handler) GetArtist(w http.ResponseWriter, r *http.Request) {
	user, ok := h.currentUser(w, r)
	if !ok {
		return
	}
	artist, ok := h.artist(w, r, user.ID)
	if !ok {
		return
	}
	page := ArtistPage{Artist: artist}
	var err error
	if page.Releases, err = h.library.ArtistReleases(r.Context(), user.ID, artist.ID); err != nil {
		writeInternalError(w, r, "artist songs", err)
		return
	}
	songs := []string{}
	for _, release := range page.Releases {
		for _, song := range release.Songs {
			songs = append(songs, song.ID)
		}
	}
	if page.MainGenres, err = h.stations.SongMainGenres(r.Context(), songs); err != nil {
		writeInternalError(w, r, "artist genres", err)
		return
	}
	if page.SimilarCount, err = h.stations.SimilarCount(r.Context(), artist.ID); err != nil {
		writeInternalError(w, r, "artist similar songs", err)
		return
	}
	if page.Station, err = h.stations.ForArtist(r.Context(), user.ID, artist.ID); err != nil {
		writeInternalError(w, r, "artist station", err)
		return
	}
	if page.Followed, err = h.personal.Follows(r.Context(), user.ID, artist.ID); err != nil {
		writeInternalError(w, r, "artist followed", err)
		return
	}
	// The songs above are the ones to count, should a scan run in between.
	page.SongCount = len(songs)
	writeJSON(w, http.StatusOK, page)
}

// GetArtistCover returns the cover art of one of the artist's songs (the
// same one every time while their songs are unchanged), 204 without any.
func (h *Handler) GetArtistCover(w http.ResponseWriter, r *http.Request) {
	user, ok := h.currentUser(w, r)
	if !ok {
		return
	}
	artist, ok := h.artist(w, r, user.ID)
	if !ok {
		return
	}
	ids, err := h.library.ArtistCoverCandidates(r.Context(), artist.ID, coverCandidates)
	if err != nil {
		writeInternalError(w, r, "artist cover", err)
		return
	}
	h.writeFirstCover(w, r, "artist cover", ids, wholeDay)
}

// artist reads the {id} artist as the user may see them, answering the request
// itself when there is none.
func (h *Handler) artist(w http.ResponseWriter, r *http.Request, userID string) (library.Artist, bool) {
	id, ok := parseUUIDParam(w, r, "id")
	if !ok {
		return library.Artist{}, false
	}
	artist, err := h.library.GetArtist(r.Context(), userID, id)
	if errors.Is(err, library.ErrNotFound) {
		http.Error(w, "artist not found", http.StatusNotFound)
		return artist, false
	}
	if err != nil {
		writeInternalError(w, r, "get artist", err)
		return artist, false
	}
	return artist, true
}
