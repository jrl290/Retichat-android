package com.newendian.retichat.service

import android.content.Context
import android.util.Log
import com.newendian.retichat.data.db.entity.InterfaceConfigEntity
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The public TCP backbones the stack uses when the user has configured no
 * interface of their own ("Default Public Endpoints" in Settings).
 *
 * At each start [selectFallbackEndpoints] tests them all at once and takes
 * the first [FALLBACK_ENDPOINT_COUNT] to accept a TCP connection, so a
 * backbone that is down costs nothing while others answer. Until 2026-10-21
 * they were tested one at a time, 5 s for each one down: with two of the
 * seven down, a cold start waited 5.5 s on average (up to 10.5 s) before the
 * stack began.
 *
 * A backbone that fails its test while another answers (the device was
 * online) is skipped at later starts for [SKIP_MS], then tested again; one
 * that answers is taken off the list. A start where none answers (offline)
 * marks none. Skipped backbones are tested only when the others can't make
 * up three. Same on iOS (DefaultEndpointManager.swift).
 *
 * The gateway's servers come first (James, 2026-11-28: "The gateway's
 * list"). retichat.com lists the public servers the house gateway is
 * connected to ([GATEWAY_SERVERS_URL], Reticulum-post GatewayServers): a
 * phone on one of them reaches our node through the gateway in one step,
 * where a route through some other server can go stale. The list is fetched
 * while the seven are tested; its servers are tested when it comes, those
 * that answer are taken first, and the rest as before. The list and its
 * tests are given until [PROBE_TIMEOUT_MS] after the start; the skip list is
 * for the seven only. With no list (retichat.com unreachable, or none), the
 * pick is as before.
 */
object DefaultEndpointManager {

    private const val TAG = "DefaultEndpoint"

    /** Well-known public Reticulum TCP endpoints. Keep in sync with iOS. */
    private val ENDPOINTS = listOf(
        "rns.noderage.org" to 4242,
        "rns.michmesh.net" to 7822,
        "world.reticulum.is" to 3400,
        "rmap.world" to 4242,
        "vjs.hu" to 5858,
        "202.61.243.41" to 4965,
        "45.77.109.86" to 4965,
    )

    /** Mirror iOS: inject three invisible fallback backbones when needed. */
    const val FALLBACK_ENDPOINT_COUNT = 3

    // Match iOS: a default backbone only counts as usable if TCP connect
    // succeeds within the same 5-second budget the stack treats as real.
    private const val PROBE_TIMEOUT_MS = 5_000L

    /**
     * How long a backbone that failed its test is skipped (James, 2026-10-21:
     * "Add a blacklist also").
     */
    const val SKIP_MS = 24 * 60 * 60 * 1000L

    /** The servers the house gateway is connected to, for every Retichat to connect to first. */
    const val GATEWAY_SERVERS_URL = "https://retichat.com/reticulum/v1/servers"

    /** More than the gateway holds (it holds two), as retichat.com allows. */
    const val MAX_LISTED = 8

    /** User-facing label for the invisible fallback backbone pool. */
    const val DEFAULT_NAME = "Default Public Endpoints"

    private val _inUse = MutableStateFlow<List<Pair<String, Int>>>(emptyList())

    /**
     * The backbones in the running stack's config, for Settings. Empty when
     * the stack uses the user's own interfaces or Default TCP is off.
     */
    val inUse: StateFlow<List<Pair<String, Int>>> = _inUse.asStateFlow()

    fun setInUse(endpoints: List<Pair<String, Int>>) {
        _inUse.value = endpoints
    }

    /** Runs the tests still going after the pick, and records their outcome. */
    private val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** The backbones for this start: the first three to answer. */
    suspend fun selectFallbackEndpoints(context: Context): List<Pair<String, Int>> {
        val now = System.currentTimeMillis()
        val failedAt = decodeSkipList(UserPreferences.backboneSkipList(context))
        val skipped = ENDPOINTS.filter { isSkipped(failedAt, it, now) }
        var gateway: List<Pair<String, Int>>? = null
        val picked = pick(
            order = ENDPOINTS.shuffled(),
            failedAt = failedAt,
            now = now,
            timeoutMs = PROBE_TIMEOUT_MS,
            background = background,
            probe = { probeConnectability(it, PROBE_TIMEOUT_MS.toInt()) },
            record = { next ->
                UserPreferences.setBackboneSkipList(context, encodeSkipList(next))
                if (next.keys != failedAt.keys) {
                    Log.i(TAG, "Skipped for 24 h after a failed test: ${next.keys.sorted().ifEmpty { listOf("none") }.joinToString()}")
                }
            },
            listed = { withContext(Dispatchers.IO) { fetchGatewayServers() }.also { gateway = it } },
        )
        Log.i(
            TAG,
            "Picked ${picked.joinToString { key(it) }} in ${System.currentTimeMillis() - now} ms" +
                "; the gateway's: ${gateway?.joinToString { key(it) }?.ifEmpty { "none" } ?: "no answer"}" +
                if (skipped.isEmpty()) "" else "; skipped (failed before): ${skipped.joinToString { key(it) }}",
        )
        return picked
    }

