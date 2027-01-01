package pro.relaytv

/** Selections belong to an address, even if a service disappears and returns during a scan. */
internal class DiscoverySelection(saved: List<RelayHost>) {
    private val savedUrls = saved.mapNotNull { HostStore.normalizeBaseUrl(it.baseUrl) }.toSet()
    private val choices = mutableMapOf<String, Boolean>()
    private var selectNew = true

    var servers = emptyList<DiscoveredRelayTvServer>()
        private set

    val selected get() = servers.filter { isSelected(it) }

    fun update(results: List<DiscoveredRelayTvServer>) {
        // The scanner reuses unchanged entries across successive snapshots.
        servers = results.mapIndexedNotNull { index, server ->
            if (servers.getOrNull(index) === server) return@mapIndexedNotNull server
            val url = HostStore.normalizeBaseUrl(server.baseUrl) ?: return@mapIndexedNotNull null
            if (url == server.baseUrl) server else server.copy(baseUrl = url)
        }.distinctBy { it.baseUrl }
    }

    fun isSaved(server: DiscoveredRelayTvServer) = server.baseUrl in savedUrls

    fun isSelected(server: DiscoveredRelayTvServer) =
        !isSaved(server) && (choices[server.baseUrl] ?: selectNew)

    fun setSelected(server: DiscoveredRelayTvServer, checked: Boolean) {
        if (!isSaved(server)) choices[server.baseUrl] = checked
    }

    fun setAll(checked: Boolean) {
        selectNew = checked
        choices.clear()
    }
}
