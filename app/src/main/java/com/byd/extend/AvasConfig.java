package com.byd.extend;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Immutable, allowlisted AVAS configuration shared by the app and audio helper. */
public final class AvasConfig {
    public static final List<String> PROFILE_IDS = Collections.unmodifiableList(Arrays.asList(
            "lock", "unlock", "power_off", "power_on"));
    private static final int MAX_JSON_LENGTH = 1_048_576;
    private static final int VERSION = 6;

    public final List<Profile> profiles;
    public final Engine engine;

    public AvasConfig(List<Profile> profiles) {
        this(profiles, Engine.defaults());
    }

    public AvasConfig(List<Profile> profiles, Engine engine) {
        if (profiles == null || profiles.size() != PROFILE_IDS.size()) {
            throw new IllegalArgumentException("all AVAS profiles are required");
        }
        if (engine == null) throw new IllegalArgumentException("engine is null");
        List<Profile> copy = Collections.unmodifiableList(new ArrayList<>(profiles));
        Set<String> assetIds = new HashSet<>();
        for (int index = 0; index < PROFILE_IDS.size(); index++) {
            if (copy.get(index) == null
                    || !PROFILE_IDS.get(index).equals(copy.get(index).id)) {
                throw new IllegalArgumentException("invalid AVAS profile order");
            }
            for (Asset asset : copy.get(index).assets) {
                if (!assetIds.add(asset.id)) {
                    throw new IllegalArgumentException("duplicate asset id");
                }
            }
        }
        this.profiles = copy;
        this.engine = engine;
    }

    public static AvasConfig empty() {
        List<Profile> profiles = new ArrayList<>();
        for (String id : PROFILE_IDS) {
            profiles.add(new Profile(id, false, false, 15, "", Collections.emptyList(), true));
        }
        return new AvasConfig(profiles, Engine.defaults());
    }

    public Profile profile(String id) {
        int index = PROFILE_IDS.indexOf(id);
        if (index < 0) throw new IllegalArgumentException("unknown AVAS profile");
        return profiles.get(index);
    }

    public AvasConfig withProfile(Profile profile) {
        if (profile == null) throw new IllegalArgumentException("profile is null");
        int index = PROFILE_IDS.indexOf(profile.id);
        if (index < 0) throw new IllegalArgumentException("unknown AVAS profile");
        List<Profile> copy = new ArrayList<>(profiles);
        copy.set(index, profile);
        return new AvasConfig(copy, engine);
    }

    public AvasConfig withEngine(Engine engine) {
        return new AvasConfig(profiles, engine);
    }

    public String toJson() {
        try {
            JSONObject root = new JSONObject().put("version", VERSION);
            JSONArray values = new JSONArray();
            for (Profile profile : profiles) {
                JSONArray assets = new JSONArray();
                for (Asset asset : profile.assets) {
                    assets.put(new JSONObject().put("id", asset.id).put("name", asset.name));
                }
                values.put(new JSONObject()
                        .put("id", profile.id)
                        .put("enabled", profile.enabled)
                        .put("random", profile.random)
                        .put("volume", profile.volume)
                        .put("internalSpeaker", profile.internalSpeaker)
                        .put("oncePerPowerCycle", profile.oncePerPowerCycle)
                        .put("selectedAssetId", profile.selectedAssetId)
                        .put("skipConcurrentLockUnlock", profile.skipConcurrentLockUnlock)
                        .put("onlyWhenLockingPoweredOff", profile.onlyWhenLockingPoweredOff)
                        .put("assets", assets));
            }
            JSONObject engineValue = new JSONObject()
                    .put("enabled", engine.enabled)
                    .put("packId", engine.packId)
                    .put("exteriorEnabled", engine.exteriorEnabled)
                    .put("exteriorVolume", engine.exteriorVolume)
                    .put("interiorEnabled", engine.interiorEnabled)
                    .put("interiorVolume", engine.interiorVolume)
                    .put("navigationPriority", engine.navigationPriority)
                    .put("buttonOnly", engine.buttonOnly)
                    .put("soundInPark", engine.soundInPark);
            return root.put("profiles", values).put("engine", engineValue).toString();
        } catch (Exception error) {
            throw new IllegalStateException("AVAS serialization failed", error);
        }
    }

