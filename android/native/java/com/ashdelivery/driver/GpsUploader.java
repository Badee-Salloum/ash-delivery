package com.ashdelivery.driver;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.webkit.CookieManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.net.URL;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Uploads one persisted batch. Never infers that a whole batch succeeded from an HTTP code. */
final class GpsUploader {
    enum Outcome { COMPLETE, PARTIAL, RETRY, SHIFT_OVER, AUTH_REQUIRED }
    static final int BATCH_SIZE = 500;
    static final String WAIT_FOR_LOGIN = "gpsWaitForLogin";

    static void verifiedLogin(Context context) {
        synchronized (GpsUploadSession.class) {
            context.getSharedPreferences(TrackerService.PREFS, Context.MODE_PRIVATE)
                    .edit().remove(WAIT_FOR_LOGIN).apply();
            GpsUploadSession.afterLogin();
        }
    }

    private final Context context;
    private final GpsFixStore store;
    private final String shiftId;
    private final String origin;
    private final String url;
    private final GpsUploadSession session;

    GpsUploader(Context context, GpsFixStore store, String shiftId, String origin) {
        this.context = context;
        this.store = store;
        this.shiftId = shiftId;
        this.origin = origin;
        this.url = origin + "/api/shifts/" + shiftId + "/gps";
        session = !origin.isEmpty() && origin.equals(GpsFixStore.configuredOrigin(context))
                ? currentSession() : null;
    }

    private GpsUploadSession currentSession() {
        synchronized (GpsUploadSession.class) {
            String cookies = null;
            try { cookies = CookieManager.getInstance().getCookie(url); }
            catch (Exception unavailable) { /* An unavailable cookie jar cannot authorize a request. */ }
            boolean waiting = context.getSharedPreferences(TrackerService.PREFS, Context.MODE_PRIVATE)
                    .getBoolean(WAIT_FOR_LOGIN, false);
            return GpsUploadSession.current(origin, cookies, waiting);
        }
    }

    /** A changed session cannot inherit this uploader's grant, denials, or sliding cookie. */
    boolean paused() {
        return session == null || session.paused(shiftId) || currentSession() != session;
    }

    boolean deniedForCurrentSession() {
        return session == null || (session.paused(shiftId) && currentSession() == session);
    }

    private int responseCode(HttpURLConnection connection) throws Exception {
        int status = connection.getResponseCode();
        session.recordResponse(shiftId, status);
        if (status == 401) {
            // Remember only the pause across worker/process restarts. A delayed 401 must not
            // block a newer login, even when recovery kept the same cookie.
            synchronized (GpsUploadSession.class) {
                if (currentSession() != session) return status;
                context.getSharedPreferences(TrackerService.PREFS, Context.MODE_PRIVATE)
                        .edit().putBoolean(WAIT_FOR_LOGIN, true).apply();
            }
            store.recordFailure("session_required");
        }
        return status;
    }

