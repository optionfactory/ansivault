package net.optionfactory.jetbrains.ansivault

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

class PasswordScriptTest {
    private val dir: Path = Files.createTempDirectory("ansivault-scripts")

    private fun script(name: String, body: String): Path {
        val file = dir.resolve(name)
        Files.writeString(file, "#!/bin/sh\n$body\n")
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwx------"))
        return file
    }

    private fun run(file: Path, vaultId: String = "dev", timeout: Long = 10, cancelled: () -> Boolean = { false }) =
        PasswordScript.run(file, vaultId, dir, System.getenv(), timeout, cancelled)

    private fun assertFails(expected: String, block: () -> Unit) {
        try {
            block()
            fail("expected an IOException containing '$expected'")
        } catch (e: IOException) {
            assertTrue(e.message, e.message!!.contains(expected))
        }
    }

    @Test
    fun `a plain script gets no arguments and its stdout is the password`() {
        val file = script("pass.sh", """printf ' s3cret %s \r\n\n' "${'$'}#"""")
        assertFalse(PasswordScript.isClient(file))
        assertEquals("only line breaks are stripped, like ansible", " s3cret 0 ", run(file))
    }

    @Test
    fun `a client script gets the vault id`() {
        val file = script("secrets-client.sh", """[ "${'$'}1" = "--vault-id" ] && echo "pw-${'$'}2"""")
        assertTrue(PasswordScript.isClient(file))
        assertTrue(PasswordScript.isClient(dir.resolve("secrets-client")))
        assertEquals("pw-prod", run(file, "prod"))
    }

    @Test
    fun `runs in the given directory with the given environment`() {
        val file = script("env.sh", """echo "${'$'}PWD ${'$'}ANSIVAULT_TEST"""")
        val out = PasswordScript.run(file, "dev", dir, mapOf("ANSIVAULT_TEST" to "ok", "PATH" to "/usr/bin:/bin"))
        assertEquals("${dir.toRealPath()} ok", out)
    }

    @Test
    fun `exit codes and empty output are errors with stderr in the message`() {
        assertFails("Vault password script x-client did not find a secret for vault id 'prod': no such key (") {
            run(script("x-client", "echo 'no such key' >&2; exit 2"), "prod")
        }
        assertFails("returned 2") { run(script("plain.sh", "exit 2")) }
        assertFails("returned 1: locked") { run(script("locked.sh", "echo locked >&2; exit 1")) }
        assertFails("empty password") { run(script("empty.sh", "echo")) }
    }

    @Test
    fun `a script that does not answer is stopped`() {
        assertFails("did not answer in 1 seconds") { run(script("slow.sh", "sleep 30"), timeout = 1) }
        assertFails("cancelled") { run(script("wait.sh", "sleep 30"), cancelled = { true }) }
    }

    @Test
    fun `a plain password file is read whole, without surrounding whitespace`() {
        val file = Files.writeString(dir.resolve("pass.txt"), "\n  s3cret  \n")
        assertFalse(PasswordScript.isScript(file))
        assertEquals("s3cret", AnsibleVaultSecret.readPasswordFile(file))
    }
}
