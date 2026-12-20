package io.github.csn8079.gnssbridge.update

import io.github.csn8079.gnssbridge.BuildConfig
import io.github.csn8079.gnssbridge.RobolectricCase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

class UpdateCheckerTest : RobolectricCase() {
    private val local = BuildConfig.GIT_COMMIT

    /** Answers like GitHub for the three requests a check makes; anything else is a 404. */
    private fun github(head: String = "a".repeat(40), compare: String = """{"ahead_by":3}""", release: String? = releaseJson("v9.9.9")) =
        HttpGet { url ->
            when {
                url.endsWith("/commits/main") -> """{"sha":"$head"}"""
                url.contains("/compare/") -> compare
                url.endsWith("/releases/latest") -> release ?: throw IOException("HTTP 404")
                else -> throw IOException("HTTP 404")
            }
        }

    private fun releaseJson(tag: String, asset: String = "gnss-bridge-9.9.9-release.apk", sha: String? = "0".repeat(64)) = """
        {"tag_name":"$tag","name":"GNSS流转 $tag","html_url":"https://github.com/CSN8079/gnss-bridge/releases/tag/$tag",
         "body":"| 文件 | 用途 | SHA-256 |\n|---|---|---|\n| `$asset` | 日常使用 | `${sha ?: ""}` |\n| `other-debug.apk` | 排查 | `${"f".repeat(64)}` |",
         "assets":[
           {"name":"gnss-bridge-9.9.9-debug.apk","size":10,"browser_download_url":"https://example/debug"},
           {"name":"$asset","size":3000010,"browser_download_url":"https://example/release"}
         ]}
    """.trimIndent()

    @Test
    fun sameCommitAndNoNewerReleaseMeansUpToDate() {
        val result = UpdateChecker(github(head = local, compare = """{"ahead_by":0}""", release = releaseJson("v0.0.1"))).check()
        assertTrue(result.sameCommit)
        assertEquals(0, result.aheadBy)
        assertFalse(result.newerRelease)
        assertTrue(result.upToDate)
    }

    @Test
    fun countsTheCommitsTheRemoteBranchIsAhead() {
        val result = UpdateChecker(github(compare = """{"ahead_by":3,"behind_by":0}""", release = releaseJson("v0.0.1"))).check()
        assertFalse(result.sameCommit)
        assertEquals(3, result.aheadBy)
        assertFalse("new commits alone are not a newer release", result.newerRelease)
    }

    @Test
    fun aLocalCommitThatWasNeverPushedHasAnUnknownDistance() {
        val result = UpdateChecker(github(compare = "not json", release = releaseJson("v0.0.1"))).check()
        assertNull(result.aheadBy)
        assertFalse(result.sameCommit)
    }

    @Test
    fun picksTheReleaseApkAndTheHashPrintedNextToIt() {
        val release = UpdateChecker(github(release = releaseJson("v9.9.9", sha = "ab".repeat(32)))).check().release!!
        assertEquals("gnss-bridge-9.9.9-release.apk", release.assetName)
        assertEquals("https://example/release", release.assetUrl)
        assertEquals(3000010L, release.assetSize)
        assertEquals("ab".repeat(32), release.sha256)
        assertTrue(release.isNewerThan(BuildConfig.VERSION_NAME))
    }

    @Test
    fun fallsBackToAnyApkWhenThereIsNoReleaseVariant() {
        val json = """{"tag_name":"v9.9.9","assets":[{"name":"gnss-bridge-9.9.9-debug.apk","size":5,"browser_download_url":"u"}]}"""
        val release = UpdateChecker(github(release = json)).check().release!!
        assertEquals("gnss-bridge-9.9.9-debug.apk", release.assetName)
        assertNull("no hash printed, so nothing to check against", release.sha256)
    }

    @Test
    fun aRepositoryWithoutReleasesIsNotAFailure() {
        val result = UpdateChecker(github(head = local, release = null)).check()
        assertTrue(result.upToDate)
        assertNull(result.release)
    }

    @Test
    fun anUnreachableRepositoryIsAFailure() {
        try {
            UpdateChecker(HttpGet { throw IOException("HTTP 403") }).check()
            fail("expected an IOException")
        } catch (e: IOException) {
            assertEquals("HTTP 403", e.message)
        }
    }

    @Test
    fun everyRequestGoesToTheRepositoryAndSendsNothingSecret() {
        val seen = ArrayList<String>()
        try {
            UpdateChecker(HttpGet { url -> seen += url; throw IOException("HTTP 403") }).check()
            fail("expected an IOException")
        } catch (e: IOException) {
            assertEquals("HTTP 403", e.message)
        }
        assertEquals(listOf("https://api.github.com/repos/CSN8079/gnss-bridge/commits/main"), seen)
    }

    @Test
    fun versionTagsCompareNumerically() {
        assertTrue(VersionOrder.compare("v1.3.0", "1.2.1") > 0)
        assertTrue(VersionOrder.compare("v1.2.1", "1.2.1") == 0)
        assertTrue(VersionOrder.compare("1.2.9", "1.2.10") < 0)
        assertTrue(VersionOrder.compare("v1.3.0", "1.2.9") > 0)
        assertTrue(VersionOrder.compare("1.3.0-rc1", "1.3.0") < 0)
        assertEquals(0, VersionOrder.compare("nightly", "1.2.1"))
        assertNotNull(local)
    }
}
