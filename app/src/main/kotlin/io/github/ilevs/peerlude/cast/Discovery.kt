package io.github.ilevs.peerlude.cast

import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.w3c.dom.Element
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.util.logging.Logger
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.coroutines.resume

private const val SSDP_HOST = "239.255.255.250"
private const val SSDP_PORT = 1900
private const val SSDP_WAIT_MS = 3_000L
private const val RECEIVE_TIMEOUT_MS = 250
private const val PACKET_BYTES = 2048
private const val NSD_WAIT_MS = 4_000L
private const val CAST_SERVICE = "_googlecast._tcp"
private const val ST_AV_TRANSPORT = "urn:schemas-upnp-org:service:AVTransport:1"

// Samsung TVs answer only a search for the device type (or all root devices), not for the AVTransport service.
private const val ST_RENDERER = "urn:schemas-upnp-org:device:MediaRenderer:1"
private const val ST_ROOT = "upnp:rootdevice"
private const val ST_ROKU = "roku:ecp"

/**
 * Finds TVs on the local network: DLNA renderers and Rokus by SSDP, Cast devices and TVs running Peerlude (which
 * [tv] streams to) by mDNS, except this device's own announcement [ownName].
 */
class Discovery(
    private val nsd: NsdManager,
    private val http: OkHttpClient,
    private val io: CoroutineDispatcher,
    private val tv: TvSender? = null,
    private val ownName: () -> String? = { null },
) {
    suspend fun find(): List<Renderer> =
        coroutineScope {
            val cast = async { runCatching { castDevices() }.getOrDefault(emptyList()) }
            val ssdp = withContext(io) { ssdpRenderers(http) }
            (cast.await() + ssdp).distinctBy { it.kind to it.host }
        }

    @Suppress("DEPRECATION") // resolveService and host: their replacements need API 34, minSdk is 26
    private suspend fun castDevices(): List<Renderer> {
        val found = Channel<NsdServiceInfo>(Channel.UNLIMITED)
        val listeners =
            listOfNotNull(
                CAST_SERVICE,
                TV_SERVICE.takeIf {
                    tv != null
                },
            ).associateWith { _ -> NsdListener { found.trySend(it) } }
        listeners.forEach { (type, listener) -> nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener) }
        val devices = mutableListOf<Renderer>()
        try {
            withTimeoutOrNull(NSD_WAIT_MS) {
                // One at a time: before API 34 a second resolve while one runs fails.
                for (service in found) {
                    val info = resolve(service) ?: continue
                    castAddress(info)?.hostAddress?.let { host -> renderer(info, host)?.let(devices::add) }
                }
            }
        } finally {
            listeners.values.forEach { runCatching { nsd.stopServiceDiscovery(it) } }
        }
        return devices
    }

    private fun renderer(
        info: NsdServiceInfo,
        host: String,
    ): Renderer? {
        val sender = tv
        return when {
            !info.serviceType.contains(TV_SERVICE) -> {
                val name = info.attributes["fn"]?.toString(Charsets.UTF_8) ?: info.serviceName
                GoogleCastRenderer(name, host, info.port)
            }

            sender == null || info.serviceName == ownName() -> {
                null
            }

            else -> {
                PeerludeTv(info.serviceName, host, info.port, sender)
            }
        }
    }

    // The IPv4 address when the device has one: from an IPv6 link-local one the TV would get a media URL it
    // cannot open (`http://fe80::…%wlan0:port/…`), and Android 14 can resolve to either.
    @Suppress("DEPRECATION") // see castDevices
    private fun castAddress(info: NsdServiceInfo): InetAddress? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            info.hostAddresses.firstOrNull { it is Inet4Address } ?: info.hostAddresses.firstOrNull()
        } else {
            info.host
        }

    @Suppress("DEPRECATION") // see castDevices
    private suspend fun resolve(service: NsdServiceInfo): NsdServiceInfo? =
        suspendCancellableCoroutine { continuation ->
            nsd.resolveService(
                service,
                object : NsdManager.ResolveListener {
                    override fun onResolveFailed(
                        serviceInfo: NsdServiceInfo,
                        errorCode: Int,
                    ) = continuation.resume(null)

                    override fun onServiceResolved(serviceInfo: NsdServiceInfo) = continuation.resume(serviceInfo)
                },
            )
        }
}

private class NsdListener(
    private val onFound: (NsdServiceInfo) -> Unit,
) : NsdManager.DiscoveryListener {
    override fun onServiceFound(serviceInfo: NsdServiceInfo) = onFound(serviceInfo)

    override fun onStartDiscoveryFailed(
        serviceType: String,
        errorCode: Int,
    ) {
        // Nothing found then; the list stays empty.
    }

    override fun onStopDiscoveryFailed(
        serviceType: String,
        errorCode: Int,
    ) {
        // Discovery ends with the scan anyway.
    }

    override fun onDiscoveryStarted(serviceType: String) {
        // Results come through onServiceFound.
    }

    override fun onDiscoveryStopped(serviceType: String) {
        // Nothing to clean up.
    }

    override fun onServiceLost(serviceInfo: NsdServiceInfo) {
        // The scan is short, a device lost during it is listed anyway and fails on connect.
    }
}

