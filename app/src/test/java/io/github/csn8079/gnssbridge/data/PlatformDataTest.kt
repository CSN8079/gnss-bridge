package io.github.csn8079.gnssbridge.data

import android.view.WindowInsetsController
import io.github.csn8079.gnssbridge.MainActivity
import io.github.csn8079.gnssbridge.RobolectricCase
import io.github.csn8079.gnssbridge.proto.Crypto
import org.robolectric.Robolectric
import org.robolectric.annotation.Config
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingUriTest : RobolectricCase() {
    @Test
    fun roundTrips() {
        val payload = PairingUri.Payload("9f1c-uuid", HostPort("192.168.43.1", 47890), "042617")
        assertEquals(payload, PairingUri.decode(PairingUri.encode(payload.senderId, payload.target, payload.pin)))
    }

    @Test
    fun keepsLeadingZerosInTheCode() {
        val encoded = PairingUri.encode("id", HostPort("10.0.0.2", 1), "000042")
        assertEquals("000042", PairingUri.decode(encoded)!!.pin)
    }

    @Test
    fun acceptsSurroundingWhitespace() {
        val encoded = PairingUri.encode("id", HostPort("10.0.0.2", 1), "123456")
        assertEquals("123456", PairingUri.decode("  $encoded\n")!!.pin)
    }

    @Test
    fun rejectsEverythingThatIsNotAPairingCode() {
        assertNull(PairingUri.decode(""))
        assertNull(PairingUri.decode("https://example.com/pair?i=id&a=1.2.3.4:1&p=123456"))
        assertNull(PairingUri.decode("gnssbridge://other?i=id&a=1.2.3.4:1&p=123456"))
        assertNull(PairingUri.decode(PairingUri.encode("id", HostPort("1.2.3.4", 1), "12345"))) // five digits
        assertNull(PairingUri.decode(PairingUri.encode("id", HostPort("1.2.3.4", 1), "12345a")))
        assertNull(PairingUri.decode(PairingUri.encode("", HostPort("1.2.3.4", 1), "123456")))
    }

    @Test
    fun validatesAndNormalisesCodes() {
        assertTrue(PairingUri.isPin("000000"))
        assertFalse(PairingUri.isPin("12345"))
        assertFalse(PairingUri.isPin("1234567"))
        assertFalse(PairingUri.isPin("12345a"))
        assertEquals("123456", PairingUri.normalizePin("123 456"))
        assertEquals("123456", PairingUri.normalizePin("123-456"))
        assertEquals("1234", PairingUri.normalizePin("12ab34"))
    }
}

class PrefsPairingStoreTest : RobolectricCase() {
    private val store = PrefsPairingStore(app)

    @Test
    fun senderIdentityIsStableAcrossInstances() {
        val first = store.senderId
        assertTrue(first.isNotBlank())
        assertEquals(first, PrefsPairingStore(app).senderId)
    }

    @Test
    fun pairingCodeIsSixDigitsAndChangesOnlyWhenAsked() {
        val before = store.pin
        assertTrue(PairingUri.isPin(before))
        assertEquals(before, PrefsPairingStore(app).pin)
        val rotated = store.rotatePin()
        assertTrue(PairingUri.isPin(rotated))
        assertEquals(rotated, PrefsPairingStore(app).pin)
    }

    @Test
    fun receiverTokensSurviveARestart() {
        val token = Crypto.randomToken()
        store.putReceiver("tablet-1", token, "小米平板")
        assertArrayEquals(token, PrefsPairingStore(app).receiverToken("tablet-1"))
        assertNull(store.receiverToken("unknown"))
        val peer = PrefsPairingStore(app).receivers().single()
        assertEquals("tablet-1", peer.id)
        assertEquals("小米平板", peer.name)
        assertTrue(peer.lastSeenMs > 0)
        store.removeReceiver("tablet-1")
        assertTrue(PrefsPairingStore(app).receivers().isEmpty())
    }

    @Test
    fun senderTokensSurviveARestart() {
        val token = Crypto.randomToken()
        store.putSender("phone-1", token, "小米17 Max")
        assertArrayEquals(token, PrefsPairingStore(app).senderToken("phone-1"))
        assertEquals("小米17 Max", PrefsPairingStore(app).senders().single().name)
        store.removeSender("phone-1")
        assertTrue(store.senders().isEmpty())
    }

    @Test
    fun peersAreListedMostRecentlySeenFirst() {
        store.putReceiver("old", Crypto.randomToken(), "old")
        store.touchPeer(onSenderSide = true, peerId = "new")
        store.putReceiver("new", Crypto.randomToken(), "new")
        store.putSender("unrelated", Crypto.randomToken(), "must not appear here")
        assertEquals(listOf("new", "old"), store.receivers().map { it.id })
        assertEquals("unrelated", store.senders().single().id)
    }

    @Test
    fun remembersTheLastTargetAndSender() {
        store.lastTarget = "192.168.43.1:47890"
        store.lastSenderId = "phone-1"
        assertEquals("192.168.43.1:47890", PrefsPairingStore(app).lastTarget)
        assertEquals("phone-1", PrefsPairingStore(app).lastSenderId)
    }
}