    public static AvasConfig parse(String json) {
        if (json == null || json.isEmpty() || json.length() > MAX_JSON_LENGTH) {
            throw new IllegalArgumentException("invalid AVAS configuration size");
        }
        try {
            JSONObject root = new JSONObject(json);
            int version = strictInt(root.get("version"), "version");
            if (version < 1 || version > VERSION) {
                throw new IllegalArgumentException("unsupported AVAS configuration");
            }
            if (version >= 3) requireKeys(root, "version", "profiles", "engine");
            else requireKeys(root, "version", "profiles");
            JSONArray input = root.getJSONArray("profiles");
            if (input.length() != PROFILE_IDS.size()) {
                throw new IllegalArgumentException("all AVAS profiles are required");
            }
            List<Profile> profiles = new ArrayList<>();
            for (int index = 0; index < input.length(); index++) {
                JSONObject value = input.getJSONObject(index);
                if (version == 1) {
                    requireKeys(value, "id", "enabled", "random", "volume",
                            "selectedAssetId", "assets");
                } else if (version < 4) {
                    requireKeys(value, "id", "enabled", "random", "volume",
                            "selectedAssetId", "skipConcurrentLockUnlock", "assets");
                } else if (version == 4) {
                    requireKeys(value, "id", "enabled", "random", "volume",
                            "selectedAssetId", "skipConcurrentLockUnlock", "onlyWhenLockingPoweredOff", "assets");
                } else if (version == 5) {
                    requireKeys(value, "id", "enabled", "random", "volume", "internalSpeaker",
                            "selectedAssetId", "skipConcurrentLockUnlock", "onlyWhenLockingPoweredOff", "assets");
                } else {
                    requireKeys(value, "id", "enabled", "random", "volume", "internalSpeaker",
                            "selectedAssetId", "skipConcurrentLockUnlock", "onlyWhenLockingPoweredOff",
                            "oncePerPowerCycle", "assets");
                }
                JSONArray assetValues = value.getJSONArray("assets");
                List<Asset> assets = new ArrayList<>();
                for (int assetIndex = 0; assetIndex < assetValues.length(); assetIndex++) {
                    JSONObject asset = assetValues.getJSONObject(assetIndex);
                    requireKeys(asset, "id", "name");
                    assets.add(new Asset(asset.getString("id"), asset.getString("name")));
                }
                profiles.add(new Profile(value.getString("id"), strictBoolean(value.get("enabled")),
                        strictBoolean(value.get("random")), strictInt(value.get("volume"), "volume"),
                        value.getString("selectedAssetId"), assets,
                        version == 1 || strictBoolean(value.get("skipConcurrentLockUnlock")),
                        version >= 4 && strictBoolean(value.get("onlyWhenLockingPoweredOff")),
                        version >= 5 && strictBoolean(value.get("internalSpeaker")),
                        version >= 6 && strictBoolean(value.get("oncePerPowerCycle"))));
            }
            Engine engine = version >= 3
                    ? parseEngine(root.getJSONObject("engine")) : Engine.defaults();
            return new AvasConfig(profiles, engine);
        } catch (IllegalArgumentException error) {
            throw error;
        } catch (Exception error) {
            throw new IllegalArgumentException("invalid AVAS configuration", error);
        }
    }

    private static void requireKeys(JSONObject value, String... expected) {
        if (value.length() != expected.length) {
            throw new IllegalArgumentException("unexpected AVAS configuration field");
        }
        for (String key : expected) {
            if (!value.has(key)) {
                throw new IllegalArgumentException("missing AVAS configuration field");
            }
        }
    }

    private static boolean strictBoolean(Object value) {
        if (!(value instanceof Boolean)) throw new IllegalArgumentException("invalid boolean");
        return (Boolean) value;
    }

    private static String strictString(Object value, String field) {
        if (!(value instanceof String)) throw new IllegalArgumentException("invalid " + field);
        return (String) value;
    }

    private static Engine parseEngine(JSONObject value) throws org.json.JSONException {
        List<String> keys = new ArrayList<>(Arrays.asList("enabled", "packId", "exteriorEnabled",
                "exteriorVolume", "interiorEnabled", "interiorVolume"));
        if (value.has("navigationPriority")) keys.add("navigationPriority");
        if (value.has("buttonOnly")) keys.add("buttonOnly");
        if (value.has("soundInPark")) keys.add("soundInPark");
        requireKeys(value, keys.toArray(new String[0]));
        return new Engine(strictBoolean(value.get("enabled")),
                strictString(value.get("packId"), "packId"),
                strictBoolean(value.get("exteriorEnabled")),
                strictInt(value.get("exteriorVolume"), "exteriorVolume"),
                strictBoolean(value.get("interiorEnabled")),
                strictInt(value.get("interiorVolume"), "interiorVolume"),
                !value.has("navigationPriority") || strictBoolean(value.get("navigationPriority")),
                value.has("buttonOnly") && strictBoolean(value.get("buttonOnly")),
                !value.has("soundInPark") || strictBoolean(value.get("soundInPark")));
    }

