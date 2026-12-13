package app.dash;

import java.util.Map;
import java.util.Set;

final class WlDecision {
    static final int UNKNOWN = -1, OFF = 0, ON = 1, NONET = 2;

    static int classify(boolean domestic, int foreign) {
        if (foreign >= 2) return OFF;
        if (domestic) return ON;
        return foreign == 1 ? OFF : NONET;
    }

    // One reachable foreign site can be an exception in an operator's allowlist.
    static int ongoing(int previous, int measured, int foreign) {
        return previous == ON && measured == OFF && foreign < 2 ? ON : measured;
    }

    static boolean confirm(int previous, int measured, int pending) {
        return measured != previous && measured != pending && (measured == ON || measured == NONET);
    }

    // Try another responder next time if the fastest one stalled on a real download.
    static String candidate(Map<String, Integer> delays, Set<String> frozen, Set<String> failed) {
        String best = null, retry = null;
        for (String tag : delays.keySet()) {
            if (delays.get(tag) <= 0 || frozen.contains(tag)) continue;
            if (retry == null || delays.get(tag) < delays.get(retry)) retry = tag;
            if (!failed.contains(tag) && (best == null || delays.get(tag) < delays.get(best))) best = tag;
        }
        return best != null ? best : retry;
    }
}
