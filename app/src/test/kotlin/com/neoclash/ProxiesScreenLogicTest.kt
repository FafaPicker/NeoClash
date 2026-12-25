package com.neoclash

import com.neoclash.core.VpnState
import com.neoclash.data.ProxyMode
import com.neoclash.data.SubscriptionProfile
import com.neoclash.data.UserSettings
import com.neoclash.ui.proxies.resolveProxiesLoadKey
import com.neoclash.ui.proxies.runCatchingNonCancellation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class ProxiesScreenLogicTest {

    @Test(expected = CancellationException::class)
    fun runCatchingNonCancellation_rethrowsLeftCompositionCancellation() {
        runCatchingNonCancellation {
            throw CancellationException("The coroutine scope left the composition")
        }
    }

    @Test
    fun runCatchingNonCancellation_handlesSuccessAndNonCancellationErrors() {
        val ok = runCatchingNonCancellation { "loaded" }
        assertEquals("loaded", ok.getOrNull())

        val failure = runCatchingNonCancellation<String> { throw IOException("boom") }
        assertTrue(failure.isFailure)
        assertEquals("boom", failure.exceptionOrNull()?.message)
    }

    @Test
    fun runCatchingNonCancellation_doesNotOverwriteErrorMessageWhenOldLoadIsCancelled() = runTest {
        var errorMessage: String? = null
        val oldLoadStarted = CompletableDeferred<Unit>()
        val allowOldLoadToCancel = CompletableDeferred<Unit>()

        val oldJob = launch {
            runCatchingNonCancellation {
                oldLoadStarted.complete(Unit)
                allowOldLoadToCancel.await()
            }.onFailure { err ->
                errorMessage = err.message
            }
        }

        oldLoadStarted.await()
        oldJob.cancel(CancellationException("The coroutine scope left the composition"))
        // Simulate the new LaunchedEffect clearing any previous error while the old load finishes cancelling.
        errorMessage = null
        allowOldLoadToCancel.complete(Unit)
        oldJob.join()

        assertTrue(oldJob.isCancelled)
        assertNull(errorMessage)
    }

    @Test
    fun resolveProxiesLoadKey_waitsForSettingsBeforeChoosingProfile() {
        val profiles = listOf(
            SubscriptionProfile(id = "old", name = "Old", url = "", updatedAtEpochMs = 100L),
            SubscriptionProfile(id = "new", name = "New", url = "", updatedAtEpochMs = 200L)
        )

        assertNull(resolveProxiesLoadKey(VpnState.ACTIVE, 9090, settings = null, profiles = profiles))

        val ruleKey = resolveProxiesLoadKey(
            state = VpnState.ACTIVE,
            controllerPort = 9090,
            settings = UserSettings(activeProfileId = "new", proxyMode = ProxyMode.RULE),
            profiles = profiles
        )
        assertEquals("ACTIVE:9090:false:new:200", ruleKey)

        val globalKey = resolveProxiesLoadKey(
            state = VpnState.ACTIVE,
            controllerPort = 9090,
            settings = UserSettings(activeProfileId = "new", proxyMode = ProxyMode.GLOBAL),
            profiles = profiles
        )
        assertEquals("ACTIVE:9090:true:new:200", globalKey)

        val fallbackKey = resolveProxiesLoadKey(
            state = VpnState.STOPPED,
            controllerPort = 0,
            settings = UserSettings(activeProfileId = null, proxyMode = ProxyMode.RULE),
            profiles = profiles
        )
        assertEquals("STOPPED:0:false:old:100", fallbackKey)
    }
}
