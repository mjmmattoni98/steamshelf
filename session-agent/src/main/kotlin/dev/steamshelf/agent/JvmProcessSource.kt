package dev.steamshelf.agent

import dev.steamshelf.session.ProcessSample

/**
 * Local-only OS process scanner using Java's [ProcessHandle] API.
 *
 * Privacy rules:
 * - Only executable basename (`info().command()` filename) is kept. [ProcessSample.commandLine] is ALWAYS "".
 * - `info().commandLine()` is consulted ONLY when `info().command()` is absent, and only its first token
 *   (the executable path) is used — command-line arguments are never retained or returned.
 * - Individual process permission failures (`SecurityException`) or races with process exit skip that process.
 * - Returns deduplicated `(pid, startedAtEpochMs)` entries sorted by `pid` for deterministic behavior.
 * - Never launches anything, never injects hooks, never opens process memory, never scans filesystems.
 */
object JvmProcessSource {
    const val MAX_SCANNED_PROCESSES = 65_536

    fun sample(): List<ProcessSample> {
        val stream = try {
            ProcessHandle.allProcesses()
        } catch (_: SecurityException) {
            return emptyList()
        } catch (_: RuntimeException) {
            return emptyList()
        }
        val out = ArrayList<ProcessSample>()
        val seen = HashSet<Pair<Long, Long>>()
        try {
            val iterator = stream.limit(MAX_SCANNED_PROCESSES.toLong()).iterator()
            while (true) {
                val hasNext = try {
                    iterator.hasNext()
                } catch (_: SecurityException) {
                    false
                } catch (_: RuntimeException) {
                    false
                }
                if (!hasNext) break

                val handle = try {
                    iterator.next()
                } catch (_: SecurityException) {
                    continue
                } catch (_: RuntimeException) {
                    continue
                } ?: continue

                try {
                    val pid = handle.pid()
                    val info = handle.info()
                    val commandPath = info.command().orElse(null)
                    val name = if (!commandPath.isNullOrBlank()) {
                        executableBasename(commandPath)
                    } else {
                        val cmd = info.commandLine().orElse(null)
                        if (cmd.isNullOrBlank()) "" else executableBasename(firstToken(cmd))
                    }
                    if (name.isBlank()) continue
                    val startedAt = try {
                        info.startInstant().map { instant -> instant.toEpochMilli() }.orElse(0L)
                    } catch (_: SecurityException) {
                        0L
                    }
                    if (seen.add(pid to startedAt)) {
                        out.add(
                            ProcessSample(
                                pid = pid,
                                name = name.take(255),
                                commandLine = "",
                                startedAtEpochMs = startedAt,
                            ),
                        )
                    }
                } catch (_: SecurityException) {
                    // Access denied for this process: skip it silently.
                } catch (_: RuntimeException) {
                    // Process exited mid-inspection or OS info unavailable: skip it.
                }
            }
        } finally {
            stream.close()
        }
        return out.sortedWith(compareBy<ProcessSample> { it.pid }.thenBy { it.startedAtEpochMs })
    }

    private fun firstToken(commandLine: String): String {
        val trimmed = commandLine.trim()
        if (trimmed.startsWith("\"")) {
            val end = trimmed.indexOf('"', 1)
            return if (end > 1) trimmed.substring(1, end) else trimmed.substring(1)
        }
        return trimmed.takeWhile { !it.isWhitespace() }
    }

    private fun executableBasename(raw: String): String {
        val trimmed = raw.trim().trim('"')
        val slash = maxOf(trimmed.lastIndexOf('/'), trimmed.lastIndexOf('\\'))
        return (if (slash >= 0) trimmed.substring(slash + 1) else trimmed).trim()
    }
}
