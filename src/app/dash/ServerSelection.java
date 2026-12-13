package app.dash;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** Settings for the concrete rows shown when the menu opened. */
final class ServerSelection {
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
