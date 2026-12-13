package com.victorpolitakis.pesto.accessibility

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context

/**
 * Brings the mic button back soon after HyperOS kills Pesto despite [KeepAliveNotification]
 * (the button that clears all the recent apps).
 * Android reconnects the accessibility service after 1 s, but after repeated kills it waits
 * 4, 16, 64, then 256 s. Any start of our process reconnects it at once, so the job has no work.
 * A force stop cancels jobs: then only the user can open Pesto again.
 */
class ReconnectJobService : JobService() {
    override fun onStartJob(params: JobParameters): Boolean = false

    override fun onStopJob(params: JobParameters): Boolean = false

    companion object {
        private val DELAYS_MS = longArrayOf(2_000L, 4_000L, 7_000L, 10_000L, 15_000L, 25_000L, 45_000L)
        private const val FIRST_JOB_ID = 7_100

        /** Called when the app leaves the screen, since a killed process cannot schedule anything. */
        fun schedule(context: Context) {
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
            val component = ComponentName(context, ReconnectJobService::class.java)
            DELAYS_MS.forEachIndexed { index, delay ->
                scheduler.schedule(
                    JobInfo.Builder(FIRST_JOB_ID + index, component)
                        .setMinimumLatency(delay)
                        .setOverrideDeadline(delay + 1_000L)
                        .build(),
                )
            }
        }
    }
}