    /** What [pick] waits on: a test's answer, or the gateway's list. */
    private sealed interface PickEvent {
        data class Tested(val endpoint: Pair<String, Int>, val ok: Boolean) : PickEvent
        data class Listed(val servers: List<Pair<String, Int>>) : PickEvent
    }

    /**
     * Tests [order]'s backbones at once and returns the first
     * [FALLBACK_ENDPOINT_COUNT] to answer, in the order they answered. Those
     * [failedAt] marks within [SKIP_MS] are tested only once the rest can't
     * make up three. Fewer answering are padded in [order], skipped ones
     * last, so the stack has backbones to reconnect to once the network is
     * back. Tests still running carry on in [background]; when all are done,
     * [record] gets the updated skip list.
     *
     * [listed], the gateway's servers, is asked at the same time and given
     * [timeoutMs]. Its servers are tested when it answers, skipped or not, in
     * what is left of [timeoutMs]; those that answer come first, and the pick
     * waits for them as long as they may. Their tests are not in the skip
     * list, unless the seven's own test was already running.
     */
    internal suspend fun pick(
        order: List<Pair<String, Int>>,
        failedAt: Map<String, Long>,
        now: Long,
        timeoutMs: Long,
        background: CoroutineScope,
        probe: suspend (Pair<String, Int>) -> Boolean,
        record: (Map<String, Long>) -> Unit,
        listed: (suspend () -> List<Pair<String, Int>>)? = null,
    ): List<Pair<String, Int>> {
        val started = System.nanoTime()
        val left = { (timeoutMs - (System.nanoTime() - started) / 1_000_000).coerceAtLeast(0) }
        val skipped = order.filter { isSkipped(failedAt, it, now) }
        val fresh = order.filterNot { it in skipped }
        val events = Channel<PickEvent>(Channel.UNLIMITED)
        // The seven's tests at the full timeout, which the skip list is made of.
        val counted = mutableListOf<Deferred<Pair<Pair<String, Int>, Boolean>>>()
        val inFlight = mutableSetOf<Pair<String, Int>>()
        val results = LinkedHashMap<Pair<String, Int>, Boolean>()
        fun test(endpoints: List<Pair<String, Int>>, withinMs: Long, counts: Boolean) {
            for (endpoint in endpoints) {
                if (endpoint in inFlight || endpoint in results) continue
                inFlight += endpoint
                val answer = CompletableDeferred<Boolean>()
                background.launch { answer.complete(runCatching { probe(endpoint) }.getOrDefault(false)) }
                val test = background.async {
                    // The connect has its own timeout; a name lookup has none.
                    val ok = withTimeoutOrNull(withinMs) { answer.await() } ?: false
                    events.send(PickEvent.Tested(endpoint, ok))
                    endpoint to ok
                }
                if (counts) counted += test
            }
        }

        var listing = listed != null
        var gateway: List<Pair<String, Int>> = emptyList()
        if (listed != null) {
            background.launch {
                val servers = withTimeoutOrNull(timeoutMs) { runCatching { listed() }.getOrDefault(emptyList()) }
                events.send(PickEvent.Listed(servers ?: emptyList()))
            }
        }
        test(fresh, timeoutMs, counts = true)
        var skippedTested = false
        while (true) {
            val answered = results.count { it.value }
            val settled = !listing && gateway.all { it in results }
            if (settled && answered >= FALLBACK_ENDPOINT_COUNT) break
            if (!skippedTested && !listing && answered + inFlight.size < FALLBACK_ENDPOINT_COUNT) {
                skippedTested = true
                test(skipped, timeoutMs, counts = true)
            }
            if (inFlight.isEmpty() && !listing) break
            when (val event = events.receive()) {
                is PickEvent.Listed -> {
                    listing = false
                    gateway = event.servers
                    test(gateway, left(), counts = false)
                }
                is PickEvent.Tested -> {
                    inFlight -= event.endpoint
                    results[event.endpoint] = event.ok
                }
            }
        }

        val all = counted.toList()
        background.launch { record(updatedSkipList(failedAt, all.awaitAll(), now)) }
        val answered = results.filterValues { it }.keys.toList()
        return (answered.filter { it in gateway } + answered.filterNot { it in gateway } + fresh + skipped)
            .distinct().take(FALLBACK_ENDPOINT_COUNT)
    }

