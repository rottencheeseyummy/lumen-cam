package com.littlekenzy.lumencam.feature.livetovideo.worker

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.littlekenzy.lumencam.domain.model.DeviceTier
import com.littlekenzy.lumencam.domain.repository.DeviceProfileRepository
import com.littlekenzy.lumencam.feature.livetovideo.data.ExportJobRepository
import com.littlekenzy.lumencam.feature.livetovideo.data.ProjectRepository
import com.littlekenzy.lumencam.feature.livetovideo.domain.ExportJobState
import com.littlekenzy.lumencam.feature.livetovideo.domain.ExportPhase
import com.littlekenzy.lumencam.feature.livetovideo.domain.ExportSettings
import com.littlekenzy.lumencam.feature.livetovideo.domain.ExportVideoUseCase
import com.littlekenzy.lumencam.feature.livetovideo.domain.ParseLivePhotoResult
import com.littlekenzy.lumencam.feature.livetovideo.domain.ParseLivePhotoUseCase
import com.littlekenzy.lumencam.feature.livetovideo.domain.PlanTimelineUseCase
import com.littlekenzy.lumencam.feature.livetovideo.domain.SavedPreset
import com.littlekenzy.lumencam.feature.livetovideo.domain.SavedProject
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Foreground WorkManager worker executing Live-to-Video exports in the background.
 * Survives app backgrounding, reports progress/ETA to both the UI and system notification,
 * supports pause/cancel, and enables sequential batch exports of multiple presets.
 */
@HiltWorker
class LiveToVideoExportWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted params: WorkerParameters,
    private val projectRepo: ProjectRepository,
    private val jobRepo: ExportJobRepository,
    private val parseUseCase: ParseLivePhotoUseCase,
    private val planUseCase: PlanTimelineUseCase,
    private val exportUseCase: ExportVideoUseCase,
    private val deviceProfileRepo: DeviceProfileRepository,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val jobId = inputData.getString(KEY_JOB_ID) ?: id.toString()
        val projectId = inputData.getString(KEY_PROJECT_ID) ?: return Result.failure()
        val project = projectRepo.getProject(projectId) ?: return Result.failure()

        ensureChannel()
        runCatching { setForeground(createForegroundInfo(jobId, "Preparing Live to Video…", 0)) }

        return try {
            val tier = runCatching { deviceProfileRepo.profile().detectedTier }.getOrDefault(DeviceTier.MID)
            jobRepo.update(ExportJobState(jobId, ExportPhase.PARSING, 0.02f))
            val parsed = parseUseCase(project.sourceUris, allowStillFallback = true, analyzeClips = true)
            val sources = parsed.mapNotNull { (it as? ParseLivePhotoResult.Success)?.source }
            if (sources.isEmpty()) {
                jobRepo.update(ExportJobState(jobId, ExportPhase.FAILED, error = "No valid source clips found"))
                return Result.failure()
            }

            val overridesById = sources.mapNotNull { src ->
                project.overridesByUri[src.sourceUri]?.let { src.id to it }
            }.toMap()
            val plan = planUseCase(sources, project.settings, overridesById, interpolationAvailable = tier != DeviceTier.LOW)

            val summary = exportUseCase(
                sources = sources,
                plan = plan,
                settings = project.settings,
                tier = tier,
                jobId = jobId,
                isPaused = { jobRepo.isPaused(jobId) },
                isCancelled = { isStopped || jobRepo.isCancelled(jobId) },
                onProgress = { st ->
                    jobRepo.update(st)
                    val pct = (st.progress * 100).toInt().coerceIn(0, 100)
                    val eta = st.etaSeconds?.let { " · ~${it}s left" }.orEmpty()
                    runCatching {
                        setForegroundAsync(createForegroundInfo(jobId, "${st.phase.label}$eta", pct))
                    }
                },
            )

            projectRepo.saveProject(project.copy(lastOutputUri = summary.outputUri))
            Result.success(Data.Builder().putString(KEY_OUTPUT_URI, summary.outputUri).build())
        } catch (_: CancellationException) {
            jobRepo.update(ExportJobState(jobId, ExportPhase.CANCELLED))
            Result.failure()
        } catch (t: Throwable) {
            jobRepo.update(ExportJobState(jobId, ExportPhase.FAILED, error = t.message ?: "Export failed"))
            Result.failure()
        } finally {
            jobRepo.clearFlags(jobId)
        }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "Live to Video Exports", NotificationManager.IMPORTANCE_LOW),
                )
            }
        }
    }

    private fun createForegroundInfo(jobId: String, title: String, progressPct: Int): ForegroundInfo {
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("LumenCam · Live to Video")
            .setContentText(title)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, progressPct, progressPct == 0)
            .build()
        val notifId = jobId.hashCode() and 0x7FFFFFFF
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(notifId, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(notifId, notification)
        }
    }

    companion object {
        const val CHANNEL_ID = "lumencam_ltv_export"
        const val KEY_JOB_ID = "job_id"
        const val KEY_PROJECT_ID = "project_id"
        const val KEY_OUTPUT_URI = "output_uri"
    }
}

@Singleton
class LiveToVideoWorkScheduler @Inject constructor(
    @ApplicationContext private val context: Context,
    private val projectRepo: ProjectRepository,
) {
    fun enqueueBackgroundExport(project: SavedProject): String {
        val saved = projectRepo.saveProject(project)
        val jobId = UUID.randomUUID().toString()
        val req = OneTimeWorkRequestBuilder<LiveToVideoExportWorker>()
            .setInputData(
                Data.Builder()
                    .putString(LiveToVideoExportWorker.KEY_JOB_ID, jobId)
                    .putString(LiveToVideoExportWorker.KEY_PROJECT_ID, saved.id)
                    .build(),
            )
            .addTag("ltv_export")
            .build()
        WorkManager.getInstance(context)
            .enqueueUniqueWork("ltv_export_queue", ExistingWorkPolicy.APPEND_OR_REPLACE, req)
        return jobId
    }

    /** Queues multiple preset exports (e.g. 20 s Reels + 60 s Shorts) sequentially in WorkManager. */
    fun enqueueBatchPresets(
        baseProject: SavedProject,
        presets: List<SavedPreset>,
    ): List<String> = presets.map { preset ->
        val p = baseProject.copy(
            id = UUID.randomUUID().toString(),
            name = "${baseProject.name} (${preset.name})",
            settings = preset.settings,
        )
        enqueueBackgroundExport(p)
    }

    fun cancelAll() {
        WorkManager.getInstance(context).cancelAllWorkByTag("ltv_export")
    }
}
