package io.github.csn8079.gnssbridge.platform

import android.Manifest
import android.app.AppOpsManager
import io.github.csn8079.gnssbridge.RobolectricCase
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.Shadows.shadowOf

class PermsTest : RobolectricCase() {
    private val appOps: AppOpsManager get() = app.getSystemService(AppOpsManager::class.java)

    @Test
    fun preciseLocationIsPreciseEvenWhenLimitedToTheForeground() {
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        // How Android 12+ stores "while using the app" for location: a foreground-only app-op mode.
        shadowOf(appOps).setMode(AppOpsManager.OPSTR_FINE_LOCATION, android.os.Process.myUid(), app.packageName, AppOpsManager.MODE_FOREGROUND)

        assertTrue(Perms.hasFineLocation(app))
    }

    @Test
    fun approximateOnlyIsNotPrecise() {
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        // What the system does when the user picks "approximate": coarse stays, fine is switched off.
        shadowOf(appOps).setMode(AppOpsManager.OPSTR_FINE_LOCATION, android.os.Process.myUid(), app.packageName, AppOpsManager.MODE_IGNORED)

        assertFalse(Perms.hasFineLocation(app))
        assertTrue(Perms.hasCoarseLocation(app))
    }

    @Test
    fun backgroundLocationIsASeparateGrant() {
        assertFalse(Perms.hasBackgroundLocation(app))
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        assertTrue(Perms.hasBackgroundLocation(app))
    }
}
