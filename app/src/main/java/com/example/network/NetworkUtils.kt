package com.example.network

import android.os.Build
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.MessageDigest
import java.util.UUID

object NetworkUtils {
    const val MULTICAST_GROUP = "224.0.0.167"
    const val DEFAULT_PORT = 53317

    fun getLocalIpv4Addresses(): List<String> {
        val addresses = mutableListOf<String>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            for (intf in interfaces) {
                if (!intf.isUp || intf.isLoopback || intf.isVirtual) continue
                val name = intf.name.lowercase()
                // Prioritize Wi-Fi / Ethernet / Hotspot interfaces
                val isPreferred = name.startsWith("wlan") || name.startsWith("eth") || name.startsWith("ap")
                for (addr in intf.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val hostAddress = addr.hostAddress ?: continue
                        if (isPreferred) {
                            addresses.add(0, hostAddress)
                        } else {
                            addresses.add(hostAddress)
                        }
                    }
                }
            }
        } catch (_: Exception) {
            // Return whatever was discovered
        }
        return addresses.distinct()
    }

    fun getPrimaryLocalIp(): String? = getLocalIpv4Addresses().firstOrNull()

    fun getSubnetHosts(localIp: String): List<String> {
        val parts = localIp.split(".")
        if (parts.size != 4) return emptyList()
        val prefix = "${parts[0]}.${parts[1]}.${parts[2]}"
        val myLastOctet = parts[3].toIntOrNull() ?: -1
        return (1..254)
            .filter { it != myLastOctet }
            .map { "$prefix.$it" }
    }

    fun generateFingerprint(): String {
        val raw = "${UUID.randomUUID()}-${Build.MODEL}-${System.nanoTime()}"
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray())
        return digest.joinToString("") { "%02x".format(it) }.take(32)
    }

    fun defaultDeviceAlias(): String {
        val model = Build.MODEL?.trim().orEmpty()
        return if (model.isNotEmpty()) model else "Android Device"
    }

    fun formatBytes(bytes: Long): String {
        if (bytes < 0) return "0 B"
        val units = arrayOf("B", "KB", "MB", "GB", "TB")
        var value = bytes.toDouble()
        var unitIdx = 0
        while (value >= 1024.0 && unitIdx < units.lastIndex) {
            value /= 1024.0
            unitIdx++
        }
        return if (unitIdx == 0) {
            "${bytes} B"
        } else {
            String.format(java.util.Locale.US, "%.1f %s", value, units[unitIdx])
        }
    }

    fun formatSpeed(bytesPerSec: Long): String {
        if (bytesPerSec <= 0L) return "0 B/s"
        return "${formatBytes(bytesPerSec)}/s"
    }
}
