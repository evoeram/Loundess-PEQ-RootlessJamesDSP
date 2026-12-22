package me.timschneeberger.rootlessjamesdsp.utils

import android.content.ContextWrapper
import me.timschneeberger.rootlessjamesdsp.utils.RoutingObserver.DeviceGroup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class RoutingObserverTest {
    private val observer = RoutingObserver(ContextWrapper(null))

    private fun device(name: String, address: String, group: DeviceGroup) =
        observer.Device(name, address, group)

    /** Puts a listener on the observer without the media router and the prefs it normally needs. */
    private fun listen(into: MutableList<RoutingObserver.Device?>) {
        val field = RoutingObserver::class.java.getDeclaredField("callbacks")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val list = field.get(observer) as MutableList<RoutingObserver.RoutingChangedCallback>
        list.add(object : RoutingObserver.RoutingChangedCallback {
            override fun onRoutingDeviceChanged(device: RoutingObserver.Device?) {
                into.add(device)
            }
        })
    }

    @Test
    fun sameOutputIsEqual() {
        val a = device("Pixel Buds", "AA:BB", DeviceGroup.BLUETOOTH)
        val b = device("Pixel Buds", "AA:BB", DeviceGroup.BLUETOOTH)
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
    }

    @Test
    fun differentOutputsAreNot() {
        val a = device("Pixel Buds", "AA:BB", DeviceGroup.BLUETOOTH)
        assertNotEquals(a, device("Pixel Buds", "CC:DD", DeviceGroup.BLUETOOTH))
        assertNotEquals(a, device("Galaxy Buds", "AA:BB", DeviceGroup.BLUETOOTH))
        assertNotEquals(a, device("Pixel Buds", "AA:BB", DeviceGroup.USB))
    }

    @Test
    fun theSameOutputTwiceDoesNotReachTheListeners() {
        // A route event builds a new Device, so without equals every volume or
        // description update looked like a new output.
        val reported = mutableListOf<RoutingObserver.Device?>()
        listen(reported)
        val device = device("Pixel Buds", "AA:BB", DeviceGroup.BLUETOOTH)
        observer.currentDevice = device
        observer.currentDevice = observer.Device("Pixel Buds", "AA:BB", DeviceGroup.BLUETOOTH)
        assertEquals(1, reported.size)
        observer.retrigger()
        assertEquals(2, reported.size)
    }
}
