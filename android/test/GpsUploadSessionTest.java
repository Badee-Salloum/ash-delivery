package com.ashdelivery.driver;

/** No Android SDK or phone required. Run npm test in android/ with JDK 21 on PATH. */
public final class GpsUploadSessionTest {
    private static final String ORIGIN = "https://driver.example";
    private static final String A = "ash_session=synthetic-driver-A";
    private static final String B = "ash_session=synthetic-driver-B";
    private static final String SHIFT = "owner-A";
    private static final String OTHER = "owner-B";
    private static int assertions;

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
        assertions++;
    }

    private static GpsUploadSession session(String header) {
        return GpsUploadSession.current(ORIGIN, header, false);
    }

    public static void main(String[] args) {
        for (String cookie : new String[]{null, "", "theme=ar", "ash_session=", "prefix_ash_session=abc", A + "; " + B}) {
            check(session(cookie).paused(SHIFT), "missing or ambiguous session");
        }
        GpsUploadSession first = session("theme=ar; " + A + "; extra=1");
        check(A.equals(first.cookie), "only ASH session goes over the wire");
        check(!first.paused(SHIFT) && !first.canPost(SHIFT), "must check owner before posting");
        first.recordOwner(SHIFT, true);
        check(first.canPost(SHIFT) && !first.canPost(OTHER), "ownership is shift-specific");
        first.recordResponse(SHIFT, 503);
        check(first.canPost(SHIFT), "temporary outage does not revoke a verified owner");
        first.recordResponse(SHIFT, 401);
        first.recordOwner(SHIFT, true);
        check(first.paused(OTHER) && !first.canPost(SHIFT), "late success cannot override session expiry");
        int retries = 0;
        for (int i = 0; i < 100; i++) if (!session(A).paused(SHIFT)) retries++;
        check(retries == 0, "worker must not retry a rejected session");
        GpsUploadSession.afterLogin(); // Lose in-memory state as on a process restart.
        check(GpsUploadSession.current(ORIGIN, A, true).paused(SHIFT), "persisted pause survives restart");

        GpsUploadSession.afterLogin();
        GpsUploadSession second = session(B);
        check(!second.paused(SHIFT) && !second.canPost(SHIFT), "a new account must recheck ownership");
        second.recordResponse(SHIFT, 403);
        second.recordOwner(SHIFT, true);
        second.recordOwner(OTHER, true);
        check(second.paused(SHIFT) && second.canPost(OTHER), "403 blocks only the inaccessible shift");
        second.recordOwner("admin", false);
        check(second.paused("admin"), "non-owner status must never authorize uploads");
        second.recordResponse("missing", 404);
        check(second.paused("missing"), "absent shift must not loop");

        GpsUploadSession.afterLogin();
        GpsUploadSession renewed = session(B);
        check(renewed != second && !renewed.canPost(OTHER), "account recovery starts a new generation");
        renewed.recordOwner(OTHER, true);
        second.recordResponse(OTHER, 401);
        check(renewed.canPost(OTHER), "old response cannot pause a new login");
        check(session(null).paused(OTHER) && !session(B).canPost(OTHER), "logout clears cached ownership");
        check(!GpsUploadSession.current("https://test.example", B, false).canPost(OTHER), "origin isolation");
        System.out.println("GPS session assertions passed: " + assertions);
    }
}
