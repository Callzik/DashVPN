package app.dash;

/** A channel may only offer its own release APK from this repository. */
final class UpdateChannel {
    private static final String BASE = "https://github.com/Callzik/DashVPN/releases/download/";

    static boolean valid(boolean beta, String channel, String version, String url, String sha) {
        if (!(beta ? "beta" : "stable").equals(channel) || !sha.matches("[a-f0-9]{64}")) return false;
        if (!version.matches("[0-9]+[.][0-9]+[.][0-9]+" + (beta ? "-beta[.][0-9]+" : ""))) return false;
        String tag = (beta ? "beta-" : "android-v") + version;
        return url.equals(BASE + tag + "/Dash-" + version + ".apk");
    }
}
