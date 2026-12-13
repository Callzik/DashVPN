package app.dash;

public class StartupProbesTest {
    public static void main(String[] args) throws Exception {
        StartupProbes failed = new StartupProbes(2);
        failed.finished(-1);
        failed.finished(-1);
        long start = System.nanoTime();
        failed.awaitStart(3000, 1500);
        if (System.nanoTime() - start > 1000000000L) throw new AssertionError("all failed but still waited");

        StartupProbes quick = new StartupProbes(3);
        quick.finished(-1);
        quick.finished(250);
        if (quick.grace(1500) != 350 || quick.grace(50) != 50) throw new AssertionError("fast grace");
        start = System.nanoTime();
        quick.awaitStart(3000, 1500);
        long ms = (System.nanoTime() - start) / 1000000;
        if (ms < 300 || ms > 1300 || quick.awaitAll(0)) throw new AssertionError("tail " + ms);
        quick.finished(670);
        if (!quick.awaitAll(0)) throw new AssertionError("late result");
        StartupProbes slow = new StartupProbes(1);
        slow.finished(251);
        if (slow.grace(1500) != 1500) throw new AssertionError("slow grace");
        System.out.println("StartupProbesTest passed, fast grace " + ms + " ms");
    }
}
