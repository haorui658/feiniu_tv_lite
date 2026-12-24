package ink.sunrui.feiniutv.modules.server

import android.content.Context
import android.net.wifi.WifiManager
import android.util.Log
import ink.sunrui.feiniutv.store.ServerStore
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.InterfaceAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.URL
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 局域网发现（三段式，参考聚映 MediaNest 的 DefaultDiscoveryService）：
 *
 *  A. 种子探测：已配置地址 + 历史发现记录 + 各网段网关（.1），优先并发验证；
 *  B. 广播发现：UDP 广播（FNTV-DISCOVER-1 → 5666~5668）+ SSDP M-SEARCH，收集主动应答的 IP；
 *  C. 网段扫描：本机所在 /24 逐 IP 做短连接探测，端口通了再用 HTTP 握手确认是飞牛影视。
 *
 * 握手确认口径与聚映一致（命中即停）：
 *   1) 根路径自动跳转到 /v（飞牛影视入口）；
 *   2) 或 /v/ 可直接访问且页面含「飞牛影视」/「/v/assets/」（反代部署）。
 *
 * 三段结束后由 [ScanDeviceActivity] 再用 mDNS（_trim_media._tcp）补充搜索。
 * 全部为本地局域网通信，不访问任何第三方服务器。
 */
class LanDiscovery(
    context: Context,
    private val listener: Listener
) {

    interface Listener {
        fun onStage(stage: Stage, detail: String)
        fun onFound(entry: ServerEntry, via: String)
        fun onFinished(foundCount: Int)
    }

    enum class Stage { SEED, BROADCAST, SWEEP, DONE }

    private val appContext = context.applicationContext
    private val cancelled = AtomicBoolean(false)
    @Volatile
    private var pool: ExecutorService? = null
    @Volatile
    private var multicastLock: WifiManager.MulticastLock? = null
    private val seen = Collections.synchronizedSet(HashSet<String>())
    private val foundHosts = Collections.synchronizedSet(HashSet<String>())

    fun start() {
        Thread({ runDiscovery() }, "fntv-lan-discovery").start()
    }

    fun cancel() {
        cancelled.set(true)
        try {
            pool?.shutdownNow()
        } catch (_: Throwable) {
        }
        releaseMulticastLock()
    }

    private fun isCancelled(): Boolean = cancelled.get()

    private fun runDiscovery() {
        val executor = Executors.newFixedThreadPool(THREADS)
        pool = executor
        try {
            acquireMulticastLock()
            val locals = localIpv4Addresses()
            Log.i(TAG, "local IPv4: $locals")

            // ---- A. 种子 ----
            listener.onStage(Stage.SEED, "")
            val seeds = ArrayList<String>()
            ServerStore.getHost().orEmpty().trim().let { if (it.isNotEmpty()) seeds.add(it) }
            seeds.addAll(ServerStore.getKnownHosts())
            for (ip in locals) seeds.add(gatewayOf(ip))
            val seedTargets = dedupe(seeds).filter { it != "0.0.0.0" && !locals.contains(it) }
            submitHosts(executor, seedTargets, SEED_PORTS, "SEED", 12)
            if (isCancelled()) {
                finish()
                return
            }

            // ---- B. UDP 广播 + SSDP ----
            listener.onStage(Stage.BROADCAST, "")
            val broadcastHits = ArrayList<String>()
            udpProbe(locals, broadcastHits)
            ssdpProbe(broadcastHits)
            val udpTargets = dedupe(broadcastHits).filter { !locals.contains(it) }
            if (udpTargets.isNotEmpty()) {
                Log.i(TAG, "broadcast/ssdp hits: $udpTargets")
                submitHosts(executor, udpTargets, SEED_PORTS, "UDP", 8)
            }
            if (isCancelled()) {
                finish()
                return
            }

            // ---- C. /24 网段扫描 ----
            val sweep = ArrayList<String>()
            var count = 0
            for (ip in locals) {
                if (count >= 2) break
                sweep.addAll(hosts24(ip))
                count++
            }
            val sweepTargets = dedupe(sweep).filter { !locals.contains(it) }
            listener.onStage(Stage.SWEEP, sweepTargets.size.toString())
            Log.i(TAG, "sweeping ${sweepTargets.size} addresses on ports ${SWEEP_PORTS.joinToString()}")
            submitHosts(executor, sweepTargets, SWEEP_PORTS, "SWEEP", 35)

            finish()
        } catch (t: Throwable) {
            Log.w(TAG, "discovery failed", t)
            finish()
        } finally {
            try {
                executor.shutdown()
            } catch (_: Throwable) {
            }
            releaseMulticastLock()
        }
    }

    private fun finish() {
        if (isCancelled()) return
        listener.onStage(Stage.DONE, foundHosts.size.toString())
        listener.onFinished(foundHosts.size)
    }

    private fun submitHosts(
        executor: ExecutorService,
        hosts: List<String>,
        ports: IntArray,
        method: String,
        timeoutSec: Int
    ): CountDownLatch {
        val latch = CountDownLatch(hosts.size)
        for (host in hosts) {
            try {
                executor.execute {
                    try {
                        if (isCancelled()) return@execute
                        for (port in ports) {
                            if (isCancelled()) return@execute
                            if (!portOpen(host, port)) continue
                            val key = "$host:$port"
                            if (!seen.add(key)) continue
                            val started = System.currentTimeMillis()
                            if (!isFnosServer(host, port)) continue
                            val latency = System.currentTimeMillis() - started
                            val entry = ServerEntry(
                                displayName = "飞牛 NAS · $host",
                                host = host,
                                port = port
                            )
                            foundHosts.add(host)
                            ServerStore.rememberHost(host)
                            Log.i(TAG, "found via $method: ${entry.address} (${latency}ms)")
                            listener.onFound(entry, method)
                            break
                        }
                    } catch (t: Throwable) {
                        Log.d(TAG, "probe $host failed: ${t.javaClass.simpleName}")
                    } finally {
                        latch.countDown()
                    }
                }
            } catch (_: Throwable) {
                latch.countDown()
            }
        }
        try {
            latch.await(timeoutSec.toLong(), TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
        }
        return latch
    }

    /** 短连接探测端口是否开放 */
    private fun portOpen(host: String, port: Int): Boolean {
        val socket = Socket()
        return try {
            socket.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
            true
        } catch (_: Throwable) {
            false
        } finally {
            try {
                socket.close()
            } catch (_: Throwable) {
            }
        }
    }

    /** HTTP 握手确认是否为飞牛影视（根路径跳 /v 或 /v/ 为飞牛影视前端） */
    private fun isFnosServer(host: String, port: Int): Boolean {
        val base = "http://$host:$port"
        if (redirectsToV(base)) return true
        if (servesFnosVPage(base)) return true
        return false
    }

    private fun redirectsToV(baseUrl: String): Boolean {
        var conn: HttpURLConnection? = null
        return try {
            val root = if (baseUrl.endsWith("/")) baseUrl else "$baseUrl/"
            conn = URL(root).openConnection() as HttpURLConnection
            conn.requestMethod = "GET"
            conn.connectTimeout = 1500
            conn.readTimeout = 1500
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("User-Agent", USER_AGENT)
            conn.setRequestProperty("Accept-Encoding", "identity")
            conn.setRequestProperty("Connection", "close")
            val status = conn.responseCode
            if (status < 200 || status >= 400) return false
            val path = conn.url?.path ?: ""
            path == "/v" || path.startsWith("/v/")
        } catch (_: Throwable) {
            false
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Throwable) {
            }
        }
    }

    private fun servesFnosVPage(baseUrl: String): Boolean {
        var conn: HttpURLConnection? = null
        return try {
            conn = URL("$baseUrl/v/").openConnection() as HttpURLConnection
            conn.requestMethod = "GET"
            conn.connectTimeout = 1500
            conn.readTimeout = 2000
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("User-Agent", USER_AGENT)
            conn.setRequestProperty("Accept-Encoding", "identity")
            conn.setRequestProperty("Connection", "close")
            val status = conn.responseCode
            if (status < 200 || status >= 400) return false
            val stream = conn.inputStream ?: return false
            val body = stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            body.contains("飞牛影视") || body.contains("/v/assets/")
        } catch (_: Throwable) {
            false
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Throwable) {
            }
        }
    }

    /** UDP 广播探测：多发几个端口，收集任何主动应答的 IP */
    private fun udpProbe(locals: List<String>, hits: MutableList<String>) {
        var socket: DatagramSocket? = null
        try {
            socket = DatagramSocket()
            socket.soTimeout = 400
            socket.broadcast = true
            val payload = "FNTV-DISCOVER-1".toByteArray(Charsets.UTF_8)
            val targets = ArrayList<String>()
            targets.add("255.255.255.255")
            for (ip in locals) targets.add(broadcast24(ip))
            for (target in dedupe(targets)) {
                val addr = try {
                    InetAddress.getByName(target)
                } catch (_: Throwable) {
                    continue
                }
                for (port in 5666..5668) {
                    try {
                        socket.send(DatagramPacket(payload, payload.size, addr, port))
                    } catch (_: Throwable) {
                    }
                }
            }
            val deadline = System.currentTimeMillis() + 900
            while (System.currentTimeMillis() < deadline && !isCancelled()) {
                try {
                    val buf = ByteArray(512)
                    val packet = DatagramPacket(buf, buf.size)
                    socket.receive(packet)
                    val ip = packet.address?.hostAddress
                    if (!ip.isNullOrEmpty() && !hits.contains(ip)) hits.add(ip)
                } catch (_: java.net.SocketTimeoutException) {
                    // 继续等到 deadline
                } catch (_: Throwable) {
                    break
                }
            }
        } catch (t: Throwable) {
            Log.d(TAG, "UDP probe unavailable: ${t.javaClass.simpleName}")
        } finally {
            try {
                socket?.close()
            } catch (_: Throwable) {
            }
        }
    }

    /** SSDP M-SEARCH：很多 NAS / 路由会应答，至少能拿到 IP */
    private fun ssdpProbe(hits: MutableList<String>) {
        var socket: DatagramSocket? = null
        try {
            socket = DatagramSocket()
            socket.soTimeout = 300
            val msg = "M-SEARCH * HTTP/1.1\r\n" +
                "HOST: 239.255.255.250:1900\r\n" +
                "MAN: \"ssdp:discover\"\r\n" +
                "MX: 1\r\n" +
                "ST: ssdp:all\r\n\r\n"
            val payload = msg.toByteArray(Charsets.UTF_8)
            val group = InetAddress.getByName("239.255.255.250")
            try {
                socket.send(DatagramPacket(payload, payload.size, group, 1900))
            } catch (_: Throwable) {
            }
            val deadline = System.currentTimeMillis() + 1000
            while (System.currentTimeMillis() < deadline && !isCancelled()) {
                try {
                    val buf = ByteArray(1024)
                    val packet = DatagramPacket(buf, buf.size)
                    socket.receive(packet)
                    val ip = packet.address?.hostAddress
                    if (!ip.isNullOrEmpty() && !hits.contains(ip)) hits.add(ip)
                } catch (_: java.net.SocketTimeoutException) {
                    // 无应答是常态，继续等到 deadline
                } catch (_: Throwable) {
                    break
                }
            }
        } catch (_: Throwable) {
            // SSDP 无应答/不可用均不算错误
        } finally {
            try {
                socket?.close()
            } catch (_: Throwable) {
            }
        }
    }

    // ====================== 网络地址工具 ======================

    private fun localIpv4Addresses(): List<String> {
        val out = ArrayList<String>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            if (interfaces != null) {
                for (ni in interfaces) {
                    try {
                        if (!ni.isUp || ni.isLoopback) continue
                        val name = ni.name?.lowercase().orEmpty()
                        if (name.startsWith("docker") || name.startsWith("veth") ||
                            name.startsWith("tun") || name.startsWith("tap")) continue
                        val addrs: List<InterfaceAddress> = ni.interfaceAddresses ?: continue
                        for (ia in addrs) {
                            val a = ia.address
                            if (a is Inet4Address && !a.isLoopbackAddress) {
                                val ip = a.hostAddress ?: continue
                                if (isLan(ip) && !out.contains(ip)) out.add(ip)
                            }
                        }
                    } catch (_: Throwable) {
                    }
                }
            }
        } catch (t: Throwable) {
            Log.d(TAG, "enumerate interfaces failed: ${t.javaClass.simpleName}")
        }
        if (out.isEmpty()) {
            try {
                val wm = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                val ipInt = wm?.connectionInfo?.ipAddress ?: 0
                if (ipInt != 0) {
                    val ip = (ipInt and 0xff).toString() + "." +
                        ((ipInt shr 8) and 0xff) + "." +
                        ((ipInt shr 16) and 0xff) + "." +
                        ((ipInt shr 24) and 0xff)
                    if (isLan(ip)) out.add(ip)
                }
            } catch (_: Throwable) {
            }
        }
        return out
    }

    private fun acquireMulticastLock() {
        try {
            val wm = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
            val lock = wm.createMulticastLock("fntv-lan-discovery")
            lock.setReferenceCounted(true)
            lock.acquire()
            multicastLock = lock
        } catch (t: Throwable) {
            Log.d(TAG, "multicast lock unavailable: ${t.javaClass.simpleName}")
        }
    }

    private fun releaseMulticastLock() {
        try {
            multicastLock?.release()
        } catch (_: Throwable) {
        }
        multicastLock = null
    }

    private fun isLan(ip: String): Boolean =
        ip.startsWith("192.168.") || ip.startsWith("10.") ||
            ip.startsWith("172.16.") || ip.startsWith("172.17.") ||
            ip.startsWith("172.18.") || ip.startsWith("172.19.") ||
            ip.startsWith("172.2") || ip.startsWith("172.30.") ||
            ip.startsWith("172.31.") || ip.startsWith("169.254.")

    private fun ipToLong(ip: String): Long {
        val parts = ip.split('.')
        if (parts.size != 4) return -1
        var result = 0L
        for (p in parts) {
            val v = p.toIntOrNull() ?: return -1
            if (v < 0 || v > 255) return -1
            result = (result shl 8) or v.toLong()
        }
        return result
    }

    private fun longToIp(v: Long): String =
        ((v shr 24) and 0xff).toString() + "." +
            ((v shr 16) and 0xff) + "." +
            ((v shr 8) and 0xff) + "." +
            (v and 0xff)

    private fun hosts24(ip: String): List<String> {
        val value = ipToLong(ip)
        if (value < 0) return emptyList()
        val base = value and 0xffffff00L
        val out = ArrayList<String>(254)
        for (host in 1..254) out.add(longToIp(base + host))
        return out
    }

    private fun broadcast24(ip: String): String {
        val value = ipToLong(ip)
        if (value < 0) return "255.255.255.255"
        return longToIp((value and 0xffffff00L) or 0xffL)
    }

    private fun gatewayOf(ip: String): String {
        val value = ipToLong(ip)
        if (value < 0) return ""
        return longToIp((value and 0xffffff00L) + 1L)
    }

    private fun dedupe(input: List<String>): List<String> {
        val out = ArrayList<String>()
        for (s in input) {
            if (s.isNotBlank() && !out.contains(s)) out.add(s)
        }
        return out
    }

    companion object {
        private const val TAG = "LanDiscovery"
        private const val THREADS = 16
        private const val CONNECT_TIMEOUT_MS = 350
        private const val USER_AGENT = "FeiniuTVLite/1.0"

        // 飞牛常见端口：5666（NAS Web，/v 为影视入口）；8005 / 8096 兼容其他部署
        private val SWEEP_PORTS = intArrayOf(5666, 8005, 8096)
        private val SEED_PORTS = intArrayOf(5666, 8005, 8096, 80, 8080)
    }
}