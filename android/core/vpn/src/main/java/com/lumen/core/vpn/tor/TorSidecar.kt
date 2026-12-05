package com.lumen.core.vpn.tor

import android.content.Context
import com.lumen.core.config.mixnet.MixNetDetour
import com.lumen.core.config.tor.torSlotPort
import com.lumen.core.vpn.VpnLogBus
import com.lumen.core.vpn.mixnet.MixNetRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.min

/**
 * Connects through Tor. Several bridges are tried at once, each in its own Tor instance
 * ("slot"). The first instance whose traffic really passes an HTTP check wins; the others
 * are stopped. Without the tor binary only one bridge is tried at a time.
 */
object TorSidecar {
    private const val TAG = "TOR"
    private const val SLOT_TIMEOUT_MS = 240_000L
    private const val RACE_TIMEOUT_MS = 480_000L
    private const val POLL_MS = 500L
    const val MAX_PARALLEL = 3
    /** How long the second pinned instance may take after the first one works. */
    private const val PINNED_WAIT_MS = 90_000L

    /** True while two instances run, each pinned to one network (combined SIM + Wi-Fi mode). */
    @Volatile private var pinned = false
    private val bootstrapRe = Regex("Bootstrapped (\\d+)%")

    /** One bridge to try. */
    /** [exit] is the country the exit relay must be in; [geoip] and [geoip6] are its GeoIP files. */
    data class Candidate(
        val transport: String,
        val line: String,
        val exit: String = "",
        val geoip: String = "",
        val geoip6: String = "",
    )

    /** The instance that connected: its SOCKS port is where the VPN sends traffic. */
    class Winner(val port: Int, val transport: String, val line: String)

    private val _progress = MutableStateFlow(-1)

    /** Bootstrap percent of the best running instance, or -1 when no Tor run is starting. */
    val progress: StateFlow<Int> = _progress.asStateFlow()

    private val slotPct = ConcurrentHashMap<Int, Int>()

    /**
     * Tries [candidates] and returns the first working one. Throws with a readable reason when
     * none works in time.
     */
    suspend fun connect(context: Context, candidates: List<Candidate>): Winner {
        require(candidates.isNotEmpty()) { "No Tor bridge to try" }
        stop(context)
        val binary = TorRunnerService.torBinary(context)
        if (candidates.size > 1 && !binary.exists()) {
            val nearby = runCatching {
                File(context.applicationInfo.nativeLibraryDir).list()?.filter { it.contains("tor") }?.joinToString(", ")
            }.getOrNull().orEmpty()
            VpnLogBus.warning(TAG, "tor binary ${binary.name} is not packaged; trying one bridge at a time. Found: $nearby")
        }
        // Combined SIM + Wi-Fi with both networks up: one Tor instance per network, balanced locally.
        if (binary.exists() && MixNetRuntime.isRunning && MixNetRuntime.bothLinksUp()) {
            pinned = true
            val won = racePinned(context, ConcurrentLinkedQueue(candidates), ConcurrentLinkedQueue())
            if (won.isNotEmpty()) return finishPinned(won)
            VpnLogBus.warning(TAG, "Pinned Tor instances did not connect; trying the shared path")
            pinned = false
        }
        val slots = if (candidates.size > 1 && binary.exists()) min(MAX_PARALLEL, candidates.size) else 1
        val queue = ConcurrentLinkedQueue(candidates)
        val remaining = AtomicInteger(slots)
        val winnerSlot = AtomicInteger(-1)
        val done = CompletableDeferred<Winner>()
        val failures = ConcurrentLinkedQueue<String>()
        _progress.value = 0
        VpnLogBus.info(TAG, "Trying ${candidates.size} bridge(s) on $slots instance(s)")
        val winner = withTimeoutOrNull(RACE_TIMEOUT_MS) {
            coroutineScope {
                val jobs = (0 until slots).map { slot ->
                    launch(Dispatchers.IO) {
                        try {
                            while (!done.isCompleted) {
                                val next = queue.poll() ?: break
                                val w = runCandidate(context, slot, next, failures)
                                if (w != null) {
                                    // Only the first working slot may win; a late one stops itself.
                                    if (winnerSlot.compareAndSet(-1, slot)) done.complete(w) else stopSlot(context, slot)
                                    break
                                }
                            }
                        } finally {
                            if (remaining.decrementAndGet() == 0) {
                                done.completeExceptionally(
                                    IllegalStateException(failures.lastOrNull() ?: "No Tor bridge connected")
                                )
                            }
                        }
                    }
                }
                val result = done.await()
                jobs.forEachIndexed { slot, job -> if (slot != winnerSlot.get()) job.cancel() }
                result
            }
        }
        if (winner == null) {
            stop(context)
            throw IllegalStateException("No Tor bridge connected in time (${failures.size} failed)")
        }
        _progress.value = 100
        VpnLogBus.info(TAG, "Tor is ready on 127.0.0.1:${winner.port} via ${winner.transport}")
        return winner
    }

