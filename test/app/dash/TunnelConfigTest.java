package app.dash;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** VPN DNS must stay inside the selected proxy, including during failover. */
public final class TunnelConfigTest {
    private static void require(boolean value) {
        if (!value) throw new AssertionError();
    }

    @SuppressWarnings("unchecked")
    public static void main(String[] args) {
        ConfigBuilder.Options opt = new ConfigBuilder.Options();
        opt.secret = "test";
        opt.directSites.add("local.example");
        List<Server> servers = SubParser.parse(
                "vless://11111111-2222-3333-4444-555555555555@127.0.0.1:20251?security=none&type=tcp#Local",
                new ArrayList<String>());
        for (boolean blocked : new boolean[]{true, false}) {
            opt.blockedViaVpn = blocked;
            Map<String,Object> root = (Map<String,Object>) Json.parse(ConfigBuilder.build(servers, opt));
            Map<?,?> tun = (Map<?,?>) ((List<?>) root.get("inbounds")).get(0);
            require("gvisor".equals(tun.get("stack")) && (Long) tun.get("mtu") == 1400);
            Map<?,?> dns = (Map<?,?>) root.get("dns");
            List<Map<String,Object>> rules = (List<Map<String,Object>>) dns.get("rules");
            require("dns-direct".equals(rules.get(0).get("server")));
            require("dns-remote".equals(dns.get("final")));
            int protectedServers = 0, backupRules = 0;
            for (Map<String,Object> srv : (List<Map<String,Object>>) dns.get("servers")) {
                if ("dns-direct".equals(srv.get("tag"))) continue;
                require("https".equals(srv.get("type")) && ConfigBuilder.SELECTOR.equals(srv.get("detour")));
                protectedServers++;
            }
            for (Map<String,Object> rule : rules) {
                if ("dns-backup".equals(rule.get("server"))) {
                    require(ConfigBuilder.BACKUP_MODE.equals(rule.get("clash_mode")));
                    backupRules++;
                }
            }
            require(protectedServers == 2 && backupRules == (blocked ? 2 : 1));
        }
        System.out.println("TunnelConfigTest: ok");
    }
}
