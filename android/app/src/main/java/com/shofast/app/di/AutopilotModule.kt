package com.shofast.app.di

import com.shofast.app.domain.autopilot.AutopilotActionBridge
import com.shofast.app.domain.autopilot.Phase5AutopilotActionBridge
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
        impl: Phase5AutopilotActionBridge,
    ): AutopilotActionBridge
}
