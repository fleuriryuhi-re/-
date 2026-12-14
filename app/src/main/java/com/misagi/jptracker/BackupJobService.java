package com.misagi.jptracker;

import android.app.job.JobParameters;
import android.app.job.JobService;

/** 定期バックアップ（1日1回） */
public class BackupJobService extends JobService {

    @Override
    public boolean onStartJob(final JobParameters params) {
        new Thread(() -> {
            try {
                BackupHelper.backupNow(getApplicationContext());
            } catch (Exception ignored) {}
            jobFinished(params, false);
        }).start();
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return true;
    }
}
