package com.bitacora.timer

import android.content.Context
import android.os.Build
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

// Red de seguridad en segundo plano. Corre cada ~1 h (ver MainActivity.scheduleBackgroundSync)
// y, además, apenas vuelve la conexión si un sync falló (soon). Baja lo que el push no haya
// traído y SUBE lo que haya quedado pendiente — por ejemplo, una pausa desde el widget hecha
// sin señal, que antes no llegaba a los demás dispositivos hasta volver a abrir la app.
class SyncWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): Result {
        var ok = true
        val changed = Sync.syncNow(applicationContext) { ok = false }
        Surfaces.refreshIfStale(applicationContext, changed)
        return if (!ok && SOON in tags && runAttemptCount < 8) Result.retry() else Result.success()
    }

    companion object {
        private const val SOON = "bitacora-pronto"

        /** Un sync apenas haya conexión, reintentando. Uno solo pendiente a la vez. */
        fun soon(ctx: Context) {
            val req = OneTimeWorkRequestBuilder<SyncWorker>()
                .addTag(SOON)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.SECONDS)
            // Antes de Android 12, un trabajo urgente exige mostrar una notificación propia.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                req.setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            WorkManager.getInstance(ctx).enqueueUniqueWork(SOON, ExistingWorkPolicy.KEEP, req.build())
        }
    }
}
