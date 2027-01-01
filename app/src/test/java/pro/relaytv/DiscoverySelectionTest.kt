package pro.relaytv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiscoverySelectionTest {
    private val saved = RelayHost("id", "Custom name", "http://TV.local:80/", "token")
    private val existing = DiscoveredRelayTvServer("Office", "http://tv.local", "/ui")
    private val first = DiscoveredRelayTvServer("Office", "http://tv.local:8787", "/ui")
    private val second = DiscoveredRelayTvServer("Den", "http://[fd00::1]:8787", "/ui")
    private val selection = DiscoverySelection(listOf(saved))

    @Test
    fun selectsOnlyNewAddressesAndDeduplicatesEquivalentUrls() {
        selection.update(listOf(existing, first, first.copy(baseUrl = "TV.local:8787/"), second))
        assertEquals(listOf(existing, first, second), selection.servers)
        assertEquals(listOf(first, second), selection.selected)
        selection.setSelected(existing, true)
        assertTrue(selection.isSaved(existing))
        assertFalse(selection.isSelected(existing))
    }

    @Test
    fun remembersChoicesAcrossReorderingLossAndNewResults() {
        selection.update(listOf(first))
        selection.setSelected(first, false)
        selection.update(listOf(second, first.copy(name = "Renamed")))
        assertEquals(listOf(second), selection.selected)
        selection.update(emptyList())
        assertTrue(selection.selected.isEmpty())
        selection.update(listOf(first, second))
        assertEquals(listOf(second), selection.selected)
    }

    @Test
    fun bulkChoiceAppliesToLateArrivalsAndNeverAddsSavedHosts() {
        selection.update(listOf(first))
        selection.setAll(false)
        selection.update(listOf(existing, first, second))
        assertTrue(selection.selected.isEmpty())
        selection.setSelected(second, true)
        assertEquals(listOf(second), selection.selected)
        selection.setAll(true)
        assertEquals(listOf(first, second), selection.selected)
    }

    @Test
    fun addingRechecksSavedAddressesAndKeepsExistingProfilesIntact() {
        val hosts = listOf(saved)
        val additions = HostStore.newDiscoveredHosts(hosts, listOf(existing, first, second, first))
        assertEquals(listOf(first.baseUrl, second.baseUrl), additions.map { it.baseUrl })
        assertTrue(additions.all { it.apiToken.isEmpty() })
        assertEquals(2, additions.map { it.id }.distinct().size)
        assertTrue(HostStore.newDiscoveredHosts(hosts + additions, listOf(existing, first, second)).isEmpty())
    }

    @Test
    fun aliasesAndAddressChangesRetireOnlyUnadvertisedEndpoints() {
        val found = ResolvedServices()
        assertTrue(found.update("a", first))
        assertFalse(found.update("a", first))
        found.update("b", first)
        assertEquals(listOf(first), found.snapshot())
        found.remove("a")
        assertEquals(listOf(first), found.snapshot())
        found.update("b", second)
        assertEquals(listOf(second), found.snapshot())
        found.remove("b")
        assertTrue(found.snapshot().isEmpty())
    }
}
