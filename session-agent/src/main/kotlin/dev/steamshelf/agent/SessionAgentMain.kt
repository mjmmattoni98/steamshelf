package dev.steamshelf.agent

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import java.io.File
import java.io.IOException
import java.io.PrintStream
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

private const val DEFAULT_CONFIG_NAME = "session-agent.json"

private enum class CliMode { INIT, RUN, ONCE, CHECK_CONFIG, PRINT_CONFIG, HELP }

private data class CliOptions(
    val mode: CliMode,
    val configPath: String,
    val initOverwrite: Boolean = false,
)

/**
 * Entry point of the optional desktop session agent.
 *
 * Never logs or prints tokens. Run `main` with `--help` for CLI usage, or see `session-agent/README.md`.
 */
fun main(args: Array<String>) {
    val code = runSessionAgentCli(args, System.out, System.err)
    if (code != 0) exitProcess(code)
}

/** Testable CLI body. Returns process exit code; never calls [exitProcess] itself. */
fun runSessionAgentCli(
    args: Array<String>,
    out: PrintStream = System.out,
    err: PrintStream = System.err,
): Int {
    val options = try {
        parseCliOptions(args)
    } catch (e: IllegalArgumentException) {
        err.println(e.message)
        err.println(usageText())
        return 2
    }
    if (options.mode == CliMode.HELP) {
        out.println(usageText())
        return 0
    }

    val configFile = File(options.configPath)
    if (options.mode == CliMode.INIT) {
        try {
            AgentConfig.writeInitExample(configFile, overwrite = options.initOverwrite)
        } catch (e: IllegalStateException) {
            err.println(e.message)
            err.println("Usa un directorio nuevo o --init ${configFile.path} --force para sobrescribir / choose another path or pass --force.")
            return 2
        } catch (e: IOException) {
            err.println("No se pudo escribir la configuración / could not write config: ${e.javaClass.simpleName}")
            return 2
        }
        out.println("Configuración de ejemplo creada en: ${configFile.absolutePath} (permisos rw------- si POSIX)")
        out.println("Example config created at: ${configFile.absolutePath} (chmod 600 best effort)")
        out.println("")
        out.println("Siguientes pasos / Next steps:")
        out.println("1. Edita serverUrl con la URL de tu servidor (HTTPS, o HTTP solo en localhost). / Set serverUrl to your server URL.")
        out.println("2. En la web de tu servidor abre Ajustes → Agentes de sesión y crea un token con scope SESSIONS_WRITE")
        out.println("   (NO uses el token completo de la app móvil). / Mint a dedicated SESSIONS_WRITE token (not the mobile API token).")
        out.println("3. Recomendado: export $TOKEN_ENV_VAR=\"<token>\"  (o edita 'token' en el JSON; nunca lo compartas).")
        out.println("   En el servidor, targetKey puede omitirse si indicas steamAppId (se mapea a owned-<steamAppId>), o usa la key de estantería.")
        out.println("4. Revisa rules: SOLO se vigilan los ejecutables listados explícitamente. / Only explicitly listed executables are watched.")
        out.println("5. Valida sin red:   --check-config --config ${configFile.path}")
        out.println("   Prueba un pase:   --once --config ${configFile.path}")
        out.println("   Modo continuo:    --config ${configFile.path}   (Ctrl+C / SIGTERM cierra y vuelca intervalos abiertos)")
        return 0
    }

    val config = try {
        AgentConfig.load(configFile)
    } catch (e: SerializationException) {
        // SerializationException messages may embed a raw JSON snippet (potentially near token) — never print them.
        err.println("JSON de configuración inválido / invalid config JSON (${e.javaClass.simpleName}); revisa la sintaxis del archivo.")
        return 2
    } catch (e: IllegalArgumentException) {
        err.println("Configuración inválida / invalid config: ${e.message}")
        return 2
    } catch (e: IOException) {
        err.println("No se pudo leer el archivo de configuración / cannot read config file: ${configFile.absolutePath}")
        return 2
    }

    if (options.mode == CliMode.CHECK_CONFIG) {
        out.println("OK: configuración y reglas válidas / config & rules valid — ${config.rules.size} regla(s), server=${config.normalizedServerUrl()}, flush=${config.flushIntervalSeconds}s")
        val t = config.resolvedToken()
        if (t.isBlank() || t == PLACEHOLDER_TOKEN) {
            out.println("AVISO / note: token vacío o placeholder; define $TOKEN_ENV_VAR con un token SESSIONS_WRITE antes de reportar.")
        }
        return 0
    }

    if (options.mode == CliMode.PRINT_CONFIG) {
        val redacted = config.copy(token = if (config.token.isBlank()) "" else "***")
        out.println(Json(AgentConfig.jsonFormat) { encodeDefaults = true }.encodeToString(AgentConfig.serializer(), redacted))
        return 0
    }

    try {
        validateAgentToken(config.resolvedToken())
    } catch (e: IllegalArgumentException) {
        err.println(e.message)
        return 2
    }

    val spoolFile = try {
        config.resolveSpoolFile(configFile.absoluteFile.parentFile ?: File("."), configFile)
    } catch (e: IllegalArgumentException) {
        err.println(e.message)
        return 2
    }

    val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        encodeDefaults = false
    }
    val log: (String) -> Unit = { msg -> timestampedLine(out, msg) }

    val baseHttp = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()
    val httpClient = SessionAgentHttpClient(baseHttp, json)

    // Non-secret startup summary: never print token.
    log("steamshelf-session-agent: server=${config.normalizedServerUrl()} reglas=${config.rules.size} spool=${spoolFile.absolutePath}")

    val spool = OfflineSpool(file = spoolFile, json = json, onLog = log)
    val runtime = SessionAgentRuntime(
        config = config,
        client = httpClient,
        spool = spool,
        processSource = { JvmProcessSource.sample() },
        onLog = log,
        tokenProvider = { config.resolvedToken() },
    )

    if (options.mode == CliMode.ONCE) {
        return try {
            runBlocking { runtime.runOnce(flushAll = true) }
            val pending = runBlocking { spool.size() }
            log("Pase --once completado / one-shot pass complete; pendientes en spool / spool pending=$pending")
            0
        } catch (e: Exception) {
            err.println("Error en --once / --once failed: ${e.javaClass.simpleName}")
            1
        } finally {
            httpClient.close()
            baseHttp.dispatcher.executorService.shutdown()
            baseHttp.connectionPool.evictAll()
        }
    }

    // Continuous daemon mode until SIGINT/SIGTERM.
    log("Agente iniciado (Ctrl+C o SIGTERM para salir limpiamente) / agent running (Ctrl+C or SIGTERM for clean shutdown)")
    try {
        runBlocking {
            val job = launch { runtime.runForever() }
            val hook = Thread({
                job.cancel()
                runBlocking { job.join() }
            }, "steamshelf-session-agent-shutdown")
            Runtime.getRuntime().addShutdownHook(hook)
            try {
                job.join()
            } finally {
                runCatching { Runtime.getRuntime().removeShutdownHook(hook) }
                runtime.shutdown()
                job.cancelAndJoin()
            }
        }
        log("Agente detenido limpiamente / agent stopped cleanly")
        return 0
    } catch (e: Exception) {
        err.println("Agente terminado por error / agent exited with error: ${e.javaClass.simpleName}")
        return 1
    } finally {
        httpClient.close()
        baseHttp.dispatcher.executorService.shutdown()
        baseHttp.connectionPool.evictAll()
    }
}

