package com.displayswarm.client

import java.net.Inet4Address
import java.net.InetAddress
import java.net.InterfaceAddress
import java.net.NetworkInterface

/** This phone's addresses on the networks it shares with other devices. */
object LocalNet {
    /** Mobile data and VPN interfaces: private addresses there reach no one nearby. */
    private val NOT_LOCAL = listOf("rmnet", "ccmni", "pdp", "tun", "ppp", "v4-", "clat")

    fun sameSubnet(a: ByteArray, b: ByteArray, bits: Int): Boolean =
        a.size == b.size && bits <= a.size * 8 && (0 until bits).all { i ->
            ((a[i / 8].toInt() shr (7 - i % 8)) and 1) == ((b[i / 8].toInt() shr (7 - i % 8)) and 1)
        }

    fun isLocalInterface(name: String) = NOT_LOCAL.none { name.startsWith(it) }

    private fun addresses(): List<Pair<String, InterfaceAddress>> = try {
        NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
            .flatMap { n -> n.interfaceAddresses.filter { it.address is Inet4Address }.map { n.name to it } }
    } catch (_: Exception) {
        emptyList()
    }

    /**
     * This phone's IPv4 address on the same subnet as [host], if it has one. A
     * phone acting as the hotspot routes its own apps out over mobile data, so a
     * socket for a hotspot client must be bound to this address.
     */
    fun addressTowards(host: String): InetAddress? = try {
        val target = InetAddress.getByName(host).address
        addresses().firstOrNull { (_, ia) ->
            sameSubnet(ia.address.address, target, ia.networkPrefixLength.toInt())
        }?.second?.address
    } catch (_: Exception) {
        null
    }

    /** Addresses another device on the same Wi-Fi or hotspot can reach, Wi-Fi first. */
    fun reachable(): List<InetAddress> = addresses()
        .filter { (name, ia) -> isLocalInterface(name) && ia.address.isSiteLocalAddress }
        .sortedBy { (name, _) -> if (name.startsWith("wlan")) 0 else 1 }
        .map { it.second.address }.distinct()
}
