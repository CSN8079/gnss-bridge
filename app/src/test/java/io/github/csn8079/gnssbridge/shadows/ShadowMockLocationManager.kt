package io.github.csn8079.gnssbridge.shadows

import android.location.Location
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowLocationManager
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Gives Robolectric's LocationManager the part of the mock-location API that matters here.
 *
 * Robolectric ignores the test-provider calls by default. This shadow keeps track of which
 * test providers are registered and, when a test provider receives a location, hands it to
 * the listeners of that provider, which is what the real framework does for every app on the
 * device. Tests can also make registration fail the way it does for an app that has not been
 * selected as the mock location app.
 */
@Implements(className = "android.location.LocationManager")
class ShadowMockLocationManager : ShadowLocationManager() {
    val registered = LinkedHashSet<String>()
    val injected = CopyOnWriteArrayList<Location>()

    /** Thrown by every registration attempt while set, e.g. a SecurityException. */
    var refusal: RuntimeException? = null

    // ShadowLocationManager declares a nested class that is also called ProviderProperties, and
    // in Kotlin an inherited classifier shadows an import, so the framework type is spelled out.
    @Implementation
    fun addTestProvider(provider: String, properties: android.location.provider.ProviderProperties) {
        register(provider)
    }

    @Implementation
    fun addTestProvider(provider: String, properties: android.location.provider.ProviderProperties, providerPackages: Set<String>) {
        register(provider)
    }

    @Implementation
    fun addTestProvider(
        provider: String, requiresNetwork: Boolean, requiresSatellite: Boolean, requiresCell: Boolean, hasMonetaryCost: Boolean,
        supportsAltitude: Boolean, supportsSpeed: Boolean, supportsBearing: Boolean, powerRequirement: Int, accuracy: Int,
    ) {
        register(provider)
    }

    @Implementation
    fun setTestProviderEnabled(provider: String, enabled: Boolean) {
        if (provider !in registered) throw IllegalArgumentException("No test provider \"$provider\" is registered")
    }

    @Implementation
    fun setTestProviderLocation(provider: String, location: Location) {
        if (provider !in registered) throw IllegalArgumentException("Provider \"$provider\" not registered")
        val copy = Location(location)
        injected += copy
        simulateLocation(copy)
    }

    @Implementation
    fun removeTestProvider(provider: String) {
        registered -= provider
    }

    private fun register(provider: String) {
        refusal?.let { throw it }
        if (!registered.add(provider)) throw IllegalArgumentException("Provider \"$provider\" already exists")
    }
}
