package com.gathin.tvhome;

import android.util.Log;

/** Logs lock screen and bridge calls that Android refused, so they show in logcat instead of vanishing. */
final class LockLog {
    static final String TAG = "TvHome.Lock";

    interface Reporter {
        void failed(String what, RuntimeException e);
    }

    /** Where failures go; tests replace it, since android.util.Log is not available there. */
    static Reporter reporter = (what, e) -> Log.w(TAG, what + " failed", e);

    private LockLog() {
    }

    static void failed(String what, RuntimeException e) {
        reporter.failed(what, e);
    }
}