    /**
     * Two instances, one pinned to Wi-Fi and one to the mobile network. Each takes candidates until
     * one works. After the first success the other gets [PINNED_WAIT_MS] more.
     */
    private suspend fun racePinned(
        context: Context,
        queue: ConcurrentLinkedQueue<Candidate>,
        failures: ConcurrentLinkedQueue<String>,
    ): List<Winner> = coroutineScope {
        _progress.value = 0
        val winners = ConcurrentLinkedQueue<Winner>()
        val jobs = (0 until 2).map { slot ->
            launch(Dispatchers.IO) {
                while (true) {
                    val next = queue.poll() ?: break
                    val w = runCandidate(context, slot, next, failures)
                    if (w != null) {
                        winners.add(w)
                        break
                    }
                }
            }
        }
        withTimeoutOrNull(RACE_TIMEOUT_MS) {
            while (winners.isEmpty() && jobs.any { it.isActive }) delay(POLL_MS)
        }
        if (winners.isNotEmpty()) withTimeoutOrNull(PINNED_WAIT_MS) { jobs.forEach { it.join() } }
        jobs.forEach { if (it.isActive) it.cancel() }
        winners.toList()
    }

    /** One working instance is used directly; two are balanced by [TorBalancer]. */
    private fun finishPinned(won: List<Winner>): Winner {
        val winner = if (won.size > 1) {
            TorBalancer.start(won.map { it.port })
            Winner(TorBalancer.PORT, "balanced", won[0].line)
        } else {
            won[0]
        }
        _progress.value = 100
        val how = if (won.size > 1) "${won.size} instances, Wi-Fi and mobile" else "one instance"
        VpnLogBus.info(TAG, "Tor is ready on 127.0.0.1:${winner.port} via ${winner.transport} ($how)")
        return winner
    }

    /**
     * Runs one bridge through MixNet when it is on. If Tor refuses its config because of that
     * setting, the same bridge is tried once more without MixNet, and Tor's warning is logged.
     */
    private suspend fun runCandidate(
        context: Context,
        slot: Int,
        cand: Candidate,
        failures: ConcurrentLinkedQueue<String>,
    ): Winner? {
        val mixed = MixNetRuntime.isRunning
        val before = failures.size
        val first = runSlot(context, slot, cand, failures, upstream = mixed)
        if (first != null || !mixed) return first
        val reason = failures.toList().drop(before).lastOrNull().orEmpty()
        // Refused config, or no progress at all through MixNet: the same bridge is tried once directly.
        val refused = reason.contains("Reading config failed")
        val stalled = reason.contains("stopped at 0%")
        if (!refused && !stalled) return null
        val warning = torWarning(context, slot)
        VpnLogBus.warning(TAG, "${cand.transport}: Tor did not connect through MixNet ($warning); trying without MixNet")
        return runSlot(context, slot, cand, failures, upstream = false)
    }

    /** The first warning or error Tor printed in this slot's run, for the log. */
    private fun torWarning(context: Context, slot: Int): String = runCatching {
        File(TorRunnerService.slotDir(context, slot), "stdout.log").readLines()
            .firstOrNull { it.contains("[warn]") || it.contains("[err]") }
            ?.substringAfter("] ")?.take(200)
    }.getOrNull() ?: "no warning in the Tor output"

