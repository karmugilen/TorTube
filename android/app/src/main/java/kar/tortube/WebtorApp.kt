package kar.tortube

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicInteger
import kar.tortube.core.EngineClient
import android.net.ConnectivityManager
import android.util.Log
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class WebtorApp : Application() {
    val playbackLeases = PlaybackLeases { if (::session.isInitialized) session.refreshTransferNotification() }
    val httpPlaybackLease = HttpPlaybackLease(playbackLeases)
    private var networkMonitor: NetworkMonitor? = null
    lateinit var engine: EngineHost
        private set
    lateinit var engineClient: EngineClient
        private set
    lateinit var session: LibrarySession
        private set
    lateinit var thumbnails: ThumbnailRepository
        private set
    lateinit var mesh: kar.tortube.mesh.TorTubeMesh
        private set
    val searchEngine: kar.tortube.search.SearchEngine by lazy { kar.tortube.search.SearchEngine(this) }

    private val _appIcon = MutableStateFlow<ImageBitmap?>(null)
    val appIcon: StateFlow<ImageBitmap?> = _appIcon.asStateFlow()

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val startedActivities = AtomicInteger(0)
    private val liveActivities: MutableSet<Activity> =
        Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))
    @Volatile private var backgroundOfflineJob: Job? = null

    @Volatile private var activityRef: WeakReference<Activity>? = null

    fun setCurrentActivity(activity: Activity) {
        activityRef = WeakReference(activity)
    }

    fun clearCurrentActivity(activity: Activity) {
        if (activityRef?.get() === activity) activityRef = null
    }

    fun currentActivity(): Activity? = activityRef?.get()

    fun finishAllActivities() {
        mainHandler.post {
            val snapshot = synchronized(liveActivities) { liveActivities.toList() }
            for (activity in snapshot) {
                if (!activity.isFinishing && !activity.isDestroyed) {
                    runCatching { activity.finishAndRemoveTask() }
                        .onFailure { runCatching { activity.finish() } }
                }
            }
            activityRef?.get()?.let { cur ->
                if (!cur.isFinishing && !cur.isDestroyed) {
                    runCatching { cur.finishAndRemoveTask() }
                        .onFailure { runCatching { cur.finish() } }
                }
            }
        }
    }

    /** Called when the user taps Stop on the background notification: stops mesh + active transfers and closes the app. */
    fun stopFromNotification() {
        backgroundOfflineJob?.cancel()
        backgroundOfflineJob = null
        if (::mesh.isInitialized) {
            mesh.stopForAppExit()
        }
        finishAllActivities()
        if (::session.isInitialized) {
            session.stopAllAndExit()
        }
    }

    override fun onCreate() {
        super.onCreate()
        engine = EngineHost(this)
        engineClient = EngineClient(engine)
        session = LibrarySession(this, engineClient, engine)
        thumbnails = ThumbnailRepository(this, engine)
        mesh = kar.tortube.mesh.TorTubeMesh(this)
        engine.start()
        session.start()
        mesh.start()
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityCreated(a: Activity, b: Bundle?) {
                liveActivities.add(a)
            }
            override fun onActivityStarted(activity: Activity) {
                val count = startedActivities.incrementAndGet()
                if (count == 1 || mesh.isPresencePaused()) {
                    backgroundOfflineJob?.cancel()
                    backgroundOfflineJob = null
                    mesh.setAppForeground(true)
                    mesh.setForegroundPresence(true)
                }
            }
            override fun onActivityStopped(activity: Activity) {
                if (startedActivities.decrementAndGet() <= 0) {
                    startedActivities.set(0)
                    backgroundOfflineJob?.cancel()
                    backgroundOfflineJob = appScope.launch {
                        // Wait 6s so screen rotations or MainActivity <-> PlayerActivity switches never flap
                        delay(6_000)
                        if (startedActivities.get() <= 0) {
                            mesh.setAppForeground(false)
                            mesh.setForegroundPresence(false)
                        }
                    }
                }
            }
            override fun onActivityResumed(a: Activity) {}
            override fun onActivityPaused(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {
                liveActivities.remove(a)
            }
        })
        appScope.launch {
            // Pre-warm app icon & search engine off the main thread so first tab switch is instant
            runCatching {
                _appIcon.value = packageManager.getApplicationIcon(packageName).toBitmap(96, 96).asImageBitmap()
            }
            runCatching { searchEngine }
            if (engine.awaitReady()) {
                runCatching {
                    val port = engineClient.stats().listenPort
                    if (port in 1..65535) mesh.setBitTorrentPort(port)
                }
            }
        }
        val cm = getSystemService(ConnectivityManager::class.java)
        networkMonitor = NetworkMonitor(cm) { snapshot ->
            session.updateNetworkState(snapshot)
            if (::mesh.isInitialized) {
                mesh.onNetworkChanged(snapshot)
            }
        }
        runCatching { networkMonitor!!.start() }
            .onFailure { Log.e(EngineHost.TAG, "Could not monitor network changes", it) }
    }
}
