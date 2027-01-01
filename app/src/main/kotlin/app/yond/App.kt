package app.yond

import android.app.Activity
import android.app.Application
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import app.yond.net.Connection
import app.yond.net.DeviceKey
import app.yond.net.PreferencesServerStore
import java.util.concurrent.Executor

class App : Application() {
    val connection by lazy { Connection(PreferencesServerStore(this), DeviceKey, Build.MODEL, mainExecutor()) }

    private fun mainExecutor(): Executor {
        val handler = Handler(Looper.getMainLooper())
        return Executor { handler.post(it) }
    }

    override fun onCreate() {
        super.onCreate()
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            private var started = 0
            override fun onActivityStarted(activity: Activity) { if (started++ == 0) connection.setWanted(true) }
            override fun onActivityStopped(activity: Activity) { if (--started == 0) connection.setWanted(false) }
            override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }
}

val Activity.connection: Connection get() = (application as App).connection
