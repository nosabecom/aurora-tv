package com.nosabecom.auroratv.bridge;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.util.Log;

/**
 * Persisted periodic {@link JobScheduler} watchdog that guarantees {@link BridgeService}
 * recovers even after repeated LMKD kills, crashes, reboots, or Android background FGS limits.
 */
public final class BridgeWatchdogJobService extends JobService {

    private static final String TAG = "AuroraBridgeWatchdog";

    private static final int JOB_ID_PERIODIC = 4102;
    private static final int JOB_ID_KICK = 4103;
    private static final long PERIODIC_INTERVAL_MS = 15L * 60L * 1000L;

    static void ensureScheduled(Context context) {
        JobScheduler scheduler = (JobScheduler) context.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (scheduler == null) {
            return;
        }
        if (scheduler.getPendingJob(JOB_ID_PERIODIC) != null) {
            return;
        }
        ComponentName component = new ComponentName(context, BridgeWatchdogJobService.class);
        JobInfo job = new JobInfo.Builder(JOB_ID_PERIODIC, component)
                .setPeriodic(PERIODIC_INTERVAL_MS)
                .setPersisted(true)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_NONE)
                .build();
        int result = scheduler.schedule(job);
        Log.i(TAG, "Scheduled periodic watchdog job: result=" + result);
    }

    static void scheduleImmediateKick(Context context) {
        JobScheduler scheduler = (JobScheduler) context.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (scheduler == null) {
            return;
        }
        ComponentName component = new ComponentName(context, BridgeWatchdogJobService.class);
        JobInfo job = new JobInfo.Builder(JOB_ID_KICK, component)
                .setMinimumLatency(3_000L)
                .setOverrideDeadline(15_000L)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_NONE)
                .build();
        int result = scheduler.schedule(job);
        Log.i(TAG, "Scheduled immediate recovery kick job: result=" + result);
    }

    static void cancelAll(Context context) {
        JobScheduler scheduler = (JobScheduler) context.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (scheduler == null) {
            return;
        }
        scheduler.cancel(JOB_ID_PERIODIC);
        scheduler.cancel(JOB_ID_KICK);
        Log.i(TAG, "Cancelled bridge watchdog jobs");
    }

    @Override
    public boolean onStartJob(JobParameters params) {
        BridgeConfig config = BridgeConfig.load(this);
        if (!config.isActive()) {
            Log.i(TAG, "Watchdog tick: bridge inactive; cancelling watchdog");
            cancelAll(this);
            return false;
        }

        ensureScheduled(this);
        BridgeService instance = BridgeService.getActiveInstance();
        if (instance == null) {
            Log.w(TAG, "Watchdog tick: BridgeService is not running; restarting");
            BridgeService.startOrReload(this);
        } else {
            instance.onWatchdogTick();
        }
        return false;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return false;
    }
}
