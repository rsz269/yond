package app.yond

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import app.yond.core.PairedServer
import app.yond.ui.Thumbnails
import java.io.File
import java.util.concurrent.Executor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher

class App : Application() {
    /** For coroutines on the main thread. */
    val scope = CoroutineScope(SupervisorJob() + Handler(Looper.getMainLooper()).let { handler -> Executor { handler.post(it) } }.asCoroutineDispatcher())
    val backend by lazy { Backend(PreferencesStore(this), File(filesDir, "servers"), scope) }
    val thumbnails by lazy { Thumbnails(backend) }

    override fun onCreate() {
        super.onCreate()
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            private var started = 0
            override fun onActivityStarted(activity: Activity) { if (started++ == 0) backend.setWanted(true) }
            override fun onActivityStopped(activity: Activity) { if (--started == 0) backend.setWanted(false) }
            override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }
}

val Activity.app: App get() = application as App

/** In the app's private storage, which other apps cannot read and backups leave out. */
private class PreferencesStore(context: Context) : ServerStore {
    private val preferences = context.getSharedPreferences("server", Context.MODE_PRIVATE)
    override var showThoughts: Boolean
        get() = preferences.getBoolean("thoughts", false)
        set(value) = preferences.edit().putBoolean("thoughts", value).apply()
    override fun load() = preferences.getString("server", null)?.let(PairedServer::fromJson)
    override fun save(server: PairedServer?) = preferences.edit().putString("server", server?.toJson()).apply()
}
