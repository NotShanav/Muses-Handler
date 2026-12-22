package com.muses.handler

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent

/**
 * A job Android itself starts about every 15 minutes (and after a restart of the phone), even when
 * this app's process was stopped. All it does is check that the listener service is running and,
 * if it is not, bring it back. It does no network and reads nothing.
 */
class WatchdogJob : JobService() {

    override fun onStartJob(params: JobParameters): Boolean {
        Thread({
            try {
                Rebind.ensureRunning(applicationContext)
            } finally {
                jobFinished(params, false)
            }
        }, "handler-watchdog").start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean = false

    companion object {
        private const val JOB_ID = 4711

        fun schedule(context: Context) {
            val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
            if (scheduler.getPendingJob(JOB_ID) != null) return
            val job = JobInfo.Builder(JOB_ID, ComponentName(context, WatchdogJob::class.java))
                .setPeriodic(15 * 60 * 1000L)
                .setPersisted(true)
                .build()
            runCatching { scheduler.schedule(job) }
        }
    }
}

/** After the phone restarts or the app is updated: set the watchdog going and bring the service back. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        WatchdogJob.schedule(context)
        val pending = goAsync()
        Thread({
            try { Rebind.ensureRunning(context.applicationContext) } finally { pending.finish() }
        }, "handler-boot").start()
    }
}
