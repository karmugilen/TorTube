package kar.tortube.update

import kar.tortube.BuildConfig
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** Dedicated unauthenticated GitHub Releases API client for TorTube. */
internal class GithubReleaseSource {
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(60, TimeUnit.SECONDS)
        .build()

    data class Fetch(val release: AppRelease?, val etag: String?, val unchanged: Boolean = false)

    fun latest(etag: String?): Fetch {
        val request = Request.Builder()
            .url("https://api.github.com/repos/$REPO/releases/latest")
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .header("User-Agent", "TorTube-Android")
        etag?.let { request.header("If-None-Match", it) }

        client.newCall(request.build()).execute().use { response ->
            if (response.code == 304) return Fetch(null, etag, unchanged = true)
            if (response.code == 404) return Fetch(null, null)
            check(response.isSuccessful) {
                if (response.code == 403 || response.code == 429) {
                    "GitHub is busy. Try again later."
                } else {
                    "Couldn’t check for updates. Try again when connected."
                }
            }
            val bodyStr = response.body?.string() ?: error("Empty release response")
            val json = JSONObject(bodyStr)
            val tag = json.optString("tag_name", "").takeIf { it.isNotBlank() }
                ?: error("Release has no version")
            if (json.optBoolean("draft", false) ||
                json.optBoolean("prerelease", false) ||
                !AppVersions.isStable(tag)
            ) {
                return Fetch(null, response.header("ETag"))
            }

            val pageUrl = json.getString("html_url")
            require(pageUrl.startsWith("https://github.com/$REPO/releases/tag/"))

            var versionCode: Long? = null
            val assetsArr: JSONArray = json.optJSONArray("assets") ?: JSONArray()
            for (i in 0 until assetsArr.length()) {
                val obj = assetsArr.optJSONObject(i) ?: continue
                if (obj.optString("state") == "uploaded" && obj.optString("name") == "update.json") {
                    val manifestUrl = obj.optString("browser_download_url", "")
                    if (manifestUrl.startsWith("https://github.com/$REPO/releases/download/") &&
                        obj.optLong("size", 0L) in 1..16_384
                    ) {
                        runCatching {
                            client.newCall(Request.Builder().url(manifestUrl).build()).execute().use { metaResp ->
                                if (metaResp.isSuccessful) {
                                    val meta = JSONObject(metaResp.body?.string().orEmpty())
                                    if (meta.optString("applicationId") == BuildConfig.APPLICATION_ID &&
                                        meta.optString("versionName") == tag.removePrefix("v")
                                    ) {
                                        versionCode = meta.optLong("versionCode", 0L).takeIf { it > 0 }
                                    }
                                }
                            }
                        }
                    }
                    break
                }
            }

            return Fetch(
                release = AppRelease(
                    tag = tag,
                    versionName = tag.removePrefix("v"),
                    versionCode = versionCode,
                    notes = json.optString("body", "").take(8_000),
                    pageUrl = pageUrl,
                ),
                etag = response.header("ETag"),
            )
        }
    }

    companion object {
        const val REPO = "karmugilen/TorTube"
    }
}
