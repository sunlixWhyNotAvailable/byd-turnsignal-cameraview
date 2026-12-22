package com.byd.extend;

import android.content.Context;
import android.content.SharedPreferences;
import android.location.Location;
import android.location.LocationManager;
import android.net.ConnectivityManager;
import android.os.SystemClock;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowSystemClock;

import static org.junit.Assert.assertEquals;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 33)
public final class WeatherAndroidLocationTest {
    @Test @Config(sdk = 29)
    public void missingOemProviderIsReportedBeforeNetworkWork() {
        Context app = RuntimeEnvironment.getApplication();
        java.util.List<String> reasons = new java.util.ArrayList<>();
        WeatherRuntime weather = new WeatherRuntime(app, app.getSharedPreferences("weather-test", 0),
                (event, fields) -> {
                    if ("weather_provider_check_failed".equals(event))
                        for (int i = 0; i < fields.length; i += 2)
                            if ("reason".equals(fields[i])) reasons.add((String) fields[i + 1]);
                });
        try {
            org.junit.Assert.assertThrows(IllegalStateException.class, weather::checkWeatherProvider);
            assertEquals(List.of("provider_not_resolved"), reasons);
        } finally {
            weather.shutdown();
        }
    }

    @Test public void gpsMockGpsImmediatelyRechecksWeatherEvenWhenWaitingForNetwork() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        LocationManager manager = context.getSystemService(LocationManager.class);
        shadowOf(context.getSystemService(ConnectivityManager.class)).clearAllNetworks();
        SharedPreferences prefs = context.getSharedPreferences("weather-test", Context.MODE_PRIVATE);
        prefs.edit().putBoolean(WeatherRuntime.PREF_ENABLED, true).commit();
        BlockingQueue<String> sources = new LinkedBlockingQueue<>();
        BlockingQueue<String> waits = new LinkedBlockingQueue<>();
        BlockingQueue<String> providers = new LinkedBlockingQueue<>();
        WeatherRuntime weather = new WeatherRuntime(context, prefs, (event, fields) -> {
            List<Object> data = Arrays.asList(fields);
            if ("weather_location_subscribed".equals(event)) providers.add((String) fields[1]);
            if ("weather_location_source".equals(event)) sources.add((String) data.get(data.indexOf("to") + 1));
            if ("weather_prerequisite_wait".equals(event)) waits.add((String) fields[1]);
        });
        try {
            weather.start();
            weather.vehiclePowerChanged(true, false);
            assertEquals("gps", providers.poll(5, TimeUnit.SECONDS));
            assertEquals("network", waits.poll(5, TimeUnit.SECONDS));
            for (boolean mock : new boolean[]{false, true, false}) {
                ShadowSystemClock.advanceBy(Duration.ofSeconds(1));
                Location point = new Location(LocationManager.GPS_PROVIDER);
                point.setElapsedRealtimeNanos(SystemClock.elapsedRealtimeNanos());
                point.setTime(System.currentTimeMillis());
                point.setLatitude(50);
                point.setLongitude(30);
                point.setAccuracy(5);
                point.setMock(mock);
                shadowOf(manager).simulateLocation(point);
                assertEquals(mock ? "mock" : "gps", sources.poll(5, TimeUnit.SECONDS));
                assertEquals("network", waits.poll(5, TimeUnit.SECONDS));
            }
        } finally {
            weather.shutdown();
        }
    }
}