    Outcome flushOnce() {
        if (paused()) return Outcome.AUTH_REQUIRED;
        if (!session.canPost(shiftId)) return Outcome.RETRY;
        List<GpsFixStore.Fix> sending = store.batch(shiftId, origin, BATCH_SIZE);
        if (sending.isEmpty()) return Outcome.COMPLETE;
        if ("offline".equals(networkLabel(context))) return Outcome.RETRY;
        JSONObject body = new JSONObject();
        try {
            body.put("source", "phone_bg");
            JSONArray fixes = new JSONArray();
            for (GpsFixStore.Fix fix : sending) fixes.put(fix.json);
            body.put("fixes", fixes);
        } catch (Exception error) {
            store.recordFailure("encode_error");
            return Outcome.RETRY;
        }

        HttpURLConnection connection = null;
        try {
            connection = open(url, "POST");
            connection.setDoOutput(true);
            connection.setRequestProperty("content-type", "application/json");
            try (OutputStreamWriter out = new OutputStreamWriter(connection.getOutputStream(), "UTF-8")) {
                out.write(body.toString());
            }
            int status = responseCode(connection);
            if (paused()) return Outcome.AUTH_REQUIRED;
            if (status == 409) {
                store.recordFailure("shift_not_live");
                return Outcome.SHIFT_OVER;
            }
            if (status < 200 || status >= 300) {
                store.recordFailure("http_" + status);
                return Outcome.RETRY;
            }
            writeBackCookies(url, connection);
            JSONObject response = new JSONObject(readBody(connection));
            JSONArray results = response.optJSONArray("results");
            if (results == null) {
                // A legacy 202 with aggregate counts proves nothing about individual points.
                store.recordFailure("missing_point_receipts");
                return Outcome.RETRY;
            }
            List<String> accepted = new ArrayList<>();
            Map<String, String> rejected = new HashMap<>();
            for (int i = 0; i < results.length(); i++) {
                JSONObject item = results.optJSONObject(i);
                if (item == null) continue;
                String pointId = item.optString("pointId", "");
                String receipt = item.optString("status", "");
                if ("stored".equals(receipt) || "duplicate".equals(receipt)) accepted.add(pointId);
                else if ("rejected".equals(receipt)) rejected.put(pointId, item.optString("reason", "unspecified"));
            }
            store.acknowledge(sending, accepted, rejected);
            if (!accepted.isEmpty()) {
                store.recordUploadSuccess();
                long uploadedAtMs = System.currentTimeMillis();
                context.getSharedPreferences(TrackerService.PREFS, Context.MODE_PRIVATE)
                        .edit().putLong("lastUploadedAtMs", uploadedAtMs)
                        .putLong("lastUploadedAtMs:" + shiftId, uploadedAtMs).apply();
            }
            if (accepted.size() + rejected.size() < sending.size()) {
                store.recordFailure("incomplete_point_receipts");
                return Outcome.RETRY;
            }
            return Outcome.PARTIAL;
        } catch (Exception offline) {
            store.recordFailure(networkFailureReason(offline));
            return Outcome.RETRY;
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    /** Check ownership without disclosing any stored location. A closed shift may still
     * accept fixes captured during its window. Offline and 5xx are never evidence of closure.
     */
    enum ShiftStatus { UNKNOWN, LIVE, DRAFT, ENDED }

    ShiftStatus status() {
        if (paused() || "offline".equals(networkLabel(context))) return ShiftStatus.UNKNOWN;
        HttpURLConnection connection = null;
        try {
            connection = open(url + "/status", "GET");
            int code = responseCode(connection);
            if (code == 409) return ShiftStatus.ENDED;
            if (code != 200 || paused()) return ShiftStatus.UNKNOWN;
            JSONObject response = new JSONObject(readBody(connection));
            session.recordOwner(shiftId, Boolean.TRUE.equals(response.opt("ownedByCurrentDriver")));
            if (paused() || !response.has("live")) return ShiftStatus.UNKNOWN;
            writeBackCookies(url, connection);
            if (response.optBoolean("live", false)) return ShiftStatus.LIVE;
            return "draft".equals(response.optString("state")) ? ShiftStatus.DRAFT : ShiftStatus.ENDED;
        } catch (Exception error) {
            return ShiftStatus.UNKNOWN;
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    boolean verifyOwner() {
        if (paused()) return false;
        if (!session.canPost(shiftId)) status();
        return !paused() && session.canPost(shiftId);
    }

    boolean sendDiagnostics(String serviceState) {
        if (paused() || !session.canPost(shiftId)) return false;
        HttpURLConnection connection = null;
        try {
            if ("offline".equals(networkLabel(context))) return false;
            JSONObject queue = store.diagnosticsForShift(shiftId);
            SharedPreferences prefs = context.getSharedPreferences(TrackerService.PREFS, Context.MODE_PRIVATE);
            JSONObject body = new JSONObject();
            body.put("appBuild", AshTrackerPlugin.appBuild(context));
            body.put("observedAtMs", System.currentTimeMillis());
            body.put("service", serviceState);
            body.put("permission", "unknown");
            body.put("locationEnabled", JSONObject.NULL);
            body.put("network", networkLabel(context));
            body.put("pendingCount", queue.optInt("pendingCount", 0));
            body.put("lastCapturedAtMs", nullablePositive(prefs.getLong("lastCapturedAtMs:" + shiftId, 0)));
            body.put("lastUploadedAtMs", nullablePositive(prefs.getLong("lastUploadedAtMs:" + shiftId, 0)));
            body.put("droppedExpired", queue.optInt("droppedExpired", 0));
            body.put("droppedCapacity", queue.optInt("droppedCapacity", 0));
            body.put("droppedStorage", prefs.getInt("storageFailedCount:" + shiftId, 0));
            body.put("rejectionReasons", queue.optJSONObject("rejectionReasons") == null
                    ? new JSONObject() : queue.optJSONObject("rejectionReasons"));
            connection = open(url + "/diagnostics", "POST");
            connection.setDoOutput(true);
            connection.setRequestProperty("content-type", "application/json");
            try (OutputStreamWriter out = new OutputStreamWriter(connection.getOutputStream(), "UTF-8")) {
                out.write(body.toString());
            }
            int status = responseCode(connection);
            if (status >= 200 && status < 300 && !paused()) {
                writeBackCookies(url, connection);
                return true;
            }
            return false;
        } catch (Exception ignored) {
            // A heartbeat must never delay capture or delete queued points.
            return false;
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private static Object nullablePositive(long value) { return value > 0 ? value : JSONObject.NULL; }

    private static String networkFailureReason(Exception error) {
        if (error instanceof SocketTimeoutException) return "network_timeout";
        if (error instanceof UnknownHostException) return "dns_failure";
        if (error instanceof javax.net.ssl.SSLException) return "tls_failure";
        return "network_or_server_error";
    }

    static String networkLabel(Context context) {
        ConnectivityManager manager = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (manager == null) return "unknown";
        try {
            Network active = manager.getActiveNetwork();
            NetworkCapabilities cap = manager.getNetworkCapabilities(active);
            return cap != null && cap.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ? "online" : "offline";
        } catch (Exception error) { return "unknown"; }
    }

    private HttpURLConnection open(String url, String method) throws Exception {
        if (paused()) throw new IllegalStateException("Session changed");
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setRequestMethod(method);
        connection.setConnectTimeout(15_000);
        connection.setReadTimeout(20_000);
        connection.setInstanceFollowRedirects(false);
        connection.setUseCaches(false);
        connection.setRequestProperty("cookie", session.cookie);
        return connection;
    }

    private static String readBody(HttpURLConnection connection) throws Exception {
        StringBuilder body = new StringBuilder();
        try (BufferedReader in = new BufferedReader(new InputStreamReader(connection.getInputStream(), "UTF-8"))) {
            String line;
            while ((line = in.readLine()) != null) body.append(line);
        }
        return body.toString();
    }

    private void writeBackCookies(String url, HttpURLConnection connection) {
        if (paused()) return;
        try {
            Map<String, List<String>> headers = connection.getHeaderFields();
            if (headers == null) return;
            CookieManager cm = CookieManager.getInstance();
            boolean any = false;
            for (Map.Entry<String, List<String>> header : headers.entrySet()) {
                if (header.getKey() != null && header.getKey().equalsIgnoreCase("Set-Cookie") && header.getValue() != null) {
                    for (String cookie : header.getValue()) cm.setCookie(url, cookie);
                    any = true;
                }
            }
            if (any) cm.flush();
        } catch (Exception ignored) {}
    }
}
