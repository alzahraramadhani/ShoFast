package com.shofast.app.di

import com.shofast.app.data.worker.MediaDownloadClient
import com.shofast.app.data.worker.OkHttpMediaDownloadClient
import com.shofast.app.data.worker.PreDownloadScheduler
import com.shofast.app.data.worker.QueueAlarmReconciler
import com.shofast.app.data.worker.WorkManagerPreDownloadScheduler
import com.shofast.app.domain.accessibility.AndroidShopeeAutomationBridge
import com.shofast.app.domain.accessibility.AutopilotStateMachine
import com.shofast.app.domain.accessibility.ShopeeAutomationBridge
import com.shofast.app.domain.autopilot.AndroidForegroundAppDetector
import com.shofast.app.domain.autopilot.AutopilotActionBridge
import com.shofast.app.domain.autopilot.AutopilotExecutionHandler
import com.shofast.app.domain.autopilot.AutopilotStateMachineRunner
import com.shofast.app.domain.autopilot.ExactAlarmScheduler
import com.shofast.app.domain.autopilot.ForegroundAppDetector
import com.shofast.app.domain.autopilot.Phase6AutopilotActionBridge
import com.shofast.app.domain.autopilot.Phase7AutopilotExecutionHandler
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class AutopilotModule {

    @Binds
    @Singleton
    abstract fun bindAutopilotActionBridge(
        impl: Phase6AutopilotActionBridge,
    ): AutopilotActionBridge

    @Binds
    @Singleton
    abstract fun bindPreDownloadScheduler(
        impl: WorkManagerPreDownloadScheduler,
    ): PreDownloadScheduler

    @Binds
    @Singleton
    abstract fun bindMediaDownloadClient(
        impl: OkHttpMediaDownloadClient,
    ): MediaDownloadClient

    @Binds
    @Singleton
    abstract fun bindQueueAlarmReconciler(
        impl: ExactAlarmScheduler,
    ): QueueAlarmReconciler

    @Binds
    @Singleton
    abstract fun bindAutopilotExecutionHandler(
        impl: Phase7AutopilotExecutionHandler,
    ): AutopilotExecutionHandler

    @Binds
    @Singleton
    abstract fun bindShopeeAutomationBridge(
        impl: AndroidShopeeAutomationBridge,
    ): ShopeeAutomationBridge

    @Binds
    @Singleton
    abstract fun bindAutopilotStateMachineRunner(
        impl: AutopilotStateMachine,
    ): AutopilotStateMachineRunner

    @Binds
    @Singleton
    abstract fun bindForegroundAppDetector(
        impl: AndroidForegroundAppDetector,
    ): ForegroundAppDetector
}
