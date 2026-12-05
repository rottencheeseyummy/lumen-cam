package com.littlekenzy.lumencam.camera

import android.content.Context
import com.littlekenzy.lumencam.camera.camera2.Camera2Controller
import com.littlekenzy.lumencam.camera.camerax.CameraXController
import com.littlekenzy.lumencam.domain.camera.CameraController
import com.littlekenzy.lumencam.domain.camera.CameraControllerFactory
import com.littlekenzy.lumencam.domain.model.CameraBackend
import com.littlekenzy.lumencam.domain.model.CameraCapabilities
import com.littlekenzy.lumencam.domain.model.HardwareLevel

/**
 * Creates backend controllers. Camera2 is only considered available on non-LEGACY
 * hardware that exposes RAW or manual sensor control – everywhere else CameraX's
 * compatibility layer is the safer choice.
 */
class DefaultCameraControllerFactory(
    private val context: Context,
    private val capabilities: (String) -> CameraCapabilities?,
) : CameraControllerFactory {

    override fun create(backend: CameraBackend): CameraController = when (backend) {
        CameraBackend.CAMERAX -> CameraXController(context, capabilities)
        CameraBackend.CAMERA2 -> Camera2Controller(context, capabilities)
    }

    override fun isBackendAvailable(backend: CameraBackend, cameraId: String): Boolean = when (backend) {
        CameraBackend.CAMERAX -> true
        CameraBackend.CAMERA2 -> capabilities(cameraId)?.let {
            it.hardwareLevel != HardwareLevel.LEGACY && (it.supportsRaw || it.supportsManualSensor)
        } ?: false
    }
}
