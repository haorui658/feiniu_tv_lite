package ink.sunrui.feiniutv.util

import android.content.Context
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import android.os.Build
import android.text.format.Formatter
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * 取本机在 LAN 上的 IPv4 地址（手机扫码登录的二维码要用，必须让同局域网的手机能访问到）。
 *
 * 优先级：
 *   1. ConnectivityManager 当前「活动网络」的链路地址（Android 6.0+，TV 走以太网 / Wi-Fi 都准）
 *   2. 网卡枚举：只认私有网段 IPv4（192.168/10/172.16-31），跳过 loopback、169.254、虚拟网卡、蜂窝网卡
 *   3. WifiManager 兜底（兼容 Android 5.x 且仅连着 Wi-Fi 的设备）
 *
 * 完全本地查询，不联网。
 */
object NetworkUtil {

    private val SKIP_PREFIXES = arrayOf(
        "docker", "veth", "tun", "tap", "p2p", "dummy", "sit", "ip6tnl",
        "rmnet", "ccmni", "pdp", "seth", "wwan", "clat"
    )

    fun getLanIpv4(context: Context): String? {
        // 1) 活动网络的链路地址（Android 6.0+）
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                val cm = context.applicationContext
                    .getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                val network = cm?.activeNetwork
                val lp = if (network != null) cm?.getLinkProperties(network) else null
                val ifName = lp?.interfaceName?.lowercase().orEmpty()
                if (ifName.isEmpty() || SKIP_PREFIXES.none { ifName.startsWith(it) }) {
                    val linkAddresses = lp?.linkAddresses
                    if (linkAddresses != null) {
                        for (la in linkAddresses) {
                            val addr = la.address
                            if (addr is Inet4Address && !addr.isLoopbackAddress) {
                                val ip = addr.hostAddress ?: continue
                                if (isLanIpv4(ip)) return ip
                            }
                        }
                    }
                }
            } catch (_: Throwable) {
            }
        }

        // 2) 网卡枚举
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            val preferred = ArrayList<String>()
            val others = ArrayList<String>()
            if (ifaces != null) {
                for (iface in ifaces) {
                    try {
                        if (iface.isLoopback || !iface.isUp) continue
                        val name = iface.name?.lowercase().orEmpty()
                        if (SKIP_PREFIXES.any { name.startsWith(it) }) continue
                        for (addr in iface.inetAddresses) {
                            if (addr is Inet4Address && !addr.isLoopbackAddress) {
                                val ip = addr.hostAddress ?: continue
                                if (!isLanIpv4(ip)) continue
                                if (name.startsWith("wlan") || name.startsWith("eth") ||
                                    name.startsWith("en") || name.startsWith("wifi")) {
                                    preferred.add(ip)
                                } else {
                                    others.add(ip)
                                }
                            }
                        }
                    } catch (_: Throwable) {
                    }
                }
            }
            if (preferred.isNotEmpty()) return preferred[0]
            if (others.isNotEmpty()) return others[0]
        } catch (_: Throwable) {
        }

        // 3) WifiManager 兜底
        try {
            val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val ipInt = wifi?.connectionInfo?.ipAddress ?: 0
            if (ipInt != 0) {
                @Suppress("DEPRECATION")
                val ip = Formatter.formatIpAddress(ipInt)
                if (isLanIpv4(ip)) return ip
            }
        } catch (_: Throwable) {
        }
        return null
    }

    /** 是否是局域网私有 IPv4（排除回环 / 链路本地 169.254 / 公网地址） */
    fun isLanIpv4(ip: String): Boolean {
        if (ip.isBlank() || ip == "0.0.0.0") return false
        if (ip.startsWith("127.") || ip.startsWith("169.254.")) return false
        if (ip.startsWith("192.168.") || ip.startsWith("10.")) return true
        if (ip.startsWith("172.")) {
            val second = ip.split('.').getOrNull(1)?.toIntOrNull() ?: return false
            return second in 16..31
        }
        return false
    }
}