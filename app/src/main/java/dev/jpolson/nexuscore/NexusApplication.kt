package dev.jpolson.nexuscore

import android.app.Application

class NexusApplication : Application() {

    lateinit var container: NexusContainer
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        container = NexusContainer(this).also { it.initialize() }
    }

    companion object {
        @Volatile
        var instance: NexusApplication? = null
            private set
    }
}
