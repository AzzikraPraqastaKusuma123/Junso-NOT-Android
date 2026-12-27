package id.junso.notapp

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.util.concurrent.TimeUnit

class NotificationPollWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : Worker(appContext, workerParams) {

    override fun doWork(): Result {
        NotificationHelper.checkAndNotify(applicationContext)
        try {
            AppUpdater.checkInBackground(applicationContext)
        } catch (_: Throwable) {
            // Cek versi baru tidak boleh menggagalkan cek notifikasi.
        }

        // Cek cepat beruntun setelah aplikasi ditutup, selama aplikasi belum dibuka lagi.
        val step = inputData.getInt(KEY_STEP, -1)
        if (step >= 0 && step + 1 < QUICK_DELAYS_SECONDS.size && !NotificationHelper.isInForeground()) {
            enqueueQuickStep(applicationContext, step + 1, ExistingWorkPolicy.APPEND_OR_REPLACE)
        }
        return Result.success()
    }

    companion object {
        private const val PERIODIC_WORK_NAME = "junso_not_periodic_poll"
        private const val QUICK_WORK_NAME = "junso_not_quick_poll"
        private const val KEY_STEP = "quick_step"

        // Cek cepat beruntun setelah aplikasi ditutup: 10 dtk, 20 dtk, 40 dtk, 1 mnt, 2 mnt, 4 mnt, 6 mnt.
        // Sesudahnya cek rutin 15 menit oleh WorkManager.
        private val QUICK_DELAYS_SECONDS = longArrayOf(10, 20, 40, 60, 120, 240, 360)

        fun ensureScheduled(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

            val request = PeriodicWorkRequestBuilder<NotificationPollWorker>(
                15, TimeUnit.MINUTES
            )
                .setConstraints(constraints)
                .build()

            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                PERIODIC_WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request
            )
        }

        fun enqueueQuickBackgroundCheck(context: Context) {
            enqueueQuickStep(context, 0, ExistingWorkPolicy.REPLACE)
        }

        private fun enqueueQuickStep(context: Context, step: Int, policy: ExistingWorkPolicy) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

            val request = OneTimeWorkRequestBuilder<NotificationPollWorker>()
                .setInitialDelay(QUICK_DELAYS_SECONDS[step], TimeUnit.SECONDS)
                .setConstraints(constraints)
                .setInputData(workDataOf(KEY_STEP to step))
                .build()

            WorkManager.getInstance(context).enqueueUniqueWork(QUICK_WORK_NAME, policy, request)
        }
    }
}
