package nl.rogro82.pipup.service

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import nl.rogro82.pipup.PiPupApp
import java.util.concurrent.TimeUnit

/**
 * Lightweight periodic [WorkManager] watchdog that keeps [PipUpService] and its internal HTTP
 * server running while [nl.rogro82.pipup.AppSettings.serviceKeepAlive] is enabled.
 *
 * Restarts the foreground service if the OS terminated it, or restarts the WebServer if the
 * service is alive without a listening socket. Returns [Result.retry] when a restart attempt fails.
 */
@OptIn(UnstableApi::class)
class ServiceWatchdogWorker(context: Context, params: WorkerParameters) : Worker(context, params) {

    override fun doWork(): Result {
        if (!PiPupApp.settings.serviceKeepAlive) {
            schedule(applicationContext, enabled = false)
            return Result.success()
        }
        val service = PipUpService.getInstance()
        return when {
            service == null -> restartService()
            !service.isWebServerAlive() -> {
                Log.w(TAG, "PipUpService running without live WebServer; triggering restart")
                if (service.ensureWebServerRunning()) Result.success() else Result.retry()
            }
            else -> Result.success()
        }
    }

    private fun restartService(): Result = try {
        Log.i(TAG, "PipUpService not running; attempting watchdog restart")
        applicationContext.startForegroundService(Intent(applicationContext, PipUpService::class.java))
        Result.success()
    } catch (e: IllegalStateException) {
        Log.w(TAG, "Watchdog could not restart PipUpService: ${e.message}")
        Result.retry()
    } catch (e: SecurityException) {
        Log.w(TAG, "Watchdog denied restarting PipUpService: ${e.message}")
        Result.retry()
    }

    /** Scheduling helpers for the periodic service watchdog. */
    companion object {
        private const val TAG = "ServiceWatchdog"
        private const val WORK_NAME = "service_keep_alive_watchdog"
        private const val WATCHDOG_INTERVAL_MINUTES = 15L

        /**
         * Schedules or cancels the periodic watchdog according to [enabled].
         */
        fun schedule(context: Context, enabled: Boolean) {
            val workManager = WorkManager.getInstance(context)
            if (!enabled) {
                workManager.cancelUniqueWork(WORK_NAME)
                return
            }
            val request = PeriodicWorkRequestBuilder<ServiceWatchdogWorker>(
                WATCHDOG_INTERVAL_MINUTES,
                TimeUnit.MINUTES,
            ).build()
            workManager.enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request,
            )
        }
    }
}
