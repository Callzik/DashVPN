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
        for (long ms : new long[]{5000,10000,20000,30000,60000,120000,120000})
            check(r.nextDelay(0) == ms);
        r.online(1000);
        check(r.nextDelay(60999) == 120000);
        r.online(61000);
        check(r.nextDelay(121000) == 5000);
        r.reset();
        check(r.missed("C") == 1 && r.canOptimize(101) && r.nextDelay(101) == 5000);
        r.observe("a", 0);
        r.observe("b", 10000);
        r.observe("a", 50000);
        r.observe("b", 90000);
        r.observe("c", 240000);
        check(!r.canOptimize(389999) && r.canOptimize(390000));
        r.leftFailed("b", 100);
        check(!r.prefer("b", 10, "a", 100, 101));
        check(r.prefer("a", 100, "b", 10, 101));
        check(r.prefer("b", 10, null, 0, 101));
        check(r.prefer("b", 10, "a", 100, 120100));
        for (int i = 1; i <= 21; i++) {
            boolean scan = i == 2 || i == 3 || i == 5 || i == 9 || i == 15 || i == 21;
            check(Recovery.scanProfile(i) == scan);
        }
        r.reset();
        check(r.canOptimize(102) && r.prefer("b", 10, "a", 100, 102));
        System.out.println("Recovery tests passed");
    }
}