class ThemeModeActivityTest : RobolectricCase() {
    private val lightIcons
        get() = (activity.window.insetsController!!.systemBarsAppearance and WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS) != 0

    private lateinit var activity: MainActivity

    private fun launch() {
        activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        idleMain()
    }

    @Test
    @Config(qualifiers = "notnight")
    fun followsTheSystemWhileNothingIsChosen() {
        launch()
        assertTrue("light system, light palette: dark icons", lightIcons)
    }

    @Test
    @Config(qualifiers = "notnight")
    fun darkOnDemandWhileTheSystemStaysLight() {
        AppSettings.update { it.copy(themeMode = ThemeMode.DARK) }
        launch()
        assertFalse("dark palette: light icons", lightIcons)
    }

    @Test
    @Config(qualifiers = "night")
    fun lightOnDemandWhileTheSystemStaysDark() {
        AppSettings.update { it.copy(themeMode = ThemeMode.LIGHT) }
        launch()
        assertTrue("light palette: dark icons", lightIcons)
    }

    @Test
    @Config(qualifiers = "notnight")
    fun changingTheChoiceRestylesTheOpenActivity() {
        launch()
        AppSettings.update { it.copy(themeMode = ThemeMode.DARK) }
        idleMain()
        assertFalse(lightIcons)
        AppSettings.update { it.copy(themeMode = ThemeMode.SYSTEM) }
        idleMain()
        assertTrue(lightIcons)
    }
}
class AppSettingsTest : RobolectricCase() {
    @Test
    fun defaultsMatchTheDataClass() {
        assertEquals(Prefs(), AppSettings.state.value)
    }

    @Test
    fun updatesArePublishedAndPersisted() {
        AppSettings.update { it.copy(tcpPort = 50000, connectMode = ConnectMode.BLUETOOTH, smoothing = true, smoothingRateHz = 10, receiverKeepAwake = false) }
        assertEquals(Prefs.DEFAULT_PORT, 47890)
        assertEquals(50000, AppSettings.state.value.tcpPort)
        assertEquals(ConnectMode.BLUETOOTH, AppSettings.state.value.connectMode)
        assertTrue(AppSettings.state.value.smoothing)
        assertEquals(10, AppSettings.state.value.smoothingRateHz)
        assertFalse(AppSettings.state.value.receiverKeepAwake)

        // A new process only has the preferences file to go on.
        AppSettings.reset()
        AppSettings.init(app)
        assertEquals(50000, AppSettings.state.value.tcpPort)
        assertEquals(ConnectMode.BLUETOOTH, AppSettings.state.value.connectMode)
        assertTrue(AppSettings.state.value.smoothing)
        assertEquals(10, AppSettings.state.value.smoothingRateHz)
        assertFalse(AppSettings.state.value.receiverKeepAwake)
        assertFalse(AppSettings.state.value.senderEnabled)
    }

    @Test
    fun unknownEnumValuesFallBackToAuto() {
        app.getSharedPreferences("settings", 0).edit().putString("connect_mode", "SOMETHING_OLD").commit()
        AppSettings.reset()
        AppSettings.init(app)
        assertEquals(ConnectMode.AUTO, AppSettings.state.value.connectMode)
    }

    @Test
    fun themeChoiceSurvivesAnewProcess() {
        AppSettings.update { it.copy(themeMode = ThemeMode.DARK) }
        AppSettings.reset()
        AppSettings.init(app)
        assertEquals(ThemeMode.DARK, AppSettings.state.value.themeMode)
    }

    @Test
    fun unknownThemeValuesFallBackToTheSystemSetting() {
        app.getSharedPreferences("settings", 0).edit().putString("theme_mode", "NIGHT_OLD").commit()
        AppSettings.reset()
        AppSettings.init(app)
        assertEquals(ThemeMode.SYSTEM, AppSettings.state.value.themeMode)
    }

    @Test
    fun themeChoiceOverridesOrFollowsTheSystem() {
        for (systemDark in listOf(false, true)) {
            assertEquals(systemDark, ThemeMode.SYSTEM.isDark(systemDark))
            assertFalse(ThemeMode.LIGHT.isDark(systemDark))
            assertTrue(ThemeMode.DARK.isDark(systemDark))
        }
    }

    @Test
    fun intervalsAreDistinctAndOrdered() {
        assertEquals(Prefs.INTERVAL_CHOICES, Prefs.INTERVAL_CHOICES.distinct().sorted())
        assertNotEquals(Prefs.INTERVAL_CHOICES, Prefs.STALE_CHOICES)
    }

    @Test
    fun theFastestIntervalIsWhatCommonChipsetsCanDo() {
        // 10 Hz is the floor of current GNSS hardware; asking for more only repeats positions.
        assertEquals(100L, Prefs.INTERVAL_CHOICES.first())
    }

    @Test
    fun smoothingRatesAreWholeNumbersOfPositionsPerSecond() {
        assertEquals(Prefs.SMOOTHING_RATES, Prefs.SMOOTHING_RATES.distinct().sorted())
        assertTrue(Prefs.SMOOTHING_RATES.contains(Prefs().smoothingRateHz))
        assertTrue(Prefs.SMOOTHING_RATES.all { it > 0 && 1_000 % it == 0 })
    }
}
