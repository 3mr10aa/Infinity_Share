package app.continuum.share

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities

/**
 * بيقول لنا فيه شبكة محلية ولا لأ. مش مهم يكون فيها إنترنت:
 * واي فاي بدون إنترنت لسه بتنقل الملفات.
 */
object LinkGate {
    @Volatile
    private var link = false
    private var installed = false

    /** إشارة للتغيير: المحرك بيسجّل هنا عشان يعيد التنسيق فورًا. */
    @Volatile
    var onChange: (() -> Unit)? = null

    fun install(ctx: Context) {
        if (installed) return
        installed = true
        val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return
        link = compute(cm)
        runCatching {
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = update(cm)

                override fun onLost(network: Network) = update(cm)

                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) =
                    update(cm)
            })
        }
    }

    private fun update(cm: ConnectivityManager) {
        val next = compute(cm)
        if (next == link) return
        link = next
        runCatching { onChange?.invoke() }
    }

    private fun compute(cm: ConnectivityManager): Boolean {
        val n = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(n) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }

    fun hasLocalLink(): Boolean = link
}
