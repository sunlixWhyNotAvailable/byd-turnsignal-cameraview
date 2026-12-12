package com.byd.extend;

import org.json.JSONObject;
import java.io.IOException;
import java.util.*;
import java.util.regex.*;

/** One OEM-reported uplink, checked against the live kernel. No interface-number heuristics. */
final class Apn3Link {
    private static final Pattern DEVICE = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_.-]{0,14}");
    private static final Pattern RULE = Pattern.compile(
            "(?m)^([0-9]{1,10}):[ \\t]+from all lookup ([0-9]{1,10})[ \\t]*\\r?$");
    final String iface, source;
    final int index, table;

    Apn3Link(String iface, String source, int index, int table) throws IOException {
        if (!validDevice(iface) || !ipv4(source) || index <= 0 || !validTable(table))
            throw new IOException("Invalid APN3 link iface=" + iface + " index=" + index + " table=" + table);
        this.iface = iface;
        this.source = source;
        this.index = index;
        this.table = table;
    }

    static boolean validDevice(String name) {
        return name != null && !name.equals("lo") && DEVICE.matcher(name).matches();
    }

    static boolean ipv4(String address) {
        if (address == null || address.length() > 15) return false;
        String[] parts = address.split("\\.", -1);
        if (parts.length != 4) return false;
        for (String part : parts)
            if (!part.matches("0|[1-9][0-9]{0,2}") || Integer.parseInt(part) > 255) return false;
        int first = Integer.parseInt(parts[0]);
        return first > 0 && first != 127 && first < 224;
    }

    static String rejection(String iface, String state, String real, String disable) {
        if ("1".equals(disable) || "true".equalsIgnoreCase(disable)) return "apn3_disabled";
        if (iface.isEmpty()) return "apn3_interface_missing";
        if (!validDevice(iface)) return "apn3_interface_invalid";
        if ((!state.isEmpty() && !"connect".equals(state)) || (!real.isEmpty() && !"connect".equals(real)))
            return "apn3_not_connected state=" + state + " real_state=" + real;
        return null;
    }

    static final class AddressUnavailable extends IOException {
        AddressUnavailable(String reason) { super(reason); }
    }

    static String address(String ip, Collection<String> assigned) throws IOException {
        if (!ip.isEmpty()) {
            if (ipv4(ip) && assigned.contains(ip)) return ip;
            throw new AddressUnavailable("APN3 OEM IPv4 not assigned: " + ip);
        }
        Set<String> candidates = new LinkedHashSet<>();
        for (String candidate : assigned) if (ipv4(candidate)) candidates.add(candidate);
        if (candidates.size() != 1) throw new AddressUnavailable("APN3 IPv4 count=" + candidates.size());
        return candidates.iterator().next();
    }

    private static boolean validTable(long id) {
        return id > 0 && id < Integer.MAX_VALUE && (id < 253 || id > 255);
    }

    static int policy(String rules) throws IOException {
        Matcher m = RULE.matcher(rules);
        long first = Integer.MAX_VALUE;
        int selected = -1;
        while (m.find()) {
            long priority = Long.parseLong(m.group(1)), table = Long.parseLong(m.group(2));
            if (priority > 0 && priority < first && validTable(table)) {
                first = priority;
                selected = (int) table;
            }
        }
        if (selected < 0) throw new IOException("No unconditional OEM IPv4 policy table");
        return selected;
    }

    boolean selected(String route, String host, int uid, boolean owned) {
        if (route == null) return false;
        String[] tokens = route.trim().split("\\s+");
        if (!tokens[0].equals(host) && !tokens[0].equals(host + "/32")) return false;
        boolean device = false, viaTable = false, address = false, socketUid = false;
        for (int i = 1; i + 1 < tokens.length; i++) {
            String value = tokens[i + 1];
            switch (tokens[i]) {
                case "dev": device = iface.equals(value); break;
                case "from": case "src":
                    if (!source.equals(value)) return false;
                    address = true;
                    break;
                case "uid":
                    if (!Integer.toString(uid).equals(value)) return false;
                    socketUid = true;
                    break;
                case "table": viaTable = Integer.toString(table).equals(value); break;
                case "via": if (owned) return false; break;
            }
        }
        return device && address && socketUid && (!owned || viaTable);
    }

    boolean same(Apn3Link other) {
        return other != null && iface.equals(other.iface) && source.equals(other.source)
                && index == other.index && table == other.table;
    }

    JSONObject json() throws Exception {
        return new JSONObject().put("iface", iface).put("ifindex", index).put("source", source)
                .put("table", table).put("gateway", "0.0.0.0");
    }

    static Apn3Link parse(JSONObject value) throws Exception {
        if (!"0.0.0.0".equals(value.getString("gateway"))) throw new IOException("Unexpected APN3 gateway");
        return new Apn3Link(value.getString("iface"), value.getString("source"),
                value.getInt("ifindex"), value.getInt("table"));
    }

    @Override public String toString() {
        return "iface=" + iface + " ifindex=" + index + " source=" + source + " table=" + table;
    }
}
