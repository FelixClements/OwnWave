package main

import (
	"testing"
	"time"

	"github.com/stretchr/testify/require"
)

func TestUserRate(t *testing.T) {
	now := time.Unix(1000, 0)
	l := newUserRate(10, 5)
	l.now = func() time.Time { return now }
	take := func(user string) (n int, wait time.Duration) {
		for {
			if wait = l.Take(user); wait > 0 {
				return n, wait
			}
			n++
		}
	}
	n, wait := take("alice")
	require.Equal(t, 10, n)
	require.Equal(t, 200*time.Millisecond, wait)
	now = now.Add(wait)
	n, _ = take("alice")
	require.Equal(t, 1, n, "after the wait there is one, and being refused cost nothing")
	n, _ = take("bob")
	require.Equal(t, 10, n, "each user has a budget")
	now = now.Add(time.Second)
	n, _ = take("alice")
	require.Equal(t, 5, n)
	now = now.Add(time.Hour)
	n, _ = take("alice")
	require.Equal(t, 10, n, "it does not grow past the burst")
}
