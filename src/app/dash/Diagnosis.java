package app.dash;

/** A failed primary probe is ambiguous. Only a second domain can confirm recovery.
 * The IP probe offers evidence about DNS, never a latency sample for selection. */
final class Diagnosis {
    static final String SECONDARY = "https://cp.cloudflare.com/generate_204";
    static final String NUMERIC = "https://1.1.1.1/";
    enum Link { OFFLINE, ONLINE, UNKNOWN }
    interface Probe {
        int delay(String url) throws Exception;
    }

    final int delay;
    final String message;

    private Diagnosis(int delay, String message) {
        this.delay = delay;
        this.message = message;
    }

    static Diagnosis investigate(Probe probe, Link link) throws Exception {
        if (link == Link.OFFLINE) return new Diagnosis(-1, "Нет активной сети");
        int d = probe.delay(SECONDARY);
        if (d > 0) return new Diagnosis(d, "Основной контрольный сайт недоступен. Резервный отвечает через VPN");
        if (probe.delay(NUMERIC) > 0)
            return new Diagnosis(-1, "Запрос по IP прошёл, оба домена недоступны. Возможен сбой DNS или фильтрация сайтов");
        if (link == Link.ONLINE)
            return new Diagnosis(-1, "Система видит интернет, но контрольные адреса через VPN недоступны. Возможен обрыв туннеля");
        return new Diagnosis(-1, "Нет ответа через VPN. Система не подтвердила доступ в интернет");
    }
}
