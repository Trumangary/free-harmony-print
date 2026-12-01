package com.example.freeharmonyprint

import android.content.Context
import android.net.ConnectivityManager
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import java.lang.reflect.Field
import java.net.InetAddress

/**
 * 双网协同：让 WiFi 只做局域网打印，默认网络让给移动数据（政务专网）。
 *
 * Android 只有一个默认网络，WiFi（Score 60）总是压过移动数据（Score 50），
 * 导致政务 App 的流量跟着 WiFi 走、到不了移动内网。把 WiFi 改成
 * 「静态 IP、无默认网关」后，系统没有可用的 WiFi 默认路由，会把默认网络
 * 让给移动数据；而 192.168.1.0/24 的直连路由仍然保留，打印不受影响。
 *
 * 所有操作可通过 restoreDhcp() 一键恢复，不改动路由器。
 */
object NetworkAssistant {

    data class Status(
        val wifiConnected: Boolean,
        val wifiSsid: String,
        val wifiIp: String,
        val defaultNetwork: String,
        val staticLanOnly: Boolean
    )

    fun status(context: Context): Status {
        val wm = context.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val info = wm?.connectionInfo
        val wifiIp = if (info == null || info.ipAddress == 0) {
            "-"
        } else {
            val i = info.ipAddress
            "${i and 0xff}.${(i shr 8) and 0xff}.${(i shr 16) and 0xff}.${(i shr 24) and 0xff}"
        }
        val ssid = info?.ssid?.trim('"') ?: "-"
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

        @Suppress("DEPRECATION")
        val active = cm?.activeNetworkInfo
        val defaultNet = when {
            active == null -> "无"
            active.type == ConnectivityManager.TYPE_WIFI -> "WiFi"
            active.type == ConnectivityManager.TYPE_MOBILE -> "移动数据"
            else -> "其他(${active.typeName})"
        }
        return Status(info != null && info.networkId >= 0, ssid, wifiIp, defaultNet, isStaticLanOnly(context))
    }

    /** 递归查找字段（兼容不同 ROM 上字段声明在父类的情况）。 */
    private fun findField(clazz: Class<*>, name: String): Field? {
        var c: Class<*>? = clazz
        while (c != null) {
            try {
                return c.getDeclaredField(name).apply { isAccessible = true }
            } catch (e: NoSuchFieldException) {
                c = c.superclass
            }
        }
        return null
    }

    private fun isStaticLanOnly(context: Context): Boolean {
        return try {
            val wm = context.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val info = wm.connectionInfo ?: return false
            val conf = wm.configuredNetworks?.firstOrNull { it.networkId == info.networkId }
                ?: return false
            val f = findField(WifiConfiguration::class.java, "ipConfiguration") ?: return false
            val ipConfig = f.get(conf) ?: return false
            val assignment = findField(ipConfig.javaClass, "ipAssignment")?.get(ipConfig)?.toString()
                ?: return false
            if (!assignment.contains("STATIC")) return false
            val sic = findField(ipConfig.javaClass, "staticIpConfiguration")?.get(ipConfig) ?: return false
            findField(sic.javaClass, "gateway")?.get(sic) == null
        } catch (t: Throwable) {
            false
        }
    }

    /** 把当前 WiFi 改成「静态 IP + 无网关 + 无 DNS」。 */
    fun enableLanOnly(context: Context, ipAddress: String, prefixLength: Int = 24): String {
        return try {
            val wm = context.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val info = wm.connectionInfo ?: return "失败：未连接 WiFi"
            val conf = wm.configuredNetworks?.firstOrNull { it.networkId == info.networkId }
                ?: return "失败：找不到当前 WiFi 配置"

            val ipConfigClass = Class.forName("android.net.IpConfiguration")
            val ipConfig = ipConfigClass.getConstructor().newInstance()

            val assignmentClass = Class.forName("android.net.IpConfiguration\$IpAssignment")
            val staticAssignment = assignmentClass.getField("STATIC").get(null)
            findField(ipConfigClass, "ipAssignment")!!.set(ipConfig, staticAssignment)

            val sicClass = Class.forName("android.net.StaticIpConfiguration")
            val sic = sicClass.getConstructor().newInstance()

            val linkAddressClass = Class.forName("android.net.LinkAddress")
            val linkAddress = linkAddressClass
                .getConstructor(InetAddress::class.java, Integer.TYPE)
                .newInstance(InetAddress.getByName(ipAddress), prefixLength)
            findField(sicClass, "ipAddress")!!.set(sic, linkAddress)
            findField(sicClass, "gateway")!!.set(sic, null)
            // dnsServers/domains 是 final 字段，默认构造已初始化为空，不反射赋值

            findField(ipConfigClass, "staticIpConfiguration")!!.set(ipConfig, sic)
            findField(WifiConfiguration::class.java, "ipConfiguration")!!.set(conf, ipConfig)

            val netId = wm.updateNetwork(conf)
            if (netId < 0) return "失败：updateNetwork 返回 -1（权限或配置受限）"

            wm.disconnect()
            wm.reconnect()
            "已设置：$ipAddress/$prefixLength 无网关，WiFi 重连中。稍后点刷新确认默认网络"
        } catch (e: SecurityException) {
            "失败：权限不足 ${e.message}"
        } catch (t: Throwable) {
            "失败：${t.javaClass.simpleName} ${t.message}"
        }
    }

    /** 恢复 DHCP。 */
    fun restoreDhcp(context: Context): String {
        return try {
            val wm = context.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val info = wm.connectionInfo ?: return "失败：未连接 WiFi"
            val conf = wm.configuredNetworks?.firstOrNull { it.networkId == info.networkId }
                ?: return "失败：找不到当前 WiFi 配置"

            val ipConfigClass = Class.forName("android.net.IpConfiguration")
            val ipConfig = ipConfigClass.getConstructor().newInstance()
            val assignmentClass = Class.forName("android.net.IpConfiguration\$IpAssignment")
            findField(ipConfigClass, "ipAssignment")!!.set(ipConfig, assignmentClass.getField("DHCP").get(null))
            findField(WifiConfiguration::class.java, "ipConfiguration")!!.set(conf, ipConfig)

            val netId = wm.updateNetwork(conf)
            if (netId < 0) return "失败：updateNetwork 返回 -1"

            wm.disconnect()
            wm.reconnect()
            "已恢复 DHCP 自动获取，WiFi 重连中"
        } catch (t: Throwable) {
            "失败：${t.javaClass.simpleName} ${t.message}"
        }
    }
}
