package com.byd.extend;

import android.content.SharedPreferences;
import android.view.KeyEvent;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** The raw OEM observations are local to this Android input mapping. */
public final class SteeringKeyTraining {
    public static final String KEY = "steering_key_training";
    public static final int SKIP = -1;
    private static final int MAX_KEYS = 64;
    public static final int MAX_NAME = 80;

    public final int shortCode;
    public final int doubleCode;
    public final int holdCode;
    public final String alias;

    public SteeringKeyTraining(int shortCode, int doubleCode, int holdCode, String alias) {
        if (!validCode(shortCode) || (doubleCode != SKIP && !validCode(doubleCode))
                || (holdCode != SKIP && !validCode(holdCode))
                || (holdCode != shortCode && holdCode != SKIP && holdCode == doubleCode)
                || alias.length() > MAX_NAME) {
            throw new IllegalArgumentException("invalid steering key training");
        }
        this.shortCode = shortCode;
        this.doubleCode = doubleCode;
        this.holdCode = holdCode;
        this.alias = alias;
    }

    public static boolean validCode(int code) {
        return code > KeyEvent.KEYCODE_UNKNOWN && code <= 65535 && code != KeyEvent.KEYCODE_BACK;
    }

    public boolean matches(int rawCode) {
        return shortCode == rawCode || doubleCode == rawCode || holdCode == rawCode;
    }

    public static SteeringKeyTraining find(List<SteeringKeyTraining> keys, int rawCode) {
        if (!validCode(rawCode)) return null;
        for (SteeringKeyTraining key : keys) if (key.matches(rawCode)) return key;
        return null;
    }

    public static List<SteeringKeyTraining> load(SharedPreferences preferences) {
        try {
            return decode(preferences.getString(KEY, "[]"));
        } catch (IllegalArgumentException | ClassCastException invalid) {
            android.util.Log.w("SteeringKeyTraining", "Could not load steering training", invalid);
            return Collections.emptyList();
        }
    }

    public static boolean save(SharedPreferences preferences, SteeringKeyTraining key) {
        List<SteeringKeyTraining> keys = new ArrayList<>(load(preferences));
        keys.removeIf(existing -> existing.shortCode == key.shortCode);
        if (keys.size() == MAX_KEYS || find(keys, key.shortCode) != null
                || find(keys, key.doubleCode) != null || find(keys, key.holdCode) != null) return false;
        keys.add(key);
        write(preferences, keys);
        return true;
    }

    public static void remove(SharedPreferences preferences, int shortCode) {
        List<SteeringKeyTraining> keys = new ArrayList<>(load(preferences));
        if (keys.removeIf(key -> key.shortCode == shortCode)) write(preferences, keys);
    }

    static List<SteeringKeyTraining> decode(String encoded) {
        try {
            JSONArray items = new JSONArray(encoded);
            if (items.length() > MAX_KEYS) throw new IllegalArgumentException("too many trained keys");
            List<SteeringKeyTraining> keys = new ArrayList<>();
            for (int i = 0; i < items.length(); i++) {
                JSONObject item = items.getJSONObject(i);
                SteeringKeyTraining key = new SteeringKeyTraining(item.getInt("short"),
                        item.getInt("double"), item.getInt("hold"), item.getString("alias"));
                if (find(keys, key.shortCode) != null || find(keys, key.doubleCode) != null
                        || find(keys, key.holdCode) != null) {
                    throw new IllegalArgumentException("conflicting steering key training");
                }
                keys.add(key);
            }
            keys.sort((left, right) -> Integer.compare(left.shortCode, right.shortCode));
            return Collections.unmodifiableList(keys);
        } catch (JSONException invalid) {
            throw new IllegalArgumentException("invalid steering key training JSON", invalid);
        }
    }

    static String encode(List<SteeringKeyTraining> keys) {
        JSONArray items = new JSONArray();
        try {
            for (SteeringKeyTraining key : keys) {
                items.put(new JSONObject().put("short", key.shortCode).put("double", key.doubleCode)
                        .put("hold", key.holdCode).put("alias", key.alias));
            }
        } catch (JSONException error) {
            throw new IllegalStateException("could not encode steering key training", error);
        }
        return items.toString();
    }

    private static void write(SharedPreferences preferences, List<SteeringKeyTraining> keys) {
        preferences.edit().putString(KEY, encode(keys)).apply();
    }
}
