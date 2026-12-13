package app.dash;

import static app.dash.WlDecision.*;
import java.util.*;

public final class WlDecisionTest {
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    public static void main(String[] args) {
        check(classify(false, 0) == NONET && classify(true, 0) == ON);
        check(classify(true, 1) == ON && classify(true, 2) == OFF);
        check(ongoing(ON, classify(false, 1), 1) == ON);
        check(ongoing(ON, classify(false, 2), 2) == OFF);
        check(confirm(OFF, ON, UNKNOWN) && !confirm(OFF, ON, ON));
        check(!confirm(OFF, OFF, ON) && confirm(OFF, NONET, ON));
        check(confirm(ON, NONET, UNKNOWN) && !confirm(ON, NONET, NONET));
        Map<String,Integer> delays = new HashMap<>();
        delays.put("a", 19);
        delays.put("b", 50);
        delays.put("c", 100);
        Set<String> frozen = new HashSet<>(), failed = new HashSet<>();
        check("a".equals(candidate(delays, frozen, failed)));
        frozen.add("a");
        check("b".equals(candidate(delays, frozen, failed)));
        failed.add("b");
        check("c".equals(candidate(delays, frozen, failed)));
        failed.add("c");
        check("b".equals(candidate(delays, frozen, failed)));
        frozen.addAll(delays.keySet());
        check(candidate(delays, frozen, failed) == null);
        System.out.println("WlDecisionTest: ok");
    }
}
