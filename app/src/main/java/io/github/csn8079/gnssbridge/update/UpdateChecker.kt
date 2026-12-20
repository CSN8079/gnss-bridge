package io.github.csn8079.gnssbridge.update

import io.github.csn8079.gnssbridge.BuildConfig
import org.json.JSONException
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** One GET returning the body as text; throws [IOException] with the status code otherwise. Replaced in tests. */
fun interface HttpGet {
    fun get(url: String): String
}

/** What the project's GitHub repository looks like right now. */
data class CheckResult(
    /** Full SHA of the tip of the default branch. */
    val headSha: String,
    /** Commits the remote branch has beyond the one this APK was built from; null when unknown. */
    val aheadBy: Int?,
    val release: Release?,
) {
    /** The remote tip is the commit this APK was built from. */
    val sameCommit: Boolean get() = headSha == BuildConfig.GIT_COMMIT

    /** There is a Release newer than this APK, so there is something to install. */
    val newerRelease: Boolean get() = release != null && release.isNewerThan(BuildConfig.VERSION_NAME)

    /** Nothing to fetch: same commit, and no Release that is ahead of the installed version. */
    val upToDate: Boolean get() = sameCommit && !newerRelease
}

/** The newest published Release and the APK in it that suits an update. */
data class Release(
    val tag: String,
    val name: String?,
    /** Page on GitHub; opened when the user wants to read the notes first. */
    val pageUrl: String?,
    val body: String?,
    /** Name and download URL of the release APK; null when the Release has none. */
    val assetName: String?,
    val assetUrl: String?,
    val assetSize: Long,
    /** SHA-256 of the asset as printed in the Release notes; null when the notes do not give one. */
    val sha256: String?,
) {
    fun isNewerThan(installedVersion: String): Boolean = VersionOrder.compare(tag, installedVersion) > 0
}

/**
 * Compares version tags such as `v1.3.0` with version names such as `1.2.1`. A tag that is not
 * of the form `v?X.Y.Z` sorts as "not newer".
 */
object VersionOrder {
    private val SHAPE = Regex("^v?(\\d+)\\.(\\d+)\\.(\\d+)(-.*)?$")

    /** Positive when [tag] is newer than [installed], negative when older, 0 when equal or unknown. */
    fun compare(tag: String, installed: String): Int {
        val a = parts(tag) ?: return 0
        val b = parts(installed) ?: return 0
        for (i in 0..2) {
            if (a[i] != b[i]) return a[i].compareTo(b[i])
        }
        // 1.3.0-rc1 comes before 1.3.0.
        val aPre = tag.contains('-')
        val bPre = installed.contains('-')
        return if (aPre == bPre) 0 else if (aPre) -1 else 1
    }

    private fun parts(version: String): List<Int>? =
        SHAPE.matchEntire(version.trim())?.groupValues?.subList(1, 4)?.map { it.toInt() }
}

/**
 * Asks GitHub what the repository holds and compares it with this APK. Unauthenticated: the
 * repository is public, and GitHub allows 60 such requests an hour per address, far more than
 * one check of two requests.
 */
open class UpdateChecker(
    private val http: HttpGet = HttpGet { url -> fetch(url) },
    private val ownerRepo: String = OWNER_REPO,
    private val branch: String = BRANCH,
) {
    /** Blocking; throws [IOException] when GitHub cannot be reached or answers with an error. */
    open fun check(): CheckResult {
        val api = "https://api.github.com/repos/$ownerRepo"
        // Without the tip of the branch nothing can be said, so this one has to work.
        val head = OrgJson.string(http.get("$api/commits/$branch"), "sha") ?: throw IOException("no commit in GitHub's answer")
        val local = BuildConfig.GIT_COMMIT
        val ahead = if (local == "unknown") {
            null
        } else {
            // 404 when the local commit was never pushed; then the distance is simply unknown.
            runCatching { OrgJson.int(http.get("$api/compare/${local.substring(0, 12)}...$branch"), "ahead_by") }.getOrNull()
        }
        // A repository without any Release answers 404; that is a fact, not a failure.
        val release = runCatching { http.get("$api/releases/latest") }.getOrNull()?.let(::parseRelease)
        return CheckResult(head, ahead, release)
    }

    private fun parseRelease(json: String): Release? {
        val tag = OrgJson.string(json, "tag_name") ?: return null
        val assets = OrgJson.objects(json, "assets")
        val asset = assets.firstOrNull { OrgJson.string(it, "name")?.endsWith("-release.apk") == true }
            ?: assets.firstOrNull { OrgJson.string(it, "name")?.endsWith(".apk") == true }
        val name = asset?.let { OrgJson.string(it, "name") }
        val body = OrgJson.string(json, "body")
        return Release(
            tag = tag,
            name = OrgJson.string(json, "name"),
            pageUrl = OrgJson.string(json, "html_url"),
            body = body,
            assetName = name,
            assetUrl = asset?.let { OrgJson.string(it, "browser_download_url") },
            assetSize = asset?.let { OrgJson.long(it, "size") } ?: 0L,
            // The Release notes carry a table with the SHA-256 of each APK.
            sha256 = if (name != null && body != null) sha256Of(name, body) else null,
        )
    }

    private fun sha256Of(assetName: String, body: String): String? {
        val at = body.indexOf("`$assetName`")
        if (at < 0) return null
        // The hash sits a table cell or two after the file name; anything further off is another file's.
        return Regex("[0-9a-f]{64}").find(body, at)?.takeIf { it.range.first - at < 160 }?.value
    }

    private companion object {
        const val OWNER_REPO = "CSN8079/gnss-bridge"
        const val BRANCH = "main"
    }
}

private fun fetch(url: String): String {
    val connection = URL(url).openConnection() as HttpURLConnection
    try {
        connection.connectTimeout = 15_000
        connection.readTimeout = 15_000
        connection.setRequestProperty("Accept", "application/vnd.github+json")
        // GitHub refuses requests without a User-Agent.
        connection.setRequestProperty("User-Agent", "GNSSBridge-Android/${BuildConfig.VERSION_NAME}")
        val code = connection.responseCode
        if (code !in 200..299) throw IOException("HTTP $code")
        return connection.inputStream.bufferedReader().use { it.readText() }
    } finally {
        connection.disconnect()
    }
}

/** The few JSON reads the checker needs, without pulling in a library. */
internal object OrgJson {
    /** The string under [key]; null when absent or empty. */
    fun string(json: String, key: String): String? = try {
        org.json.JSONObject(json).optString(key).takeIf { it.isNotEmpty() }
    } catch (e: JSONException) {
        throw IOException("unexpected answer from GitHub: ${e.message}", e)
    }

    fun int(json: String, key: String): Int = try {
        org.json.JSONObject(json).getInt(key)
    } catch (e: JSONException) {
        throw IOException("unexpected answer from GitHub: ${e.message}", e)
    }

    fun long(json: String, key: String): Long = try {
        org.json.JSONObject(json).getLong(key)
    } catch (e: JSONException) {
        throw IOException("unexpected answer from GitHub: ${e.message}", e)
    }

    fun objects(json: String, key: String): List<String> = try {
        val array = org.json.JSONObject(json).optJSONArray(key) ?: return emptyList()
        (0 until array.length()).map { array.getJSONObject(it).toString() }
    } catch (e: JSONException) {
        throw IOException("unexpected answer from GitHub: ${e.message}", e)
    }
}
