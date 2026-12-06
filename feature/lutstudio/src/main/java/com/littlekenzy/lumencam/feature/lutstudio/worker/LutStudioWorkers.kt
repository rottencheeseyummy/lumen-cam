package com.littlekenzy.lumencam.feature.lutstudio.worker

import android.content.Context
import android.util.Log
import androidx.hilt.work.HiltWorker
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.littlekenzy.lumencam.domain.repository.SettingsRepository
import com.littlekenzy.lumencam.feature.lutstudio.data.LutStudioRepository
import com.littlekenzy.lumencam.feature.lutstudio.domain.FetchCommunityIndexUseCase
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.flow.first
import java.io.File
import java.util.concurrent.TimeUnit

private const val TAG = "LutStudioWorkers"

/**
 * Periodic WorkManager worker refreshing the curated Community LUT index over Wi-Fi (Section 8).
 * Skips silently when Community LUTs are disabled in settings or while video recording is active.
 */
@HiltWorker
class CommunityIndexRefreshWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted params: WorkerParameters,
    private val fetchIndex: FetchCommunityIndexUseCase,
    private val settingsRepo: SettingsRepository,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val settings = runCatching { settingsRepo.settings.first() }.getOrNull()
        if (settings != null && !settings.lutCommunityEnabled) return Result.success()
        if (RecordingGuard.isRecordingVideo) {
            Log.d(TAG, "Skipping community index refresh while video recording is active")
            return Result.retry()
        }
        return runCatching {
            fetchIndex.loadCurated()
            Result.success()
        }.getOrElse {
            Log.w(TAG, "Community index refresh failed", it)
            Result.retry()
        }
    }

    companion object {
        private const val UNIQUE_NAME = "lutstudio_community_index_refresh"

        fun schedule(context: Context, wifiOnly: Boolean = true, intervalDays: Long = 1L) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
                .build()
            val req = PeriodicWorkRequestBuilder<CommunityIndexRefreshWorker>(
                intervalDays.coerceAtLeast(1L),
                TimeUnit.DAYS,
            ).setConstraints(constraints).build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                UNIQUE_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                req,
            )
        }
    }
}

/**
 * Background WorkManager worker for downloading large GitHub LUT pack zipballs with progress,
 * cancellation and retry support (Section 8).
 */
@HiltWorker
class LutPackDownloadWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted params: WorkerParameters,
    private val repo: LutStudioRepository,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val fullName = inputData.getString(KEY_REPO_FULL_NAME) ?: return Result.failure()
        val branch = inputData.getString(KEY_BRANCH) ?: "main"
        val dest = File(repo.storage.cacheDir, "downloads/${fullName.replace('/', '_')}.zip")
        val res = repo.githubClient.downloadRepoZipball(
            fullName = fullName,
            branch = branch,
            destZip = dest,
            isCancelled = { isStopped },
            onProgress = { dl, total ->
                val pct = if (total > 0L) ((dl * 100L) / total).toInt().coerceIn(0, 100) else 0
                setProgressAsync(workDataOf(KEY_PROGRESS to pct, KEY_BYTES to dl))
            },
        )
        return res.fold(
            onSuccess = { file -> Result.success(workDataOf(KEY_ZIP_PATH to file.absolutePath)) },
            onFailure = { err ->
                if (isStopped) Result.failure()
                else Result.failure(workDataOf(KEY_ERROR to (err.message ?: "Download failed")))
            },
        )
    }

    companion object {
        const val KEY_REPO_FULL_NAME = "repo_full_name"
        const val KEY_BRANCH = "branch"
        const val KEY_PROGRESS = "progress"
        const val KEY_BYTES = "bytes"
        const val KEY_ZIP_PATH = "zip_path"
        const val KEY_ERROR = "error"

        fun enqueue(context: Context, fullName: String, branch: String, wifiOnly: Boolean) =
            OneTimeWorkRequestBuilder<LutPackDownloadWorker>()
                .setInputData(workDataOf(KEY_REPO_FULL_NAME to fullName, KEY_BRANCH to branch))
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
                        .build(),
                )
                .build()
                .also { WorkManager.getInstance(context).enqueue(it) }
    }
}

/** Lightweight volatile flag updated by CameraViewModel so background LUT refresh never interrupts video capture. */
object RecordingGuard {
    @Volatile
    var isRecordingVideo: Boolean = false
}