/** DLNA renderers and Rokus that answer an SSDP search; a device that answers but cannot be described is left out. */
internal fun ssdpRenderers(
    http: OkHttpClient,
    waitMs: Long = SSDP_WAIT_MS,
): List<Renderer> =
    runCatching { ssdpSearch(listOf(ST_AV_TRANSPORT, ST_RENDERER, ST_ROOT, ST_ROKU), waitMs) }
        .getOrDefault(emptyList())
        // One device answers several searches; a Roku also answers as a root device, and must stay a Roku.
        .sortedByDescending { (target, _) -> target == ST_ROKU }
        .distinctBy { (_, location) -> location }
        .mapNotNull { (target, location) -> runCatching { describe(http, target, location) }.getOrNull() }

private fun describe(
    http: OkHttpClient,
    target: String,
    location: String,
): Renderer? {
    val host = location.toHttpUrl().host
    return if (target == ST_ROKU) roku(http, host) else dlna(http, host, location)
}

private fun dlna(
    http: OkHttpClient,
    host: String,
    location: String,
): Renderer? {
    val device = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(get(http, location).byteInputStream())
    val name = device.getElementsByTagName("friendlyName").item(0)?.textContent ?: host
    val services = device.getElementsByTagName("service")
    val control =
        (0 until services.length)
            .map { services.item(it) as Element }
            .firstOrNull { it.text("serviceType").startsWith("urn:schemas-upnp-org:service:AVTransport") }
            ?.text("controlURL") ?: return null
    return DlnaRenderer(name, host, requireNotNull(location.toHttpUrl().resolve(control)).toString(), http)
}

private fun roku(
    http: OkHttpClient,
    host: String,
): Renderer {
    val info = get(http, "http://$host:8060/query/device-info")
    val name = Regex("<(?:user-device-name|friendly-device-name)>([^<]+)<").find(info)?.groupValues?.get(1)
    return RokuRenderer(name ?: "Roku", host, http)
}

private fun get(
    http: OkHttpClient,
    url: String,
): String = http.newCall(Request.Builder().url(url).build()).execute().use { it.body?.string().orEmpty() }

internal fun Element.text(tag: String) =
    getElementsByTagName(tag)
        .item(0)
        ?.textContent
        ?.trim()
        .orEmpty()

/** SSDP M-SEARCH for [targets]: each answer's search target and description URL. */
internal fun ssdpSearch(
    targets: List<String>,
    waitMs: Long = SSDP_WAIT_MS,
): List<Pair<String, String>> =
    MulticastSocket().use { socket ->
        socket.soTimeout = RECEIVE_TIMEOUT_MS
        val group = InetAddress.getByName(SSDP_HOST)
        // On every network, not only the default one: with a VPN on, the default route leads into the tunnel
        // and the TV on the Wi-Fi never hears the search.
        val networks = multicastNetworks().ifEmpty { listOf(null) }
        networks.forEach { network ->
            network?.let { runCatching { socket.networkInterface = it } }
            targets.forEach { target ->
                val search =
                    "M-SEARCH * HTTP/1.1\r\nHOST: $SSDP_HOST:$SSDP_PORT\r\nMAN: \"ssdp:discover\"\r\n" +
                        "MX: 2\r\nST: $target\r\n\r\n"
                val bytes = search.toByteArray()
                // UDP gets lost; TVs answer the same search once anyway.
                repeat(2) { runCatching { socket.send(DatagramPacket(bytes, bytes.size, group, SSDP_PORT)) } }
            }
        }
        val answers = mutableSetOf<Pair<String, String>>()
        val deadline = System.currentTimeMillis() + waitMs
        val buffer = ByteArray(PACKET_BYTES)
        while (System.currentTimeMillis() < deadline) {
            val packet = DatagramPacket(buffer, buffer.size)
            if (runCatching { socket.receive(packet) }.isFailure) continue
            parseSsdp(String(packet.data, 0, packet.length, Charsets.UTF_8))?.let(answers::add)
        }
        answers.toList()
    }

private fun multicastNetworks(): List<NetworkInterface> =
    NetworkInterface.getNetworkInterfaces().toList().filter { network ->
        network.isUp &&
            !network.isLoopback &&
            network.supportsMulticast() &&
            network.inetAddresses.toList().any { it is Inet4Address }
    }

/** An SSDP answer's `ST` and `LOCATION` headers, or null if either is missing. */
internal fun parseSsdp(answer: String): Pair<String, String>? {
    val headers =
        answer
            .lines()
            .mapNotNull { line -> line.split(':', limit = 2).takeIf { it.size == 2 } }
            .associate { (name, value) -> name.trim().lowercase() to value.trim() }
    val target = headers["st"]
    val location = headers["location"]
    return if (target != null && location != null) target to location else null
}

/** Announces this TV's [TvReceiver] on [port], so phones on the network find it; [onName] gets the name it got. */
fun announceTv(
    nsd: NsdManager,
    name: String,
    port: Int,
    onName: (String) -> Unit,
) {
    val info =
        NsdServiceInfo().apply {
            serviceName = name
            serviceType = TV_SERVICE
            setPort(port)
        }
    nsd.registerService(
        info,
        NsdManager.PROTOCOL_DNS_SD,
        object : NsdManager.RegistrationListener {
            // Another device may hold the name: the system then picks one like "Name (2)".
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) = onName(serviceInfo.serviceName)

            override fun onRegistrationFailed(
                serviceInfo: NsdServiceInfo,
                errorCode: Int,
            ) {
                Logger.getLogger("peerlude").warning("tv receiver: not announced, error $errorCode")
            }

            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {
                // The announcement lives as long as the app.
            }

            override fun onUnregistrationFailed(
                serviceInfo: NsdServiceInfo,
                errorCode: Int,
            ) {
                // Never unregistered.
            }
        },
    )
}