    /**
     * The skip list after a start's tests: expired entries dropped, and, if
     * any backbone answered, each that failed marked [now] and each that
     * answered cleared. With none answering the device was offline, which
     * says nothing about the backbones.
     */
    internal fun updatedSkipList(
        failedAt: Map<String, Long>,
        results: List<Pair<Pair<String, Int>, Boolean>>,
        now: Long,
    ): Map<String, Long> {
        val next = failedAt.filterValues { now - it in 0 until SKIP_MS }.toMutableMap()
        if (results.none { it.second }) return next
        for ((endpoint, ok) in results) {
            if (ok) next.remove(key(endpoint)) else next[key(endpoint)] = now
        }
        return next
    }

    internal fun isSkipped(failedAt: Map<String, Long>, endpoint: Pair<String, Int>, now: Long): Boolean =
        failedAt[key(endpoint)]?.let { now - it in 0 until SKIP_MS } ?: false

    internal fun key(endpoint: Pair<String, Int>): String = "${endpoint.first}:${endpoint.second}"

    /** "host:port=epochMs" entries, comma-separated, as stored in the preferences. */
    internal fun encodeSkipList(failedAt: Map<String, Long>): String =
        failedAt.entries.sortedBy { it.key }.joinToString(",") { "${it.key}=${it.value}" }

    internal fun decodeSkipList(text: String): Map<String, Long> =
        text.split(',').mapNotNull { entry ->
            val at = entry.substringAfterLast('=', "").toLongOrNull() ?: return@mapNotNull null
            entry.substringBeforeLast('=') to at
        }.toMap()

    /**
     * GET /v1/servers's answer, `{"servers": [{"host": …, "port": …}, …]}`:
     * at most [MAX_LISTED], each a plain host (letters, digits, dots,
     * hyphens, an IPv6 address's colons) with a port, without repeats.
     * Read by pattern, since org.json is only a stub in unit tests; anything
     * else gives none. Same on iOS (FallbackBackbones.parseServers). Every
     * `]` and `}` is escaped: Android's regex engine is ICU's, which refuses
     * some that the JVM's takes as they are.
     */
    internal fun parseServers(json: String): List<Pair<String, Int>> {
        val list = Regex("\"servers\"\\s*:\\s*\\[(.*)\\]", RegexOption.DOT_MATCHES_ALL).find(json)?.groupValues?.get(1)
            ?: return emptyList()
        return Regex("\\{([^\\{\\}]*)\\}").findAll(list).mapNotNull { entry ->
            val fields = entry.groupValues[1]
            val host = Regex("\"host\"\\s*:\\s*\"([^\"\\\\]*)\"").find(fields)?.groupValues?.get(1)
            val port = Regex("\"port\"\\s*:\\s*(\\d{1,5})(?![\\d.])").find(fields)?.groupValues?.get(1)?.toIntOrNull()
            if (host == null || port == null || port !in 1..65535 || host.length !in 1..253 ||
                !host.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in ".-:" }
            ) {
                null
            } else {
                host.lowercase() to port
            }
        }.distinct().take(MAX_LISTED).toList()
    }

    /**
     * The gateway's servers, from retichat.com: none when the answer is not
     * that list, and the log says why. The request carries nothing about the
     * phone.
     */
    private fun fetchGatewayServers(): List<Pair<String, Int>> = runCatching {
        val connection = URL(GATEWAY_SERVERS_URL).openConnection() as HttpURLConnection
        connection.connectTimeout = PROBE_TIMEOUT_MS.toInt()
        connection.readTimeout = PROBE_TIMEOUT_MS.toInt()
        connection.useCaches = false
        connection.setRequestProperty("Accept", "application/json")
        try {
            val status = connection.responseCode
            if (status == HttpURLConnection.HTTP_OK) {
                val text = connection.inputStream.bufferedReader().use { it.readText() }
                parseServers(text).also { if (it.isEmpty()) Log.i(TAG, "The gateway's servers: retichat.com listed none (${text.take(120)})") }
            } else {
                Log.w(TAG, "The gateway's servers: retichat.com answered HTTP $status")
                emptyList()
            }
        } finally {
            connection.disconnect()
        }
    }.getOrElse { error ->
        Log.w(TAG, "The gateway's servers: no answer from retichat.com (${error.javaClass.simpleName}: ${error.message})")
        emptyList()
    }

    /** Build synthetic fallback interfaces. Never persisted to Room. */
    fun fallbackInterfaceConfigs(endpoints: List<Pair<String, Int>>): List<InterfaceConfigEntity> =
        endpoints.mapIndexed { idx, (host, port) ->
            InterfaceConfigEntity(
                id = -(idx + 1L),
                name = "DefaultBackbone${idx + 1}",
                type = "TCPClientInterface",
                enabled = true,
                configJson = """{"target_host":"$host","target_port":"$port"}""",
            )
        }

    private fun probeConnectability(endpoint: Pair<String, Int>, timeoutMs: Int): Boolean =
        runCatching {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(endpoint.first, endpoint.second), timeoutMs)
                true
            }
        }.getOrDefault(false)
}
