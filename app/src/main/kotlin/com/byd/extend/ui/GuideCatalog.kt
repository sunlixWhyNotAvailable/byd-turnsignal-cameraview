package com.byd.extend.ui

import com.byd.extend.*

internal enum class GuideExample {
    Standard, Front, Placement, Original, Correction, Output, Button, Center, Tailscale, TailscalePublic, Zrok, Direct, Avm, Sr, Timed
}

internal data class GuideStep(
    val tab: RootTab,
    val category: Int,
    val motionTab: Int,
    val group: String,
    val target: String,
    val title: String,
    val explanation: String,
    val related: List<String> = emptyList(),
    val example: GuideExample = GuideExample.Standard
) {
    val topicKey = "$tab:$target"
    val targets = listOf(target) + related
}

internal class GuideTour(val steps: List<GuideStep>, val index: Int = 0) {
    val current = steps[index]
    val singleTopic get() = steps.size == 1
    val first get() = index == 0
    val last get() = index == steps.lastIndex
    fun previous() = if (first) this else GuideTour(steps, index - 1)
    fun next() = if (last) null else GuideTour(steps, index + 1)
}

internal fun List<GuideStep>.matching(query: String): List<GuideStep> {
    val words = query.trim().split(Regex("\\s+"))
    return filter { step ->
        val text = "${step.group} ${step.title} ${step.explanation}"
        words.all { text.contains(it, ignoreCase = true) }
    }
}

