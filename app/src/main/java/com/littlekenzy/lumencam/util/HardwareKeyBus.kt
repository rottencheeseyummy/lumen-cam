package com.littlekenzy.lumencam.util

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import javax.inject.Inject
import javax.inject.Singleton

/** Bridges hardware shutter keys (volume / camera key) from the Activity to the camera VM. */
@Singleton
class HardwareKeyBus @Inject constructor() {
    private val _shutter = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val shutter: SharedFlow<Unit> = _shutter

    /** True while the camera screen is visible and volume-key shutter is enabled. */
    @Volatile var isListening: Boolean = false

    fun tryEmitShutter(): Boolean = isListening && _shutter.tryEmit(Unit)
}
