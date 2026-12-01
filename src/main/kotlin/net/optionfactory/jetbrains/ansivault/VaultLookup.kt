package net.optionfactory.jetbrains.ansivault

import com.intellij.ide.impl.isTrusted
import com.intellij.openapi.project.Project
import net.optionfactory.jetbrains.ansivault.AnsibleVaultSecret.AnsibleConfig
import net.optionfactory.jetbrains.ansivault.configuration.CredentialManager
import net.optionfactory.jetbrains.ansivault.configuration.VaultSettings
import net.optionfactory.jetbrains.ansivault.crypto.data.VaultInfo.Companion.DEFAULT_VAULT_ID
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.isReadable
import kotlin.io.path.isRegularFile

/**
 * Where the vault passwords of a project come from: the ansible config files considered, the vault settings
 * found in them (or in the environment) and, for each vault id, its password source.
 * [AnsibleVaultSecret.search] uses it to get the passwords and the settings page shows it.
 */
class VaultLookup(
    val configFiles: List<ConfigFile>,
    val settings: List<Setting>,
    /** In try order, one per vault id. */
    val sources: List<PasswordSource>,
    /** The vault id used to encrypt, null when it has to be chosen (several vault ids, none configured). */
    val encryptVaultId: EncryptVaultId?,
    val vaultIdMatch: Boolean,
    /** Password scripts are run only in trusted projects. */
    val scriptsAllowed: Boolean = true,
) {
    /** A config file location; [path] is null when not set (ANSIBLE_CONFIG) or not found (in the project). */
    data class ConfigFile(val label: String, val path: Path?, val exists: Boolean, val inUse: Boolean)

    /** A vault setting: [value] and [origin] (environment variable or config file) are null when not set. */
    data class Setting(val key: String, val value: String?, val origin: String?)

    enum class FileStatus { READABLE, EMPTY, MISSING, UNREADABLE }

    /**
     * The password of a vault id: read from [file], or, when the file is null (`prompt`) or not usable,
     * taken from the credential store if [saved] there, otherwise asked.
     */
    data class PasswordSource(
        val vaultId: String,
        val file: Path?,
        val fileStatus: FileStatus?,
        /** An executable password file: run by [PasswordScript], its stdout is the password. */
        val script: Boolean,
        val saved: Boolean,
        /** The setting that defines this source, with its origin; null when nothing is configured. */
        val definedBy: String?,
        /** Where a script runs: the directory of the ansible.cfg that defines it (where ansible is usually run). */
        val workDir: Path? = null,
    ) {
        val fromFile: Boolean get() = fileStatus == FileStatus.READABLE
    }

    data class EncryptVaultId(val vaultId: String, val origin: String)

    companion object {
        const val VAULT_PASSWORD_FILE = "vault_password_file"
        const val VAULT_IDENTITY_LIST = "vault_identity_list"
        const val VAULT_IDENTITY = "vault_identity"
        const val VAULT_ENCRYPT_IDENTITY = "vault_encrypt_identity"
        const val VAULT_ID_MATCH = "vault_id_match"
        val SETTINGS = listOf(VAULT_PASSWORD_FILE, VAULT_IDENTITY_LIST, VAULT_IDENTITY, VAULT_ENCRYPT_IDENTITY, VAULT_ID_MATCH)
        private val TRUE = setOf("true", "yes", "on", "1", "y", "t")

        fun resolve(project: Project): VaultLookup {
            return resolve(
                config = AnsibleConfig.load(project),
                isSaved = { vaultId -> CredentialManager.getPassword(project, vaultId) != null },
                projectEncryptVaultId = VaultSettings.getInstance(project).state.encryptVaultId,
                // experimental in 2024.3, but the public API JetBrains' own plugins use before running project code
                // shortcut: deprecated since 2025.2, use TrustedProjects.isProjectTrusted(project) when pluginSinceBuild >= 252
                scriptsAllowed = @Suppress("UnstableApiUsage") project.isTrusted(),
            )
        }

        internal fun resolve(
            config: AnsibleConfig,
            isSaved: (String) -> Boolean,
            projectEncryptVaultId: String,
            scriptsAllowed: Boolean = true,
        ): VaultLookup {
            val values = SETTINGS.associateWith { config.get(it) }
            val defaultVaultId = values[VAULT_IDENTITY]?.value ?: DEFAULT_VAULT_ID

            // vault id -> password file (null = prompt); same order as ansible: identity list, then password file
            val configured = values[VAULT_IDENTITY_LIST]?.let { list ->
                AnsibleVaultSecret.parseVaultIdentityList(list.value, defaultVaultId)
                    .map { (id, source) -> Configured(id, list.resolve(source), "$VAULT_IDENTITY_LIST in ${list.origin}", list.baseDir) }
            }.orEmpty() + listOfNotNull(values[VAULT_PASSWORD_FILE]?.let {
                Configured(defaultVaultId, it.resolve(it.value), "$VAULT_PASSWORD_FILE in ${it.origin}", it.baseDir)
            })

            val sources = configured.ifEmpty { listOf(Configured(defaultVaultId, null, null, null)) }
                .distinctBy { it.vaultId }
                .map { (vaultId, file, definedBy, workDir) ->
                    PasswordSource(
                        vaultId = vaultId,
                        file = file,
                        fileStatus = file?.let { fileStatus(it) },
                        script = file != null && PasswordScript.isScript(file),
                        saved = isSaved(vaultId),
                        definedBy = definedBy,
                        workDir = workDir,
                    )
                }

            val encryptVaultId = projectEncryptVaultId.trim().ifEmpty { null }?.let { EncryptVaultId(it, "AnsiVault project setting") }
                ?: values[VAULT_ENCRYPT_IDENTITY]?.let { EncryptVaultId(it.value, "$VAULT_ENCRYPT_IDENTITY in ${it.origin}") }
                ?: sources.singleOrNull()?.let { EncryptVaultId(it.vaultId, "the only vault id") }

            val inUse = config.files.toSet()
            return VaultLookup(
                configFiles = config.candidates.map { ConfigFile(it.label, it.path, it.exists, it.path in inUse && usedBy(it.path, values)) },
                settings = SETTINGS.map { key -> Setting(key, values[key]?.value, values[key]?.origin) },
                sources = sources,
                encryptVaultId = encryptVaultId,
                vaultIdMatch = values[VAULT_ID_MATCH]?.value?.lowercase() in TRUE,
                scriptsAllowed = scriptsAllowed,
            )
        }

        private data class Configured(val vaultId: String, val file: Path?, val definedBy: String?, val workDir: Path?)

        private fun usedBy(path: Path?, values: Map<String, AnsibleConfig.Value?>): Boolean {
            return path != null && values.values.any { it?.origin == path.toString() }
        }

        private fun fileStatus(file: Path): FileStatus {
            return when {
                !file.exists() -> FileStatus.MISSING
                !file.isRegularFile() || !file.isReadable() -> FileStatus.UNREADABLE
                PasswordScript.isScript(file) -> FileStatus.READABLE // run, not read: its password is not known here
                AnsibleVaultSecret.readPasswordFile(file) == null -> FileStatus.EMPTY
                else -> FileStatus.READABLE
            }
        }
    }
}
