package pro.relaytv

import okhttp3.Call

/** Main-thread ownership of the remote page and its one outstanding health check. */
internal class RemoteNavigation {
    var host: RelayHost? = null
        private set
    var generation = 0L
        private set
    var failures = 0
        private set
    var pickerRequired = true
        private set
    private var probe: Call? = null

    fun navigate(target: RelayHost?) {
        generation++
        probe?.cancel()
        probe = null
        host = target
        failures = 0
        pickerRequired = target == null
    }

    fun ownsPage(owner: Long, url: String?): Boolean =
        owner == generation && WebBridgePolicy.isTrustedBridgeOrigin(host?.baseUrl, url)

    fun beginProbe(): Call? {
        val target = host ?: return null
        if (pickerRequired || probe != null) return null
        return Net.client.newCall(Net.get("${target.baseUrl}/health")).also { probe = it }
    }

    fun complete(call: Call, healthy: Boolean, requirePickerOnFailure: Boolean): Boolean {
        // OkHttp also cancels on timeout. Only superseded calls lose ownership.
        if (probe !== call) return false
        probe = null
        failures = if (healthy) 0 else failures + 1
        pickerRequired = !healthy && requirePickerOnFailure
        return true
    }
}

// Keep observing playback while the remote is visible, before the service's five-minute
// idle timeout. Starting on each heartbeat would continually reset polling backoff.
internal fun shouldRefreshMediaService(recovered: Boolean, elapsedSinceStartMs: Long): Boolean =
    recovered || elapsedSinceStartMs >= 4 * 60_000L
