package com.littlekenzy.lumencam.update

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

sealed interface ManualCheckResult {
    data object Idle : ManualCheckResult
    data object Checking : ManualCheckResult
    data object UpToDate : ManualCheckResult
    data class UpdateFound(val info: AppUpdateInfo) : ManualCheckResult
}

@HiltViewModel
class UpdateViewModel @Inject constructor(
    private val checker: GitHubUpdateChecker,
    private val downloader: ApkDownloader,
) : ViewModel() {

    private val _pendingUpdate = MutableStateFlow<AppUpdateInfo?>(null)
    val pendingUpdate: StateFlow<AppUpdateInfo?> = _pendingUpdate.asStateFlow()

    private val _downloadState = MutableStateFlow<DownloadState>(DownloadState.Idle)
    val downloadState: StateFlow<DownloadState> = _downloadState.asStateFlow()

    private val _manualStatus = MutableStateFlow<ManualCheckResult>(ManualCheckResult.Idle)
    val manualStatus: StateFlow<ManualCheckResult> = _manualStatus.asStateFlow()

    private var autoChecked = false
    private var downloadJob: Job? = null

    fun checkOnStartup() {
        if (autoChecked) return
        autoChecked = true
        viewModelScope.launch {
            val update = checker.checkForUpdate(force = false)
            if (update != null) {
                _downloadState.value = DownloadState.Idle
                _pendingUpdate.value = update
            }
        }
    }

    /** Manual check from Settings: if a newer APK is found, opens dialog & starts in-app download automatically. */
    fun checkManually() {
        if (_manualStatus.value == ManualCheckResult.Checking) return
        _manualStatus.value = ManualCheckResult.Checking
        viewModelScope.launch {
            val update = checker.checkForUpdate(force = true)
            if (update != null) {
                _pendingUpdate.value = update
                _manualStatus.value = ManualCheckResult.UpdateFound(update)
                if (update.apkDownloadUrl != null && _downloadState.value !is DownloadState.Downloading) {
                    startDownload(update)
                }
            } else {
                _manualStatus.value = ManualCheckResult.UpToDate
            }
        }
    }

    fun startDownload(info: AppUpdateInfo? = _pendingUpdate.value) {
        val target = info ?: return
        val apkUrl = target.apkDownloadUrl
        if (apkUrl.isNullOrBlank()) {
            _downloadState.value = DownloadState.Error("File APK tidak tersedia di rilis ini")
            return
        }
        downloadJob?.cancel()
        _downloadState.value = DownloadState.Downloading(0L, target.apkSizeBytes ?: -1L)
        downloadJob = viewModelScope.launch {
            try {
                val file = downloader.download(
                    url = apkUrl,
                    tagName = target.tagName,
                    expectedSizeBytes = target.apkSizeBytes,
                ) { downloaded, total ->
                    _downloadState.value = DownloadState.Downloading(downloaded, total)
                }
                _downloadState.value = DownloadState.ReadyToInstall(file)
            } catch (_: CancellationException) {
                _downloadState.value = DownloadState.Idle
            } catch (t: Throwable) {
                _downloadState.value = DownloadState.Error(t.message ?: "Gagal mengunduh update")
            }
        }
    }

    fun cancelDownload() {
        downloadJob?.cancel()
        downloadJob = null
        _downloadState.value = DownloadState.Idle
    }

    fun consumeManualStatus() {
        _manualStatus.value = ManualCheckResult.Idle
    }

    fun remindInOneDay() {
        val current = _pendingUpdate.value ?: return
        cancelDownload()
        checker.remindInOneDay(current.tagName)
        _pendingUpdate.value = null
    }

    fun dismissForSession() {
        cancelDownload()
        _pendingUpdate.value = null
    }
}
