package com.byd.extend;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;
import org.json.JSONObject;

/** v1.14.1 recorded intent before add. Only the same-boot post-add event confirms the write. */
final class Apn3Legacy {
    private static final Pattern ACK = Pattern.compile("destination=(\\S+) iface=(\\S+) uid=2000");
    private static final Pattern SOURCE = Pattern.compile(" active=true .*?iface=(\\S+) source=(\\S+)");
    private Apn3Legacy() {}

    static Map<String, String> pending(JSONObject receipt, String boot) throws Exception {
        Map<String, String> result = new LinkedHashMap<>();
        if (boot.equals(receipt.getString("boot"))) {
            JSONObject rows = receipt.getJSONObject("routes");
            for (Iterator<String> it = rows.keys(); it.hasNext();) {
                String ip = it.next(), iface = rows.getString(ip);
                if (!Apn3Link.ipv4(ip) || !Apn3Link.validDevice(iface))
                    throw new IOException("Invalid legacy APN3 route");
                result.put(ip, iface);
            }
        }
        return result;
    }

    static Map<String, String> confirmed(Map<String, String> pending, String boot, List<Path> journals,
                                         Apn3Store.Trust trust) throws Exception {
        Map<String, String> result = new LinkedHashMap<>();
        String iface = "", source = "";
        int pid = -1;
        for (Path path : journals) {
            if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) continue;
            trust.check(path, false);
            try (BufferedReader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
                String line;
                while ((line = reader.readLine()) != null) {
                    JSONObject event = new JSONObject(line);
                    if (!boot.equals(event.optString("boot_id")) || !"viewing_helper".equals(event.optString("source")))
                        continue;
                    String stage = event.optString("stage");
                    String details = event.optString("details");
                    int writer = event.optInt("pid", -1);
                    if (stage.equals("apn3_route_cleanup") || writer != pid) {
                        result.clear();
                        iface = source = "";
                        pid = writer;
                    }
                    if (stage.equals("apn3_active_changed")) {
                        Matcher active = SOURCE.matcher(details);
                        if (active.find()) {
                            iface = active.group(1);
                            source = active.group(2);
                        }
                    } else if (stage.equals("apn3_route_added")) {
                        Matcher ack = ACK.matcher(details);
                        if (ack.matches() && writer > 0 && ack.group(2).equals(pending.get(ack.group(1))))
                            result.put(ack.group(1), ack.group(2));
                    }
                }
            }
        }
        // The first DNS route can precede the active notification.
        for (Iterator<Map.Entry<String, String>> it = result.entrySet().iterator(); it.hasNext();) {
            Map.Entry<String, String> e = it.next();
            if (!iface.equals(e.getValue()) || !Apn3Link.ipv4(source)) it.remove();
            else e.setValue(source);
        }
        return result;
    }
}
