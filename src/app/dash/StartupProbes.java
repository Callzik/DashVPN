package app.dash;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** The caller can start using a responsive group while slower probes finish. */
final class StartupProbes {
    private final CountDownLatch first = new CountDownLatch(1);
    private final CountDownLatch all;
    private final AtomicInteger firstDelay = new AtomicInteger();

    StartupProbes(int count) {
        all = new CountDownLatch(count);
    }

    void finished(int delay) {
        if (delay > 0 && firstDelay.compareAndSet(0, delay)) first.countDown();
        all.countDown();
        // No success is possible once the last probe has failed.
        if (all.getCount() == 0) first.countDown();
    }

    boolean awaitAll(long limit) throws InterruptedException {
        return all.await(limit, TimeUnit.MILLISECONDS);
    }

    long grace(long maximum) {
        int delay = firstDelay.get();
        return delay > 0 && delay <= 250 ? Math.min(maximum, 350) : maximum;
    }

    void awaitStart(long limit, long maximum) throws InterruptedException {
        if (maximum == 0) awaitAll(limit);
        else if (first.await(limit, TimeUnit.MILLISECONDS)) awaitAll(grace(maximum));
    }
}
