package com.eladkay.vibeview.airplay.internal

import com.eladkay.vibeview.airplay.AirPlayConfig
import org.slf4j.LoggerFactory
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import javax.jmdns.JmDNS
import java.util.concurrent.ConcurrentHashMap
import javax.jmdns.ServiceEvent
import javax.jmdns.ServiceInfo
import javax.jmdns.ServiceListener

/**
 * Registers the `_airplay._tcp` and `_raop._tcp` Bonjour services on the active
 * LAN interface so Apple devices can discover the receiver.
 */
internal class AirPlayAdvertiser(
    private val config: AirPlayConfig,
    private val publicKeyHex: String,
) {

    private var jmdns: JmDNS? = null

    fun start(address: InetAddress? = null) {
        val bindAddress = address ?: pickAddress()
            ?: throw IllegalStateException("No usable network interface for Bonjour advertising")
        val dns = JmDNS.create(bindAddress, config.serverName)
        jmdns = dns

        val airplayService = ServiceInfo.create(
            "_airplay._tcp.local.", config.serverName, config.airplayPort, 0, 0, airplayProps()
        )
        dns.registerService(airplayService)

        val raopName = config.deviceId.replace(":", "") + "@" + config.serverName
        val raopService = ServiceInfo.create(
            "_raop._tcp.local.", raopName, config.airtunesPort, 0, 0, raopProps()
        )
        dns.registerService(raopService)
        dns.addServiceListener(CONTROL_SERVICE_TYPE, controlListener)

        log.info(
            "Advertising '{}' on {} (_airplay._tcp:{}, _raop._tcp:{})",
            config.serverName, bindAddress.hostAddress, config.airplayPort, config.airtunesPort
        )
    }

    /**
     * Port of a sender's remote-control service, or null if none is advertised. Blocks.
     *
     * Matches on the service [name] first and falls back to any control service hosted at
     * the sender's [address]: the name is derived from a header the sender chooses, the
     * address is where its stream actually comes from.
     */
    fun resolveControlPort(name: String, address: InetAddress, timeoutMs: Long = 3_000): Int? {
        val dns = jmdns ?: return null
        fun known(): Int? {
            val services = controlServices.values
            val match = services.firstOrNull { it.name.equals(name, ignoreCase = true) }
                ?: services.firstOrNull { address in it.inetAddresses }
            return match?.port?.takeIf { it > 0 }
        }
        known()?.let { return it }
        runCatching { dns.getServiceInfo(CONTROL_SERVICE_TYPE, name, timeoutMs) }.getOrNull()
            ?.takeIf { it.port > 0 }?.let { return it.port }
        runCatching { dns.list(CONTROL_SERVICE_TYPE, timeoutMs) }.getOrNull()
            ?.forEach { controlServices[it.name] = it }
        return known()
    }

    /** Names of the control services seen on the network, for diagnosing a failed lookup. */
    fun controlServiceNames(): List<String> = controlServices.keys.sorted()

    /**
     * Keeps senders' control services resolved in the background, so a remote key press
     * doesn't have to wait on a Bonjour query.
     */
    private val controlServices = ConcurrentHashMap<String, ServiceInfo>()
    private val controlListener = object : ServiceListener {
        override fun serviceAdded(event: ServiceEvent) {
            event.dns.requestServiceInfo(event.type, event.name)
        }
        override fun serviceRemoved(event: ServiceEvent) {
            controlServices.remove(event.name)
        }
        override fun serviceResolved(event: ServiceEvent) {
            event.info?.let { controlServices[event.name] = it }
        }
    }

    fun stop() {
        jmdns?.let {
            runCatching {
                it.unregisterAllServices()
                it.close()
            }
        }
        jmdns = null
        controlServices.clear()
    }

    private fun pickAddress(): InetAddress? =
        NetworkInterface.getNetworkInterfaces().asSequence()
            .filter { runCatching { it.isUp && !it.isLoopback && !it.isVirtual }.getOrDefault(false) }
            .sortedBy { nic -> if (nic.name.startsWith("wlan") || nic.name.startsWith("eth")) 0 else 1 }
            .flatMap { it.inetAddresses.asSequence() }
            .firstOrNull { it is Inet4Address && !it.isLoopbackAddress && it.isSiteLocalAddress }

    private val passwordProtected: String
        get() = if (!config.password.isNullOrEmpty()) "true" else "false"

    private fun airplayProps(): Map<String, String> = mapOf(
        "deviceid" to config.deviceId,
        "features" to InfoResponse.FEATURES_TXT,
        "srcvers" to InfoResponse.SOURCE_VERSION,
        "flags" to "0x4",
        "vv" to "2",
        "model" to InfoResponse.MODEL,
        "pw" to passwordProtected,
        "rhd" to "5.6.0.0",
        "pk" to publicKeyHex,
        "pi" to config.pairingId,
    )

    private fun raopProps(): Map<String, String> = mapOf(
        "ch" to "2",
        "cn" to "0,1,2,3",
        "da" to "true",
        "et" to "0,3,5",
        "vv" to "2",
        "ft" to InfoResponse.FEATURES_TXT,
        "am" to InfoResponse.MODEL,
        "md" to "0,1,2",
        "rhd" to "5.6.0.0",
        "pw" to passwordProtected,
        "sr" to "44100",
        "ss" to "16",
        "sv" to "false",
        "tp" to "UDP",
        "txtvers" to "1",
        "sf" to "0x4",
        "vs" to InfoResponse.SOURCE_VERSION,
        "vn" to "65537",
        "pk" to publicKeyHex,
    )

    companion object {
        private const val CONTROL_SERVICE_TYPE = "_dacp._tcp.local."
        private val log = LoggerFactory.getLogger(AirPlayAdvertiser::class.java)
    }
}
