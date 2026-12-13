package main

import "time"

// Accessed under Core.mu. A missed probe only counts against the server tested.
type recoveryPolicy struct {
	failed, observed                                     string
	misses                                               int
	retryDelay                                           time.Duration
	holdUntil, onlineSince, previousChange, recentChange time.Time
	lastBad                                              string
	avoidUntil                                           time.Time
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
		hold := time.Minute
		if !r.previousChange.IsZero() && now.Sub(r.previousChange) <= 2*time.Minute {
			hold = 5 * time.Minute
		}
		if until := now.Add(hold); until.After(r.holdUntil) {
			r.holdUntil = until
		}
		r.previousChange, r.recentChange = r.recentChange, now
		r.misses = 0
	}
	r.observed = tag
}
func (r *recoveryPolicy) canOptimize(now time.Time) bool { return !now.Before(r.holdUntil) }
func (r *recoveryPolicy) online(now time.Time) {
	if r.onlineSince.IsZero() {
		r.onlineSince = now
	}
}

func (r *recoveryPolicy) nextDelay(now time.Time) time.Duration {
	if !r.onlineSince.IsZero() && now.Sub(r.onlineSince) >= time.Minute {
		r.retryDelay = 0
	}
	r.onlineSince = time.Time{}
	if r.retryDelay < 30*time.Second {
		r.retryDelay = min(30*time.Second, max(5*time.Second, r.retryDelay*2))
	} else {
		r.retryDelay = min(2*time.Minute, r.retryDelay*2)
	}
	return r.retryDelay
}

// Keep checking the active member every tick, but back off full profile scans.
func scanProfile(misses int) bool {
	return misses == 2 || misses == 3 || misses == 5 || (misses >= 9 && (misses-9)%6 == 0)
}

func (r *recoveryPolicy) leftFailed(tag string, now time.Time) {
	r.lastBad, r.avoidUntil = tag, now.Add(2*time.Minute)
}

func (r *recoveryPolicy) prefer(candidate string, delay int, best string, bestDelay int, now time.Time) bool {
	if delay <= 0 {
		return false
	}
	if best == "" {
		return true
	}
	if now.Before(r.avoidUntil) && (r.lastBad == candidate) != (r.lastBad == best) {
		return r.lastBad != candidate
	}
	return delay < bestDelay
}

func faster(current, best int) bool { return best > 0 && current-best >= 150 && current*2 >= best*3 }