    private static int strictInt(Object value, String field) {
        if (!(value instanceof Number)) throw new IllegalArgumentException("invalid " + field);
        Number number = (Number) value;
        double decimal = number.doubleValue();
        long integer = number.longValue();
        if (!Double.isFinite(decimal) || decimal != integer
                || integer < Integer.MIN_VALUE || integer > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("invalid " + field);
        }
        return (int) integer;
    }

    public static final class Engine {
        public final boolean enabled;
        public final String packId;
        public final boolean exteriorEnabled;
        public final int exteriorVolume;
        public final boolean interiorEnabled;
        public final int interiorVolume;
        public final boolean navigationPriority;
        public final boolean buttonOnly;
        public final boolean soundInPark;

        public Engine(boolean enabled, String packId, boolean exteriorEnabled,
                int exteriorVolume, boolean interiorEnabled, int interiorVolume) {
            this(enabled, packId, exteriorEnabled, exteriorVolume, interiorEnabled, interiorVolume, true);
        }

        public Engine(boolean enabled, String packId, boolean exteriorEnabled,
                int exteriorVolume, boolean interiorEnabled, int interiorVolume, boolean navigationPriority) {
            this(enabled, packId, exteriorEnabled, exteriorVolume, interiorEnabled, interiorVolume,
                    navigationPriority, false);
        }

        public Engine(boolean enabled, String packId, boolean exteriorEnabled,
                int exteriorVolume, boolean interiorEnabled, int interiorVolume,
                boolean navigationPriority, boolean buttonOnly) {
            this(enabled, packId, exteriorEnabled, exteriorVolume, interiorEnabled, interiorVolume,
                    navigationPriority, buttonOnly, true);
        }

        public Engine(boolean enabled, String packId, boolean exteriorEnabled,
                int exteriorVolume, boolean interiorEnabled, int interiorVolume,
                boolean navigationPriority, boolean buttonOnly, boolean soundInPark) {
            if (!AvasEngineSettings.PACK_IDS.contains(packId)) {
                throw new IllegalArgumentException("invalid engine pack id");
            }
            if (exteriorVolume < 0 || exteriorVolume > 100
                    || interiorVolume < 0 || interiorVolume > 100) {
                throw new IllegalArgumentException("invalid engine volume");
            }
            this.enabled = enabled;
            this.packId = packId;
            this.exteriorEnabled = exteriorEnabled;
            this.exteriorVolume = exteriorVolume;
            this.interiorEnabled = interiorEnabled;
            this.interiorVolume = interiorVolume;
            this.navigationPriority = navigationPriority;
            this.buttonOnly = buttonOnly;
            this.soundInPark = soundInPark;
        }

        public static Engine defaults() {
            return new Engine(false, AvasEngineSettings.DEFAULT_PACK_ID,
                    true, 15, false, 15);
        }
    }

    public static final class Profile {
        public final String id;
        public final boolean enabled;
        public final boolean random;
        public final int volume;
        public final String selectedAssetId;
        public final List<Asset> assets;
        public final boolean skipConcurrentLockUnlock;
        public final boolean onlyWhenLockingPoweredOff;
        public final boolean internalSpeaker;
        public final boolean oncePerPowerCycle;

        public Profile(String id, boolean enabled, boolean random, int volume,
                String selectedAssetId, List<Asset> assets) {
            this(id, enabled, random, volume, selectedAssetId, assets, true);
        }

        public Profile(String id, boolean enabled, boolean random, int volume,
                String selectedAssetId, List<Asset> assets, boolean skipConcurrentLockUnlock) {
            this(id, enabled, random, volume, selectedAssetId, assets, skipConcurrentLockUnlock, false);
        }

        public Profile(String id, boolean enabled, boolean random, int volume,
                String selectedAssetId, List<Asset> assets, boolean skipConcurrentLockUnlock,
                boolean onlyWhenLockingPoweredOff) {
            this(id, enabled, random, volume, selectedAssetId, assets,
                    skipConcurrentLockUnlock, onlyWhenLockingPoweredOff, false);
        }

        public Profile(String id, boolean enabled, boolean random, int volume,
                String selectedAssetId, List<Asset> assets, boolean skipConcurrentLockUnlock,
                boolean onlyWhenLockingPoweredOff, boolean internalSpeaker) {
            this(id, enabled, random, volume, selectedAssetId, assets,
                    skipConcurrentLockUnlock, onlyWhenLockingPoweredOff, internalSpeaker, false);
        }

