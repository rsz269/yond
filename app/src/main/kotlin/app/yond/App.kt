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
    val backend by lazy { Backend(PreferencesStore(this), File(filesDir, "servers"), scope, strings = AndroidStrings(this)) }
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

private class AndroidStrings(private val context: Context) : Strings {
    override val stopped: String get() = context.getString(R.string.note_stopped)
    override val interrupted: String get() = context.getString(R.string.note_interrupted)
    override fun agentStopped(reason: String) = context.getString(R.string.note_agent_stopped, reason)
    override fun notAnswered(title: String) = context.getString(R.string.note_not_answered, title)
    override fun exitCode(code: Int) = context.getString(R.string.exit_code, code)
    override val notConnected: String get() = context.getString(R.string.not_connected)
    override fun notSent(error: String) = context.getString(R.string.not_sent, error)
    override fun groupEdits(n: Int) = context.resources.getQuantityString(R.plurals.group_edits, n, n)
    override fun groupReads(n: Int) = context.resources.getQuantityString(R.plurals.group_reads, n, n)
    override fun groupSearches(n: Int) = context.resources.getQuantityString(R.plurals.group_searches, n, n)
    override fun groupExecutions(n: Int) = context.resources.getQuantityString(R.plurals.group_executions, n, n)
    override fun groupOthers(n: Int) = context.resources.getQuantityString(R.plurals.group_others, n, n)
    override val listAnd: String get() = context.getString(R.string.list_and)
}
