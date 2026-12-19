package app.dash;

import java.util.*;

public class ServerSelectionTest {
    static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }
    static Server server(String name, String id) {
        Server s = new Server();
        s.name = s.rawName = name;
        s.profileId = id;
        SubParser.classify(s);
        s.origGroup = s.group;
        return s;
    }
    public static void main(String[] args) {
        for (String n : Arrays.asList("Ускорение БС #1 осталось 60 ГБ", "[бс]", "🇷🇺 БС #5", "Бс2"))
            check(server(n, "").group == Server.LTE);
        for (String n : Arrays.asList("Обслуживание", "Абсолют", "БСА"))
            check(server(n, "").group == Server.REGULAR);
        check(server("Авто БС", "").group == Server.EXCLUDED);
        Server a = server("A", "fi"), b = server("B", "fi"), c = server("БС", "other");
        List<Server> all = Arrays.asList(a,b,c), group = Arrays.asList(a,b);
        Map<String,String> roles = new HashMap<>();
        Set<String> off = new HashSet<>();
        roles.put(c.name, "regular");
        String pin = ServerSelection.apply(all, Arrays.asList(a), "lte", off, roles, "@profile:fi");
        check(pin.equals("@profile:fi") && !roles.containsKey("B"));
        pin = ServerSelection.apply(all, group, "lte", off, roles, pin);
        check(pin.equals("@lte:fi") && ServerSelection.role(c, roles).equals("regular"));
        pin = ServerSelection.apply(all, group, "both", off, roles, pin);
        check(pin.equals("@lte:fi"));
        pin = ServerSelection.apply(all, group, "off", off, roles, pin);
        check(pin.isEmpty() && off.size() == 2 && !off.contains(c.name));
        check(ServerSelection.apply(all, group, "on", off, roles, c.name).equals(c.name));
        check(off.isEmpty() && roles.get("B").equals("both"));
        List<String> tags = Arrays.asList("a","b","c");
        Map<String,Integer> delays = new HashMap<>();
        delays.put("unrelated", 1);
        delays.put("a", -1);
        check(ServerSelection.bestMember(tags, delays, false) == null);
        check("a".equals(ServerSelection.bestMember(tags, delays, true)));
        delays.put("b", 150);
        delays.put("c", 47);
        check("c".equals(ServerSelection.bestMember(tags, delays, true)));
        check("b".equals(ServerSelection.bestMember(tags.subList(0, 2), delays, false)));
        System.out.println("ServerSelection OK");
    }
}
