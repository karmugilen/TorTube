package kar.tortube.update

import org.json.JSONObject

/** Public GitHub release metadata for TorTube update checks. */
data class AppRelease(
    val tag: String,
    val versionName: String,
    val versionCode: Long?,
    val notes: String,
    val pageUrl: String,
) {
    fun toJson(): String = JSONObject().apply {
        put("tag", tag)
        put("versionName", versionName)
        if (versionCode != null) put("versionCode", versionCode)
        put("notes", notes)
        put("pageUrl", pageUrl)
    }.toString()

    companion object {
        fun fromJson(raw: String?): AppRelease? {
            if (raw.isNullOrBlank()) return null
            return runCatching {
                val o = JSONObject(raw)
                AppRelease(
                    tag = o.getString("tag"),
                    versionName = o.getString("versionName"),
                    versionCode = if (o.has("versionCode") && !o.isNull("versionCode")) o.getLong("versionCode") else null,
                    notes = o.optString("notes", ""),
                    pageUrl = o.getString("pageUrl"),
                )
            }.getOrNull()
        }
    }
}

data class AppUpdateState(
    val release: AppRelease? = null,
    val checking: Boolean = false,
    val lastCheckedAt: Long = 0L,
    val error: String? = null,
)

/** Only stable numbered tags (vX.Y.Z) are eligible; local builds compare their numbered portion. */
object AppVersions {
    private fun parts(value: String, installed: Boolean): List<Long>? {
        val pattern = if (installed) {
            Regex("^v?(\\d+)\\.(\\d+)\\.(\\d+)(?:-local)?$")
        } else {
            Regex("^v?(\\d+)\\.(\\d+)\\.(\\d+)$")
        }
        return pattern.matchEntire(value)?.groupValues?.drop(1)?.map { it.toLongOrNull() ?: return null }
    }

    fun newer(tag: String, installed: String): Boolean {
        val target = parts(tag, false) ?: return false
        val current = parts(installed, true) ?: return false
        return target.zip(current).firstOrNull { (a, b) -> a != b }?.let { (a, b) -> a > b } ?: false
    }

    fun isStable(tag: String): Boolean = parts(tag, false) != null
}
