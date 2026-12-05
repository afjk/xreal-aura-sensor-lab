package dev.aura.liveviewer;

import android.annotation.SuppressLint;
import android.hardware.GeomagneticField;
import android.location.GnssStatus;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Handler;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.function.Consumer;

final class GpsFeed implements LocationListener {
    private static final String PROVIDER = LocationManager.GPS_PROVIDER;
    private final LocationManager location;
    private final Handler handler;
    private final Consumer<JSONObject> output;
    private boolean listening;
    private boolean fixed;

    GpsFeed(LocationManager location, Handler handler, Consumer<JSONObject> output) {
        this.location = location;
        this.handler = handler;
        this.output = output;
    }

    @SuppressLint("MissingPermission")
    void start(boolean permitted) {
        if (listening) return;
        if (!permitted) {
            state("permission_required");
            return;
        }
        if (!location.getAllProviders().contains(PROVIDER)) {
            state("unavailable");
            return;
        }
        try {
            listening = true;
            fixed = false;
            boolean enabled = location.isProviderEnabled(PROVIDER);
            state(enabled ? "searching" : "disabled");
            if (enabled) {
                var cached = location.getLastKnownLocation(PROVIDER);
                if (cached != null) fix(cached, true);
            }
            location.registerGnssStatusCallback(handler::post, satellites);
            location.requestLocationUpdates(PROVIDER, 1000, 0, this, handler.getLooper());
        } catch (SecurityException | IllegalArgumentException error) {
            stop();
            state("unavailable");
            Log.w(ViewerActivity.TAG, "GPS subscription", error);
        }
    }

    void stop() {
        if (!listening) return;
        listening = false;
        fixed = false;
        location.removeUpdates(this);
        location.unregisterGnssStatusCallback(satellites);
        state("paused");
    }

    @Override public void onProviderEnabled(String provider) {
        if (listening) state("searching");
    }

    @Override public void onProviderDisabled(String provider) {
        fixed = false;
        if (listening) state("disabled");
    }

    @Override public void onLocationChanged(Location sample) {
        if (!listening) return;
        fixed = true;
        fix(sample, false);
    }

    private void fix(Location sample, boolean cached) {
        long received = SystemClock.elapsedRealtimeNanos();
        try {
            var field = new GeomagneticField((float) sample.getLatitude(), (float) sample.getLongitude(),
                    sample.hasAltitude() ? (float) sample.getAltitude() : 0f, sample.getTime());
            output.accept(base("gps_fix")
                    .put("state", cached ? "cached" : "fixed")
                            .put("cached", cached)
                            .put("callback_received_elapsed_ns", Long.toString(received))
                    .put("age_ms_at_read", Math.max(0, (SystemClock.elapsedRealtimeNanos()
                            - sample.getElapsedRealtimeNanos()) / 1_000_000))
                    .put("device_time_ns", Long.toString(sample.getElapsedRealtimeNanos()))
                    .put("fix_unix_ms", sample.getTime())
                    .put("latitude_deg", sample.getLatitude()).put("longitude_deg", sample.getLongitude())
                    .put("altitude_wgs84_m", sample.hasAltitude() ? sample.getAltitude() : JSONObject.NULL)
                    .put("horizontal_accuracy_m", sample.hasAccuracy() ? sample.getAccuracy() : JSONObject.NULL)
                    .put("vertical_accuracy_m", sample.hasVerticalAccuracy() ? sample.getVerticalAccuracyMeters() : JSONObject.NULL)
                    .put("speed_m_s", sample.hasSpeed() ? sample.getSpeed() : JSONObject.NULL)
                    .put("course_true_deg", sample.hasBearing() ? sample.getBearing() : JSONObject.NULL)
                    .put("declination_deg", field.getDeclination()));
        } catch (JSONException error) {
            Log.w(ViewerActivity.TAG, "GPS fix serialization", error);
        }
    }

    private final GnssStatus.Callback satellites = new GnssStatus.Callback() {
        @Override public void onSatelliteStatusChanged(GnssStatus status) {
            if (!listening) return;
            try {
                var entries = new JSONArray();
                int used = 0;
                for (int i = 0; i < status.getSatelliteCount(); i++) {
                    if (status.usedInFix(i)) used++;
                    entries.put(new JSONObject().put("svid", status.getSvid(i))
                            .put("constellation_id", status.getConstellationType(i))
                            .put("cn0_db_hz", status.getCn0DbHz(i))
                            .put("azimuth_deg", status.getAzimuthDegrees(i))
                            .put("elevation_deg", status.getElevationDegrees(i))
                            .put("used_in_fix", status.usedInFix(i)));
                }
                output.accept(base("gps_satellites").put("state", fixed ? "fixed" : "searching")
                        .put("visible", status.getSatelliteCount()).put("used", used).put("satellites", entries));
            } catch (JSONException error) {
                Log.w(ViewerActivity.TAG, "GNSS status serialization", error);
            }
        }
    };

    private void state(String state) {
        try {
            output.accept(base("gps_status").put("state", state));
        } catch (JSONException error) {
            Log.w(ViewerActivity.TAG, "GPS status serialization", error);
        }
    }

    private JSONObject base(String kind) throws JSONException {
        return new JSONObject().put("kind", kind).put("source", "puck").put("provider", PROVIDER)
                .put("clock", "android_elapsed_realtime")
                .put("device_time_ns", Long.toString(SystemClock.elapsedRealtimeNanos()));
    }
}
