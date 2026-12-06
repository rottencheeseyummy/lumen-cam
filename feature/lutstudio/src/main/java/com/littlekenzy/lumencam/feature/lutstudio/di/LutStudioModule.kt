package com.littlekenzy.lumencam.feature.lutstudio.di

import android.content.Context
import androidx.room.Room
import com.littlekenzy.lumencam.feature.lutstudio.data.GitHubLutClient
import com.littlekenzy.lumencam.feature.lutstudio.data.LutStorageManager
import com.littlekenzy.lumencam.feature.lutstudio.data.db.CommunityRepoDao
import com.littlekenzy.lumencam.feature.lutstudio.data.db.LutDao
import com.littlekenzy.lumencam.feature.lutstudio.data.db.LutStudioDatabase
import com.littlekenzy.lumencam.feature.lutstudio.data.db.TemplateDao
import com.littlekenzy.lumencam.feature.lutstudio.data.db.UsageEventDao
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object LutStudioModule {

    @Provides
    @Singleton
    fun provideDatabase(@ApplicationContext context: Context): LutStudioDatabase =
        Room.databaseBuilder(context, LutStudioDatabase::class.java, LutStudioDatabase.DB_NAME)
            .addMigrations(LutStudioDatabase.MIGRATION_1_2)
            .build()

    @Provides fun provideLutDao(db: LutStudioDatabase): LutDao = db.lutDao()
    @Provides fun provideTemplateDao(db: LutStudioDatabase): TemplateDao = db.templateDao()
    @Provides fun provideUsageEventDao(db: LutStudioDatabase): UsageEventDao = db.usageEventDao()
    @Provides fun provideCommunityRepoDao(db: LutStudioDatabase): CommunityRepoDao = db.communityRepoDao()

    @Provides
    @Singleton
    fun provideLutStorageManager(@ApplicationContext context: Context): LutStorageManager =
        LutStorageManager(context)

    @Provides
    @Singleton
    fun provideGitHubLutClient(
        @ApplicationContext context: Context,
        storage: LutStorageManager,
    ): GitHubLutClient = GitHubLutClient(context, storage)
}
