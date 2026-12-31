package com.mustafa.sijil;

import android.app.job.JobParameters;
import android.app.job.JobService;

public class BackupJobService extends JobService {
    @Override
    public boolean onStartJob(final JobParameters params) {
        if (!DriveBackupManager.hasAnyTarget(this) || !DriveBackupManager.isAutoEnabled(this) || !DriveBackupManager.isPending(this)) {
            return false;
        }
        DriveBackupManager.runPendingSyncAsync(this, new DriveBackupManager.SyncCallback() {
            @Override
            public void onDone(boolean ok, boolean needsRetry, String message) {
                jobFinished(params, !ok && needsRetry);
            }
        });
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return DriveBackupManager.isPending(this);
    }
}
