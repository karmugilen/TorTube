package kar.tortube

import android.app.Activity
import android.app.Application
import android.os.Bundle
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicInteger
import kar.tortube.core.EngineClient
import android.net.ConnectivityManager
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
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

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val startedActivities = AtomicInteger(0)
    @Volatile private var backgroundOfflineJob: Job? = null

    @Volatile private var activityRef: WeakReference<Activity>? = null

    fun setCurrentActivity(activity: Activity) {
        activityRef = WeakReference(activity)
    }

    fun clearCurrentActivity(activity: Activity) {
        if (activityRef?.get() === activity) activityRef = null
    }

    fun currentActivity(): Activity? = activityRef?.get()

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
            override fun onActivityStarted(activity: Activity) {
                if (startedActivities.incrementAndGet() == 1) {
                    backgroundOfflineJob?.cancel()
                    backgroundOfflineJob = null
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
                            mesh.setForegroundPresence(false)
                        }
                    }
                }
            }
            override fun onActivityCreated(a: Activity, b: Bundle?) {}
            override fun onActivityResumed(a: Activity) {}
            override fun onActivityPaused(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {}
        })
        appScope.launch {
            if (engine.awaitReady()) {
                runCatching {
                    val port = engineClient.stats().listenPort
                    if (port in 1..65535) mesh.setBitTorrentPort(port)
                }
            }
        }
        val cm = getSystemService(ConnectivityManager::class.java)
        networkMonitor = NetworkMonitor(cm, session::updateNetworkState)
        runCatching { networkMonitor!!.start() }
            .onFailure { Log.e(EngineHost.TAG, "Could not monitor network changes", it) }
    }
}
