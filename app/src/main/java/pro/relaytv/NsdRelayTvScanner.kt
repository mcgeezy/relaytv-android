package pro.relaytv

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat

data class DiscoveredRelayTvServer(
    val name: String,
    val baseUrl: String,
    val path: String,
)

class NsdRelayTvScanner(context: Context) {
    private val appContext = context.applicationContext
    private val nsdManager = appContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val uiHandler = Handler(Looper.getMainLooper())

    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var timeoutRunnable: Runnable? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    private fun localizedContext(): Context = ContextCompat.getContextForLanguage(appContext)

    companion object {
        private const val SERVICE_TYPE = "_relaytv._tcp."
    }

    interface Callback {
        fun onUpdate(servers: List<DiscoveredRelayTvServer>)
        fun onFinished(servers: List<DiscoveredRelayTvServer>)
        fun onError(message: String)
    }

    fun scan(timeoutMs: Long = 8_000L, callback: Callback) {
        stop()

        val found = linkedMapOf<String, DiscoveredRelayTvServer>()
        val serviceNameToBase = mutableMapOf<String, String>()
        // Keep the in-flight entry in the queue so repeated announcements coalesce.
        val pendingResolves = linkedMapOf<String, NsdServiceInfo>()
        var resolveInFlight = false
        lateinit var listener: NsdManager.DiscoveryListener

        fun isActive() = discoveryListener === listener

        fun finish(error: String? = null) {
            if (!isActive()) return
            stop()
            if (error == null) callback.onFinished(found.values.toList()) else callback.onError(error)
        }

        fun upsertResolved(info: NsdServiceInfo) {
            val attributes = info.attributes
            val serviceTag = attributes?.get("service")?.toUtf8()?.lowercase()
            if (!serviceTag.isNullOrBlank() && serviceTag != "relaytv") return

            val ip = nsdHostAddress(info)
            if (ip.isBlank()) return
            val host = if (ip.contains(":")) "[$ip]" else ip
            val base = HostStore.normalizeBaseUrl("http://$host:${info.port}") ?: return
            val path = attributes?.get("path")?.toUtf8()?.ifBlank { "/ui" } ?: "/ui"
            val rawServiceName = info.serviceName.trim()
            val name = attributes?.get("name")?.toUtf8()?.takeIf { it.isNotBlank() }
                ?: rawServiceName.ifBlank { localizedContext().getString(R.string.app_name) }

            if (rawServiceName.isNotEmpty()) {
                serviceNameToBase[rawServiceName] = base
            }
            val server = DiscoveredRelayTvServer(name = name, baseUrl = base, path = path)
            // Keep existing rows in place as additional servers arrive.
            if (found.put(base, server) != server) callback.onUpdate(found.values.toList())
        }

        fun drainResolveQueue(retryCount: Int = 0) {
            if (!isActive() || resolveInFlight) return
            val next = pendingResolves.values.firstOrNull() ?: return
            val key = next.serviceName.trim()
            resolveInFlight = true
            resolveServiceCompat(next, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    uiHandler.post {
                        if (!isActive()) return@post
                        val retryDelay = when (errorCode) {
                            NsdManager.FAILURE_ALREADY_ACTIVE -> if (retryCount < 3) 50L else null
                            NsdManager.FAILURE_INTERNAL_ERROR, NsdManager.FAILURE_MAX_LIMIT ->
                                if (retryCount == 0) 200L else null
                            else -> null
                        }
                        if (retryDelay != null && pendingResolves[key] === next) {
                            uiHandler.postDelayed({
                                resolveInFlight = false
                                drainResolveQueue(if (pendingResolves[key] === next) retryCount + 1 else 0)
                            }, retryDelay)
                            return@post
                        }
                        resolveInFlight = false
                        if (pendingResolves[key] === next) pendingResolves.remove(key)
                        drainResolveQueue()
                    }
                }

                override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                    uiHandler.post {
                        if (!isActive()) return@post
                        resolveInFlight = false
                        // A lost service may have been re-announced during resolution.
                        if (pendingResolves[key] === next) {
                            pendingResolves.remove(key)
                            upsertResolved(serviceInfo)
                        }
                        drainResolveQueue()
                    }
                }
            })
        }

        listener = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                uiHandler.post { finish(localizedContext().getString(R.string.discovery_start_failed_code, errorCode)) }
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                uiHandler.post { finish(localizedContext().getString(R.string.discovery_stop_failed_code, errorCode)) }
            }

            override fun onDiscoveryStarted(serviceType: String) = Unit

            override fun onDiscoveryStopped(serviceType: String) {
                uiHandler.post { finish() }
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (!serviceInfo.serviceType.orEmpty().trimEnd('.').equals(SERVICE_TYPE.trimEnd('.'), ignoreCase = true)) return
                uiHandler.post {
                    if (!isActive()) return@post
                    val name = serviceInfo.serviceName.trim()
                    if (pendingResolves.putIfAbsent(name, serviceInfo) == null) drainResolveQueue()
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                uiHandler.post {
                    if (!isActive()) return@post
                    val rawServiceName = serviceInfo.serviceName.trim()
                    pendingResolves.remove(rawServiceName)
                    val mappedBase = serviceNameToBase.remove(rawServiceName)
                    val fallbackBase = nsdHostAddress(serviceInfo)
                        .takeIf { it.isNotBlank() && serviceInfo.port > 0 }
                        ?.let { ip ->
                            val host = if (ip.contains(":")) "[$ip]" else ip
                            HostStore.normalizeBaseUrl("http://$host:${serviceInfo.port}")
                        }
                    val base = mappedBase ?: fallbackBase ?: return@post
                    if (found.remove(base) != null) {
                        callback.onUpdate(found.values.toList())
                    }
                }
            }
        }

        discoveryListener = listener
        acquireMulticastLock()
        val started = runCatching {
            nsdManager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        }.isSuccess
        if (!started) {
            finish(localizedContext().getString(R.string.discovery_unable_to_start))
            return
        }

        // A name can arrive just before the deadline, while its address is still resolving.
        val deadline = Runnable {
            if (pendingResolves.isEmpty()) {
                finish()
            } else {
                timeoutRunnable = Runnable { finish() }.also { uiHandler.postDelayed(it, 1_500L) }
            }
        }
        timeoutRunnable = deadline
        uiHandler.postDelayed(deadline, timeoutMs)
    }

    fun stop() {
        timeoutRunnable?.let { uiHandler.removeCallbacks(it) }
        timeoutRunnable = null

        discoveryListener?.let { listener ->
            runCatching { nsdManager.stopServiceDiscovery(listener) }
        }
        discoveryListener = null
        releaseMulticastLock()
    }

    private fun acquireMulticastLock() {
        if (multicastLock?.isHeld == true) return
        val wifi = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
        multicastLock = wifi.createMulticastLock("relaytv-mdns-scan").apply {
            setReferenceCounted(false)
            runCatching { acquire() }
        }
    }

    private fun releaseMulticastLock() {
        val lock = multicastLock ?: return
        runCatching {
            if (lock.isHeld) lock.release()
        }
        multicastLock = null
    }

    @Suppress("DEPRECATION")
    private fun resolveServiceCompat(serviceInfo: NsdServiceInfo, listener: NsdManager.ResolveListener) {
        nsdManager.resolveService(serviceInfo, listener)
    }

    @Suppress("DEPRECATION")
    private fun nsdHostAddress(serviceInfo: NsdServiceInfo): String =
        (serviceInfo.host?.hostAddress ?: "").trim().substringBefore('%')
}

private fun ByteArray.toUtf8(): String = toString(Charsets.UTF_8).trim()
