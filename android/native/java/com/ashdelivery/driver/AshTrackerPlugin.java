package com.ashdelivery.driver;

import android.content.Context;
import android.content.Intent;
import android.location.LocationManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import org.json.JSONObject;

/** Optional capture only. No native request for a tracking grant, fix or settings visit. */
@CapacitorPlugin(name = "AshTracker")
public class AshTrackerPlugin extends Plugin {

    private final Handler handler = new Handler(Looper.getMainLooper());

    /** Cached clients can only start silently too. */
    @PluginMethod
    public void start(PluginCall call) { startSilently(call); }

    /** This distinct method lets new web clients avoid older APKs whose start() prompts. */
    @PluginMethod
    public void startSilently(PluginCall call) {
        String shiftId = call.getString("shiftId");
        String origin = GpsFixStore.configuredOrigin(getContext());
        if (shiftId == null || shiftId.trim().isEmpty() || origin.isEmpty() || !origin.equals(call.getString("origin"))) {
            call.reject("Invalid shift or origin");
            return;
        }
        // A location foreground service must hold an existing OS grant. Never ask for one.
        if (!TrackerService.canCapture(getContext()) || !locationEnabled(getContext())) {
            call.resolve(new JSObject().put("started", false).put("reason", "tracking_unavailable"));
            return;
        }
        Intent intent = new Intent(getContext(), TrackerService.class);
        intent.putExtra(TrackerService.EXTRA_SHIFT_ID, shiftId);
        intent.putExtra(TrackerService.EXTRA_ORIGIN, origin);
        intent.putExtra(TrackerService.EXTRA_PROVISIONAL, Boolean.TRUE.equals(call.getBoolean("provisional")));
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) getContext().startForegroundService(intent);
            else getContext().startService(intent);
        } catch (Exception denied) {
            call.resolve(new JSObject().put("started", false).put("reason", "service_start_failed"));
            return;
        }
        GpsUploadWorker.schedule(getContext());
        // startForegroundService returns before onStartCommand. Observe the actual service outcome.
        handler.postDelayed(() -> {
            boolean running = TrackerService.serviceRunning && shiftId.equals(TrackerService.activeShiftId);
            JSObject result = new JSObject().put("started", running);
            if (!running) result.put("reason", "service_start_failed");
            call.resolve(result);
        }, 750L);
    }

    /** Stop tracking. Also happens on its own when the server answers 409 — see TrackerService. */
    @PluginMethod
    public void stop(PluginCall call) {
        getContext().getSharedPreferences(TrackerService.PREFS, Context.MODE_PRIVATE).edit()
                .remove(TrackerService.KEY_SHIFT_ID).remove(TrackerService.KEY_ORIGIN)
                .remove(TrackerService.KEY_PROVISIONAL_SHIFT_ID)
                .remove(TrackerService.KEY_PROVISIONAL_STARTED_AT_MS).apply();
        getContext().stopService(new Intent(getContext(), TrackerService.class));
        // The service may already be dead when the WebView sees the closed shift. Clear its
        // separate reminder in that case too; the ongoing foreground notice is OS-managed.
        android.app.NotificationManager notifications = (android.app.NotificationManager)
                getContext().getSystemService(Context.NOTIFICATION_SERVICE);
        if (notifications != null) notifications.cancel(TrackerService.ALERT_NOTIFICATION_ID);
        GpsUploadWorker.schedule(getContext());
        call.resolve();
    }

    /**
     * Whether a native capture layer exists at all.
     *
     * The web beacon reads this to stand down: two layers writing the same shift would double the
     * battery cost of a ride and produce duplicate route points.
     */
    @PluginMethod
    public void status(PluginCall call) {
        GpsFixStore store = new GpsFixStore(getContext());
        try {
            JSONObject queue = new JSONObject();
            boolean queueAvailable = true;
            try {
                store.fillMissingOrigin(getBridge().getServerUrl());
                store.prune();
                queue = store.diagnostics();
            } catch (Exception storageError) {
                queueAvailable = false;
            }
            android.content.SharedPreferences prefs = getContext().getSharedPreferences(
                    TrackerService.PREFS, Context.MODE_PRIVATE);
            String activeShiftId = TrackerService.activeShiftId;
            String captureKey = activeShiftId == null ? "lastCapturedAtMs" : "lastCapturedAtMs:" + activeShiftId;
            String uploadKey = activeShiftId == null ? "lastUploadedAtMs" : "lastUploadedAtMs:" + activeShiftId;
            long lastCapture = prefs.getLong(captureKey, 0);
            long lastStorageFailure = activeShiftId == null ? 0 :
                    prefs.getLong("lastStorageFailureAtMs:" + activeShiftId, 0);
            String lastFailure = !queueAvailable ? "sqlite_unavailable" :
                    lastStorageFailure > lastCapture ? "sqlite_write_failed" :
                    queue.optString("lastFailureReason", "");
            if (prefs.getBoolean(GpsUploader.WAIT_FOR_LOGIN, false)) lastFailure = "session_required";
            else if ("session_required".equals(lastFailure)) lastFailure = "";
            JSObject result = new JSObject()
                    .put("available", true)
                    .put("platform", "android")
                    .put("nativeVersionCode", appBuild(getContext()))
                    .put("network", GpsUploader.networkLabel(getContext()))
                    .put("serviceRunning", TrackerService.serviceRunning)
                    .put("activeShiftId", activeShiftId == null ? JSONObject.NULL : activeShiftId)
                    .put("lastCapturedAtMs", nullablePositive(prefs.getLong(captureKey, 0)))
                    .put("lastUploadedAtMs", nullablePositive(prefs.getLong(uploadKey, 0)))
                    .put("queueAvailable", queueAvailable)
                    .put("pendingCount", queueAvailable ? queue.optInt("pendingCount", 0) : JSONObject.NULL)
                    .put("rejectedCount", queue.optInt("rejectedCount", 0))
                    .put("rejectionReasons", queue.optJSONObject("rejectionReasons") == null
                            ? new JSONObject() : queue.optJSONObject("rejectionReasons"))
                    .put("droppedExpired", queue.optInt("event_expired", 0))
                    .put("droppedCapacity", queue.optInt("event_capacity", 0))
                    .put("storageFailedCount", prefs.getInt(activeShiftId == null ? "storageFailedCount" :
                            "storageFailedCount:" + activeShiftId, 0))
                    .put("lastFailureReason", lastFailure);
            GpsUploadWorker.schedule(getContext());
            call.resolve(result);
        } finally { store.close(); }
    }

    private static Object nullablePositive(long value) { return value > 0 ? value : JSONObject.NULL; }

    /** A fresh login should retry retained fixes immediately, including from completed shifts. */
    @PluginMethod
    public void retryUploads(PluginCall call) {
        GpsUploader.verifiedLogin(getContext());
        GpsUploadWorker.kickNow(getContext());
        call.resolve();
    }

    static int appBuild(Context context) {
        try {
            android.content.pm.PackageInfo info = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) return (int) info.getLongVersionCode();
            return info.versionCode;
        } catch (Exception error) { return 0; }
    }

    static boolean locationEnabled(Context context) {
        LocationManager manager = (LocationManager) context.getSystemService(Context.LOCATION_SERVICE);
        if (manager == null) return false;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) return manager.isLocationEnabled();
        return manager.isProviderEnabled(LocationManager.GPS_PROVIDER)
                || manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER);
    }
}
