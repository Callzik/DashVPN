package app.dash;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** Profile selection and settings for the rows shown when the menu opened. */
final class ServerSelection {
    // A first selection can try an unmeasured member. Failover requires a positive result.
    static String bestMember(List<String> tags, Map<String, Integer> delays, boolean initial) {
        String best = null;
        for (String tag : tags) {
            Integer d = delays.get(tag);
            if (d != null && d > 0 && (best == null || d < delays.get(best))) best = tag;
        }
        if (best == null && initial && !tags.isEmpty()) return tags.get(0);
        return best;
    }

    static String role(Server s, Map<String, String> roles) {
        String r = roles.get(s.name);
        return r != null ? r : s.origGroup == Server.LTE ? "lte" : s.both ? "both" : "regular";
    }

    static String apply(List<Server> all, List<Server> targets, String action, Set<String> off,
                        Map<String, String> roles, String pin) {
        for (Server s : targets) {
            if ("off".equals(action)) off.add(s.name);
            else {
                off.remove(s.name);
                if (!"on".equals(action)) roles.put(s.name, action);
            }
        }
        // Keep a profile pin on the same side while any member remains.
        // Follow a moved profile, or return to automatic when it is disabled.
        if (pin.isEmpty() || off.contains(pin)) return "";
        String moved = "";
        boolean affected = false;
        for (Server s : all) {
            if (s.profileId.isEmpty() || !(pin.equals(s.profilePin(false)) || pin.equals(s.profilePin(true)))) continue;
            affected = true;
            if (off.contains(s.name)) continue;
            String r = role(s, roles);
            if ("both".equals(r) || pin.equals(s.profilePin("lte".equals(r)))) return pin;
            moved = s.profilePin("lte".equals(r));
        }
        return affected ? moved : pin;
    }
}
