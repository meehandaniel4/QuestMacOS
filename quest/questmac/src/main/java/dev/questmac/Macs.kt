package dev.questmac

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import dev.questmac.core.ClientHandshake
import dev.questmac.core.Identity
import dev.questmac.core.SecretStore
import java.net.InetSocketAddress
import java.util.UUID
import org.json.JSONObject

data class FoundMac(val id: String, val name: String, val address: InetSocketAddress)

/** Paired Macs, in storage only this app can read. */
class MacStore(context: Context) : SecretStore {
    private val prefs = context.getSharedPreferences("macs", Context.MODE_PRIVATE)

    val me: Identity = Identity(
        prefs.getString("me", null) ?: UUID.randomUUID().toString().also { prefs.edit().putString("me", it).apply() },
        "Quest (${Build.MODEL})",
    )
    var last: String?
        get() = prefs.getString("last", null)
        set(v) { prefs.edit().putString("last", v).apply() }

    private fun entry(id: String) = prefs.getString("mac.$id", null)?.let(::JSONObject)
    override fun secret(macId: String): ByteArray? = entry(macId)?.optString("secret")?.takeIf { it.isNotEmpty() }?.let(ClientHandshake::unb64)
    override fun save(macId: String, name: String, secret: ByteArray) {
        val j = (entry(macId) ?: JSONObject()).put("name", name).put("secret", ClientHandshake.b64(secret))
        prefs.edit().putString("mac.$macId", j.toString()).commit()
    }
    fun remember(id: String, a: InetSocketAddress) {
        val j = (entry(id) ?: return).put("host", a.address?.hostAddress ?: a.hostString).put("port", a.port)
        prefs.edit().putString("mac.$id", j.toString()).apply()
    }
    fun saved(id: String): FoundMac? = entry(id)?.takeIf { it.has("host") }?.let { FoundMac(id, it.optString("name", "Mac"), InetSocketAddress(it.getString("host"), it.getInt("port"))) }
    /** The saved Mac at this address, or one with an unknown id. */
    fun at(host: String, port: Int = 47820): FoundMac =
        prefs.all.keys.filter { it.startsWith("mac.") }.firstNotNullOfOrNull { k -> saved(k.removePrefix("mac."))?.takeIf { it.address.hostString == host } }
            ?: FoundMac("", host, InetSocketAddress(host, port))
    fun forget(id: String) { prefs.edit().remove("mac.$id").apply(); if (last == id) last = null }
}

/** Finds Macs running QuestMac on this network. Callbacks arrive on the main thread. */
class Discovery(context: Context, private val changed: (List<FoundMac>) -> Unit) {
    private val nsd = context.getSystemService(NsdManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val found = LinkedHashMap<String, FoundMac>()
    private val toResolve = ArrayDeque<NsdServiceInfo>()
    private var resolving = false
    private var listener: NsdManager.DiscoveryListener? = null

    fun start() {
        if (listener != null) return
        found.clear()
        val l = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(type: String) {}
            override fun onDiscoveryStopped(type: String) {}
            override fun onStartDiscoveryFailed(type: String, code: Int) { main.postDelayed({ if (listener === this) { listener = null; start() } }, 3000) }
            override fun onStopDiscoveryFailed(type: String, code: Int) {}
            override fun onServiceFound(s: NsdServiceInfo) { main.post { toResolve += s; resolveNext() } }
            override fun onServiceLost(s: NsdServiceInfo) { main.post { if (found.remove(s.serviceName) != null) changed(found.values.toList()) } }
        }
        listener = l
        nsd.discoverServices("_questmac._tcp", NsdManager.PROTOCOL_DNS_SD, l)
    }

    fun stop() {
        listener?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        listener = null
    }

    /** Android resolves one service at a time. */
    @Suppress("DEPRECATION")
    private fun resolveNext() {
        if (resolving) return
        val s = toResolve.removeFirstOrNull() ?: return
        resolving = true
        nsd.resolveService(s, object : NsdManager.ResolveListener {
            override fun onResolveFailed(i: NsdServiceInfo, code: Int) { main.post { resolving = false; resolveNext() } }
            override fun onServiceResolved(i: NsdServiceInfo) {
                main.post {
                    resolving = false
                    val id = i.attributes["id"]?.let { String(it) }
                    if (id != null && i.host != null) { found[i.serviceName] = FoundMac(id, i.serviceName, InetSocketAddress(i.host, i.port)); changed(found.values.toList()) }
                    resolveNext()
                }
            }
        })
    }
}
