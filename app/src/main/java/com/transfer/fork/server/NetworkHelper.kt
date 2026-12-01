// SPDX-License-Identifier: MIT
package com.transfer.fork.server

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.net.Inet4Address
import java.net.NetworkInterface

data class NetworkInfo(
    val localIp: String? = null,        // e.g. 192.168.1.42
    val localHostname: String? = null,  // e.g. pixel‑2.lan
    val hotspotIp: String? = null,       // e.g. 10.0.0.1 (when acting as hotspot)
    val usbIp: String? = null,           // e.g. 192.168.42.129 (USB tethering)
) {
    val mainIp: String?
        get() =  when {
            localIp != null -> localIp
            hotspotIp != null -> hotspotIp
            usbIp != null -> usbIp
            else -> null
    }
}


/**
 * A helper class to monitor network state and provide the current WiFi IP address.
 * It uses ConnectivityManager.NetworkCallback to listen for network changes.
 */
class NetworkHelper(context: Context,
                    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
) {
    private data class IpInfo(val wifiAddress: Inet4Address?, val hotspotIp: String?, val usbIp: String?)

    private val applicationContext = context.applicationContext
    private val connectivityManager =
        applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private val _networkInfo  = MutableStateFlow<NetworkInfo>(NetworkInfo())
    val networkInfo : StateFlow<NetworkInfo> = _networkInfo.asStateFlow()


    private val hotspotReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            // Any change in hotspot state ⇒ re‑scan interfaces
            refresh()
        }
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network)  {refresh()}
        override fun onLost(network: Network)       {refresh()}
        override fun onCapabilitiesChanged(
            network: Network,
            capabilities: NetworkCapabilities
        ) {refresh()}
    }

    init {
        // Get initial IP address on creation
        refresh()
    }

    /**
     * Registers the network callback to start listening for network changes.
     */
    fun register() {
        // Watch Wi-Fi and, on Android 12+, USB tethering which also carries the server.
        val builder = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.addTransportType(NetworkCapabilities.TRANSPORT_USB)
        }
        val networkRequest = builder.build()
        try {
            connectivityManager.registerNetworkCallback(networkRequest, networkCallback)
        } catch (e: SecurityException) {
            Timber.e(e, "Failed to register network callback. Missing ACCESS_NETWORK_STATE permission?")
        }
        applicationContext.registerReceiver(
            hotspotReceiver,
            IntentFilter("android.net.wifi.WIFI_AP_STATE_CHANGED")
        )

    }

    /**
     * Unregisters the network callback to stop listening and prevent memory leaks.
     */
    fun unregister() {
        try {
            connectivityManager.unregisterNetworkCallback(networkCallback)
            Timber.d("Network callback unregistered.")
        } catch (e: Exception) {
            // Can throw IllegalArgumentException if not registered, which is safe to ignore.
            Timber.e(e, "Error unregistering network callback.")
        }
    }

    /**
     * Fetches the current local IP address and updates the state flow.
     */
    private fun refresh() = scope.launch {
        val startTime = System.currentTimeMillis()
        Timber.i("Starting network refresh")
        
        val wifiname = getWifiInterfaceName(applicationContext)
        Timber.i("Wifi interface name: $wifiname")

        val ipInfo = findIpAddresses(wifiname)
        val newLocalIp = ipInfo.wifiAddress
        val newHotspot = ipInfo.hotspotIp

        val newHostname = newLocalIp?.let { findHostname(it) }

        val newSnapshot = NetworkInfo(
            localIp = newLocalIp?.hostAddress,
            localHostname = newHostname,
            hotspotIp = newHotspot,
            usbIp = ipInfo.usbIp,
        )

        if (newSnapshot != _networkInfo.value) {
            _networkInfo.value = newSnapshot
            val duration = System.currentTimeMillis() - startTime
            Timber.i("Network info updated → $newSnapshot (${duration}ms)")
        } else {
            val duration = System.currentTimeMillis() - startTime
            Timber.i("Network info unchanged (${duration}ms)")
        }
    }
    private suspend fun findHostname(addr: Inet4Address): String? = withContext(Dispatchers.IO) {
        runCatching { addr.canonicalHostName }.getOrNull()?.takeIf { it != addr.hostAddress }
    }

    /**
     * find the name of the Wi‑Fi interface.
     */
    fun getWifiInterfaceName(context: Context): String? {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        for (network in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(network) ?: continue
            // a Wi‑Fi
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue
            // not a VPN
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) continue

            val lp = cm.getLinkProperties(network)
            val iface = lp?.interfaceName
            if (!iface.isNullOrBlank()) return iface
        }
        return null
    }


    private fun isUsbInterface(name: String): Boolean =
        name.startsWith("ncm") || name.startsWith("usb") || name.startsWith("rndis")

    /**
     * Scans all active network interfaces to find the device's local IPv4 addresses
     * for the Wi‑Fi client, the hotspot and USB tethering.
     *
     * If [wifiName], its address will be used
     * as the Wi‑Fi IP . Otherwise, the first non-USB interface will be treated as
     * hotspot, and USB interfaces as USB tethering.
     *
     * @return An [IpInfo] containing the nullable Wi‑Fi, hotspot and USB IP addresses.
     */
    private fun findIpAddresses(wifiName:String?): IpInfo {
        // Collect all relevant interfaces (Wi‑Fi, hotspot or USB tethering)
        val interfaces = NetworkInterface
            .getNetworkInterfaces()
            .toList()
            .asSequence()
            .filter {
                it.name.startsWith("wlan") || it.name.startsWith("ap") ||
                    it.name.startsWith("swlan") || it.name.startsWith("wifi") ||
                    isUsbInterface(it.name)
            }
            .filter { it.isUp && !it.isLoopback }
            .toList()
        if (interfaces.isEmpty()) {
            Timber.w("No Wi‑Fi, hotspot or USB interfaces found")
            return IpInfo(null, null, null)
        }
        val chosenWifi = wifiName?.let { name ->
            interfaces.find { it.name == name } ?: run { Timber.e("Wi‑Fi IP on interface $name not found"); null }
        }
        val chosenHotspot = interfaces.firstOrNull { it.name != chosenWifi?.name && !isUsbInterface(it.name) }
        val chosenUsb = interfaces.firstOrNull { isUsbInterface(it.name) }

        // Helper to extract IPv4
        fun extractIp(nif: NetworkInterface?): Inet4Address? = nif
            ?.inetAddresses
            ?.asSequence()
            ?.filterIsInstance<Inet4Address>()
            ?.find { !it.isLoopbackAddress }

        // Extract IPs
        val wifiAddress = extractIp(chosenWifi).also {
            if (it != null) Timber.i("Wi‑Fi on ${chosenWifi?.name} → ${it.hostAddress}")
            else Timber.w("No IPv4 address on Wi‑Fi interface ${chosenWifi?.name}")
        }

        val hotspotIp = extractIp(chosenHotspot)?.hostAddress?.also {
            Timber.i("Hotspot on ${chosenHotspot?.name} → $it")
        } ?: run {
            Timber.w("No hotspot interface or no IPv4 address on hotspot interface")
            null
        }

        val usbIp = extractIp(chosenUsb)?.hostAddress?.also {
            Timber.i("USB tethering on ${chosenUsb?.name} → $it")
        }

        return IpInfo(wifiAddress, hotspotIp, usbIp)
    }



    /**
     * Scans network interfaces to find the device's local IPv4 address on the WiFi network.
     */
    private fun getWifiIp(): Inet4Address? {
        val networks = connectivityManager.allNetworks
        for (network in networks) {
            val capabilities = connectivityManager.getNetworkCapabilities(network)
            if (capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
                val linkProperties = connectivityManager.getLinkProperties(network)
                linkProperties?.linkAddresses?.forEach { linkAddress ->
                    val ipAddress = linkAddress.address
                    // We want an IPv4 address that is not a loopback address.
                    if (ipAddress is Inet4Address && !ipAddress.isLoopbackAddress) {
                        return ipAddress
                    }
                }
            }
        }
        return null
    }
    private fun getHotspotIP(): String? {
        // TODO: also track changes like on/off
        NetworkInterface.getNetworkInterfaces().iterator().asSequence()
            .filter { ni ->
                ni.isUp &&
                        !ni.isLoopback &&
                        // common Soft-AP interface prefixes
                        (ni.name.startsWith("ap") || ni.name.startsWith("wlan") ||
                                ni.name.contains("swlan", ignoreCase = true))
            }
            .flatMap { ni -> ni.inetAddresses.toList().asSequence() }
            .filterIsInstance<Inet4Address>()
            .filterNot { it.isLoopbackAddress }
            .firstOrNull()
            ?.let { return it.hostAddress }
        return null

    }
    }