private fun parseCliOptions(args: Array<String>): CliOptions {
    var mode: CliMode? = null
    var configPath: String? = null
    var initOverwrite = false
    var i = 0
    fun defaultConfig() = System.getenv(CONFIG_ENV_VAR)?.takeIf { it.isNotBlank() } ?: DEFAULT_CONFIG_NAME
    while (i < args.size) {
        when (val arg = args[i]) {
            "--init" -> {
                if (mode != null && mode != CliMode.INIT) throw IllegalArgumentException("Combina opciones incompatibles / incompatible options")
                mode = CliMode.INIT
                if (i + 1 < args.size && !args[i + 1].startsWith("--")) {
                    configPath = args[i + 1]
                    i++
                }
            }
            "--force" -> initOverwrite = true
            "--config" -> {
                require(i + 1 < args.size) { "--config necesita una ruta / requires a path" }
                configPath = args[i + 1]
                i++
            }
            "--once" -> {
                require(mode == null || mode == CliMode.ONCE) { "Combina --once con una sola acción / combine with one action only" }
                mode = CliMode.ONCE
            }
            "--check-config" -> {
                require(mode == null || mode == CliMode.CHECK_CONFIG) { "--check-config incompatible con otras acciones" }
                mode = CliMode.CHECK_CONFIG
            }
            "--print-config" -> {
                require(mode == null || mode == CliMode.PRINT_CONFIG) { "--print-config incompatible con otras acciones" }
                mode = CliMode.PRINT_CONFIG
            }
            "--help", "-h" -> return CliOptions(CliMode.HELP, defaultConfig())
            else -> {
                if (arg.startsWith("--config=")) {
                    configPath = arg.substringAfter("=")
                } else {
                    throw IllegalArgumentException("Argumento desconocido / unknown argument: $arg")
                }
            }
        }
        i++
    }
    val chosenMode = mode ?: CliMode.RUN
    if (initOverwrite && chosenMode != CliMode.INIT) {
        throw IllegalArgumentException("--force solo se usa con --init / --force is only valid with --init")
    }
    return CliOptions(chosenMode, configPath ?: defaultConfig(), initOverwrite)
}

private fun usageText(): String = """
    steamshelf-session-agent — agente voluntario de intervalos de juego / voluntary session interval agent

    Uso / Usage:
      --init [ruta] [--force]                 Crea plantilla JSON (chmod 600) / Writes example config
      --config <ruta>                         Ejecuta en continuo / Runs continuously (default config: $DEFAULT_CONFIG_NAME o env $CONFIG_ENV_VAR)
      --once [--config <ruta>]                Un pase (vuelca intervalos abiertos) y sale / One flush pass then exit
      --check-config [--config <ruta>]        Valida config y reglas sin red / Validate config & rules offline
      --print-config [--config <ruta>]        Imprime config con token oculto / Prints config with token redacted
      --help                                  Muestra esta ayuda / Shows this help

    Token (scope SESSIONS_WRITE, NO token móvil completo):
      Variable de entorno $TOKEN_ENV_VAR (prioridad) o 'token' en el config.
      Nunca se imprime ni se guarda en el spool.
""".trimIndent()

private fun timestampedLine(out: PrintStream, message: String) {
    out.println("${Instant.now()} $message")
}
