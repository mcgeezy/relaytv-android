package pro.relaytv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ServerProfilesTest {
    private val a = RelayHost("a", "A", "http://a.local")
    private val b = RelayHost("b", "B", "http://b.local")
    private val saved = ServerProfiles(listOf(a, b), a.id)

    @Test
    fun activeRemovalSelectsFallbackThenClearsLastSelection() {
        val remaining = saved.remove(a.id)
        assertEquals(b.id, remaining.activeId)
        assertEquals(b, remaining.active)
        val empty = remaining.remove(b.id)
        assertNull(empty.activeId)
        assertNull(empty.active)
    }

    @Test
    fun manualAddAndActiveEditSelectTheSavedTargetWhileInactiveChangesLeaveItAlone() {
        val moved = a.copy(baseUrl = "http://moved.local", apiToken = "new")
        val edited = saved.save(moved)
        assertEquals(moved, edited.active)
        assertEquals(moved, edited.save(b.copy(name = "New name")).active)
        assertEquals(moved, edited.remove(b.id).active)
        val added = b.copy(id = "new", baseUrl = moved.baseUrl)
        assertEquals(added, edited.save(added).active)
    }

    @Test
    fun firstRunMultiAddRequiresExplicitChoiceEvenAfterRemovingOne() {
        val empty = ServerProfiles(emptyList(), null)
        val servers = listOf(a, b).map { DiscoveredRelayTvServer(it.name, it.baseUrl, "/ui") }
        val multiple = empty.addDiscovered(servers)
        assertEquals(2, multiple.hosts.size)
        assertNull(multiple.activeId)
        assertNull(multiple.active)
        assertNull(multiple.remove(multiple.hosts.first().id).active)
        val chosen = multiple.hosts.last()
        assertEquals(chosen, multiple.copy(activeId = chosen.id).active)
        val single = empty.addDiscovered(servers.take(1))
        assertEquals(a.baseUrl, single.active?.baseUrl)
        assertEquals(single.active, single.addDiscovered(servers).active)
    }
}
