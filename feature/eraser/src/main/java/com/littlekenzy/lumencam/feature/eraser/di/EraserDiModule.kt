package com.littlekenzy.lumencam.feature.eraser.di

import android.content.Context
import com.littlekenzy.lumencam.domain.media.C2paCredentialsService
import com.littlekenzy.lumencam.domain.media.NoOpC2paCredentialsService
import com.littlekenzy.lumencam.domain.repository.MediaRepository
import com.littlekenzy.lumencam.feature.eraser.data.EditHistoryStore
import com.littlekenzy.lumencam.feature.eraser.data.ModelManager
import com.littlekenzy.lumencam.feature.eraser.data.PlaceholderCloudInpaintService
import com.littlekenzy.lumencam.feature.eraser.domain.CloudInpaintService
import com.littlekenzy.lumencam.feature.eraser.domain.DetectObjectsUseCase
import com.littlekenzy.lumencam.feature.eraser.domain.ExportEraserUseCase
import com.littlekenzy.lumencam.feature.eraser.domain.InpaintUseCase
import com.littlekenzy.lumencam.feature.eraser.domain.MoveSubjectUseCase
import com.littlekenzy.lumencam.feature.eraser.domain.OutpaintUseCase
import com.littlekenzy.lumencam.feature.eraser.domain.SegmentMaskUseCase
import com.littlekenzy.lumencam.feature.eraser.domain.SpecializedToolsUseCase
import com.littlekenzy.lumencam.feature.eraser.ml.DelegateSelector
import com.littlekenzy.lumencam.feature.eraser.ml.LiteRtInpainter
import com.littlekenzy.lumencam.feature.eraser.ml.LiteRtSegmenter
import com.littlekenzy.lumencam.feature.eraser.ml.ThermalBatteryMonitor
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object EraserDiModule {

    @Provides @Singleton
    fun modelManager(@ApplicationContext context: Context) = ModelManager(context)

    @Provides @Singleton
    fun delegateSelector(@ApplicationContext context: Context) = DelegateSelector(context)

    @Provides @Singleton
    fun thermalBatteryMonitor(@ApplicationContext context: Context) = ThermalBatteryMonitor(context)

    @Provides @Singleton
    fun editHistoryStore(@ApplicationContext context: Context) = EditHistoryStore(context)

    @Provides @Singleton
    fun cloudInpaintService(): CloudInpaintService = PlaceholderCloudInpaintService()

    @Provides @Singleton
    fun c2paCredentialsService(): C2paCredentialsService = NoOpC2paCredentialsService()

    @Provides @Singleton
    fun liteRtInpainter(modelManager: ModelManager, selector: DelegateSelector) =
        LiteRtInpainter(modelManager, selector)

    @Provides @Singleton
    fun liteRtSegmenter(modelManager: ModelManager, selector: DelegateSelector) =
        LiteRtSegmenter(modelManager, selector)

    @Provides fun detectObjectsUseCase(segmenter: LiteRtSegmenter) = DetectObjectsUseCase(segmenter)
    @Provides fun segmentMaskUseCase(segmenter: LiteRtSegmenter) = SegmentMaskUseCase(segmenter)
    @Provides fun inpaintUseCase(inpainter: LiteRtInpainter, cloud: CloudInpaintService) = InpaintUseCase(inpainter, cloud)
    @Provides fun outpaintUseCase(inpaint: InpaintUseCase) = OutpaintUseCase(inpaint)
    @Provides fun moveSubjectUseCase(inpaint: InpaintUseCase) = MoveSubjectUseCase(inpaint)
    @Provides fun specializedToolsUseCase(inpaint: InpaintUseCase) = SpecializedToolsUseCase(inpaint)

    @Provides
    fun exportEraserUseCase(
        @ApplicationContext context: Context,
        media: MediaRepository,
        c2pa: C2paCredentialsService,
    ) = ExportEraserUseCase(context, media, c2pa)
}
