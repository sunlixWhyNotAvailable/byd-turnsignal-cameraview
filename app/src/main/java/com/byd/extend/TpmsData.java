package com.byd.extend;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.List;
import java.util.ArrayList;
import org.json.JSONObject;

/** TPMS registration and wheel sets inspired by BYDMate (https://github.com/AndyShaman/BYDMate). */
public final class TpmsData {
    private TpmsData() { }
    static final String[] READS = {"22F194", "223305", "223306", "223307", "223308"};

    static byte[] bytes(String hex) {
        if (hex == null || !hex.matches("(?:[0-9A-Fa-f]{2})+")) throw new IllegalArgumentException("Invalid hex");
        byte[] result = new byte[hex.length() / 2];
        for (int i = 0; i < result.length; i++) result[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        return result;
    }
    static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) out.append(String.format(Locale.ROOT, "%02X", value & 255));
        return out.toString();
    }
    public static String id(String text) {
        String value = text.trim().toUpperCase(Locale.ROOT);
        if (!value.matches("[0-9A-F]{8}") || value.equals("00000000") || value.equals("FFFFFFFF"))
            throw new IllegalArgumentException("ID must be 8 hexadecimal characters, excluding 00000000/FFFFFFFF");
        return value;
    }
    public static boolean supportedIdentity(String f194) {
        return profile(f194) != null;
    }
    // BYDMate TpmsWire (80539ffb). K1 and HI revisions require a complete F194 match.
    static String profile(String f194) {
        if (f194 == null) return null;
        return switch (f194) {
            case "62F1944B31001196F0000105" -> "K1_DENZA_N7";
            case "62F1944B3100131BF00051E0" -> "K1_SONG_L_EV_2025";
            case "62F1944B31001482F00046EA" -> "K1_SONG_PLUS_EV_2025";
            case "62F1944B31011393019A0423" -> "K1_SEA_LION_05_EV_2025";
            case "62F1944B310011E7F0001104" -> "K1_YUAN_UP_2025";
            case "62F194484900139FF00046E0" -> "HI_YUAN_PLUS_2025";
            case "62F194484900124DF00045E0" -> "HI_SEA_LION_06_EV";
            default -> f194.matches("62F1944845[0-9A-F]{6}F0[0-9A-F]{6}") ? "HE" : null;
        };
    }
    static String slot(int i, String uds) {
        byte[] data = bytes(uds);
        if (i < 0 || i > 3 || data.length != 14 || data[0] != 0x62 || data[1] != 0x33
                || (data[2] & 255) != 5 + i || (data[7] & 255) > 1)
            throw new IllegalArgumentException("Unexpected TPMS slot shape at position " + i);
        return hex(Arrays.copyOfRange(data, 3, 7));
    }
    static int securityKey(int seed) {
        return ((((seed >>> 1) ^ seed) << 3) ^ (seed >>> 2)) ^ 0x6500001D;
    }
    static String frameIdentity(byte[] raw) {
        int end = raw.length >= 7 ? Math.min(raw.length, 7 + (raw[3] & 255)) : raw.length;
        return hex(Arrays.copyOf(raw, end));
    }
    static JSONObject frame(String request, byte[] raw) throws Exception {
        if (raw.length < 7 || raw[0] != 0x0A) throw new IllegalArgumentException("Malformed OEM RX header");
        int length = raw[3] & 255;
        if (raw.length < 7 + length || (raw[4] & 255) != 1 || (raw[5] & 255) != 1)
            throw new IllegalArgumentException("Truncated/multiframe RX, bytes=" + raw.length);
        if ((raw[1] & 255) != 7 || (raw[2] & 255) != 0x28)
            throw new IllegalStateException("Foreign ECU diagnostic traffic");
        String uds = hex(Arrays.copyOfRange(raw, 7, 7 + length));
        int result = raw[6] & 255;
        JSONObject out = new JSONObject().put("uds", uds).put("oem_result", result);
        if (result != 1) {
            if (!uds.isEmpty() && !uds.startsWith(request)) throw new IllegalStateException("Foreign gateway response");
            return out.put("kind", "gateway_status");
        }
        int sid = Integer.parseInt(request.substring(0, 2), 16);
        if (uds.startsWith(String.format(Locale.ROOT, "7F%02X", sid)) && uds.length() >= 6) {
            int nrc = Integer.parseInt(uds.substring(4, 6), 16);
            return out.put("kind", nrc == 0x78 ? "pending" : "negative").put("nrc", nrc);
        }
        String echo = (sid == 0x22 || sid == 0x2E) ? request.substring(2, 6) : request.substring(2, 4);
        String prefix = String.format(Locale.ROOT, "%02X", sid + 0x40) + echo;
        if (!uds.startsWith(prefix)) throw new IllegalStateException("Unmatched diagnostic response for service " + sid);
        return out.put("kind", "positive");
    }

    public static List<String> positions(List<String> input, boolean allowRepeated) {
        if (input.size() != 4) throw new IllegalArgumentException("Exactly four IDs required");
        List<String> result = new ArrayList<>(4);
        for (String item : input) result.add(id(item));
        if (!allowRepeated && new HashSet<>(result).size() != 4)
            throw new IllegalArgumentException("Duplicate sensor IDs");
        return java.util.Collections.unmodifiableList(result);
    }

    // Only an ordered prefix of our own incomplete operation may contain repeated IDs.
    public static boolean partial(List<String> before, List<String> target, List<String> actual) {
        return partial(before, target, actual, 3);
    }

    static boolean partial(List<String> before, List<String> target, List<String> actual, int lastAttempt) {
        if (before.size() != 4 || target.size() != 4 || actual.size() != 4 ||
                actual.equals(before) || actual.equals(target)) return false;
        List<String> intermediate = new ArrayList<>(before);
        for (int i = 0; i < 3 && i <= lastAttempt; i++) {
            intermediate.set(i, target.get(i));
            if (intermediate.equals(actual)) return true;
        }
        return false;
    }

    static void validatePlan(String block, List<String> current, String expectedBlock,
                             List<String> expected, List<String> target, List<String> interruptedTarget) {
        if (!supportedIdentity(block) || !block.equals(expectedBlock))
            throw new IllegalStateException("Unknown or changed TPMS controller");
        if (!current.equals(expected)) throw new IllegalStateException("Sensor IDs changed since confirmation");
        positions(target, false);
        boolean recovery = interruptedTarget != null;
        positions(current, recovery);
        if (recovery && !partial(target, positions(interruptedTarget, false), current))
            throw new IllegalStateException("Not an intermediate state of the interrupted change");
        if (current.equals(target)) throw new IllegalArgumentException("No ID changes requested");
    }
}
