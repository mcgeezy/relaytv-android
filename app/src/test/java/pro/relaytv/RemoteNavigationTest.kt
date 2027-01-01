package pro.relaytv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteNavigationTest {
    private val a = RelayHost("a", "A", "http://a.local")
    private val b = RelayHost("b", "B", "http://b.local")
    private val navigation = RemoteNavigation()

    @Test
    fun oldSuccessAndFailureCannotOwnTheNewPageOrClearItsProbe() {
        navigation.navigate(a)
        val oldPage = navigation.generation
        val old = checkNotNull(navigation.beginProbe())
        navigation.navigate(b)
        val current = checkNotNull(navigation.beginProbe())
        assertTrue(old.isCanceled())
        assertEquals("http://b.local/health", current.request().url.toString())
        assertFalse(navigation.complete(old, healthy = true))
        assertNull(navigation.beginProbe())
        assertTrue(navigation.complete(current, healthy = true))
        assertFalse(navigation.ownsPage(oldPage, "http://a.local/ui"))
        assertTrue(navigation.ownsPage(navigation.generation, "http://b.local/ui"))

        val heartbeat = checkNotNull(navigation.beginProbe())
        navigation.navigate(a)
        val latest = checkNotNull(navigation.beginProbe())
        assertTrue(navigation.complete(latest, healthy = true))
        assertFalse(navigation.complete(heartbeat, healthy = false))
        assertFalse(navigation.ownsPage(oldPage, "http://a.local/ui"))
        assertFalse(navigation.ownsPage(navigation.generation, "http://b.local/ui"))
        assertEquals(0, navigation.failures)
        assertFalse(navigation.pickerRequired)
    }

    @Test
    fun lateSuccessAfterReturningToSameHostCannotUndoNewFailure() {
        navigation.navigate(a)
        val old = checkNotNull(navigation.beginProbe())
        navigation.navigate(b)
        navigation.navigate(a)
        val latest = checkNotNull(navigation.beginProbe())
        assertTrue(navigation.complete(latest, healthy = false))
        assertFalse(navigation.complete(old, healthy = true))
        assertEquals(1, navigation.failures)
        assertTrue(navigation.pickerRequired)
    }

    @Test
    fun reloadSupersedesHeartbeatEvenAtSameUrlAndResetsFailures() {
        navigation.navigate(a)
        assertTrue(navigation.complete(checkNotNull(navigation.beginProbe()), healthy = true))
        val page = navigation.generation
        val failed = checkNotNull(navigation.beginProbe())
        assertTrue(navigation.complete(failed, healthy = false))
        assertEquals(1, navigation.failures)
        val retry = checkNotNull(navigation.beginProbe())
        assertNull(navigation.beginProbe())
        navigation.navigate(a)
        assertTrue(retry.isCanceled())
        assertEquals(0, navigation.failures)
        assertFalse(navigation.ownsPage(page, "http://a.local/ui"))
        val reload = checkNotNull(navigation.beginProbe())
        assertFalse(navigation.complete(retry, healthy = false))
        assertTrue(navigation.complete(reload, healthy = true))
    }

    @Test
    fun removalOrDestructionInvalidatesAllCallbacksAndStopsProbes() {
        navigation.navigate(a)
        val owner = navigation.generation
        val call = checkNotNull(navigation.beginProbe())
        navigation.navigate(null)
        assertTrue(call.isCanceled())
        assertFalse(navigation.complete(call, healthy = true))
        assertFalse(navigation.ownsPage(owner, "http://a.local/ui"))
        assertNull(navigation.beginProbe())
        assertTrue(navigation.pickerRequired)
    }

    @Test
    fun requiredPickerSurvivesFirstRunAndFailedInitialProbeUntilExplicitRetry() {
        assertTrue(navigation.pickerRequired)
        assertNull(navigation.beginProbe())
        navigation.navigate(a)
        val initial = checkNotNull(navigation.beginProbe())
        assertTrue(navigation.complete(initial, healthy = false))
        assertTrue(navigation.pickerRequired)
        assertNull(navigation.beginProbe())
        navigation.navigate(a)
        assertFalse(navigation.pickerRequired)
    }

    @Test
    fun offlineReloadEditAndRemovalRequirePickerUntilSuccessfulProbe() {
        for (target in listOf(a, a, a.copy(baseUrl = "http://edited.local"), b)) {
            navigation.navigate(target)
            val call = checkNotNull(navigation.beginProbe())
            assertTrue(navigation.complete(call, healthy = false))
            assertTrue(navigation.pickerRequired)
            assertNull(navigation.beginProbe())
        }
        navigation.navigate(b)
        assertTrue(navigation.complete(checkNotNull(navigation.beginProbe()), healthy = true))
        assertFalse(navigation.pickerRequired)
        assertTrue(navigation.complete(checkNotNull(navigation.beginProbe()), healthy = false))
        assertFalse(navigation.pickerRequired)
    }

    @Test
    fun sameHostReloadNeedsConfirmationEvenWhenPreviouslyHealthy() {
        navigation.navigate(a)
        assertTrue(navigation.complete(checkNotNull(navigation.beginProbe()), healthy = true))
        navigation.navigate(a)
        val pending = checkNotNull(navigation.beginProbe())
        navigation.navigate(a)
        assertFalse(navigation.complete(pending, healthy = true))
        assertTrue(navigation.complete(checkNotNull(navigation.beginProbe()), healthy = false))
        assertTrue(navigation.pickerRequired)
    }

    @Test
    fun normalHeartbeatsDoNotRepeatedlyRestartService() {
        assertFalse(shouldRefreshMediaService(false, 500))
        assertFalse(shouldRefreshMediaService(false, 30_000))
        assertTrue(shouldRefreshMediaService(true, 30_000))
        assertTrue(shouldRefreshMediaService(false, 240_000))
    }
}
