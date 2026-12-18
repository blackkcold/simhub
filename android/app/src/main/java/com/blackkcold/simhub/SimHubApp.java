package com.blackkcold.simhub;

import android.app.Application;

public final class SimHubApp extends Application {
    private static SimHubApp instance;
    public void onCreate() { super.onCreate(); instance = this; RemoteOta.reconcileInstalledVersion(this); AppUpdater.reconcileLocalUpdate(this); EnrollmentManager.resumePendingReset(this); SyncJobService.schedule(this); NotificationHelper.ensureChannels(this); NetworkFailoverPolicy.watch(this); }
    public static SimHubApp get() { return instance; }
}
