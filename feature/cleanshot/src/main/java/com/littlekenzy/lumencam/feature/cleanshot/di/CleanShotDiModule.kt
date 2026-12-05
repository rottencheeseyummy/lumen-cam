package com.littlekenzy.lumencam.feature.cleanshot.di

import android.content.Context
import com.littlekenzy.lumencam.feature.cleanshot.data.CleanShotSessionCache
import com.littlekenzy.lumencam.feature.cleanshot.data.FrameBufferStore
import com.littlekenzy.lumencam.feature.cleanshot.domain.AlignFramesUseCase
import com.littlekenzy.lumencam.feature.cleanshot.domain.CaptureBurstUseCase
import com.littlekenzy.lumencam.feature.cleanshot.domain.DetectMotionUseCase
import com.littlekenzy.lumencam.feature.cleanshot.domain.FuseBackgroundUseCase
import com.littlekenzy.lumencam.feature.cleanshot.processing.TripodDetector
import com.littlekenzy.lumencam.feature.eraser.domain.InpaintUseCase
import com.littlekenzy.lumencam.feature.eraser.ml.LiteRtSegmenter
import com.littlekenzy.lumencam.feature.eraser.ml.ThermalBatteryMonitor
import com.littlekenzy.lumencam.rendering.processing.OffscreenImageProcessor
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object CleanShotDiModule {

    @Provides
    @Singleton
    fun provideTripodDetector(@ApplicationContext context: Context): TripodDetector =
        TripodDetector(context)

    @Provides
    @Singleton
    fun provideFrameBufferStore(@ApplicationContext context: Context): FrameBufferStore =
        FrameBufferStore(context)

    @Provides
    @Singleton
    fun provideCleanShotSessionCache(): CleanShotSessionCache = CleanShotSessionCache()

    @Provides
    @Singleton
    fun provideAlignFramesUseCase(): AlignFramesUseCase = AlignFramesUseCase()

    @Provides
    @Singleton
    fun provideDetectMotionUseCase(segmenter: LiteRtSegmenter): DetectMotionUseCase =
        DetectMotionUseCase(segmenter)

    @Provides
    @Singleton
    fun provideFuseBackgroundUseCase(inpaintUseCase: InpaintUseCase): FuseBackgroundUseCase =
        FuseBackgroundUseCase(inpaintUseCase)

    @Provides
    @Singleton
    fun provideCaptureBurstUseCase(
        frameStore: FrameBufferStore,
        tripodDetector: TripodDetector,
        alignFrames: AlignFramesUseCase,
        detectMotion: DetectMotionUseCase,
        fuseBackground: FuseBackgroundUseCase,
        sessionCache: CleanShotSessionCache,
        thermalMonitor: ThermalBatteryMonitor,
        offscreenGpu: OffscreenImageProcessor,
    ): CaptureBurstUseCase = CaptureBurstUseCase(
        frameStore = frameStore,
        tripodDetector = tripodDetector,
        alignFrames = alignFrames,
        detectMotion = detectMotion,
        fuseBackground = fuseBackground,
        sessionCache = sessionCache,
        thermalMonitor = thermalMonitor,
        offscreenGpu = offscreenGpu,
    )
}
