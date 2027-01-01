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

    @Suppress("UNUSED_PARAMETER")
    fun ensureMigrated(ctx: Context) {
        // no-op
    }

    internal fun parseHostsJson(raw: String?): List<RelayHost> {
        if (raw.isNullOrBlank()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    add(
                        RelayHost(
                            id = o.optString("id"),
                            name = o.optString("name", "Server"),
                            baseUrl = normalizeBaseUrl(o.optString("baseUrl")) ?: "",
                            apiToken = o.optString("apiToken").trim(),
                        )
                    )
                }
            }.filter { it.id.isNotBlank() && it.baseUrl.isNotBlank() }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun loadHosts(ctx: Context): List<RelayHost> {
        ensureMigrated(ctx)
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

    fun saveHosts(ctx: Context, hosts: List<RelayHost>) {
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
        val serialized = arr.toString()
        hostsCache = HostsCache(serialized, parseHostsJson(serialized))
        prefs(ctx).edit().putString(KEY_HOSTS, serialized).apply()
    }

    fun getActiveHostId(ctx: Context): String? {
        ensureMigrated(ctx)
        return prefs(ctx).getString(KEY_ACTIVE, null)
    }

    fun setActiveHostId(ctx: Context, id: String) {
        prefs(ctx).edit().putString(KEY_ACTIVE, id).apply()
    }

    fun getActiveHost(ctx: Context): RelayHost? {
        val hosts = loadHosts(ctx)
        if (hosts.isEmpty()) return null
        val active = getActiveHostId(ctx)
        val hit = hosts.firstOrNull { it.id == active } ?: hosts.first()
        if (hit.id != active) setActiveHostId(ctx, hit.id)
        return hit
    }

    fun getActiveBaseUrl(ctx: Context): String? {
        val hit = getActiveHost(ctx) ?: return null
        return normalizeBaseUrl(hit.baseUrl) ?: ""
    }

    fun getApiTokenForBase(ctx: Context, baseUrl: String): String {
        val normalized = normalizeBaseUrl(baseUrl) ?: return ""
        val active = getActiveHost(ctx)
        if (active != null && normalizeBaseUrl(active.baseUrl) == normalized) {
            return active.apiToken.trim()
        }
        return loadHosts(ctx)
            .firstOrNull { normalizeBaseUrl(it.baseUrl) == normalized }
            ?.apiToken
            ?.trim()
            .orEmpty()
    }

    fun upsert(ctx: Context, host: RelayHost) {
        val hosts = loadHosts(ctx).toMutableList()
        val idx = hosts.indexOfFirst { it.id == host.id }
        if (idx >= 0) hosts[idx] = host else hosts.add(host)
        saveHosts(ctx, hosts)
    }

    fun remove(ctx: Context, id: String) {
        val hosts = loadHosts(ctx).filterNot { it.id == id }
        saveHosts(ctx, hosts)
        val active = getActiveHostId(ctx)
        if (active == id) {
            val next = hosts.firstOrNull()
            if (next != null) setActiveHostId(ctx, next.id) else prefs(ctx).edit().remove(KEY_ACTIVE).apply()
        }
    }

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

    fun create(ctx: Context, name: String, baseUrl: String, apiToken: String = ""): RelayHost {
        val norm = normalizeBaseUrl(baseUrl) ?: ""
        val host = RelayHost(
            id = UUID.randomUUID().toString(),
            name = name.ifBlank { ctx.getString(R.string.default_server_name) },
            baseUrl = norm,
            apiToken = apiToken.trim(),
        )
        upsert(ctx, host)
        if (getActiveHostId(ctx).isNullOrBlank()) setActiveHostId(ctx, host.id)
        return host
    }
}
