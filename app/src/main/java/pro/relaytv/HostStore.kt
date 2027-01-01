package pro.relaytv

import android.content.Context
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class RelayHost(
    val id: String,
    val name: String,
    val baseUrl: String,
    val apiToken: String = "",
)

internal data class ServerProfiles(val hosts: List<RelayHost>, val activeId: String?) {
    // First-run multi-add saves the choices without picking a target for native actions.
    val active: RelayHost? get() = hosts.firstOrNull { it.id == activeId }

    fun save(host: RelayHost): ServerProfiles {
        val index = hosts.indexOfFirst { it.id == host.id }
        if (index < 0) return ServerProfiles(hosts + host, host.id)
        return copy(hosts = hosts.toMutableList().apply { this[index] = host })
    }

    fun addDiscovered(selected: List<DiscoveredRelayTvServer>): ServerProfiles {
        val added = HostStore.newDiscoveredHosts(hosts, selected)
        val next = if (hosts.isEmpty()) added.singleOrNull()?.id else activeId
        return ServerProfiles(hosts + added, next)
    }

    fun remove(id: String): ServerProfiles {
        val remaining = hosts.filterNot { it.id == id }
        val next = if (id == activeId) remaining.firstOrNull()?.id else activeId
        return ServerProfiles(remaining, next)
    }
}

object HostStore {
    private const val PREF = "relaytv_prefs"
    private const val KEY_HOSTS = "hosts_json"
    private const val KEY_ACTIVE = "active_host_id"

    fun normalizeBaseUrl(input: String): String? {
        var s = input.trim()
        if (s.isBlank()) return null
        s = s.trimEnd('/')
        // If user entered host:port (no scheme), default to http://
        if (!s.contains("://")) {
            s = "http://" + s
        }
        val url = s.toHttpUrlOrNull() ?: return null
        return url.toString().trimEnd('/')
    }

    fun isSameServerUrl(baseUrl: String?, candidateUrl: String?): Boolean {
        val base = normalizeBaseUrl(baseUrl.orEmpty())?.toHttpUrlOrNull() ?: return false
        val target = candidateUrl?.trim()?.toHttpUrlOrNull() ?: return false
        if (base.scheme != target.scheme || base.host != target.host || base.port != target.port) {
            return false
        }
        val basePath = base.encodedPath.trimEnd('/')
        if (basePath.isEmpty()) return true
        val targetPath = target.encodedPath.trimEnd('/')
        return targetPath == basePath || targetPath.startsWith("$basePath/")
    }

    private data class HostsCache(val raw: String?, val hosts: List<RelayHost>)

    @Volatile
    private var hostsCache = HostsCache(null, emptyList())

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    internal fun parseHostsJson(raw: String?): List<RelayHost> {
        if (raw.isNullOrBlank()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optString("id").takeIf { it.isNotBlank() } ?: continue
                    val baseUrl = normalizeBaseUrl(o.optString("baseUrl")) ?: continue
                    add(
                        RelayHost(
                            id = id,
                            name = o.optString("name", "Server"),
                            baseUrl = baseUrl,
                            apiToken = o.optString("apiToken").trim(),
                        )
                    )
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun loadHosts(ctx: Context): List<RelayHost> {
        val raw = prefs(ctx).getString(KEY_HOSTS, null)
        if (raw.isNullOrBlank()) {
            hostsCache = HostsCache(null, emptyList())
            return emptyList()
        }
        val cached = hostsCache
        if (raw == cached.raw) {
            return cached.hosts
        }
        val parsed = parseHostsJson(raw)
        hostsCache = HostsCache(raw, parsed)
        return parsed
    }

    private fun serialize(hosts: List<RelayHost>): String {
        val arr = JSONArray()
        hosts.forEach {
            arr.put(
                JSONObject()
                    .put("id", it.id)
                    .put("name", it.name)
                    .put("baseUrl", normalizeBaseUrl(it.baseUrl) ?: "")
                    .put("apiToken", it.apiToken.trim())
            )
        }
        return arr.toString()
    }

    @Synchronized
    internal fun profiles(ctx: Context) = ServerProfiles(loadHosts(ctx), prefs(ctx).getString(KEY_ACTIVE, null))

    @Synchronized
    internal fun update(ctx: Context, change: (ServerProfiles) -> ServerProfiles): RelayHost? {
        val before = profiles(ctx)
        val after = change(before)
        val editor = prefs(ctx).edit()
        if (after.hosts !== before.hosts) editor.putString(KEY_HOSTS, serialize(after.hosts))
        editor.putString(KEY_ACTIVE, after.active?.id).apply()
        return after.active
    }

    fun getActiveHost(ctx: Context): RelayHost? = profiles(ctx).active

    internal fun newDiscoveredHosts(
        saved: List<RelayHost>,
        selected: List<DiscoveredRelayTvServer>,
    ): List<RelayHost> {
        val urls = saved.mapNotNullTo(mutableSetOf()) { normalizeBaseUrl(it.baseUrl) }
        return selected.mapNotNull { server ->
            val url = normalizeBaseUrl(server.baseUrl) ?: return@mapNotNull null
            if (!urls.add(url)) return@mapNotNull null
            RelayHost(UUID.randomUUID().toString(), server.name.ifBlank { "RelayTV" }, url)
        }
    }
}
