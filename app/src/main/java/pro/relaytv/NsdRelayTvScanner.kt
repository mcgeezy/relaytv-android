package pro.relaytv

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat

data class DiscoveredRelayTvServer(
    val name: String,
    val baseUrl: String,
    val path: String,
)

/** An endpoint stays visible until the last service advertising it disappears. */
internal class ResolvedServices {
    private val byName = linkedMapOf<String, DiscoveredRelayTvServer>()

    fun update(name: String, server: DiscoveredRelayTvServer): Boolean =
        byName.put(name, server) != server

    fun remove(name: String): Boolean = byName.remove(name) != null

    fun snapshot() = byName.values.distinctBy { it.baseUrl }
}

class NsdRelayTvScanner(context: Context) {
    private val appContext = context.applicationContext
    private val nsdManager = appContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val uiHandler = Handler(Looper.getMainLooper())

    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var currentResolve: NsdManager.ResolveListener? = null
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

        val found = ResolvedServices()
        // Keep the in-flight entry in the queue so repeated announcements coalesce.
        val pendingResolves = linkedMapOf<String, NsdServiceInfo>()
        var resolveInFlight = false
        lateinit var listener: NsdManager.DiscoveryListener

        fun isActive() = discoveryListener === listener

        fun finish(error: String? = null) {
            if (!isActive()) return
            stop()
            if (error == null) callback.onFinished(found.snapshot()) else callback.onError(error)
        }

        fun upsertResolved(key: String, info: NsdServiceInfo) {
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

            val server = DiscoveredRelayTvServer(name = name, baseUrl = base, path = path)
            // Keep existing rows in place as additional servers arrive.
            if (found.update(key, server)) callback.onUpdate(found.snapshot())
        }

        fun drainResolveQueue(retryCount: Int = 0) {
            if (!isActive() || resolveInFlight) return
            val next = pendingResolves.values.firstOrNull() ?: return
            val key = next.serviceName.trim()
            resolveInFlight = true
            val resolve = object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    uiHandler.post {
                        if (!isActive()) return@post
                        currentResolve = null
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
                        currentResolve = null
                        // A lost service may have been re-announced during resolution.
                        if (pendingResolves[key] === next) {
                            pendingResolves.remove(key)
                            upsertResolved(key, serviceInfo)
                        }
                        drainResolveQueue()
                    }
                }
            }
            currentResolve = resolve
            try {
                resolveServiceCompat(next, resolve)
            } catch (_: RuntimeException) {
                resolve.onResolveFailed(next, NsdManager.FAILURE_INTERNAL_ERROR)
            }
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
                    if (found.remove(rawServiceName)) {
                        callback.onUpdate(found.snapshot())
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

        if (Build.VERSION.SDK_INT >= 34) {
            currentResolve?.let { runCatching { nsdManager.stopServiceResolution(it) } }
        }
        currentResolve = null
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
