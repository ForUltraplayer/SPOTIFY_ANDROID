// @file WebPlayerHostNetworkTest.kt
// @brief The web page is told when the app's own network access is given back.
package app.myspoti.host.android

import android.app.Application
import android.net.ConnectivityManager
import android.os.Looper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class WebPlayerHostNetworkTest {
    @Test fun thePageHearsOfTheNetworkGivenBackAfterABlock() {
        val app = RuntimeEnvironment.getApplication()
        val connectivity = app.getSystemService(ConnectivityManager::class.java)
        val host = WebPlayerHost(app)
        val system = shadowOf(connectivity).networkCallbacks.single()
        val network = connectivity.activeNetwork!!
        fun told(): String? { shadowOf(Looper.getMainLooper()).idle(); return shadowOf(host.view).lastEvaluatedJavascript }

        // As Android starts a callback, and as it goes on while nothing is blocked.
        system.onAvailable(network)
        system.onBlockedStatusChanged(network, false)
        assertNull(told())
        system.onBlockedStatusChanged(network, true)
        assertNull("nothing to say while blocked", told())
        system.onBlockedStatusChanged(network, false)
        assertEquals("window.dispatchEvent(new Event('online'))", told())
    }

    @Test fun aNetworkLostAndFoundIsTheWebViewsToTell() {
        val app = RuntimeEnvironment.getApplication()
        val connectivity = app.getSystemService(ConnectivityManager::class.java)
        val host = WebPlayerHost(app)
        val system = shadowOf(connectivity).networkCallbacks.single()
        val network = connectivity.activeNetwork!!
        system.onAvailable(network)
        system.onBlockedStatusChanged(network, false)
        system.onLost(network)
        system.onAvailable(network)
        system.onBlockedStatusChanged(network, false)
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(shadowOf(host.view).lastEvaluatedJavascript)
    }
}
