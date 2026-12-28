package com.tiagoventura.ndiaio

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File

/** Ciclo de vida da biblioteca NDI: configuração, bloqueio multicast e contagem de utilizadores. */
object Ndi {
    private lateinit var ctx: Context
    private var users = 0
    private var config: String? = null
    private var lock: WifiManager.MulticastLock? = null
    var error: String? = null; private set

    fun init(c: Context) { ctx = c }
    fun version() = runCatching { if (Native.load() == null) Native.version() else "?" }.getOrDefault("?")

    private fun json(s: Settings): String {
        val ndi = JSONObject()
        if (s.machine.isNotBlank()) ndi.put("machinename", s.machine.trim())
        ndi.put("networks", JSONObject().put("ips", s.ips.list()).put("discovery", s.discovery.list()))
        if (s.groups.isNotBlank()) ndi.put("groups", JSONObject().put("send", s.groups.list()).put("recv", s.groups.list()))
        if (s.vendorId.isNotBlank()) ndi.put("vendor", JSONObject().put("name", s.vendorName.trim()).put("id", s.vendorId.trim()))
        return JSONObject().put("ndi", ndi).toString()
    }

    /** As definições de rede só mudam quando nada está a usar o NDI. */
    @Synchronized fun acquire(): Boolean {
        val want = json(Store.now)
        if (users == 0 && want != config) {
            Native.load()?.let { error = it; Log.e("NDI-AIO", it); return false }
            if (config != null) Native.shutdown()
            config = null
            File(ctx.filesDir, "ndi-config.v1.json").writeText(want)
            if (!Native.init(ctx.filesDir.absolutePath)) { error = t("CPU não suportado pelo NDI", "CPU not supported by NDI"); return false }
            config = want
        }
        if (users++ == 0) {
            // O NDI usa mDNS: sem este bloqueio o Wi-Fi descarta os pacotes multicast.
            val w = ctx.getSystemService(Context.WIFI_SERVICE) as WifiManager
            lock = w.createMulticastLock("ndi-aio").apply { setReferenceCounted(false); runCatching { acquire() } }
        }
        return true
    }

    @Synchronized fun release() {
        if (--users == 0) { runCatching { lock?.release() }; lock = null }
    }
}

fun String.list() = split(',', ';', ' ', '\n').map { it.trim() }.filter { it.isNotEmpty() }.joinToString(",")

data class Source(val name: String, val url: String) {
    /** "PC (Câmara 1)" → PC / Câmara 1 */
    val machine get() = name.substringBefore(" (")
    val channel get() = name.substringAfter(" (", name).removeSuffix(")")
}

/** Procura fontes com o NDI e, em paralelo, com o serviço de descoberta do Android. */
object Finder {
    val sources = MutableStateFlow<List<Source>>(emptyList())
    val error = MutableStateFlow<String?>(null)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private lateinit var ctx: Context
    private val nsd by lazy { ctx.getSystemService(Context.NSD_SERVICE) as NsdManager }
    private val system = java.util.Collections.synchronizedMap(LinkedHashMap<String, String>())

    fun init(c: Context) { ctx = c }

    @Synchronized fun start() {
        if (job?.isActive == true) return
        val old = job
        job = scope.launch {
            old?.join()
            if (!Ndi.acquire()) { error.value = Ndi.error; return@launch }
            error.value = null
            val s = Store.now
            val h = Native.findCreate(s.groups.list(), s.ips.list())
            val listener = browse()
            try {
                while (isActive) {
                    val found = LinkedHashMap<String, String>()
                    if (h != 0L) String(Native.findList(h)).lineSequence().filter { it.isNotBlank() }.forEach {
                        found[it.substringBefore('\t')] = it.substringAfter('\t')
                    }
                    synchronized(system) { system.forEach { (n, u) -> if (n !in found) found[n] = u } }
                    sources.value = found.map { Source(it.key, it.value) }.sortedBy { it.name.lowercase() }
                    delay(700)
                }
            } finally {
                runCatching { nsd.stopServiceDiscovery(listener) }
                system.clear()
                if (h != 0L) Native.findDestroy(h)
                Ndi.release()
            }
        }
    }

    @Synchronized fun stop() { job?.cancel() }
    fun restart() { stop(); sources.value = emptyList(); start() }

    private fun browse(): NsdManager.DiscoveryListener {
        val queue = ArrayDeque<NsdServiceInfo>()
        var busy = false
        fun next() {
            val i = synchronized(queue) { if (busy) return; queue.removeFirstOrNull()?.also { busy = true } } ?: return
            // Antes do Android 14 só pode haver uma resolução de cada vez.
            @Suppress("DEPRECATION")
            runCatching {
                nsd.resolveService(i, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(s: NsdServiceInfo, e: Int) { synchronized(queue) { busy = false }; next() }
                    override fun onServiceResolved(s: NsdServiceInfo) {
                        s.host?.hostAddress?.let { a ->
                            val ip = a.substringBefore('%')
                            system[s.serviceName.unescape()] = (if (':' in ip) "[$ip]" else ip) + ":" + s.port
                        }
                        synchronized(queue) { busy = false }; next()
                    }
                })
            }.onFailure { synchronized(queue) { busy = false } }
        }
        val l = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(t: String, e: Int) {}
            override fun onStopDiscoveryFailed(t: String, e: Int) {}
            override fun onDiscoveryStarted(t: String) {}
            override fun onDiscoveryStopped(t: String) {}
            override fun onServiceFound(s: NsdServiceInfo) { synchronized(queue) { queue.add(s) }; next() }
            override fun onServiceLost(s: NsdServiceInfo) { system.remove(s.serviceName.unescape()) }
        }
        runCatching { nsd.discoverServices("_ndi._tcp", NsdManager.PROTOCOL_DNS_SD, l) }
        return l
    }

    /** O Android devolve por vezes o nome com sequências \032 */
    private fun String.unescape(): String {
        if ('\\' !in this) return this
        val out = java.io.ByteArrayOutputStream()
        var i = 0
        while (i < length) {
            if (this[i] == '\\' && i + 3 < length + 0 && substring(i + 1, i + 4).all { it.isDigit() }) {
                out.write(substring(i + 1, i + 4).toInt()); i += 4
            } else if (this[i] == '\\' && i + 1 < length) { out.write(this[i + 1].toString().toByteArray()); i += 2 }
            else { out.write(this[i].toString().toByteArray()); i++ }
        }
        return out.toString("UTF-8")
    }
}
