package com.littlekenzy.lumencam.feature.superres.di

import android.content.Context
import com.littlekenzy.lumencam.domain.repository.ImageProcessor
import com.littlekenzy.lumencam.domain.repository.LocationRepository
import com.littlekenzy.lumencam.domain.repository.MediaRepository
import com.littlekenzy.lumencam.feature.eraser.ml.ThermalBatteryMonitor
import com.littlekenzy.lumencam.feature.superres.domain.CaptureSuperResZoomUseCase
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object SuperResDiModule {

    @Provides
    @Singleton
    fun provideCaptureSuperResZoomUseCase(
        @ApplicationContext context: Context,
        processor: ImageProcessor,
        media: MediaRepository,
        location: LocationRepository,
        thermalMonitor: ThermalBatteryMonitor,
    ): CaptureSuperResZoomUseCase = CaptureSuperResZoomUseCase(
        context = context,
        processor = processor,
        media = media,
        location = location,
        thermalMonitor = thermalMonitor,
    )
}
