package com.littlekenzy.lumencam.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.littlekenzy.lumencam.domain.model.AppSettings
import com.littlekenzy.lumencam.domain.model.DeviceProfile
import com.littlekenzy.lumencam.domain.model.DeviceTierClassifier
import com.littlekenzy.lumencam.domain.repository.DeviceProfileRepository
import com.littlekenzy.lumencam.domain.repository.SettingsRepository
import com.littlekenzy.lumencam.feature.eraser.data.ModelDownloadState
import com.littlekenzy.lumencam.feature.eraser.data.ModelManager
import com.littlekenzy.lumencam.feature.eraser.data.ModelSpec
import com.littlekenzy.lumencam.feature.livetovideo.data.ClipAnalyzer
import com.littlekenzy.lumencam.feature.livetovideo.data.PresetRepository
import com.littlekenzy.lumencam.feature.livetovideo.domain.SavedPreset
import com.littlekenzy.lumencam.feature.lutstudio.data.LutStudioRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val repo: SettingsRepository,
    private val profiles: DeviceProfileRepository,
    private val modelManager: ModelManager,
    private val presetRepository: PresetRepository,
    private val clipAnalyzer: ClipAnalyzer,
    private val lutStudioRepo: LutStudioRepository,
) : ViewModel() {

    val settings: StateFlow<AppSettings> = repo.settings.stateIn(viewModelScope, SharingStarted.Eagerly, AppSettings())
    val modelStates: StateFlow<Map<String, ModelDownloadState>> = modelManager.states
    val ltvPresets: StateFlow<List<SavedPreset>> = presetRepository.presets

    private val _profile = MutableStateFlow<DeviceProfile?>(null)
    val profile: StateFlow<DeviceProfile?> = _profile.asStateFlow()

    private val _ltvCacheBytes = MutableStateFlow(clipAnalyzer.cacheSizeBytes())
    val ltvCacheBytes: StateFlow<Long> = _ltvCacheBytes.asStateFlow()

    private val _lutCacheBytes = MutableStateFlow(0L)
    val lutCacheBytes: StateFlow<Long> = _lutCacheBytes.asStateFlow()

    private val _hasGitHubToken = MutableStateFlow(false)
    val hasGitHubToken: StateFlow<Boolean> = _hasGitHubToken.asStateFlow()

    val tierScore: Int get() = _profile.value?.let { DeviceTierClassifier.score(it.specs) } ?: 0

    fun loadProfile() = viewModelScope.launch {
        if (_profile.value == null) _profile.value = runCatching { profiles.profile() }.getOrNull()
        modelManager.refreshStates()
        _ltvCacheBytes.value = clipAnalyzer.cacheSizeBytes()
        _lutCacheBytes.value = lutStudioRepo.storage.computeStats().communityCacheBytes
        _hasGitHubToken.value = lutStudioRepo.githubClient.hasGitHubToken()
    }

    fun update(transform: (AppSettings) -> AppSettings) = viewModelScope.launch { repo.update(transform) }

    fun downloadModel(spec: ModelSpec) = viewModelScope.launch {
        modelManager.download(spec).collect()
    }

    fun deleteModel(spec: ModelSpec) = viewModelScope.launch {
        modelManager.deleteModel(spec)
    }

    fun totalModelBytes(): Long = modelManager.totalInstalledBytes()

    fun deleteLtvPreset(id: String) = presetRepository.deletePreset(id)

    fun clearLtvAnalysisCache() {
        clipAnalyzer.clearCache()
        _ltvCacheBytes.value = clipAnalyzer.cacheSizeBytes()
    }

    fun resetLutMostUsedStats() = viewModelScope.launch {
        lutStudioRepo.resetUsageStats()
    }

    fun clearLutStudioCache() {
        lutStudioRepo.storage.clearCommunityCache(0L)
        _lutCacheBytes.value = lutStudioRepo.storage.computeStats().communityCacheBytes
    }

    fun saveGitHubToken(token: String) {
        lutStudioRepo.githubClient.setGitHubToken(token)
        _hasGitHubToken.value = lutStudioRepo.githubClient.hasGitHubToken()
    }
}
