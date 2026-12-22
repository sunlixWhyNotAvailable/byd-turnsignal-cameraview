package com.byd.extend;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/** Physical binding chosen by the OEM camera host for a logical panorama request. */
final class PanoramaSource {
    static final String REQUEST = "panorama";
    static final String HIGH = "pano_h";
    static final String LOW = "pano_l";
    final String tag;
    final int id;
    final String basis;

    private PanoramaSource(String tag, int id, String basis) {
        this.tag = tag;
        this.id = id;
        this.basis = basis;
    }

    static int directionalWidth(String tag, int width, int height) {
        if (HIGH.equals(tag) && (width <= 0 || width == 7680) && (height <= 0 || height == 1300)) return 1920;
        return lowStrip(tag, width, height) ? width / 4 : 0;
    }

    static boolean confirmedDirectionalSize(int width, int height) {
        return width == 1280 && height == 960;
    }

    static boolean needsSurfaceMeasurement(int sdk, String tag, int width, int height) {
        // Some Android 10 producers expose a 960p strip under the high-resolution name.
        return sdk == 29 && HIGH.equals(tag)
                && (width <= 0 || width == 5120) && (height <= 0 || height == 960);
    }

    static boolean lowStrip(String tag, int width, int height) {
        return LOW.equals(tag) && width == 5120 && height == 960;
    }

    boolean shared() { return !apa(tag); }

    private static boolean apa(String tag) {
        for (String part : tag.split("_")) {
            if ("apa".equalsIgnoreCase(part) || "parking".equalsIgnoreCase(part)) return true;
        }
        return false;
    }

    static Set<String> panoramaRoles(Class<?> info, Set<String> special) throws IllegalAccessException {
        Set<String> roles = new LinkedHashSet<>();
        for (Field field : info.getFields()) {
            if (field.getName().startsWith("CAMERA_CAR_PANO_")
                    && field.getType() == String.class
                    && Modifier.isStatic(field.getModifiers())) {
                Object value = field.get(null);
                if (value instanceof String) (apa(field.getName()) ? special : roles).add((String) value);
            }
        }
        return roles;
    }

    static Map<String, Set<Integer>> propertyIds(String... properties) {
        Map<String, Set<Integer>> ids = new LinkedHashMap<>();
        for (String property : properties) {
            for (String item : property.split(";")) {
                String[] pair = item.trim().split(":", -1);
                if (pair.length != 2 || pair[0].trim().isEmpty()) continue;
                try {
                    int id = Integer.parseInt(pair[1].trim());
                    if (id >= 0) ids.computeIfAbsent(pair[0].trim(),
                            ignored -> new LinkedHashSet<>()).add(id);
                } catch (NumberFormatException ignored) {
                    // Non-numeric properties cannot supply a binding.
                }
            }
        }
        return ids;
    }

    static Set<String> candidates(Object advertised, Set<String> roles, Set<String> properties) {
        Set<String> names = new LinkedHashSet<>();
        names.addAll(roles);
        if (advertised instanceof String[]) advertised = java.util.Arrays.asList((String[]) advertised);
        if (advertised instanceof Collection<?>) {
            for (Object tag : (Collection<?>) advertised) {
                if (tag instanceof String && ((String) tag).startsWith("pano_")) names.add((String) tag);
            }
        }
        for (String tag : properties) if (tag.startsWith("pano_")) names.add(tag);
        names.add("apa");
        names.add("byd_apa");
        return names;
    }

    static PanoramaSource select(Map<String, Integer> ids, Set<String> roles,
                                 Map<String, Set<Integer>> properties) {
        for (String tag : new String[]{HIGH, LOW}) {
            int id = ids.getOrDefault(tag, -1);
            if (id >= 0) return new PanoramaSource(tag, id, "oem_" + tag);
        }
        PanoramaSource choice = null;
        for (Map.Entry<String, Integer> entry : ids.entrySet()) {
            String tag = entry.getKey();
            int id = entry.getValue();
            if (id < 0 || apa(tag) || !(roles.contains(tag) || tag.startsWith("pano_"))) continue;
            Set<Integer> mapped = properties.get(tag);
            if ((mapped != null && (mapped.size() != 1 || !mapped.contains(id)))
                    || (choice != null && choice.id != id)) {
                throw new IllegalStateException("Conflicting panorama bindings: " + ids + ", cam_sort=" + properties);
            }
            if (choice == null || tag.compareTo(choice.tag) < 0) {
                choice = new PanoramaSource(tag, id, roles.contains(tag) ? "oem_role" : "advertised_panorama");
            }
        }
        if (choice != null) return choice;
        for (String tag : new String[]{"apa", "byd_apa"}) {
            int id = ids.getOrDefault(tag, -1);
            if (id >= 0) return new PanoramaSource(tag, id, "legacy_apa");
        }
        throw new IllegalStateException("No recognized panorama in " + ids);
    }
}
