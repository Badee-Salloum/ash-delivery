package com.ashdelivery.driver;

import java.util.HashMap;
import java.util.Map;

/**
 * One WebView, shared by the foreground service and WorkManager. A new login always starts
 * without any shift ownership. The cookie stays in process memory and is never logged or saved.
 */
final class GpsUploadSession {
    private static GpsUploadSession active;
    private static final String NAME = "ash_session=";
    private final String origin;
    final String cookie;
    private volatile boolean expired;
    private final Map<String, Boolean> owners = new HashMap<>();

    private GpsUploadSession(String origin, String cookie) {
        this.origin = origin;
        this.cookie = cookie;
        this.expired = cookie == null;
    }

    private static String sessionCookie(String header) {
        String found = null;
        if (header != null) for (String part : header.split(";")) {
            String cookie = part.trim();
            if (!cookie.startsWith(NAME)) continue;
            if (cookie.length() == NAME.length() || found != null) return null;
            found = cookie;
        }
        return found;
    }

    static synchronized GpsUploadSession current(String origin, String header, boolean waitingForLogin) {
        String cookie = sessionCookie(header);
        if (active == null || !active.origin.equals(origin) || !java.util.Objects.equals(active.cookie, cookie)) {
            active = new GpsUploadSession(origin, cookie);
        }
        if (waitingForLogin) active.expired = true;
        return active;
    }

    static synchronized void afterLogin() {
        // MFA or account recovery may also complete without a cookie change.
        active = null;
    }

    synchronized boolean paused(String id) { return expired || Boolean.FALSE.equals(owners.get(id)); }
    synchronized boolean canPost(String id) { return !expired && Boolean.TRUE.equals(owners.get(id)); }

    synchronized void recordOwner(String id, boolean ownedByCurrentDriver) {
        // A late successful check must never undo a rejection from a parallel request.
        if (!paused(id)) owners.put(id, ownedByCurrentDriver);
    }

    synchronized void recordResponse(String id, int status) {
        if (status == 401) expired = true;
        // A different driver can have a valid cookie but no rights to an old queued shift.
        if (status == 403 || status == 404) owners.put(id, false);
    }
}