    /** Runs one bridge in [slot]. Returns the winner, or null after stopping the slot. */
    private suspend fun runSlot(
        context: Context,
        slot: Int,
        cand: Candidate,
        failures: ConcurrentLinkedQueue<String>,
        upstream: Boolean = true,
    ): Winner? {
        val port = torSlotPort(slot)
        val dir = TorRunnerService.slotDir(context, slot).apply { mkdirs() }
        val log = File(dir, "tor.log")
        var result: Winner? = null
        try {
            stopIfActive(context, slot)
            waitForPortFree(port)
            log.delete()
            TorRunnerService.stateFile(context, slot).delete()
            slotPct[slot] = 0
            publish()
            val cfg = JSONObject()
                .put("socks", port)
                // Only when the MixNet server is really listening; otherwise Tor would find no route at all.
                .put("upstream_socks", upstreamPort(slot, upstream))
                .put("log", log.absolutePath)
                .put("bridges", JSONArray().put(cand.line))
                .put("exit_country", cand.exit)
                .put("geoip_file", cand.geoip)
                .put("geoip6_file", cand.geoip6)
            TorRunnerService.start(context, slot, cfg.toString())
            result = waitForCircuit(context, slot, port, cand, log)
        } catch (c: CancellationException) {
            stopSlot(context, slot)
            throw c
        } catch (e: Exception) {
            val reason = "${cand.transport}: ${e.message ?: e.javaClass.simpleName}"
            failures.add(reason)
            VpnLogBus.warning(TAG, reason)
        }
        if (result == null) stopSlot(context, slot)
        return result
    }

    /**
     * The MixNet port this instance dials through: the pinned port of its network when two
     * instances run, the shared MixNet port otherwise, and none when MixNet is off.
     */
    private fun upstreamPort(slot: Int, upstream: Boolean): Int = when {
        !upstream || !MixNetRuntime.isRunning -> 0
        pinned -> MixNetRuntime.pinnedPortFor(slot)
        else -> MixNetDetour.PORT
    }

    /** Waits for bootstrap, then checks that traffic really leaves through the circuit. */
    private suspend fun waitForCircuit(
        context: Context,
        slot: Int,
        port: Int,
        cand: Candidate,
        log: File,
    ): Winner? {
        val start = System.currentTimeMillis()
        val deadline = start + SLOT_TIMEOUT_MS
        var best = -1
        var lastChange = start
        val stallMs = if (cand.transport == "snowflake" || cand.transport == "meek_lite") 100_000L else 50_000L
        val stateFile = TorRunnerService.stateFile(context, slot)
        while (System.currentTimeMillis() < deadline) {
            delay(POLL_MS)
            val state = runCatching { stateFile.readText().trim() }.getOrDefault("")
            if (state.startsWith("error:")) throw IllegalStateException(state.removePrefix("error:"))
            val text = runCatching { log.readText() }.getOrDefault("")
            text.lines().lastOrNull { it.contains("[err]") }?.let {
                throw IllegalStateException("Tor: ${it.substringAfter("] ").take(160)}")
            }
            val pct = bootstrapRe.findAll(text).lastOrNull()?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val now = System.currentTimeMillis()
            if (pct > best) {
                best = pct
                lastChange = now
                slotPct[slot] = pct
                publish()
            }
            if (pct >= 100) {
                if (probe(port)) return Winner(port, cand.transport, cand.line)
                throw IllegalStateException("${cand.transport}: connected, but the internet check failed")
            }
            if (now - lastChange > stallMs) throw IllegalStateException("${cand.transport}: stopped at $best%")
        }
        throw IllegalStateException("${cand.transport}: timed out at $best%")
    }

    private suspend fun probe(port: Int): Boolean = withContext(Dispatchers.IO) { TorProbe.check(port) }

    private fun publish() {
        _progress.value = slotPct.values.maxOrNull() ?: 0
    }

    private fun stopSlot(context: Context, slot: Int) {
        TorRunnerService.stop(context, slot)
        slotPct.remove(slot)
        publish()
    }

    /** Stops [slot] only when it is still running, so idle slots do not start processes for nothing. */
    private fun stopIfActive(context: Context, slot: Int) {
        val state = runCatching { TorRunnerService.stateFile(context, slot).readText().trim() }.getOrDefault("")
        if (state.isNotEmpty() && state != "stopped" && !state.startsWith("error:")) stopSlot(context, slot)
    }

    /** Stops every running Tor instance. Safe to call when nothing is running. */
    fun stop(context: Context) {
        TorBalancer.stop()
        pinned = false
        for (slot in 0 until MAX_PARALLEL) stopIfActive(context, slot)
        slotPct.clear()
        _progress.value = -1
    }

    /** The old process releases the SOCKS port a moment after it is told to stop. */
    private suspend fun waitForPortFree(port: Int) {
        repeat(20) {
            if (portFree(port)) return
            delay(250)
        }
    }

    private fun portFree(port: Int): Boolean = try {
        ServerSocket(port, 1, InetAddress.getByName("127.0.0.1")).close()
        true
    } catch (_: Exception) {
        false
    }
}
