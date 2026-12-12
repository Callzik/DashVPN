package app.dash;

/** Session policy. Times are elapsed milliseconds, independent of wall clock changes. */
final class Recovery {
    private String failed = "", observed = "";
    private int misses, retries;
    private long holdUntil;

    synchronized void reset() {
        failed = observed = "";
        misses = retries = 0;
        holdUntil = 0;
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
            holdUntil = now + 60000;
            answered();
        }
        observed = tag;
    }

    synchronized boolean canOptimize(long now) { return now >= holdUntil; }

    static boolean faster(int current, int best) {
        return best > 0 && current - best >= 150 && current * 2L >= best * 3L;
    }

    synchronized long nextDelay() {
        long delay = Math.min(30000L, 5000L << retries);
        retries = Math.min(3, retries + 1);
        return delay;
    }

    synchronized void online() { retries = 0; }
}
