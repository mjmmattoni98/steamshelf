package dev.steamshelf.sync

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dev.steamshelf.SteamShelfApp
import kotlinx.coroutines.CancellationException
import java.util.concurrent.TimeUnit

/** Sends the edits made while the server couldn't be reached, once there is a network, also with the app closed. */
class PendingEditsWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val repository = (applicationContext as SteamShelfApp).container.repository
        return try {
            // Having a network doesn't mean the server is there: Tailscale may be off.
            if (repository.sendPendingEdits()) Result.success() else Result.retry()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // The server answered and refused, a revoked token for instance. Opening the app shows it.
            Result.failure()
        }
    }

    companion object {
        private const val WORK_NAME = "pending-edits"

        fun schedule(context: Context) {
            val request = OneTimeWorkRequestBuilder<PendingEditsWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
                .build()
            // One that already waits, even at the end of a long backoff, gives way to one that tries now.
            WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.REPLACE, request)
        }
    }
}
