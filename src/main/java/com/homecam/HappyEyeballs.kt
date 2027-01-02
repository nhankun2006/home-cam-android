package com.homecam

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.SystemClock
import android.util.Log
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Lightweight RFC 8305-inspired Happy Eyeballs helper for Android.
 *
 * Features:
 * 1. Global IPv6 pre-check: skips IPv6 immediately (0ms delay) when the active
 *    network interface has no global unicast IPv6 address.
 * 2. Parallel race with 250ms stagger: tries IPv6 first; if it hasn't connected
 *    within 250ms, launches IPv4 in parallel. First TCP handshake wins and losers
 *    are cancelled/closed immediately.
 * 3. Per-network route cache: remembers the winning address family for the active
 *    network handle + target host:port so reconnects go straight to the winner.
 */
object HappyEyeballs {
    private const val TAG = "HomeCamNet"
    private const val STAGGER_DELAY_MS = 250L
    private const val CACHE_TTL_MS = 10 * 60 * 1000L

    private enum class Family { V6, V4 }

    private data class CacheEntry(
        val family: Family,
        val address: InetAddress,
        val networkKey: String,
        val cachedAtMs: Long
    )

    private val routeCache = ConcurrentHashMap<String, CacheEntry>()
    private val raceExecutor = Executors.newCachedThreadPool { r ->
        Thread(r, "HappyEyeballsWorker").apply { isDaemon = true }
    }

    @Volatile
    private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    /**
     * Strips surrounding IPv6 brackets if present, e.g. "[2405::1]" -> "2405::1".
     */
    fun stripBrackets(host: String): String {
        val trimmed = host.trim()
        return if (trimmed.startsWith("[") && trimmed.endsWith("]") && trimmed.length > 2) {
            trimmed.substring(1, trimmed.length - 1)
        } else {
            trimmed
        }
    }

    /**
     * Formats an IPv6 literal with brackets for use in URLs.
     */
    fun formatHostForUrl(host: String): String {
        val clean = stripBrackets(host)
        return if (clean.contains(':') && !clean.startsWith("[")) "[$clean]" else clean
    }

