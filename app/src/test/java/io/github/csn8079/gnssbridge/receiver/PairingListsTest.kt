package io.github.csn8079.gnssbridge.receiver

import io.github.csn8079.gnssbridge.RobolectricCase
import io.github.csn8079.gnssbridge.data.PrefsPairingStore
import io.github.csn8079.gnssbridge.proto.Crypto
import io.github.csn8079.gnssbridge.sender.SenderRuntime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The "paired devices" lists and their "forget" buttons must work while no role is running: the
 * usual moment for forgetting a phone is right after a failed pairing, when the receiver has
 * already stopped itself. The buttons used to do nothing then.
 */
class PairingListsTest : RobolectricCase() {
    private val store: PrefsPairingStore get() = PrefsPairingStore(app)

    @Test
    fun pairedPhonesAreListedBeforeTheReceiverEverRuns() {
        store.putSender("phone-1", Crypto.randomToken(), "小米17 Max")
        assertTrue("the list starts empty", ReceiverRuntime.state.value.pairedSenders.isEmpty())

        ReceiverRuntime.reloadPairing(app)

        assertEquals(listOf("phone-1"), ReceiverRuntime.state.value.pairedSenders.map { it.id })
        assertEquals("小米17 Max", ReceiverRuntime.state.value.pairedSenders.single().name)
    }

    @Test
    fun aPhoneCanBeForgottenWhileTheReceiverIsStopped() {
        store.putSender("phone-1", Crypto.randomToken(), "小米17 Max")
        store.lastSenderId = "phone-1"
        ReceiverRuntime.reloadPairing(app)

        ReceiverRuntime.forgetSender(app, "phone-1")

        assertTrue(store.senders().isEmpty())
        assertEquals("the memory of the forgotten phone must go too", "", store.lastSenderId)
        assertTrue(ReceiverRuntime.state.value.pairedSenders.isEmpty())
    }

    @Test
    fun forgettingOnePhoneLeavesTheOthers() {
        store.putSender("phone-1", Crypto.randomToken(), "One")
        store.putSender("phone-2", Crypto.randomToken(), "Two")
        store.lastSenderId = "phone-2"
        ReceiverRuntime.reloadPairing(app)

        ReceiverRuntime.forgetSender(app, "phone-1")

        assertEquals(listOf("phone-2"), ReceiverRuntime.state.value.pairedSenders.map { it.id })
        assertEquals("phone-2", store.lastSenderId)
    }

    @Test
    fun aTabletCanBeForgottenWhileTheSenderIsStopped() {
        store.putReceiver("tablet-1", Crypto.randomToken(), "小米平板 8 Pro")
        SenderRuntime.reloadPairing(app)
        assertEquals(listOf("tablet-1"), SenderRuntime.state.value.pairedDevices.map { it.id })

        SenderRuntime.forgetReceiver(app, "tablet-1")

        assertTrue(store.receivers().isEmpty())
        assertTrue(SenderRuntime.state.value.pairedDevices.isEmpty())
    }
}
