package dev.steamshelf.agent

import dev.steamshelf.session.ProcessSample
import dev.steamshelf.session.SessionReport
import dev.steamshelf.session.SessionReportBatch
import dev.steamshelf.session.SessionTracker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

/**
 * Coordinates process sampling, pure [SessionTracker] segmentation, write-ahead [OfflineSpool] persistence,
 * and batched delivery to the user's own server.
 *
 * Invariants:
 * 1. Newly closed intervals are appended to the spool BEFORE any HTTP request is attempted (write-ahead spool).
 *    A crash after the server ingests but before local spool removal simply re-sends identical deterministic
 *    report IDs on restart; the server dedupes by `id` and replies `duplicate`, and spool entries are then removed.
 * 2. `SessionTracker` keeps tracking local active time even when the server is unreachable, token is in auth
 *    cooldown, or rate-limited. Upload failures only defer network attempts; they never pause local measurement.
 * 3. Upload removal uses ONLY the exact `sentIds` captured before the HTTP call, so reports appended while the
 *    request was in flight are never removed by an earlier response.
 * 4. Token is never logged and never written to the spool (spool stores [SessionReport] objects only).
 */
class SessionAgentRuntime(
    private val config: AgentConfig,
    private val client: SessionAgentHttpClient,
    private val spool: OfflineSpool,
    private val processSource: suspend () -> List<ProcessSample>,
    private val clock: () -> Long = System::currentTimeMillis,
    private val sleep: suspend (Long) -> Unit = { delay(it) },
    private val onLog: (String) -> Unit = {},
    private val authCooldownMs: Long = 15L * 60_000L,
    private val tokenProvider: () -> String = { config.token },
    private val networkBackoffMs: List<Long> = listOf(5_000L, 15_000L, 60_000L, 300_000L),
) {
    init {
        require(authCooldownMs >= 0L) { "authCooldownMs must be >= 0" }
        require(networkBackoffMs.isNotEmpty() && networkBackoffMs.all { it >= 0L }) { "networkBackoffMs must be non-empty and non-negative" }
    }

    val tracker: SessionTracker = SessionTracker(
        flushIntervalMs = config.flushIntervalSeconds * 1_000L,
        maxSegmentMs = config.maxSegmentMinutes.toLong() * 60_000L,
        sleepGapMs = SessionTracker.DEFAULT_SLEEP_GAP_MS,
    )

    private val mutex = Mutex()

    @Volatile
    private var closed = false

    private var consecutiveFailures = 0
    private var nextNetworkAttemptAtMs = 0L
    private var authCooldownUntilMs = 0L
    private var authFailedToken: String? = null
    private var hadAuthFailure = false
    private var missingTokenLogged = false

    private val serverBaseUrl: String get() = config.serverUrl.trim().trimEnd('/')

    /** One poll + write-ahead spool + backlog upload pass (respecting network backoff and auth cooldown). */
    suspend fun tick() = mutex.withLock {
        if (closed) return@withLock
        runTickLocked(flushOpenSegments = false, ignoreBackoff = false)
    }

    /**
     * Runs a single sampling/spool/network pass. With [flushAll] = true (used by CLI `--once`), open intervals
     * are flushed from the tracker at `lastSeenMs` into the spool first, and network backoff is bypassed once so
     * a one-shot cron invocation uploads everything it can.
     */
    suspend fun runOnce(flushAll: Boolean = false) = mutex.withLock {
        if (closed) return@withLock
        runTickLocked(flushOpenSegments = flushAll, ignoreBackoff = flushAll)
    }

    /** Runs until cancelled. Always performs [shutdown] in `NonCancellable` on exit. */
    suspend fun runForever() {
        try {
            while (currentCoroutineContext().isActive && !closed) {
                try {
                    tick()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    onLog("Error inesperado en ciclo del agente / unexpected tick error: ${e.javaClass.simpleName}")
                }
                sleep(nextSleepMs())
            }
        } finally {
            withContext(NonCancellable) { shutdown() }
        }
    }

    /**
     * Idempotent graceful shutdown: stops accepting new ticks, flushes all open intervals to the spool at
     * `min(now, lastSeenMs)`, and makes ONE bounded (<=5s) best-effort upload attempt in `NonCancellable`.
     * Unreachable servers or errors never throw out of shutdown and never discard the spool.
     */
    suspend fun shutdown() = withContext(NonCancellable) {
        mutex.withLock {
            if (!closed) {
                closed = true
                val remaining = try {
                    tracker.flushAll(clock())
                } catch (e: Exception) {
                    onLog("Error cerrando intervalos al salir / tracker flush failed: ${e.javaClass.simpleName}")
                    emptyList()
                }
                if (remaining.isNotEmpty()) appendSafely(remaining)
                try {
                    withTimeoutOrNull(FINAL_SEND_TIMEOUT_MS) {
                        try {
                            uploadLoopLocked(ignoreBackoff = true)
                        } catch (e: CancellationException) {
                            // withTimeoutOrNull handles its own timeout; propagate outer cancellation if any.
                            throw e
                        } catch (e: Exception) {
                            onLog("Envío final best-effort no completado; spool conserva pendientes / final send incomplete: ${e.javaClass.simpleName}")
                        }
                    }
                } catch (e: Exception) {
                    onLog("Envío final omitido / final upload skipped: ${e.javaClass.simpleName}")
                }
            }
        }
        Unit
    }

    /** Alias for [shutdown]. */
    suspend fun close() = shutdown()

    fun isClosed(): Boolean = closed

    private suspend fun runTickLocked(flushOpenSegments: Boolean, ignoreBackoff: Boolean) {
        val now = clock()
        val sampled: List<ProcessSample>? = try {
            processSource()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Do NOT feed emptyList() on scan failure — that would look like every game exited.
            onLog("Fallo al leer procesos; se conserva estado / process scan failed, keeping state: ${e.javaClass.simpleName}")
            null
        }
        if (sampled != null) {
            val emitted = tracker.tick(sampled, now, config.rules)
            if (emitted.isNotEmpty()) appendSafely(emitted)
        }
        if (flushOpenSegments) {
            val flushed = tracker.flushAll(clock())
            if (flushed.isNotEmpty()) appendSafely(flushed)
        }
        uploadLoopLocked(ignoreBackoff = ignoreBackoff)
    }

    private suspend fun appendSafely(reports: List<SessionReport>) {
        try {
            spool.append(reports)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onLog("No se pudo escribir en el spool / failed to append to spool: ${e.javaClass.simpleName} (${reports.size} intervalos)")
        }
    }

    private suspend fun uploadLoopLocked(ignoreBackoff: Boolean) {
        if (spool.size() == 0) return
        val now = clock()
        val currentToken = tokenProvider().trim()

        if (currentToken.isBlank() || currentToken == PLACEHOLDER_TOKEN) {
            if (!missingTokenLogged) {
                missingTokenLogged = true
                onLog("Token de agente vacío o placeholder: intervalos guardados solo en spool local. Configura STEAMSHELF_AGENT_TOKEN.")
            }
            return
        }
        missingTokenLogged = false

        // Auth cooldown: 0 HTTP requests while active, unless token changed (resume immediately).
        if (authCooldownUntilMs > now) {
            if (authFailedToken != null && currentToken != authFailedToken) {
                authCooldownUntilMs = 0L
                authFailedToken = null
                onLog("Token cambiado; reanudando envío / token changed, resuming uploads")
            } else {
                return
            }
        } else if (authCooldownUntilMs != 0L) {
            // Cooldown expired: allow a retry now.
            authCooldownUntilMs = 0L
        }

        if (!ignoreBackoff && now < nextNetworkAttemptAtMs) return

        var batches = 0
        val maxBatchesPerTick = 250 // Bound work per pass (25,000 reports); remaining spool continues next tick.
        while (batches < maxBatchesPerTick && spool.size() > 0) {
            val sent = spool.peek(MAX_BATCH_SIZE)
            if (sent.isEmpty()) break
            val sentIds = sent.map { it.id }
            val batch = SessionReportBatch(
                agentId = config.agentId,
                deviceLabel = config.deviceLabel,
                reports = sent,
            )
            val ack = try {
                client.sendBatch(serverBaseUrl, currentToken, batch)
            } catch (e: CancellationException) {
                throw e
            } catch (e: AgentAuthException) {
                authCooldownUntilMs = clock() + authCooldownMs
                authFailedToken = currentToken
                hadAuthFailure = true
                consecutiveFailures = 0
                nextNetworkAttemptAtMs = 0L
                onLog("Token rechazado (401/403): crea un token de agente en Ajustes del servidor (spool conservado, pausa ${authCooldownMs / 60_000} min)")
                break
            } catch (e: AgentBadRequestException) {
                // HTTP 400/422 permanently rejects the batch envelope. Remove ONLY the sent IDs from active spool
                // (never touch concurrently added reports) and stop this network pass so a systemic proxy 400 can't
                // drain unrelated batches. Report IDs in a 2xx ack.errors map are handled via removeHandled instead.
                try {
                    spool.removeIds(sentIds.toSet())
                    onLog("Servidor rechazó el lote (HTTP ${e.statusCode}): ${sent.size} intervalos retirados del spool para evitar bucle 400 / poison batch dropped")
                } catch (ce: CancellationException) {
                    throw ce
                } catch (ex: Exception) {
                    onLog("Error retirando lote rechazado del spool / failed removing rejected batch: ${ex.javaClass.simpleName}")
                }
                break
            } catch (e: AgentRetryableException) {
                recordNetworkFailure(e.retryAfterSeconds)
                break
            } catch (e: AgentHttpException) {
                // e.g. 404/413/other non-2xx — transient from agent's perspective; spool retained.
                recordNetworkFailure(null)
                break
            } catch (e: IOException) {
                recordNetworkFailure(null)
                break
            }

            // HTTP 2xx: remove all sentIds (accepted/duplicate removed; ack.errors items permanently rejected removed).
            try {
                spool.removeHandled(ack, sentIds)
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                // Server already has deterministic IDs; retrying later is deduped server-side.
                onLog("No se pudo limpiar spool tras ack; reintento seguro por ID / failed to prune spool after ack: ${ex.javaClass.simpleName}")
                break
            }

            consecutiveFailures = 0
            nextNetworkAttemptAtMs = 0L
            authCooldownUntilMs = 0L
            authFailedToken = null
            if (hadAuthFailure) {
                hadAuthFailure = false
                onLog("Autenticación correcta de nuevo; envío reanudado / auth recovered, uploads resumed")
            }
            batches++
        }
    }

    private fun recordNetworkFailure(retryAfterSeconds: Long?) {
        consecutiveFailures = (consecutiveFailures + 1).coerceAtMost(1_000)
        val baseDelayMs = networkBackoffMs[minOf(consecutiveFailures - 1, networkBackoffMs.lastIndex).coerceAtLeast(0)]
        val retryDelayMs = when {
            retryAfterSeconds == null -> 0L
            retryAfterSeconds > 86_400L -> 86_400_000L
            retryAfterSeconds < 0L -> 0L
            else -> retryAfterSeconds * 1_000L
        }
        val delayMs = maxOf(baseDelayMs, retryDelayMs)
        nextNetworkAttemptAtMs = clock() + delayMs
        onLog("Servidor no disponible/reintentable: reintento en ${delayMs / 1_000}s; seguimiento local continúa / backing off, spool kept")
    }

    private suspend fun nextSleepMs(): Long {
        val now = clock()
        val pollMs = config.pollIntervalSeconds * 1_000L
        var wait = pollMs
        if (spool.size() > 0) {
            if (now < nextNetworkAttemptAtMs) wait = minOf(wait, nextNetworkAttemptAtMs - now)
            if (now < authCooldownUntilMs) wait = minOf(wait, authCooldownUntilMs - now)
        }
        return wait.coerceAtLeast(50L)
    }

    companion object {
        const val MAX_BATCH_SIZE = 100
        const val FINAL_SEND_TIMEOUT_MS = 5_000L
    }
}