    /**
     * Returns a stable identifier for the current active network so cached
     * IPv6/IPv4 winners automatically invalidate when switching Wi-Fi <-> 4G.
     */
    fun currentNetworkKey(): String {
        val ctx = appContext ?: return "default"
        return try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return "default"
            val network: Network = cm.activeNetwork ?: return "offline"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                network.networkHandle.toString()
            } else {
                network.toString()
            }
        } catch (_: Exception) {
            "default"
        }
    }

    /**
     * Checks whether the active network interface has at least one global
     * unicast IPv6 address (excludes link-local fe80::, loopback ::1,
     * multicast ff00::, site-local, and ULA fc00::/7).
     */
    fun hasGlobalIpv6(): Boolean {
        val ctx = appContext
        if (ctx != null) {
            try {
                val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                val activeNet = cm?.activeNetwork
                if (cm != null && activeNet != null) {
                    val lp = cm.getLinkProperties(activeNet)
                    if (lp != null) {
                        val hasGlobal = lp.linkAddresses.any { la ->
                            val addr = la.address
                            addr is Inet6Address && isGlobalUnicastIpv6(addr)
                        }
                        if (hasGlobal) return true
                        return false
                    }
                }
            } catch (_: Exception) {
                // Fall through to NetworkInterface scan.
            }
        }

        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return false
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet6Address && isGlobalUnicastIpv6(addr)) {
                        return true
                    }
                }
            }
            false
        } catch (_: Exception) {
            false
        }
    }

    private fun isGlobalUnicastIpv6(addr: Inet6Address): Boolean {
        if (addr.isAnyLocalAddress ||
            addr.isLoopbackAddress ||
            addr.isLinkLocalAddress ||
            addr.isSiteLocalAddress ||
            addr.isMulticastAddress
        ) {
            return false
        }
        val bytes = addr.address
        if (bytes.isEmpty()) return false
        val firstByte = bytes[0].toInt() and 0xFF
        // Exclude Unique Local Addresses (fc00::/7, e.g. fd7a:: used by Tailscale).
        if ((firstByte and 0xFE) == 0xFC) return false
        // Global unicast IPv6 is currently 2000::/3 (first byte 0x20..0x3F).
        return (firstByte and 0xE0) == 0x20
    }

    /**
     * Opens a TCP socket to [host]:[port] using:
     * - 0ms skip of IPv6 when no global IPv6 is present on the active network
     * - Cached winner shortcut when on the same network
     * - Happy Eyeballs parallel race (250ms stagger) otherwise
     */
    @Throws(IOException::class)
    fun connect(
        host: String,
        port: Int,
        timeoutMs: Int,
        configureSocket: (Socket) -> Unit = {},
        isCancelled: () -> Boolean = { false }
    ): Socket {
        val cleanHost = stripBrackets(host)
        val networkKey = currentNetworkKey()
        val cacheKey = "$cleanHost:$port"

        val allAddresses = try {
            InetAddress.getAllByName(cleanHost).toList()
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            throw IOException("Failed to resolve $cleanHost: ${e.message}", e)
        }

        val v6List = allAddresses.filterIsInstance<Inet6Address>()
        val v4List = allAddresses.filterIsInstance<Inet4Address>()

        // Fast path: check active network for global IPv6 if target has both families.
        val networkHasGlobalV6 = if (v6List.isNotEmpty()) hasGlobalIpv6() else false
        val usableV6 = v6List.filter { addr ->
            !isGlobalUnicastIpv6(addr) || networkHasGlobalV6
        }

        // If only one family is usable (e.g., IPv4-only Wi-Fi -> skip IPv6 with 0ms delay),
        // connect directly without spawning a race.
        if (usableV6.isEmpty() && v4List.isNotEmpty()) {
            Log.i(TAG, "$cacheKey: no global IPv6 on net=$networkKey, connecting IPv4 directly (0ms delay)")
            val socket = connectFirst(v4List, port, timeoutMs, configureSocket, isCancelled)
            putCache(cacheKey, Family.V4, socket.inetAddress, networkKey)
            return socket
        }
        if (v4List.isEmpty() && usableV6.isNotEmpty()) {
            val socket = connectFirst(usableV6, port, timeoutMs, configureSocket, isCancelled)
            putCache(cacheKey, Family.V6, socket.inetAddress, networkKey)
            return socket
        }
        if (usableV6.isEmpty() && v4List.isEmpty()) {
            throw IOException("No usable IP address for $cleanHost")
        }

        // Check per-network route cache.
        val cached = getValidCache(cacheKey, networkKey)
        if (cached != null) {
            val preferredList = if (cached.family == Family.V6) {
                listOf(cached.address) + usableV6.filter { it != cached.address }
            } else {
                listOf(cached.address) + v4List.filter { it != cached.address }
            }
            val fallbackList = if (cached.family == Family.V6) v4List else usableV6
            Log.i(TAG, "$cacheKey: cache hit ${cached.family} (${cached.address.hostAddress}) on net=$networkKey")
            return raceFamilies(
                cacheKey = cacheKey,
                networkKey = networkKey,
                primary = preferredList,
                primaryFamily = cached.family,
                secondary = fallbackList,
                secondaryFamily = if (cached.family == Family.V6) Family.V4 else Family.V6,
                timeoutMs = timeoutMs,
                configureSocket = configureSocket,
                isCancelled = isCancelled
            )
        }

        // No cache: Happy Eyeballs tries IPv6 first, waits 250ms, then races IPv4 in parallel.
        Log.i(TAG, "$cacheKey: racing IPv6 (head start ${STAGGER_DELAY_MS}ms) vs IPv4 on net=$networkKey")
        return raceFamilies(
            cacheKey = cacheKey,
            networkKey = networkKey,
            primary = usableV6,
            primaryFamily = Family.V6,
            secondary = v4List,
            secondaryFamily = Family.V4,
            timeoutMs = timeoutMs,
            configureSocket = configureSocket,
            isCancelled = isCancelled
        )
    }

    /**
     * Connects to the first reachable base URL among [candidates] (e.g. an IPv6 DDNS
     * URL and an IPv4/Tailscale fallback URL) using the same 250ms Happy Eyeballs stagger
     * and per-network cache. Returns the winning base URL string (or the first candidate
     * if probing is inconclusive).
     */
    fun pickReachableUrl(
        candidates: List<String>,
        timeoutMs: Int = 2500
    ): String {
        val clean = candidates.map { it.trim().trimEnd('/') }.filter { it.isNotEmpty() }.distinct()
        if (clean.size <= 1) return clean.firstOrNull().orEmpty()

        val networkKey = currentNetworkKey()
        val cacheKey = "url:${clean.joinToString("|")}"
        val cached = routeCache[cacheKey]
        if (cached != null &&
            cached.networkKey == networkKey &&
            (SystemClock.elapsedRealtime() - cached.cachedAtMs) < CACHE_TTL_MS
        ) {
            val idx = if (cached.family == Family.V6) 0 else 1
            if (idx in clean.indices) return clean[idx]
        }

        val hasV6 = hasGlobalIpv6()
        val ordered = if (!hasV6 && clean.any { looksLikeIpv6Url(it) }) {
            // Skip IPv6-only URLs with 0ms delay when active network has no global IPv6.
            val nonV6 = clean.filterNot { looksLikeIpv6Url(it) }
            if (nonV6.isNotEmpty()) return nonV6.first()
            clean
        } else {
            clean
        }

        val winner = AtomicReference<String?>(null)
        val finished = AtomicBoolean(false)
        val latch = CountDownLatch(1)
        val doneCount = java.util.concurrent.atomic.AtomicInteger(0)

        fun probe(urlStr: String, index: Int) {
            if (finished.get()) return
            try {
                val parsed = java.net.URL(urlStr)
                val port = if (parsed.port > 0) parsed.port else if (parsed.protocol == "https") 443 else 80
                val sock = connect(
                    host = parsed.host,
                    port = port,
                    timeoutMs = timeoutMs,
                    isCancelled = { finished.get() }
                )
                sock.close()
                if (finished.compareAndSet(false, true)) {
                    winner.set(urlStr)
                    routeCache[cacheKey] = CacheEntry(
                        family = if (index == 0) Family.V6 else Family.V4,
                        address = InetAddress.getLoopbackAddress(),
                        networkKey = networkKey,
                        cachedAtMs = SystemClock.elapsedRealtime()
                    )
                    latch.countDown()
                }
            } catch (_: Exception) {
                if (doneCount.incrementAndGet() >= ordered.size) {
                    latch.countDown()
                }
            }
        }

        val first = ordered[0]
        raceExecutor.execute { probe(first, 0) }
        if (!latch.await(STAGGER_DELAY_MS, TimeUnit.MILLISECONDS)) {
            for (i in 1 until ordered.size) {
                raceExecutor.execute { probe(ordered[i], i) }
            }
            latch.await(timeoutMs.toLong() + 200L, TimeUnit.MILLISECONDS)
        }
        return winner.get() ?: ordered.first()
    }

    private fun looksLikeIpv6Url(urlStr: String): Boolean {
        return try {
            val host = java.net.URL(urlStr).host
            host.contains(':')
        } catch (_: Exception) {
            false
        }
    }

    private fun raceFamilies(
        cacheKey: String,
        networkKey: String,
        primary: List<InetAddress>,
        primaryFamily: Family,
        secondary: List<InetAddress>,
        secondaryFamily: Family,
        timeoutMs: Int,
        configureSocket: (Socket) -> Unit,
        isCancelled: () -> Boolean
    ): Socket {
        val winner = AtomicReference<Socket?>(null)
        val winnerFamily = AtomicReference<Family?>(null)
        val winnerAddr = AtomicReference<InetAddress?>(null)
        val lastError = AtomicReference<IOException?>(null)
        val activeSockets = ConcurrentHashMap.newKeySet<Socket>()
        val staggerLatch = CountDownLatch(1)
        val doneLatch = CountDownLatch(1)
        val remainingAttempts = java.util.concurrent.atomic.AtomicInteger(2)

        fun closeAllExcept(keep: Socket?) {
            for (s in activeSockets) {
                if (s !== keep) {
                    try {
                        s.close()
                    } catch (_: Exception) {
                    }
                }
            }
            activeSockets.clear()
        }

        fun runAttempt(addresses: List<InetAddress>, family: Family, isPrimary: Boolean) {
            try {
                val sock = connectFirst(
                    addresses = addresses,
                    port = cacheKey.substringAfterLast(':').toInt(),
                    timeoutMs = timeoutMs,
                    configureSocket = configureSocket,
                    isCancelled = { winner.get() != null || isCancelled() },
                    onSocketCreated = { activeSockets.add(it) }
                )
                if (winner.compareAndSet(null, sock)) {
                    winnerFamily.set(family)
                    winnerAddr.set(sock.inetAddress)
                    closeAllExcept(sock)
                    staggerLatch.countDown()
                    doneLatch.countDown()
                } else {
                    try {
                        sock.close()
                    } catch (_: Exception) {
                    }
                }
            } catch (e: IOException) {
                lastError.compareAndSet(null, e)
                if (isPrimary) {
                    staggerLatch.countDown()
                }
            } finally {
                if (remainingAttempts.decrementAndGet() == 0) {
                    doneLatch.countDown()
                }
            }
        }

        raceExecutor.execute { runAttempt(primary, primaryFamily, isPrimary = true) }

        staggerLatch.await(STAGGER_DELAY_MS, TimeUnit.MILLISECONDS)
        if (winner.get() == null && !isCancelled()) {
            raceExecutor.execute { runAttempt(secondary, secondaryFamily, isPrimary = false) }
        } else if (winner.get() != null || isCancelled()) {
            // Secondary was never launched; decrement so done wait finishes cleanly.
            remainingAttempts.decrementAndGet()
        }

        val deadlineMs = SystemClock.elapsedRealtime() + timeoutMs.toLong() + 500L
        while (winner.get() == null && remainingAttempts.get() > 0 && !isCancelled()) {
            val waitMs = (deadlineMs - SystemClock.elapsedRealtime()).coerceAtLeast(1L)
            if (doneLatch.await(waitMs.coerceAtMost(250L), TimeUnit.MILLISECONDS)) {
                break
            }
            if (SystemClock.elapsedRealtime() >= deadlineMs) {
                break
            }
        }

        val wonSocket = winner.get()
        if (wonSocket != null) {
            val fam = winnerFamily.get() ?: primaryFamily
            val addr = winnerAddr.get() ?: wonSocket.inetAddress
            putCache(cacheKey, fam, addr, networkKey)
            Log.i(TAG, "$cacheKey: winner $fam (${addr.hostAddress}) on net=$networkKey")
            return wonSocket
        }

        closeAllExcept(null)
        throw lastError.get() ?: IOException("Timed out connecting to $cacheKey")
    }

    @Throws(IOException::class)
    private fun connectFirst(
        addresses: List<InetAddress>,
        port: Int,
        timeoutMs: Int,
        configureSocket: (Socket) -> Unit,
        isCancelled: () -> Boolean,
        onSocketCreated: (Socket) -> Unit = {}
    ): Socket {
        var lastEx: IOException? = null
        for (addr in addresses) {
            if (isCancelled()) throw IOException("Cancelled")
            val socket = Socket()
            onSocketCreated(socket)
            try {
                configureSocket(socket)
                socket.connect(InetSocketAddress(addr, port), timeoutMs)
                if (isCancelled()) {
                    socket.close()
                    throw IOException("Cancelled")
                }
                return socket
            } catch (e: IOException) {
                lastEx = e
                try {
                    socket.close()
                } catch (_: Exception) {
                }
            }
        }
        throw lastEx ?: IOException("Failed to connect to port $port")
    }

    private fun getValidCache(cacheKey: String, networkKey: String): CacheEntry? {
        val entry = routeCache[cacheKey] ?: return null
        if (entry.networkKey != networkKey) return null
        if (SystemClock.elapsedRealtime() - entry.cachedAtMs > CACHE_TTL_MS) {
            routeCache.remove(cacheKey)
            return null
        }
        return entry
    }

    private fun putCache(cacheKey: String, family: Family, address: InetAddress?, networkKey: String) {
        if (address == null) return
        routeCache[cacheKey] = CacheEntry(
            family = family,
            address = address,
            networkKey = networkKey,
            cachedAtMs = SystemClock.elapsedRealtime()
        )
    }

    fun clearCache() {
        routeCache.clear()
    }
}
