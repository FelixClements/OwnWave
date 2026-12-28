package main

import (
	"sync"
	"time"
)

// userRate limits how often each user may do something: burst times at once,
// and perSecond more every second.
type userRate struct {
	burst    int
	interval time.Duration
	now      func() time.Time

	mu sync.Mutex
	// until is when each user's budget is whole again. There is one for every
	// user who did it since the start, so it needs no bound.
	until map[string]time.Time
}

func newUserRate(burst, perSecond int) *userRate {
	return &userRate{burst: burst, interval: time.Second / time.Duration(perSecond), now: time.Now, until: map[string]time.Time{}}
}

// Take takes one from the user's budget. When it is used up it takes nothing
// and returns how long it is until there is one again.
func (l *userRate) Take(userID string) (wait time.Duration) {
	l.mu.Lock()
	defer l.mu.Unlock()
	now := l.now()
	until := l.until[userID]
	if until.Before(now) {
		until = now
	}
	until = until.Add(l.interval)
	if wait := until.Sub(now) - time.Duration(l.burst)*l.interval; wait > 0 {
		return wait
	}
	l.until[userID] = until
	return 0
}