        private Profile(String id, boolean enabled, boolean random, int volume,
                String selectedAssetId, List<Asset> assets, boolean skipConcurrentLockUnlock,
                boolean onlyWhenLockingPoweredOff, boolean internalSpeaker, boolean oncePerPowerCycle) {
            if (!PROFILE_IDS.contains(id)) throw new IllegalArgumentException("invalid profile id");
            if (oncePerPowerCycle && !"lock".equals(id) && !"unlock".equals(id))
                throw new IllegalArgumentException("cycle limit is only valid for lock and unlock");
            if (onlyWhenLockingPoweredOff && !"power_off".equals(id))
                throw new IllegalArgumentException("lock-triggered power-off is only valid for power_off");
            if (volume < 0 || volume > 100) throw new IllegalArgumentException("invalid volume");
            if (selectedAssetId == null || assets == null) {
                throw new IllegalArgumentException("null profile field");
            }
            List<Asset> copy = Collections.unmodifiableList(new ArrayList<>(assets));
            Set<String> ids = new HashSet<>();
            for (Asset asset : copy) {
                if (asset == null || !ids.add(asset.id)) {
                    throw new IllegalArgumentException("duplicate asset id");
                }
            }
            if (!selectedAssetId.isEmpty() && !ids.contains(selectedAssetId)) {
                throw new IllegalArgumentException("selected asset is not in profile");
            }
            this.id = id;
            this.enabled = enabled;
            this.random = random;
            this.volume = volume;
            this.selectedAssetId = selectedAssetId;
            this.assets = copy;
            this.onlyWhenLockingPoweredOff = onlyWhenLockingPoweredOff;
            this.skipConcurrentLockUnlock = skipConcurrentLockUnlock && !onlyWhenLockingPoweredOff;
            this.internalSpeaker = internalSpeaker;
            this.oncePerPowerCycle = oncePerPowerCycle;
        }

        public Profile withSettings(boolean enabled, boolean random, int volume,
                String selectedAssetId) {
            return withSettings(enabled, random, volume, selectedAssetId, skipConcurrentLockUnlock);
        }

        public Profile withSettings(boolean enabled, boolean random, int volume,
                String selectedAssetId, boolean skipConcurrentLockUnlock) {
            return withSettings(enabled, random, volume, selectedAssetId,
                    skipConcurrentLockUnlock, onlyWhenLockingPoweredOff);
        }

        public Profile withSettings(boolean enabled, boolean random, int volume,
                String selectedAssetId, boolean skipConcurrentLockUnlock, boolean onlyWhenLockingPoweredOff) {
            return new Profile(id, enabled, random, volume, selectedAssetId, assets,
                    skipConcurrentLockUnlock, onlyWhenLockingPoweredOff, internalSpeaker, oncePerPowerCycle);
        }

        public Profile withAssets(List<Asset> assets, String selectedAssetId) {
            return new Profile(id, enabled, random, volume, selectedAssetId, assets,
                    skipConcurrentLockUnlock, onlyWhenLockingPoweredOff, internalSpeaker, oncePerPowerCycle);
        }

        public Profile withInternalSpeaker(boolean internalSpeaker) {
            return new Profile(id, enabled, random, volume, selectedAssetId, assets,
                    skipConcurrentLockUnlock, onlyWhenLockingPoweredOff, internalSpeaker, oncePerPowerCycle);
        }

        public Profile withCycleLimit(boolean enabledForCycle) {
            return new Profile(id, enabled, random, volume, selectedAssetId, assets,
                    skipConcurrentLockUnlock, onlyWhenLockingPoweredOff, internalSpeaker, enabledForCycle);
        }
    }

    public static final class Asset {
        public final String id;
        public final String name;

        public Asset(String id, String name) {
            if (id == null || !id.matches("[0-9a-f]{32}")) {
                throw new IllegalArgumentException("invalid asset id");
            }
            if (name == null || name.trim().isEmpty() || name.length() > 256) {
                throw new IllegalArgumentException("invalid asset name");
            }
            for (int index = 0; index < name.length(); index++) {
                if (Character.isISOControl(name.charAt(index))) {
                    throw new IllegalArgumentException("invalid asset name");
                }
            }
            this.id = id;
            this.name = name;
        }

        public static Asset create(String name) {
            return new Asset(UUID.randomUUID().toString().replace("-", ""), name);
        }
    }
}
