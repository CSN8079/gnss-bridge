package io.github.csn8079.gnssbridge.update

import android.content.Intent
import android.net.Uri
import io.github.csn8079.gnssbridge.BuildConfig
import io.github.csn8079.gnssbridge.RobolectricCase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ApkInstallerTest : RobolectricCase() {
    @Test
    fun theInstallerPromptCarriesTheUriAndTheRightToReadIt() {
        val uri = Uri.parse("content://${app.packageName}${ApkInstaller.AUTHORITY_SUFFIX}/updates/gnss-bridge-9.9.9-release.apk")
        val intent = ApkInstaller.installIntent(uri)
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals("application/vnd.android.package-archive", intent.type)
        assertEquals(uri, intent.data)
        assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    @Test
    fun theFileProviderIsDeclaredForExactlyTheUpdateFolder() {
        val authority = app.packageName + ApkInstaller.AUTHORITY_SUFFIX
        val info = requireNotNull(app.packageManager.resolveContentProvider(authority, android.content.pm.PackageManager.GET_META_DATA)) {
            "provider not declared"
        }
        assertEquals("androidx.core.content.FileProvider", info.name)
        assertFalse("nobody else may open our files", info.exported)
        assertTrue(info.grantUriPermissions)
        val paths = info.metaData.getInt("android.support.FILE_PROVIDER_PATHS")
        // The XML names one folder, the cache's "updates" subfolder, and nothing else.
        val entries = ArrayList<Pair<String, String>>()
        app.resources.getXml(paths).use { parser ->
            while (parser.next() != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
                if (parser.eventType == org.xmlpull.v1.XmlPullParser.START_TAG && parser.name != "paths") {
                    entries += parser.name to parser.getAttributeValue(null, "path")
                }
            }
        }
        assertEquals(listOf("cache-path" to "updates/"), entries)
    }

    @Test
    fun installationWaitsForTheUsersAllowance() {
        val pm = shadowOf(app.packageManager)
        pm.setCanRequestPackageInstalls(false)
        assertFalse(ApkInstaller.canInstall(app))
        pm.setCanRequestPackageInstalls(true)
        assertTrue(ApkInstaller.canInstall(app))
        val allow = ApkInstaller.unknownSourcesIntent(app)
        assertEquals("package:" + app.packageName, allow.data.toString())
    }

    @Test
    fun theBuildKnowsWhatItWasBuiltFrom() {
        assertTrue(BuildConfig.GIT_COMMIT == "unknown" || BuildConfig.GIT_COMMIT.matches(Regex("[0-9a-f]{40}")))
    }
}
