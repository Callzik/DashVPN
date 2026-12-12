package app.dash;

import java.util.Map;

/** One server from the subscription, already converted to a sing-box outbound. */
public final class Server {
    public static final int REGULAR = 0;
    public static final int LTE = 1;
    public static final int EXCLUDED = 2;

    public String rawName;
    String fingerprint = "";
    String key(String scope) {
        return scope.isEmpty() || fingerprint.isEmpty() ? "" : scope + ":" + fingerprint;
    }
    // Only named multi-outbound JSON configs have a profile. Its key is scoped to the subscription.
    public String profile = "", profileId = "";

    String profilePin(boolean lte) {
        return profileId.isEmpty() ? "" : (lte ? "@lte:" : "@profile:") + profileId;
    }

    boolean inProfile(String pin) {
        return !profileId.isEmpty() && group != EXCLUDED &&
                ((group == REGULAR && profilePin(false).equals(pin))
                || ((group == LTE || both) && profilePin(true).equals(pin)));
    }
    /** Name of the subscription this server came from. */
    public String sub = "";
    public String name;
    public String tag;
    public int group;
    /** Turned off by the user: kept in the list, left out of the core. {@link #group} is then EXCLUDED. */
    public boolean off;
    public int origGroup;
    /** The user put this server into the LTE group too; {@link #group} is then REGULAR. */
    public boolean both;
    public String excludeReason;
    public Map<String, Object> outbound;
    /** Real server address (outbound may point at the local Xray). */
    public String host = "";
    /**
     * Xray outbound for transports sing-box lacks (xhttp). Then {@code outbound} is a socks
     * outbound to the bundled Xray, which carries the traffic to this server.
     */
    public Map<String, Object> xray;
    /** Outbounds the Xray one dials through (sockopt.dialerProxy), with their original tags. */
    public java.util.List<Map<String, Object>> xrayDeps;

    public String groupLabel() {
        if (both && group != EXCLUDED) return "оба";
        return group == LTE ? "LTE" : group == REGULAR ? "обычный" : "не участвует";
    }
}
