package kar.tortube.update

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kar.tortube.BuildConfig
import kar.tortube.MainActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

class AppUpdateManager private constructor(private val context: Context) {
    private val source = GithubReleaseSource()
    private val prefs = context.getSharedPreferences("app_updates", Context.MODE_PRIVATE)
    private val lock = Mutex()

    private fun cachedRelease(): AppRelease? = AppRelease.fromJson(prefs.getString("release", null))

    private fun eligible(release: AppRelease?): AppRelease? = release?.takeIf {
        if (it.versionCode != null) {
            it.versionCode > BuildConfig.VERSION_CODE
        } else {
            AppVersions.newer(it.tag, BuildConfig.VERSION_NAME)
        }
    }

    private val mutableState = MutableStateFlow(
        AppUpdateState(
            release = eligible(cachedRelease()),
            lastCheckedAt = prefs.getLong("checked_at", 0L),
        ),
    )
    val state: StateFlow<AppUpdateState> = mutableState.asStateFlow()

    suspend fun check(force: Boolean = false) = withContext(Dispatchers.IO) {
        if (!lock.tryLock()) return@withContext
        try {
            val now = System.currentTimeMillis()
            val elapsed = now - prefs.getLong("attempted_at", 0L)
            if (!force && elapsed in 0 until OPEN_CHECK_INTERVAL) return@withContext
            prefs.edit().putLong("attempted_at", now).apply()
            mutableState.update { it.copy(checking = true, error = null) }
            val result = source.latest(prefs.getString("etag", null))
            val release = if (result.unchanged) cachedRelease() else result.release
            prefs.edit()
                .putString("release", release?.toJson())
                .putString("etag", result.etag)
                .putLong("checked_at", now)
                .apply()
            val available = eligible(release)
            mutableState.update {
                it.copy(
                    release = available,
                    checking = false,
                    lastCheckedAt = now,
                )
            }
            if (available != null) {
                notifyUpdate(available)
            } else {
                (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                    .cancel(NOTIFICATION_ID)
            }
        } catch (cancelled: CancellationException) {
            mutableState.update { it.copy(checking = false) }
            throw cancelled
        } catch (error: Exception) {
            mutableState.update {
                it.copy(checking = false, error = error.message ?: "Couldn’t check for updates.")
            }
        } finally {
            lock.unlock()
        }
    }

    private fun notifyUpdate(release: AppRelease) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "App updates", NotificationManager.IMPORTANCE_DEFAULT),
        )
        if ((Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED) ||
            !manager.areNotificationsEnabled() ||
            manager.getNotificationChannel(CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE ||
            prefs.getString("notified", null) == release.tag
        ) {
            return
        }
        val intent = Intent(context, MainActivity::class.java)
            .putExtra(OPEN_UPDATES, true)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val pending = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        manager.notify(
            NOTIFICATION_ID,
            NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("TorTube ${release.versionName} is available")
                .setContentText("See what’s new on GitHub Releases.")
                .setContentIntent(pending)
                .setAutoCancel(true)
                .build(),
        )
        prefs.edit().putString("notified", release.tag).apply()
    }

    companion object {
        const val OPEN_UPDATES = "kar.tortube.OPEN_UPDATES"
        private const val CHANNEL = "app_updates"
        private const val NOTIFICATION_ID = 7140
        private const val OPEN_CHECK_INTERVAL = 6L * 60 * 60 * 1000L

        @Volatile
        private var instance: AppUpdateManager? = null

        fun getInstance(context: Context): AppUpdateManager = instance ?: synchronized(this) {
            instance ?: AppUpdateManager(context.applicationContext).also { instance = it }
        }
    }
}
