package ink.sunrui.feiniutv.modules.server

import android.content.Context
import android.content.Intent
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import ink.sunrui.feiniutv.R
import ink.sunrui.feiniutv.databinding.ActivityScanDeviceBinding
import ink.sunrui.feiniutv.modules.login.LoginActivity
import ink.sunrui.feiniutv.store.ServerStore
import java.util.ArrayDeque

/**
 * 扫描 NAS 设备（两段式）：
 *
 *  1. 先按「聚映 MediaNest」的方式做局域网发现（见 [LanDiscovery]）：
 *     种子探测 → UDP 广播 / SSDP → 本机 /24 网段扫描 + HTTP 握手确认是飞牛影视；
 *  2. 局域网扫描结束后，再用 Android NsdManager 监听 mDNS `_trim_media._tcp` 补充发现。
 *     - NsdManager.resolveService 同一时刻只允许一个请求，这里做了串行队列 + 超时兜底，
 *       避免同时发现多台设备时解析互相打架导致「有时获取不到」。
 *
 * 发现的设备实时塞进列表，OK 选中 → 写入 ServerStore → 跳 LoginActivity。
 * 严守约束：所有发现走本地局域网 / mDNS，**不访问任何第三方服务器**。
 */
class ScanDeviceActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "ScanDeviceActivity"
        private const val SERVICE_TYPE = "_trim_media._tcp"
        private const val MDNS_TIMEOUT_MS = 10_000L
        private const val RESOLVE_TIMEOUT_MS = 4_000L
    }

    private lateinit var binding: ActivityScanDeviceBinding
    private lateinit var adapter: ServerListAdapter
    private val mainHandler = Handler(Looper.getMainLooper())

    private var nsdManager: NsdManager? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var discoveryActive = false
    private var mdnsRunning = false
    private var mdnsTimeout: Runnable? = null
    private var mdnsMulticastLock: WifiManager.MulticastLock? = null

    private var lanDiscovery: LanDiscovery? = null
    private var scanGeneration = 0

    // NsdManager.resolveService 串行解析队列
    private val resolveQueue = ArrayDeque<NsdServiceInfo>()
    private var resolving = false
    private var resolveTimeoutRunnable: Runnable? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityScanDeviceBinding.inflate(layoutInflater)
        setContentView(binding.root)

        adapter = ServerListAdapter { entry ->
            ServerStore.save(entry.host, entry.port, entry.displayName)
            goToLogin()
        }
        binding.serverList.apply {
            layoutManager = LinearLayoutManager(this@ScanDeviceActivity)
            adapter = this@ScanDeviceActivity.adapter
        }

        binding.manualButton.setOnClickListener {
            startActivity(Intent(this, AddDeviceActivity::class.java))
        }
        binding.rescanButton.setOnClickListener { restartDiscovery() }

        nsdManager = getSystemService(Context.NSD_SERVICE) as? NsdManager
        startScan()
    }

    override fun onResume() {
        super.onResume()
        // 用户从 AddDeviceActivity 返回若已存了配置，直接进 Login
        if (ServerStore.isConfigured() && !isStateValidForLoginRouting()) {
            goToLogin()
        }
    }

    private fun isStateValidForLoginRouting(): Boolean {
        // 防御：onCreate 完成前别误跳
        return !this::binding.isInitialized
    }

    // ======================== 扫描总入口 ========================

    private fun startScan() {
        scanGeneration++
        val generation = scanGeneration

        adapter.clear()
        updateEmptyHint()
        binding.scanProgress.visibility = View.VISIBLE
        binding.subtitleText.text = getString(R.string.scan_subtitle)

        stopMdns()
        lanDiscovery?.cancel()

        val discovery = LanDiscovery(this, object : LanDiscovery.Listener {
            override fun onStage(stage: LanDiscovery.Stage, detail: String) {
                mainHandler.post {
                    if (generation != scanGeneration) return@post
                    when (stage) {
                        LanDiscovery.Stage.SEED ->
                            binding.subtitleText.text = getString(R.string.scan_stage_seed)
                        LanDiscovery.Stage.BROADCAST ->
                            binding.subtitleText.text = getString(R.string.scan_stage_broadcast)
                        LanDiscovery.Stage.SWEEP -> {
                            val n = detail.toIntOrNull() ?: 0
                            binding.subtitleText.text = getString(R.string.scan_stage_sweep, n)
                        }
                        LanDiscovery.Stage.DONE -> {
                            // 交给 onFinished 继续 mDNS 阶段
                        }
                    }
                }
            }

            override fun onFound(entry: ServerEntry, via: String) {
                mainHandler.post {
                    if (generation != scanGeneration) return@post
                    Log.i(TAG, "LAN found via $via: ${entry.address}")
                    adapter.upsert(entry)
                    updateEmptyHint()
                }
            }

            override fun onFinished(foundCount: Int) {
                mainHandler.post {
                    if (generation != scanGeneration) return@post
                    Log.i(TAG, "LAN discovery finished, found=$foundCount, starting mDNS")
                    startMdns(generation)
                }
            }
        })
        lanDiscovery = discovery
        discovery.start()
    }

    private fun restartDiscovery() {
        stopMdns()
        lanDiscovery?.cancel()
        lanDiscovery = null
        startScan()
    }

    // ======================== mDNS 阶段 ========================

    private fun startMdns(generation: Int) {
        val mgr = nsdManager
        if (mgr == null) {
            finalizeScan(generation)
            return
        }
        binding.subtitleText.text = getString(R.string.scan_stage_mdns)
        acquireMdnsLock()
        mdnsRunning = true
        resolveQueue.clear()
        resolving = false

        val listener = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {
                Log.w(TAG, "onStartDiscoveryFailed code=$errorCode")
                mainHandler.post {
                    if (generation != scanGeneration) return@post
                    stopMdns()
                    finalizeScan(generation)
                }
            }

            override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) {
                Log.w(TAG, "onStopDiscoveryFailed code=$errorCode")
            }

            override fun onDiscoveryStarted(serviceType: String?) {
                Log.i(TAG, "mDNS discovery started for $serviceType")
                discoveryActive = true
            }

            override fun onDiscoveryStopped(serviceType: String?) {
                Log.i(TAG, "mDNS discovery stopped for $serviceType")
                discoveryActive = false
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                Log.i(TAG, "mDNS service found: ${serviceInfo.serviceName} type=${serviceInfo.serviceType}")
                mainHandler.post { enqueueResolve(serviceInfo, generation) }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo?) {
                // 不移除 UI 项，避免发现-丢失-再发现的闪烁
            }
        }
        discoveryListener = listener
        try {
            mgr.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) {
            Log.e(TAG, "discoverServices threw", e)
            stopMdns()
            finalizeScan(generation)
            return
        }

        val timeout = Runnable {
            if (generation != scanGeneration) return@Runnable
            Log.i(TAG, "mDNS phase timeout")
            stopMdns()
            finalizeScan(generation)
        }
        mdnsTimeout = timeout
        mainHandler.postDelayed(timeout, MDNS_TIMEOUT_MS)
    }

    private fun enqueueResolve(info: NsdServiceInfo, generation: Int) {
        if (generation != scanGeneration || !mdnsRunning) return
        resolveQueue.addLast(info)
        pumpResolve(generation)
    }

    private fun pumpResolve(generation: Int) {
        if (!mdnsRunning || resolving) return
        val info = resolveQueue.pollFirst() ?: return
        val mgr = nsdManager ?: return
        resolving = true

        val timeout = Runnable {
            if (generation != scanGeneration) return@Runnable
            Log.w(TAG, "mDNS resolve timeout: ${info.serviceName}")
            resolving = false
            pumpResolve(generation)
        }
        resolveTimeoutRunnable = timeout
        mainHandler.postDelayed(timeout, RESOLVE_TIMEOUT_MS)

        try {
            mgr.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) {
                    Log.w(TAG, "mDNS resolve failed code=$errorCode name=${serviceInfo?.serviceName}")
                    mainHandler.post {
                        if (generation != scanGeneration) return@post
                        clearResolveTimeout()
                        resolving = false
                        pumpResolve(generation)
                    }
                }

                override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                    mainHandler.post {
                        if (generation != scanGeneration) return@post
                        clearResolveTimeout()
                        resolving = false
                        if (mdnsRunning) handleMdnsResolved(serviceInfo)
                        pumpResolve(generation)
                    }
                }
            })
        } catch (e: Exception) {
            Log.w(TAG, "resolveService threw", e)
            clearResolveTimeout()
            resolving = false
        }
    }

    private fun clearResolveTimeout() {
        resolveTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        resolveTimeoutRunnable = null
    }

    private fun handleMdnsResolved(serviceInfo: NsdServiceInfo) {
        val host: String = try {
            serviceInfo.host?.hostAddress.orEmpty()
        } catch (_: Throwable) {
            ""
        }
        if (host.isBlank()) return
        // 双栈设备可能先返回 IPv6 链路本地地址；本 app 仅使用 IPv4 直连
        if (host.contains(":")) {
            Log.d(TAG, "skip IPv6 mDNS address: $host")
            return
        }
        val port = if (serviceInfo.port > 0) serviceInfo.port else 5666
        val name = serviceInfo.serviceName?.takeIf { it.isNotBlank() } ?: host
        val entry = ServerEntry(name, host, port)
        Log.i(TAG, "mDNS resolved: ${entry.address} name=$name")
        ServerStore.rememberHost(host)
        adapter.upsert(entry)
        updateEmptyHint()
    }

    private fun stopMdns() {
        mdnsRunning = false
        mdnsTimeout?.let { mainHandler.removeCallbacks(it) }
        mdnsTimeout = null
        clearResolveTimeout()
        resolveQueue.clear()
        resolving = false

        val mgr = nsdManager
        val listener = discoveryListener
        discoveryListener = null
        if (mgr != null && listener != null && discoveryActive) {
            try {
                mgr.stopServiceDiscovery(listener)
            } catch (e: Exception) {
                Log.w(TAG, "stopServiceDiscovery threw", e)
            }
        }
        discoveryActive = false
        releaseMdnsLock()
    }

    private fun acquireMdnsLock() {
        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
            val lock = wm.createMulticastLock("fntv-mdns")
            lock.setReferenceCounted(true)
            lock.acquire()
            mdnsMulticastLock = lock
        } catch (_: Throwable) {
        }
    }

    private fun releaseMdnsLock() {
        try {
            mdnsMulticastLock?.release()
        } catch (_: Throwable) {
        }
        mdnsMulticastLock = null
    }

    // ======================== UI 状态 ========================

    private fun finalizeScan(generation: Int) {
        if (generation != scanGeneration) return
        binding.scanProgress.visibility = View.GONE
        if (adapter.isEmpty()) {
            binding.subtitleText.text = getString(R.string.scan_subtitle_idle)
        } else {
            binding.subtitleText.text = getString(R.string.scan_stage_done, adapter.size())
        }
        updateEmptyHint()
    }

    private fun updateEmptyHint() {
        if (adapter.isEmpty()) {
            binding.emptyHint.visibility = View.VISIBLE
            binding.serverList.visibility = View.GONE
        } else {
            binding.emptyHint.visibility = View.GONE
            binding.serverList.visibility = View.VISIBLE
        }
    }

    private fun goToLogin() {
        startActivity(Intent(this, LoginActivity::class.java))
        finish()
    }

    override fun onDestroy() {
        scanGeneration++
        lanDiscovery?.cancel()
        lanDiscovery = null
        stopMdns()
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}