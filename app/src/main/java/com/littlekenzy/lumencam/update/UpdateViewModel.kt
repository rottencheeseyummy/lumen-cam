package com.littlekenzy.lumencam.update

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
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
) : ViewModel() {

    private val _pendingUpdate = MutableStateFlow<AppUpdateInfo?>(null)
    val pendingUpdate: StateFlow<AppUpdateInfo?> = _pendingUpdate.asStateFlow()

    private val _manualStatus = MutableStateFlow<ManualCheckResult>(ManualCheckResult.Idle)
    val manualStatus: StateFlow<ManualCheckResult> = _manualStatus.asStateFlow()

    private var autoChecked = false

    fun checkOnStartup() {
        if (autoChecked) return
        autoChecked = true
        viewModelScope.launch {
            val update = checker.checkForUpdate(force = false)
            if (update != null) _pendingUpdate.value = update
        }
    }

    fun checkManually() {
        if (_manualStatus.value == ManualCheckResult.Checking) return
        _manualStatus.value = ManualCheckResult.Checking
        viewModelScope.launch {
            val update = checker.checkForUpdate(force = true)
            if (update != null) {
                _pendingUpdate.value = update
                _manualStatus.value = ManualCheckResult.UpdateFound(update)
            } else {
                _manualStatus.value = ManualCheckResult.UpToDate
            }
        }
    }

    fun consumeManualStatus() {
        _manualStatus.value = ManualCheckResult.Idle
    }

    fun remindInOneDay() {
        val current = _pendingUpdate.value ?: return
        checker.remindInOneDay(current.tagName)
        _pendingUpdate.value = null
    }

    fun dismissForSession() {
        _pendingUpdate.value = null
    }
}