internal fun guideCatalog(text: (Int) -> String): List<GuideStep> = buildList {
    fun topic(tab: RootTab, category: Int, group: Int, target: String, title: Int, body: Int,
              motionTab: Int = 1, vararg related: String, example: GuideExample = GuideExample.Standard) {
        add(GuideStep(tab, category, motionTab, text(group), target, text(title).replace('\n', ' '), text(body), related.toList(), example))
    }
    topic(RootTab.Signals, 0, R.string.guide_top, "status",
        R.string.guide_status, R.string.topic_guide_status)
    topic(RootTab.Signals, 0, R.string.guide_top, "support",
        R.string.support, R.string.topic_support)
    topic(RootTab.Signals, 0, R.string.guide_top, "language",
        R.string.guide_language, R.string.topic_guide_language, 1,
        "theme")
    topic(RootTab.Signals, 0, R.string.guide_top, "guide",
        R.string.guide_title, R.string.topic_guide_title)
    topic(RootTab.Signals, 0, R.string.mail_title, "mail",
        R.string.mail_title, R.string.topic_mail_title)
    topic(RootTab.Signals, 0, R.string.mail_title, "mail-list",
        R.string.mail_inbox, R.string.topic_mail_inbox, 1,
        "mail-toolbar", "mail-actions")
    topic(RootTab.Signals, 0, R.string.mail_title, "mail-compose",
        R.string.mail_compose, R.string.topic_mail_compose)
    topic(RootTab.Signals, 0, R.string.mail_title, "mail-profile",
        R.string.mail_settings, R.string.topic_mail_settings)
    topic(RootTab.Signals, 0, R.string.mail_title, "mail-notifications",
        R.string.guide_notifications, R.string.topic_guide_notifications)
    topic(RootTab.Settings, 0, R.string.permissions_and_runtime, "permissions:adb",
        R.string.adb_permissions, R.string.topic_adb_permissions)
    topic(RootTab.Settings, 0, R.string.permissions_and_runtime, "permissions:background",
        R.string.background_apps, R.string.topic_background_apps, 1,
        "permissions:autostart")
    topic(RootTab.Settings, 0, R.string.permissions_and_runtime, "permissions:updates",
        R.string.check_for_updates, R.string.topic_check_for_updates, 1,
        "permissions:update-hint")
    topic(RootTab.Settings, 0, R.string.permissions_and_runtime, "permissions:shutdown",
        R.string.shutdown, R.string.topic_shutdown)
    topic(RootTab.Settings, 1, R.string.camera_output_settings, "camera-output:quality-title",
        R.string.image_quality, R.string.topic_image_quality, 1,
        "camera-output:quality")
    topic(RootTab.Settings, 1, R.string.camera_output_settings, "camera-output:corner-radius",
        R.string.camera_corner_radius, R.string.topic_camera_corner_radius, 1,
        "camera-output:transparency")
    topic(RootTab.Settings, 1, R.string.camera_output_settings, "camera-output:cluster-auto-fullscreen",
        R.string.cluster_auto_fullscreen, R.string.topic_cluster_auto_fullscreen)
    topic(RootTab.Settings, 1, R.string.camera_output_settings, "camera-output:cluster-method",
        R.string.cluster_method, R.string.topic_cluster_method, 1,
        "camera-output:cluster-restore")
    topic(RootTab.Settings, 1, R.string.camera_output_settings, "camera-channel-bindings:header",
        R.string.camera_channel_bindings, R.string.topic_camera_channel_bindings, 1,
        "camera-channel-bindings:channel-4", "camera-channel-bindings:channel-1")
    topic(RootTab.Settings, 1, R.string.camera_output_settings, "camera-channel-bindings:channel-2",
        R.string.camera_channel_bindings, R.string.topic_camera_channel_bindings_settings, 1,
        "camera-channel-bindings:channel-3")
    topic(RootTab.Settings, 2, R.string.logs, "logs:actions",
        R.string.diagnostic_logs, R.string.topic_diagnostic_logs)
    topic(RootTab.Settings, 2, R.string.logs, "logs:extended-logs",
        R.string.save_extended_logs, R.string.topic_save_extended_logs, 1,
        "logs:record-logcat")
    topic(RootTab.Settings, 2, R.string.logs, "logs:compatibility",
        R.string.compatibility_package, R.string.topic_compatibility_package)
    topic(RootTab.Settings, 2, R.string.logs, "logs:presets",
        R.string.camera_presets, R.string.topic_camera_presets, 1,
        "logs:import")
    topic(RootTab.Settings, 3, R.string.wheel_keys, "wheel-keys:learn",
        R.string.wheel_keys, R.string.topic_wheel_keys)
    topic(RootTab.Signals, 0, R.string.signals_integrations, "guard:header",
        R.string.turn_signal_guard, R.string.topic_turn_signal_guard, 1,
        "guard:0", "guard:1")
    topic(RootTab.Signals, 0, R.string.signals_integrations, "guard:2",
        R.string.correction_delay, R.string.topic_correction_delay, 1,
        "guard:3")
    topic(RootTab.Signals, 0, R.string.signals_integrations, "hazard-thanks",
        R.string.hazard_thanks_title, R.string.topic_hazard_thanks_title)
    topic(RootTab.Signals, 1, R.string.signals_integrations, "music-main",
        R.string.music_and_lighting, R.string.topic_music_and_lighting)
    topic(RootTab.Signals, 1, R.string.signals_integrations, "music-exclusions",
        R.string.music_exclude_visualization, R.string.topic_music_exclude_visualization)
    topic(RootTab.Signals, 1, R.string.signals_integrations, "music-focus",
        R.string.music_capture_audio_focus, R.string.topic_music_capture_audio_focus)
    topic(RootTab.Signals, 2, R.string.signals_integrations, "weather",
        R.string.weather, R.string.topic_weather)
    topic(RootTab.Signals, 3, R.string.signals_integrations, "avas-intro",
        R.string.avas_title, R.string.topic_avas_title)
    topic(RootTab.Signals, 3, R.string.signals_integrations, "avas-header-lock",
        R.string.avas_once_per_power_cycle, R.string.topic_avas_once_per_power_cycle, 1,
        "avas-header-unlock", "avas-cycle-lock", "avas-cycle-unlock")
    topic(RootTab.Signals, 3, R.string.signals_integrations, "avas-file-lock",
        R.string.avas_add_files, R.string.topic_avas_add_files)
    topic(RootTab.Signals, 3, R.string.signals_integrations, "avas-volume-lock",
        R.string.avas_volume, R.string.topic_avas_volume)
    topic(RootTab.Signals, 3, R.string.signals_integrations, "avas-header-power_off",
        R.string.avas_power_off, R.string.topic_avas_power_off, 1,
        "avas-header-power_on", "avas-cycle-power_off", "avas-cycle-power_on")
    topic(RootTab.Signals, 3, R.string.signals_integrations, "mic-header",
        R.string.avas_microphone, R.string.topic_avas_microphone, 1,
        "mic-volume")
    topic(RootTab.Signals, 3, R.string.signals_integrations, "mic-test",
        R.string.avas_microphone_button, R.string.topic_avas_microphone_button, 1,
        "mic-binding")
    topic(RootTab.Signals, 3, R.string.signals_integrations, "engine-header",
        R.string.avas_engine, R.string.topic_avas_engine, 1,
        "engine-pack")
    topic(RootTab.Signals, 3, R.string.signals_integrations, "engine-park",
        R.string.avas_engine_navigation_priority, R.string.topic_avas_engine_navigation_priority)
    topic(RootTab.Signals, 3, R.string.signals_integrations, "engine-exterior",
        R.string.avas_exterior_output, R.string.topic_avas_exterior_output, 1,
        "engine-interior")
    topic(RootTab.Signals, 3, R.string.signals_integrations, "engine-test",
        R.string.avas_engine_key_binding, R.string.topic_avas_engine_key_binding)
    topic(RootTab.Signals, 4, R.string.signals_integrations, "adb-recovery:enabled",
        R.string.adb_recovery_title, R.string.topic_adb_recovery_title, 1,
        "adb-recovery:status")
    topic(RootTab.Signals, 4, R.string.signals_integrations, "adb-recovery:keep-wifi-car-off",
        R.string.keep_wifi_car_off, R.string.topic_keep_wifi_car_off)
    topic(RootTab.Signals, 4, R.string.signals_integrations, "adb-reminder:enabled",
        R.string.adb_reminder_title, R.string.topic_adb_reminder_title, 1,
        "adb-reminder:delay")
    topic(RootTab.Signals, 4, R.string.signals_integrations, "adb-reminder:opacity",
        R.string.adb_reminder_opacity, R.string.topic_adb_reminder_opacity, 1,
        "adb-reminder:width", "adb-reminder:radius")
    topic(RootTab.Signals, 4, R.string.signals_integrations, "adb-reminder:frame",
        R.string.adb_reminder_border, R.string.topic_adb_reminder_border, 1,
        "adb-reminder:frame-width", "adb-reminder:frame-color", "adb-reminder:editor")
    topic(RootTab.Signals, 5, R.string.signals_integrations, "calls-profiles",
        R.string.calls_title, R.string.topic_calls_title)
    topic(RootTab.Signals, 6, R.string.motion_title, "motion-checkup",
        R.string.motion_check_title, R.string.topic_motion_check_title)
    topic(RootTab.Signals, 6, R.string.motion_title, "motion-tabs",
        R.string.motion_title, R.string.topic_motion_title)
    topic(RootTab.Signals, 6, R.string.motion_title, "motion-shared-archive",
        R.string.motion_archive, R.string.topic_motion_archive)
    topic(RootTab.Signals, 6, R.string.motion_title, "motion-video:recording-mode",
        R.string.motion_record_mode, R.string.topic_motion_record_mode)
    topic(RootTab.Signals, 6, R.string.motion_title, "motion-video:recording-widget",
        R.string.motion_record_widget, R.string.topic_motion_record_widget)
    topic(RootTab.Signals, 6, R.string.motion_title, "recording-buffer",
        R.string.motion_before, R.string.topic_motion_before)
    topic(RootTab.Signals, 6, R.string.motion_title, "recording-video",
        R.string.motion_quality, R.string.topic_motion_quality)
    topic(RootTab.Signals, 6, R.string.motion_title, "motion-storage:primary",
        R.string.motion_storage, R.string.topic_motion_storage, 1,
        "motion-storage:fallback")
    topic(RootTab.Signals, 6, R.string.motion_title, "motion-storage:sentry-demo",
        R.string.motion_storage_sentry_demo, R.string.topic_motion_demo)
    topic(RootTab.Signals, 6, R.string.motion_title, "storage-limit-0",
        R.string.motion_quota, R.string.topic_motion_storage_primary, 1, "storage-limit-1")
    topic(RootTab.Signals, 6, R.string.motion_title, "storage-free-0",
        R.string.motion_keep_free, R.string.topic_motion_keep_free, 1, "storage-free-1")
    topic(RootTab.Signals, 6, R.string.motion_title, "motion-storage:oem-cleanup",
        R.string.motion_oem_cleanup, R.string.topic_motion_oem_cleanup, 1,
        "motion-storage:oem-quota")
    topic(RootTab.Signals, 6, R.string.motion_title, "motion-recording-battery",
        R.string.cameras_battery_title, R.string.topic_cameras_battery_title)
    topic(RootTab.Signals, 6, R.string.motion_title, "motion-tablet-settings",
        R.string.cameras_tablet, R.string.topic_cameras_tablet, 0)
    topic(RootTab.Signals, 6, R.string.motion_title, "tablet-templates",
        R.string.motion_edit, R.string.topic_motion_edit, 0)
    topic(RootTab.Signals, 6, R.string.motion_title, "viewing:method",
        R.string.cameras_viewing, R.string.topic_cameras_viewing, 2,
        "viewing:header", "viewing:quality")
    topic(RootTab.Signals, 6, R.string.motion_title, "viewing:internal-cameras",
        R.string.cameras_internal, R.string.topic_cameras_internal, 2,
        "viewing:mirrored-cameras")
    topic(RootTab.Signals, 6, R.string.motion_title, "viewing:restore-cellular",
        R.string.cameras_restore_cellular, R.string.topic_cameras_restore_cellular, 2,
        "viewing:apn3-check", "viewing:screen-off-after-cellular")
    topic(RootTab.Signals, 6, R.string.motion_title, "viewing-0:id",
        R.string.cameras_stream_id, R.string.topic_cameras_stream_id, 2,
        "viewing-0:password", "viewing-0:provider-actions")
    topic(RootTab.Signals, 6, R.string.motion_title, "viewing:initial",
        R.string.cameras_initial_view, R.string.topic_cameras_initial_view, 2, example = GuideExample.Tailscale)
    topic(RootTab.Signals, 6, R.string.motion_title, "viewing-1:mode",
        R.string.cameras_private, R.string.topic_cameras_private, 2,
        "viewing-1:security", "viewing-1:setup", "viewing-1:name", "viewing-1:provider-actions", example = GuideExample.Tailscale)
    topic(RootTab.Signals, 6, R.string.motion_title, "viewing-1:password",
        R.string.cameras_public, R.string.topic_tailscale_public, 2,
        "viewing-1:name", "viewing-1:provider-actions", example = GuideExample.TailscalePublic)
    topic(RootTab.Signals, 6, R.string.motion_title, "viewing-2:token",
        R.string.cameras_account_token, R.string.topic_cameras_account_token, 2,
        "viewing-2:name", "viewing-2:password", "viewing-2:provider-actions", example = GuideExample.Zrok)
    topic(RootTab.Signals, 6, R.string.motion_title, "viewing-access:status",
        R.string.cameras_access, R.string.topic_cameras_access, 2,
        "viewing-access:identity", "viewing-access:link", "viewing-access:actions", example = GuideExample.Zrok)
    topic(RootTab.Signals, 7, R.string.signals_integrations, "tpms-car",
        R.string.tpms_title, R.string.topic_tpms_title)
    topic(RootTab.Signals, 7, R.string.signals_integrations, "tpms-sets",
        R.string.tpms_sets, R.string.topic_tpms_sets)
    topic(RootTab.Signals, 8, R.string.signals_integrations, "lock:mode",
        R.string.tablet_service, R.string.topic_tablet_service, 1,
        "lock:duration", example = GuideExample.Timed)
    topic(RootTab.Signals, 8, R.string.signals_integrations, "lock:pin",
        R.string.tablet_set_pin, R.string.topic_tablet_set_pin, 1,
        "lock:start", example = GuideExample.Timed)
    topic(RootTab.Signals, 8, R.string.signals_integrations, "lock:widget",
        R.string.tablet_widget, R.string.topic_tablet_widget, example = GuideExample.Timed)
    topic(RootTab.Signals, 8, R.string.signals_integrations, "wallpaper:source",
        R.string.tablet_wallpaper, R.string.topic_tablet_wallpaper, example = GuideExample.Timed)
    topic(RootTab.Signals, 8, R.string.signals_integrations, "vin:read",
        R.string.tablet_vin_title, R.string.topic_tablet_vin_title, example = GuideExample.Timed)
    topic(RootTab.Signals, 9, R.string.signals_integrations, "task-metrics",
        R.string.tasks_title, R.string.topic_tasks_title)
    topic(RootTab.Signals, 9, R.string.signals_integrations, "task-controls",
        R.string.tasks_background, R.string.topic_tasks_background)
    topic(RootTab.Signals, 9, R.string.signals_integrations, "task-table",
        R.string.tasks_name, R.string.topic_tasks_name)
    topic(RootTab.Blind, 0, R.string.blind_zone_cameras, "profile:profile-selector",
        R.string.profile, R.string.topic_profile)
    topic(RootTab.Blind, 0, R.string.blind_zone_cameras, "profile:profile-turn",
        R.string.blind_turn_display, R.string.topic_blind_turn_display)
    topic(RootTab.Blind, 0, R.string.blind_zone_cameras, "profile:profile-auto",
        R.string.blind_auto_show, R.string.topic_blind_auto_show, 1,
        "profile:profile-object-hold")
    topic(RootTab.Blind, 0, R.string.blind_zone_cameras, "profile:profile-short-turn-hold",
        R.string.blind_hold_camera, R.string.topic_blind_hold_camera, 1,
        "profile:profile-panorama")
    topic(RootTab.Blind, 0, R.string.blind_zone_cameras, "profile:profile-presets",
        R.string.save_preset, R.string.topic_save_preset)
    topic(RootTab.Blind, 0, R.string.blind_zone_cameras, "settings-Parameters:header",
        R.string.parameters, R.string.topic_parameters, 1,
        "settings-Parameters:blind-min-speed", "settings-Parameters:blind-max-speed")
    topic(RootTab.Blind, 0, R.string.blind_zone_cameras, "settings-Parameters:blind-sharp-turn",
        R.string.opposite_camera_on_sharp_turns, R.string.topic_opposite_camera_on_sharp_turns, 1,
        "settings-Parameters:blind-warning-mode")
    topic(RootTab.Blind, 0, R.string.blind_zone_cameras, "settings-Parameters:profile-border",
        R.string.mirror_border_width, R.string.topic_mirror_border_width)
    topic(RootTab.Blind, 0, R.string.blind_zone_cameras, "settings-Placement:placement-target",
        R.string.placement, R.string.topic_placement, 1,
        "settings-Placement:placement-position", "settings-Placement:placement-size", "settings-Placement:placement-reset", example = GuideExample.Placement)
    topic(RootTab.Blind, 0, R.string.blind_zone_cameras, "settings-Calibration:calibration-stage",
        R.string.original_area, R.string.topic_original_area, 1,
        "settings-Calibration:calibration-original-crop", "settings-Calibration:calibration-original-reset", example = GuideExample.Original)
    topic(RootTab.Blind, 0, R.string.blind_zone_cameras, "settings-Calibration:calibration-correction-enabled",
        R.string.fisheye_correction, R.string.topic_fisheye_correction, 1,
        "settings-Calibration:calibration-strength", "settings-Calibration:calibration-fov", "settings-Calibration:calibration-projection", example = GuideExample.Correction)
    topic(RootTab.Blind, 0, R.string.blind_zone_cameras, "settings-Calibration:calibration-corrected-crop",
        R.string.correction, R.string.topic_correction, 1,
        "settings-Calibration:calibration-correction-reset", example = GuideExample.Correction)
    topic(RootTab.Blind, 0, R.string.blind_zone_cameras, "settings-Calibration:calibration-mirror",
        R.string.output, R.string.topic_output, 1,
        "settings-Calibration:calibration-output-mode", "settings-Calibration:calibration-rotation", example = GuideExample.Output)
    topic(RootTab.Blind, 0, R.string.blind_zone_cameras, "settings-Calibration:calibration-border",
        R.string.reset_output, R.string.topic_reset_output, 1,
        "settings-Calibration:calibration-output-reset", example = GuideExample.Output)
    topic(RootTab.Blind, 0, R.string.blind_zone_cameras, "profile:profile-enabled",
        R.string.enable_front_cameras, R.string.topic_enable_front_cameras, example = GuideExample.Front)
    topic(RootTab.Blind, 0, R.string.blind_zone_cameras, "settings-Parameters:blind-steering-angle",
        R.string.minimum_steering_angle, R.string.topic_minimum_steering_angle, 1,
        "settings-Parameters:blind-turn-required", example = GuideExample.Front)
    topic(RootTab.Parking, 0, R.string.parking_cameras, "profile:profile-view",
        R.string.camera_view, R.string.topic_camera_view, 1,
        "profile:profile-enabled")
    topic(RootTab.Parking, 0, R.string.parking_cameras, "profile:profile-bulk",
        R.string.enable_all_cameras, R.string.topic_enable_all_cameras, 1,
        "profile:profile-presets")
    topic(RootTab.Parking, 0, R.string.parking_cameras, "settings-Parameters:parking-trigger-distance",
        R.string.trigger_distance, R.string.topic_trigger_distance, 1,
        "settings-Parameters:parking-max-speed")
    topic(RootTab.Parking, 0, R.string.parking_cameras, "settings-Parameters:parking-central",
        R.string.add_the_central_camera, R.string.topic_add_the_central_camera, 1,
        "settings-Parameters:parking-alongside-reverse")
    topic(RootTab.Parking, 0, R.string.parking_cameras, "settings-Placement:placement-size",
        R.string.synchronize_size, R.string.topic_synchronize_size, 1,
        "settings-Placement:placement-sync-size", example = GuideExample.Placement)
    topic(RootTab.Distance, 0, R.string.distance_widget, "distance-widget:output-display",
        R.string.distance_output_display, R.string.topic_distance_output_display, 1,
        "distance-widget:header")
    topic(RootTab.Distance, 0, R.string.distance_widget, "distance-widget:appearance",
        R.string.distance_appearance, R.string.topic_distance_appearance, 1,
        "distance-widget:position")
    topic(RootTab.Distance, 0, R.string.distance_widget, "distance-calibration",
        R.string.calibration, R.string.topic_distance_position)
    topic(RootTab.Distance, 0, R.string.distance_widget, "distance-sr",
        R.string.distance_sr_settings, R.string.topic_distance_sr_settings, example = GuideExample.Sr)
    topic(RootTab.Distance, 0, R.string.distance_widget, "distance-widget:display-format",
        R.string.distance_display_format, R.string.topic_distance_display_format, 1,
        "distance-widget:obstacle-hold")
    topic(RootTab.Distance, 0, R.string.distance_widget, "distance-widget:visibility-binding",
        R.string.distance_visibility_button, R.string.topic_distance_visibility_button)
    topic(RootTab.Distance, 0, R.string.distance_widget, "distance-widget:widget-size",
        R.string.distance_widget_size, R.string.topic_distance_widget_size, 1,
        "distance-widget:background-size", "distance-widget:transparency")
    topic(RootTab.Distance, 0, R.string.distance_widget, "distance-widget:border-width",
        R.string.distance_widget_show_distance, R.string.topic_distance_widget_show_distance, 1,
        "distance-widget:border-color", "distance-widget:show-distance")
    topic(RootTab.Distance, 0, R.string.distance_widget, "distance-widget:presets",
        R.string.save_preset, R.string.topic_save_preset_distance)
    topic(RootTab.Distance, 0, R.string.distance_widget, "distance-zones:header",
        R.string.distance_widget_zones, R.string.topic_distance_widget_zones, 1,
        "distance-zones:zone-0")
    topic(RootTab.Distance, 0, R.string.distance_widget, "distance-zones:add-zone",
        R.string.distance_widget_add, R.string.topic_distance_widget_add)
    topic(RootTab.Reverse, 0, R.string.reverse_cameras, "profile:profile-enabled",
        R.string.enhanced_reverse_view, R.string.topic_enhanced_reverse_view, 1,
        "profile:profile-element")
    topic(RootTab.Reverse, 0, R.string.reverse_cameras, "profile:profile-cluster-auto-switch",
        R.string.reverse_auto_cluster_switch, R.string.topic_reverse_auto_cluster_switch)
    topic(RootTab.Reverse, 0, R.string.reverse_cameras, "profile:profile-widget-key",
        R.string.select_button, R.string.topic_select_button, example = GuideExample.Button)
    topic(RootTab.Reverse, 0, R.string.reverse_cameras, "profile:profile-front-integration",
        R.string.switch_cameras_by_gear, R.string.topic_switch_cameras_by_gear, 1,
        "profile:profile-switch-by-gear", "profile:profile-source", example = GuideExample.Center)
    topic(RootTab.Reverse, 0, R.string.reverse_cameras, "profile:reverse-direction-guidelines",
        R.string.direction_lines, R.string.topic_direction_lines, 1,
        "profile:reverse-camera-shift-with-steering", example = GuideExample.Center)
    topic(RootTab.Reverse, 0, R.string.reverse_cameras, "profile:profile-presets",
        R.string.camera_presets, R.string.topic_front_preset, example = GuideExample.Center)
    topic(RootTab.Reverse, 0, R.string.reverse_cameras, "settings-Parameters:reverse-visible-Background",
        R.string.reverse_composition, R.string.topic_reverse_composition, 1,
        "settings-Parameters:reverse-visible-Widget", "settings-Parameters:reverse-visible-Rear", "settings-Parameters:reverse-visible-RearLeft", "settings-Parameters:reverse-visible-RearRight", example = GuideExample.Center)
    topic(RootTab.Reverse, 0, R.string.reverse_cameras, "settings-Placement:reverse-display-target",
        R.string.placement, R.string.topic_placement_reverse, 1,
        "settings-Placement:reverse-position", "settings-Placement:reverse-size", example = GuideExample.Placement)
    topic(RootTab.Reverse, 0, R.string.reverse_cameras, "settings-Placement:reverse-layer",
        R.string.lower_layer, R.string.topic_lower_layer, 1,
        "settings-Placement:reverse-reset", example = GuideExample.Placement)
    topic(RootTab.Mirror, 0, R.string.rearview_mirror, "profile:profile-enabled",
        R.string.enable_rearview_mirror, R.string.topic_enable_rearview_mirror, 1,
        "profile:profile-panorama")
    topic(RootTab.Mirror, 0, R.string.rearview_mirror, "profile:profile-front-integration",
        R.string.integrate_front_camera, R.string.topic_integrate_front_camera, 1,
        "profile:profile-source")
    topic(RootTab.Mirror, 0, R.string.rearview_mirror, "profile:profile-presets",
        R.string.camera_presets, R.string.topic_front_preset)
    topic(RootTab.Mirror, 0, R.string.rearview_mirror, "settings-Parameters:mirror-source-binding",
        R.string.mirror_switch_source, R.string.topic_mirror_switch_source, 1,
        "settings-Parameters:mirror-visibility-binding")
    topic(RootTab.Mirror, 0, R.string.rearview_mirror, "settings-Parameters:mirror-description",
        R.string.rearview_mirror, R.string.topic_rearview_mirror, 1,
        "settings-Parameters:mirror-gesture-hint")
    topic(RootTab.Mirror, 0, R.string.rearview_mirror, "settings-Placement:placement-target",
        R.string.placement, R.string.topic_placement_mirror, 1,
        "settings-Placement:placement-position", "settings-Placement:placement-size", "settings-Placement:placement-reset", example = GuideExample.Placement)
    topic(RootTab.Debug, 0, R.string.debug, "diagnostics",
        R.string.debug, R.string.topic_debug, 1,
        "signal-manual")
    topic(RootTab.Debug, 0, R.string.debug, "direct-list",
        R.string.direct_camera, R.string.topic_direct_camera, example = GuideExample.Direct)
    topic(RootTab.Debug, 0, R.string.debug, "avm-list",
        R.string.avm_modes, R.string.topic_avm_modes, example = GuideExample.Avm)
}
