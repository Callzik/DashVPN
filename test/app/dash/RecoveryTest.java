package app.dash;

public class RecoveryTest {
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    public static void main(String[] args) {
        Recovery r = new Recovery();
        check(r.missed("A") == 1 && r.missed("B") == 1 && r.missed("B") == 2);
        r.answered();
        check(r.missed("B") == 1);
        r.observe("B", 0);
        check(r.canOptimize(0));
        r.observe("C", 100);
        r.observe("C", 30000);
        check(!r.canOptimize(60099) && r.canOptimize(60100));
        check(r.missed("C") == 1 && r.missed("C") == 2);
        check(!Recovery.faster(349, 200) && !Recovery.faster(600, 401));
        check(Recovery.faster(450, 300) && !Recovery.faster(450, 0));
        for (long ms : new long[]{5000,10000,20000,30000,30000}) check(r.nextDelay() == ms);
        r.online();
        check(r.nextDelay() == 5000);
        r.reset();
        check(r.missed("C") == 1 && r.canOptimize(101) && r.nextDelay() == 5000);
        System.out.println("Recovery tests passed");
    }
}
