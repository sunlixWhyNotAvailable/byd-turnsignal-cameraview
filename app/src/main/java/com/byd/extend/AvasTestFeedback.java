package com.byd.extend;

import java.util.HashMap;
import java.util.Map;

/** Activity-owned feedback. Automatic playback and periodic status reports do not own manual errors. */
final class AvasTestFeedback {
    private final Map<String, Integer> errors = new HashMap<>();

    int message(String profile) { return errors.getOrDefault(profile, 0); }
    void start(String profile) { errors.remove(profile); }

    void failure(String profile, String stage, String reason) {
        if ("engine".equals(profile) ? !"engine_start".equals(stage)
                : !AvasConfig.PROFILE_IDS.contains(profile)
                        || !("manual_start".equals(stage) || "manual_playback".equals(stage))) return;
        errors.put(profile, "exterior_unavailable".equals(reason) ? R.string.avas_exterior_unavailable
                : "helper_unavailable".equals(reason) ? R.string.avas_test_unavailable : R.string.avas_test_failed);
    }
}
