package main

import "time"

// Accessed under Core.mu. A missed probe only counts against the server tested.
type recoveryPolicy struct {
	failed, observed string
	misses           int
	retryDelay       time.Duration
	holdUntil        time.Time
}

func (r *recoveryPolicy) miss(tag string) int {
	if r.failed != tag {
		r.misses = 0
	}
	r.failed = tag
	r.misses++
	return r.misses
}
func (r *recoveryPolicy) observe(tag string, now time.Time) {
	if tag == "" || tag == r.observed {
		return
	}
	if r.observed != "" {
		r.holdUntil = now.Add(time.Minute)
		r.misses = 0
	}
	r.observed = tag
}
func (r *recoveryPolicy) canOptimize(now time.Time) bool { return !now.Before(r.holdUntil) }
func (r *recoveryPolicy) nextDelay() time.Duration {
	r.retryDelay = min(30*time.Second, max(5*time.Second, r.retryDelay*2))
	return r.retryDelay
}
func faster(current, best int) bool { return best > 0 && current-best >= 150 && current*2 >= best*3 }
