package com.littlekenzy.lumencam.rendering.vulkan

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

/**
 * Renderer backends. GLES 3.0 is the production path; Vulkan is reserved for a future
 * port of the same shader graph (SPIR-V compiled from the GLSL sources).
 */
enum class RendererBackend { OPENGL_ES3, VULKAN }

/**
 * Vulkan preview path – **stub**.
 *
 * What exists today: capability detection and the integration seam. [create] returns
 * null so [RendererSelector] always falls back to OpenGL ES. To implement:
 *  1. Compile `assets/shaders/` with glslc to SPIR-V (the GLSL is already 300 es-clean).
 *  2. Import the camera buffers via AHardwareBuffer (ImageReader with
 *     USAGE_GPU_SAMPLED_IMAGE) + VK_ANDROID_external_memory_android_hardware_buffer and a
 *     YCbCr sampler conversion instead of the OES texture.
 *  3. Port the pass list in CameraRenderer (grade → portrait → blur → composite → sinks)
 *     to a render graph with one VkRenderPass per pass.
 */
class VulkanPreviewRenderer private constructor() {
    companion object {
        /** True when the device reports Vulkan 1.1 hardware support (API 24+ feature flag). */
        fun isSupported(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
            val pm = context.packageManager
            return pm.hasSystemFeature(PackageManager.FEATURE_VULKAN_HARDWARE_VERSION, 0x401000)
        }

        /** Not implemented yet – always null so callers fall back to GLES. */
        @Suppress("UNUSED_PARAMETER")
        fun create(context: Context): VulkanPreviewRenderer? = null
    }
}

object RendererSelector {
    /** Picks the renderer backend; Vulkan only when the flag is on *and* an implementation exists. */
    fun select(context: Context, vulkanFlag: Boolean): RendererBackend =
        if (vulkanFlag && VulkanPreviewRenderer.isSupported(context) && VulkanPreviewRenderer.create(context) != null) {
            RendererBackend.VULKAN
        } else {
            RendererBackend.OPENGL_ES3
        }
}
