package app.dash;

/** Session policy. Times are elapsed milliseconds, independent of wall clock changes. */
final class Recovery {
    private String failed = "", observed = "";
    private static final long[] RETRY_MS = {5000, 10000, 20000, 30000, 60000, 120000};
    private int misses, retries;
    private long holdUntil, onlineSince = -1, previousChange = -1, recentChange = -1;
    private String lastBad = "";
    private long avoidUntil;

    synchronized void reset() {
        failed = observed = "";
        misses = retries = 0;
        holdUntil = avoidUntil = 0;
        previousChange = recentChange = onlineSince = -1;
        lastBad = "";
    }

    synchronized int missed(String tag) {
        if (!tag.equals(failed)) misses = 0;
        failed = tag;
        return ++misses;
    }

    synchronized void answered() {
        failed = "";
        misses = 0;
    }

    synchronized void observe(String tag, long now) {
        if (tag.isEmpty() || tag.equals(observed)) return;
        if (!observed.isEmpty()) {
            boolean burst = previousChange >= 0 && now - previousChange <= 120000;
            holdUntil = Math.max(holdUntil, now + (burst ? 300000 : 60000));
            previousChange = recentChange;
            recentChange = now;
            answered();
        }
        observed = tag;
    }

    synchronized boolean canOptimize(long now) { return now >= holdUntil; }

    static boolean faster(int current, int best) {
        return best > 0 && current - best >= 150 && current * 2L >= best * 3L;
    }

    // A brief reconnection must not restart a long series of retries at 5 seconds.
    synchronized long nextDelay(long now) {
        if (onlineSince >= 0 && now - onlineSince >= 60000) retries = 0;
        onlineSince = -1;
        long delay = RETRY_MS[retries];
        retries = Math.min(RETRY_MS.length - 1, retries + 1);
        return delay;
    }

    synchronized void online(long now) {
        if (onlineSince < 0) onlineSince = now;
    }

    // Still probe the selected member every tick. Space out scans of the whole profile.
    static boolean scanProfile(int misses) {
        return misses == 2 || misses == 3 || misses == 5 || (misses >= 9 && (misses - 9) % 6 == 0);
    }

    synchronized void leftFailed(String tag, long now) {
        lastBad = tag;
        avoidUntil = now + 120000;
    }

    synchronized boolean prefer(String candidate, int delay, String best, int bestDelay, long now) {
        if (delay <= 0) return false;
        if (best == null) return true;
        if (now < avoidUntil && lastBad.equals(candidate) != lastBad.equals(best))
            return !lastBad.equals(candidate);
        return delay < bestDelay;
    }
}
