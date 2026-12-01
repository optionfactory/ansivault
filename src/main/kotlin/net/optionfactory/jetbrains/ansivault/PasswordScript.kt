package net.optionfactory.jetbrains.ansivault

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * An executable vault password file, run like ansible does (ansible/parsing/vault/__init__.py):
 * a `*-client` script (name without extension ending in `-client`) gets `--vault-id <id>`, any other script no arguments;
 * the password is the whole stdout without leading and trailing line breaks.
 */
object PasswordScript {
    /** A client script exits with 2 when it has no secret for the vault id. */
    const val VAULT_ID_UNKNOWN_RC = 2
    const val DEFAULT_TIMEOUT_SECONDS = 120L

    fun isScript(file: Path): Boolean = Files.isRegularFile(file) && Files.isExecutable(file)

    fun isClient(file: Path): Boolean = file.fileName.toString().substringBeforeLast('.').endsWith("-client")

    fun command(file: Path, vaultId: String): List<String> {
        return if (isClient(file)) listOf(file.toString(), "--vault-id", vaultId) else listOf(file.toString())
    }

    /**
     * Runs the script and returns the password. [isCancelled] is polled while it runs (e.g. a progress indicator):
     * a script can wait for the user to unlock a secret store.
     */
    @Throws(IOException::class)
    fun run(
        file: Path,
        vaultId: String,
        workDir: Path?,
        environment: Map<String, String>,
        timeoutSeconds: Long = DEFAULT_TIMEOUT_SECONDS,
        isCancelled: () -> Boolean = { false },
    ): String {
        val process = ProcessBuilder(command(file, vaultId))
            .directory(workDir?.toFile())
            .apply { environment().apply { clear(); putAll(environment) } }
            .start()
        process.outputStream.close()
        // read in memory while it runs: the password never touches the disk
        val stdout = CompletableFuture.supplyAsync { process.inputStream.readAllBytes() }
        val stderr = CompletableFuture.supplyAsync { process.errorStream.readAllBytes() }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
        while (!process.waitFor(100, TimeUnit.MILLISECONDS)) {
            val cancelled = isCancelled()
            if (cancelled || System.nanoTime() > deadline) {
                process.descendants().forEach { it.destroyForcibly() }
                process.destroyForcibly()
                throw failure(file, if (cancelled) "cancelled" else "did not answer in $timeoutSeconds seconds")
            }
        }
        val errors = String(output(stderr, file), Charsets.UTF_8).trim()
        val exitCode = process.exitValue()
        when {
            exitCode == VAULT_ID_UNKNOWN_RC && isClient(file) -> throw failure(file, "did not find a secret for vault id '$vaultId'", errors)
            exitCode != 0 -> throw failure(file, "returned $exitCode", errors)
        }
        return String(output(stdout, file), Charsets.UTF_8).trim('\r', '\n').ifEmpty {
            throw failure(file, "returned an empty password")
        }
    }

    /** The script has exited: its output ends soon, unless a process it started in background keeps it open. */
    private fun output(stream: CompletableFuture<ByteArray>, file: Path): ByteArray {
        try {
            return stream.get(OUTPUT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } catch (e: TimeoutException) {
            throw failure(file, "exited but its output is still open: a process it starts in background must not inherit its stdout/stderr")
        }
    }

    private const val OUTPUT_TIMEOUT_SECONDS = 10L

    /** What happened first (notifications are truncated), then the script's own message, then the full path. */
    private fun failure(file: Path, what: String, errors: String = "") =
        IOException("Vault password script ${file.fileName} $what" + (if (errors.isEmpty()) "" else ": $errors") + " ($file)")
}
