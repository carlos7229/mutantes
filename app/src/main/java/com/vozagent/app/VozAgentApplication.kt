package com.vozagent.app

import android.app.Application
import com.vozagent.app.di.AppContainer

class VozAgentApplication : Application() {

    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
    }

    override fun onTerminate() {
        container.speechEngine.release()
        container.ttsGateway.shutdown()
        super.onTerminate()
    }
}
