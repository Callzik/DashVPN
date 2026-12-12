package app.dash;

public class DiagnosisTest {
    private static void test(Diagnosis.Link link, final int domain, final int ip, int count,
                             int expected, String reason) throws Exception {
        final int[] calls = {0};
        Diagnosis result = Diagnosis.investigate(new Diagnosis.Probe() {
            public int delay(String url) {
                boolean first = calls[0]++ == 0;
                if (!url.equals(first ? Diagnosis.SECONDARY : Diagnosis.NUMERIC)) throw new AssertionError(url);
                return first ? domain : ip;
            }
        }, link);
        if (result.delay != expected || calls[0] != count || !result.message.contains(reason)
                || result.message.contains("https://")) throw new AssertionError(result.message);
    }

    public static void main(String[] args) throws Exception {
        test(Diagnosis.Link.OFFLINE, -1, -1, 0, -1, "Нет активной сети");
        test(Diagnosis.Link.UNKNOWN, 53, -1, 1, 53, "Резервный");
        test(Diagnosis.Link.ONLINE, -1, 44, 2, -1, "DNS");
        test(Diagnosis.Link.ONLINE, -1, -1, 2, -1, "туннеля");
        test(Diagnosis.Link.UNKNOWN, -1, -1, 2, -1, "не подтвердила");
        System.out.println("Diagnosis tests passed");
    }
}
