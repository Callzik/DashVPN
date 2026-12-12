package app.dash;

import java.util.Collections;
import java.util.List;
import java.util.Map;

public class DnsFilterTest {
    static String config(ConfigBuilder.Options options) {
        Server s = new Server();
        s.tag = "s1";
        s.outbound = Json.obj("type", "direct", "tag", s.tag);
        return ConfigBuilder.build(Collections.singletonList(s), options);
    }

    public static void main(String[] args) {
        ConfigBuilder.Options opt = new ConfigBuilder.Options();
        opt.ruleDir = "assets/rules";
        opt.directSites.add("allow.doubleclick.net");
        String before = config(opt);
        if (before.contains("ads.srs") || before.contains("NXDOMAIN")) throw new AssertionError("default");
        opt.dnsFilter = true;
        String on = config(opt);
        Map<?, ?> dns = (Map<?, ?>) ((Map<?, ?>) Json.parse(on)).get("dns");
        List<?> rules = (List<?>) dns.get("rules");
        Map<?, ?> block = (Map<?, ?>) rules.get(1);
        if (!"dns-direct".equals(((Map<?, ?>) rules.get(0)).get("server"))
                || !Json.arr("ads").equals(block.get("rule_set"))
                || !"predefined".equals(block.get("action"))
                || !"NXDOMAIN".equals(block.get("rcode"))
                || !Json.arr("ru-inside").equals(((Map<?, ?>) rules.get(2)).get("rule_set"))
                || !on.contains("assets/rules/ads.srs"))
            throw new AssertionError("DNS precedence");
        opt.dnsFilter = false;
        if (!before.equals(config(opt))) throw new AssertionError("toggle off");
        System.out.println("DNS filter tests passed");
    }
}
