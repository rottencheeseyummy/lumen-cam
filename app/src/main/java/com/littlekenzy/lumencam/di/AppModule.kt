package com.littlekenzy.lumencam.di

import android.content.Context
import com.littlekenzy.lumencam.camera.CameraDeviceProfileRepository
import com.littlekenzy.lumencam.camera.DefaultCameraControllerFactory
import com.littlekenzy.lumencam.camera.capability.CameraCapabilityDetector
import com.littlekenzy.lumencam.data.location.AndroidLocationRepository
import com.littlekenzy.lumencam.data.media.MediaStoreRepository
import com.littlekenzy.lumencam.data.processing.GpuImageProcessor
import com.littlekenzy.lumencam.data.settings.DataStoreSettingsRepository
import com.littlekenzy.lumencam.domain.camera.CameraControllerFactory
import com.littlekenzy.lumencam.domain.camera.LivePhotoRecorder
import com.littlekenzy.lumencam.domain.camera.VideoRecorder
import com.littlekenzy.lumencam.domain.model.DeviceTier
import com.littlekenzy.lumencam.domain.model.FeatureFlags
import com.littlekenzy.lumencam.domain.repository.DeviceProfileRepository
import com.littlekenzy.lumencam.domain.repository.ImageProcessor
import com.littlekenzy.lumencam.domain.repository.LocationRepository
import com.littlekenzy.lumencam.domain.repository.MediaRepository
import com.littlekenzy.lumencam.domain.repository.SettingsRepository
import com.littlekenzy.lumencam.domain.usecase.CapturePhotoUseCase
import com.littlekenzy.lumencam.domain.usecase.DeleteMediaUseCase
import com.littlekenzy.lumencam.domain.usecase.ExportEditedImageUseCase
import com.littlekenzy.lumencam.domain.usecase.GetAvailableModesUseCase
import com.littlekenzy.lumencam.domain.usecase.ObserveGalleryUseCase
import com.littlekenzy.lumencam.domain.usecase.ResolveQualityProfileUseCase
import com.littlekenzy.lumencam.domain.usecase.SaveVideoUseCase
import com.littlekenzy.lumencam.rendering.encoder.GlVideoRecorder
import com.littlekenzy.lumencam.rendering.encoder.LivePhotoRingRecorder
import com.littlekenzy.lumencam.rendering.pipeline.CameraRenderer
import com.littlekenzy.lumencam.rendering.processing.OffscreenImageProcessor
import com.littlekenzy.lumencam.rendering.stabilization.GyroStabilizer
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Composition root. Inner layers (domain/data/camera/rendering) carry no DI annotations –
 * everything is wired here, which keeps those modules framework-agnostic and testable.
 */
@Module
@InstallIn(SingletonComponent::class)
object AppModule {

    @Provides @Singleton
    fun featureFlags(): FeatureFlags = FeatureFlags()

    @Provides @Singleton
    fun capabilityDetector(@ApplicationContext context: Context) = CameraCapabilityDetector(context)

    @Provides @Singleton
    fun cameraProfileRepository(@ApplicationContext context: Context, detector: CameraCapabilityDetector) =
        CameraDeviceProfileRepository(context, detector)

    @Provides @Singleton
    fun deviceProfileRepository(repo: CameraDeviceProfileRepository): DeviceProfileRepository = repo

    @Provides @Singleton
    fun controllerFactory(@ApplicationContext context: Context, repo: CameraDeviceProfileRepository): CameraControllerFactory =
        DefaultCameraControllerFactory(context) { repo.capabilities(it) }

    @Provides @Singleton
    fun settingsRepository(@ApplicationContext context: Context): SettingsRepository = DataStoreSettingsRepository(context)

    @Provides @Singleton
    fun mediaRepository(@ApplicationContext context: Context): MediaRepository = MediaStoreRepository(context)

    @Provides @Singleton
    fun locationRepository(@ApplicationContext context: Context): LocationRepository = AndroidLocationRepository(context)

    @Provides @Singleton
    fun offscreenProcessor(@ApplicationContext context: Context) = OffscreenImageProcessor(context)

    @Provides @Singleton
    fun imageProcessor(
        @ApplicationContext context: Context,
        gpu: OffscreenImageProcessor,
        repo: CameraDeviceProfileRepository,
    ): ImageProcessor = GpuImageProcessor(context, gpu) { repo.cachedTier() == DeviceTier.HIGH }

    @Provides
    fun capturePhotoUseCase(
        @ApplicationContext context: Context,
        processor: ImageProcessor,
        media: MediaRepository,
        location: LocationRepository,
    ) = CapturePhotoUseCase(processor, media, location) { context.cacheDir }

    @Provides fun saveVideoUseCase(media: MediaRepository) = SaveVideoUseCase(media)
    @Provides fun observeGalleryUseCase(media: MediaRepository) = ObserveGalleryUseCase(media)
    @Provides fun deleteMediaUseCase(media: MediaRepository) = DeleteMediaUseCase(media)
    @Provides fun resolveQualityUseCase() = ResolveQualityProfileUseCase()
    @Provides fun availableModesUseCase() = GetAvailableModesUseCase()

    @Provides
    fun exportEditedImageUseCase(@ApplicationContext context: Context, processor: ImageProcessor, media: MediaRepository) =
        ExportEditedImageUseCase(processor, media) { context.cacheDir }
}

/**
 * Creates the per-camera-screen GPU pipeline objects. They are owned by the CameraViewModel
 * (survive configuration changes, released in onCleared).
 */
class CameraPipelineFactory @Inject constructor(@ApplicationContext private val context: Context) {
    fun createRenderer() = CameraRenderer(context)
    fun createRecorder(renderer: CameraRenderer): VideoRecorder = GlVideoRecorder(context, renderer)
    fun createLivePhoto(renderer: CameraRenderer): LivePhotoRecorder = LivePhotoRingRecorder(renderer)
    fun createStabilizer() = GyroStabilizer(context)
}
