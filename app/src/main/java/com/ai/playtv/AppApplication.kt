package com.ai.playtv

import android.app.Application
import com.ai.playtv.base.util.Foundation
import com.ai.playtv.base.diagnostics.StartupStep
import com.ai.playtv.di.AppContainer
import com.ai.playtv.config.APP_UPDATE_REPOSITORY
import com.example.appupdater.AppUpdater

/**
 * Application composition root; initializes the explicitly selected foundation toolkit.
 * Register new capabilities here only when their documented lifecycle requires it.
 */
open class AppApplication : Application() {
    lateinit var container: AppContainer
        private set

    /** Initialize process-level toolkit context without any Sony SDK or service startup. */
    override fun onCreate() {
        super.onCreate()
        StartupStep.run("foundation") { Foundation.initialize(this) }
        container = StartupStep.run("container") { AppContainer(this) }
        AppUpdater.register(this, APP_UPDATE_REPOSITORY)
    }
}
