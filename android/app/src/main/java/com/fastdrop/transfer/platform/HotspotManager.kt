package com.fastdrop.transfer.platform

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.fastdrop.transfer.protocol.NetworkUtils
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.net.SocketFactory

data class ActiveHotspotInfo(
    val ssid: String,
    val password: String,
    val ip: String,
    val security: String
)

sealed class HotspotClientState {
    data object Idle : HotspotClientState()
    data class Connecting(val ssid: String) : HotspotClientState()
    data class Connected(val ssid: String, val network: Network) : HotspotClientState()
    data class Failed(val reason: String) : HotspotClientState()
}

/**
 * Android 10+ (API 29+) offline Wi-Fi hotspot manager:
 * - Host side: LocalOnlyHotspot
 * - Client side: WifiNetworkSpecifier + bound SocketFactory
 */
class HotspotManager(
    private val context: Context,
    private val onHotspotStateChanged: (Boolean) -> Unit = {}
) {

    private val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private val connectivityManager =
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private var reservation: WifiManager.LocalOnlyHotspotReservation? = null
    @Volatile private var networkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var boundNetwork: Network? = null
    private var generation = 0L
    private val main = Handler(Looper.getMainLooper())

    private val _activeHotspot = MutableStateFlow<ActiveHotspotInfo?>(null)
    val activeHotspot: StateFlow<ActiveHotspotInfo?> = _activeHotspot.asStateFlow()

    private val _hotspotError = MutableStateFlow<String?>(null)
    val hotspotError: StateFlow<String?> = _hotspotError.asStateFlow()

    private val _clientState = MutableStateFlow<HotspotClientState>(HotspotClientState.Idle)
    val clientState: StateFlow<HotspotClientState> = _clientState.asStateFlow()

    @SuppressLint("MissingPermission")
    fun startLocalHotspot(onStarted: (ActiveHotspotInfo) -> Unit = {}, onError: (String) -> Unit = {}) {
        stopLocalHotspot()
        _hotspotError.value = null
        val ticket = generation
        val before = runCatching { NetworkUtils.getCandidateAddresses().map { it.ip }.toSet() }.getOrDefault(emptySet())
        try {
            wifiManager.startLocalOnlyHotspot(
                object : WifiManager.LocalOnlyHotspotCallback() {
                    override fun onStarted(res: WifiManager.LocalOnlyHotspotReservation?) {
                        super.onStarted(res)
                        if (ticket != generation) { res?.close(); return }
                        if (res == null) {
                            val msg = "热点创建失败：系统未返回热点配置"
                            _hotspotError.value = msg
                            onError(msg)
                            return
                        }
                        reservation = res
                        val config = runCatching { extractCredentials(res) }.getOrNull()
                        val security = if (Build.VERSION.SDK_INT >= 30 &&
                            res.softApConfiguration.securityType == android.net.wifi.SoftApConfiguration.SECURITY_TYPE_WPA3_SAE)
                            "WPA3" else "WPA2"
                        fun waitAddress(attempt: Int) {
                            if (ticket != generation || reservation !== res) return
                            val ip = runCatching { NetworkUtils.getHotspotIp(before) }.getOrNull()
                            if (ip == null && attempt < 15) {
                                main.postDelayed({ waitAddress(attempt + 1) }, 400)
                            } else if (ip == null || config == null || config.first.isBlank() || config.second.length !in 8..63) {
                                stopLocalHotspot()
                                val msg = "无法确认热点地址或凭据，请关闭其他热点后重试，也可在同一 Wi-Fi 下扫码连接"
                                _hotspotError.value = msg
                                onError(msg)
                            } else {
                                val info = ActiveHotspotInfo(config.first, config.second, ip, security)
                                _activeHotspot.value = info
                                onHotspotStateChanged(true)
                                onStarted(info)
                            }
                        }
                        main.postDelayed({ waitAddress(0) }, 400)
                    }

                    override fun onStopped() {
                        super.onStopped()
                        if (ticket != generation) return
                        reservation = null
                        generation++
                        _activeHotspot.value = null
                        onHotspotStateChanged(false)
                    }

                    override fun onFailed(reason: Int) {
                        super.onFailed(reason)
                        if (ticket != generation) return
                        generation++
                        val msg = when (reason) {
                            ERROR_NO_CHANNEL -> "无法开启临时热点：当前无可用 Wi-Fi 信道"
                            ERROR_INCOMPATIBLE_MODE -> "请先关闭系统个人热点或飞行模式后再试"
                            ERROR_TETHERING_DISALLOWED -> "系统限制了临时热点功能"
                            else -> "开启临时热点失败（错误码 $reason），请确认已授予「附近 Wi-Fi 设备」和定位权限"
                        }
                        _hotspotError.value = msg
                        onHotspotStateChanged(false)
                        onError(msg)
                    }
                },
                Handler(Looper.getMainLooper())
            )
        } catch (_: SecurityException) {
            val msg = "缺少开启热点所需权限：请授予附近 Wi-Fi 设备 / 定位权限"
            _hotspotError.value = msg
            onHotspotStateChanged(false)
            onError(msg)
        } catch (e: Exception) {
            val msg = "开启临时热点异常：${e.message}"
            _hotspotError.value = msg
            onHotspotStateChanged(false)
            onError(msg)
        }
    }

    fun stopLocalHotspot() {
        generation++
        runCatching { reservation?.close() }
        reservation = null
        if (_activeHotspot.value != null) {
            _activeHotspot.value = null
            onHotspotStateChanged(false)
        }
    }

    fun connectToHotspot(
        ssid: String,
        password: String,
        security: String,
        onConnected: (SocketFactory, String?) -> Unit,
        onFailed: (String) -> Unit
    ) {
        disconnectFromHotspot()
        _clientState.value = HotspotClientState.Connecting(ssid)
        val request = try {
            val builder = WifiNetworkSpecifier.Builder().setSsid(ssid)
            if (security == "WPA3") builder.setWpa3Passphrase(password) else builder.setWpa2Passphrase(password)
            NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .setNetworkSpecifier(builder.build()).build()
        } catch (_: Exception) {
            val msg = "热点参数无效或当前手机不支持该安全模式，请重新扫码"
            _clientState.value = HotspotClientState.Failed(msg)
            onFailed(msg)
            return
        }
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                super.onAvailable(network)
                if (networkCallback !== this) return
                boundNetwork = network
                _clientState.value = HotspotClientState.Connected(ssid, network)
                val gateway = runCatching { connectivityManager.getLinkProperties(network) }.getOrNull()?.routes
                    ?.firstOrNull { it.isDefaultRoute && it.gateway is java.net.Inet4Address }?.gateway?.hostAddress
                onConnected(network.socketFactory, gateway?.takeIf { NetworkUtils.allowed(it) })
            }

            override fun onUnavailable() {
                super.onUnavailable()
                if (networkCallback !== this) return
                val msg = "未连接到热点 $ssid（可能已取消或信号过弱）"
                _clientState.value = HotspotClientState.Failed(msg)
                onFailed(msg)
            }

            override fun onLost(network: Network) {
                super.onLost(network)
                if (networkCallback === this && boundNetwork == network) {
                    runCatching { connectivityManager.unregisterNetworkCallback(this) }
                    networkCallback = null
                    boundNetwork = null
                    _clientState.value = HotspotClientState.Idle
                }
            }
        }
        networkCallback = callback
        try {
            connectivityManager.requestNetwork(request, callback, 35_000)
        } catch (e: Exception) {
            val msg = "请求连接热点失败：${e.message}"
            _clientState.value = HotspotClientState.Failed(msg)
            onFailed(msg)
        }
    }

    fun disconnectFromHotspot() {
        boundNetwork = null
        networkCallback?.let { cb ->
            runCatching { connectivityManager.unregisterNetworkCallback(cb) }
        }
        networkCallback = null
        _clientState.value = HotspotClientState.Idle
    }

    fun currentBoundSocketFactory(): SocketFactory? = boundNetwork?.socketFactory

    @Suppress("DEPRECATION")
    private fun extractCredentials(res: WifiManager.LocalOnlyHotspotReservation): Pair<String, String> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val softAp = res.softApConfiguration
            val ssid = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                softAp.wifiSsid?.toString()?.trim('"') ?: softAp.ssid.orEmpty()
            } else {
                softAp.ssid.orEmpty()
            }
            return ssid to softAp.passphrase.orEmpty()
        }
        val legacy = res.wifiConfiguration
        return (legacy?.SSID.orEmpty().trim('"')) to (legacy?.preSharedKey.orEmpty().trim('"'))
    }
}
