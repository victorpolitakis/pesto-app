package com.victorpolitakis.pesto.accessibility

import android.app.job.JobScheduler
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BootCompletedReceiverTest {
    private lateinit var context: Context
    private lateinit var scheduler: JobScheduler

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        scheduler = context.getSystemService(JobScheduler::class.java)
        scheduler.cancelAll()
    }

    @Test
    fun `BOOT_COMPLETED schedules reconnect and periodic watchdog jobs`() {
        BootCompletedReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        val ids = scheduler.allPendingJobs.map { it.id }.toSet()
        assertTrue("Expected one-shot reconnect job to be scheduled, got $ids", ReconnectJobService.FIRST_JOB_ID in ids)
        assertTrue("Expected periodic reconnect job to be scheduled, got $ids", ReconnectJobService.PERIODIC_JOB_ID in ids)
    }

    @Test
    fun `MY_PACKAGE_REPLACED schedules reconnect jobs`() {
        BootCompletedReceiver().onReceive(context, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
        val ids = scheduler.allPendingJobs.map { it.id }.toSet()
        assertTrue("Expected reconnect job after update, got $ids", ReconnectJobService.FIRST_JOB_ID in ids)
    }

    @Test
    fun `unrelated actions do not schedule jobs`() {
        BootCompletedReceiver().onReceive(context, Intent("com.example.UNRELATED"))
        assertTrue(scheduler.allPendingJobs.isEmpty())
    }
}
