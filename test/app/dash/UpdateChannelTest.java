package app.dash;

public class UpdateChannelTest {
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }
    public static void main(String[] args) {
        String base = "https://github.com/Callzik/DashVPN/releases/download/";
        String stable = base + "android-v2.12.8/Dash-2.12.8.apk";
        String beta = base + "beta-2.12.9-beta.2/Dash-2.12.9-beta.2.apk";
        String sha = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        check(UpdateChannel.valid(false, "stable", "2.12.8", stable, sha));
        check(UpdateChannel.valid(true, "beta", "2.12.9-beta.2", beta, sha));
        check(!UpdateChannel.valid(false, "beta", "2.12.9-beta.2", beta, sha));
        check(!UpdateChannel.valid(true, "stable", "2.12.8", stable, sha));
        check(!UpdateChannel.valid(true, "beta", "2.12.9-beta.2", stable, sha));
        check(!UpdateChannel.valid(true, "beta", "2.12.9-beta.2", beta, ""));
        check(!UpdateChannel.valid(true, "beta", "2.12.9-beta.2", beta.replace("Callzik", "x"), sha));
        System.out.println("UpdateChannel OK");
    }
}
