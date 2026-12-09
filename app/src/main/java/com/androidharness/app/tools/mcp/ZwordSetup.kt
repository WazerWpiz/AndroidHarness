package com.androidharness.app.tools.mcp

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import com.androidharness.app.data.env.LinuxEnvironmentManager
import com.androidharness.app.plugins.PluginArchives
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Zword setup (design A: Bionic stdio, no loopback port).
 *
 * Zword is a Rust reverse-engineering engine (sai2fast/zword). Its release
 * archives are glibc, which cannot run under the app's Termux (Bionic) Linux
 * prefix, so the only install path that works today is a local Bionic build
 * (`aarch64-linux-android`, interpreter /system/bin/linker64) placed in
 * `filesDir/linux/bin/` and registered as an MCP stdio server named `zword`.
 *
 * The release path exists for the day upstream ships an Android build: the
 * card checks `releases/latest`, picks an asset whose name says Android, and
 * refuses to install it unless the release also publishes a `.sha256`
 * sidecar that matches. Until then the honest answer is "no release" or
 * "no Android build", never a glibc binary.
 */
object ZwordSetup {

    const val SERVER_NAME = "zword"
    const val COMMAND = "zword-mcp"
    const val CLI_BINARY = "zword"
    const val MCP_BINARY = "zword-mcp"

    /** Unauthenticated GitHub API limit is 60 requests/hour. */
    const val RELEASES_LATEST_URL = "https://api.github.com/repos/sai2fast/zword/releases/latest"

    /** zword-mcp --version prints e.g. `zword-mcp 0.1.0 (commit 13399e63690f, aarch64-linux-android)`. */
    private val VERSION_REGEX =
        Regex("""zword-mcp\s+(\S+)\s+\(commit\s+([0-9a-fA-F]+),\s*([^)]+)\)""")

    private val json = Json { ignoreUnknownKeys = true }

    /** What `filesDir/zword/installed.json` records about the installed build. */
    @Serializable
    data class Installed(
        val version: String?,
        val commit: String?,
        val target: String?,
        val zwordSha256: String,
        val mcpSha256: String,
        val installedAt: Long,
    )

    data class ReleaseAsset(
        val name: String,
        val downloadUrl: String,
        val size: Long,
    )

    data class ReleaseInfo(val tag: String, val assets: List<ReleaseAsset>)

    sealed interface ReleaseCheck {
        /** GitHub has no release at all (404). */
        data object NoRelease : ReleaseCheck

        /** Installed version is current (or newer). */
        data class UpToDate(val tag: String) : ReleaseCheck

        /**
         * A newer tag exists with a compatible Android asset. [sha256] is
         * null when the release publishes no `.sha256` sidecar for it; the
         * card must then refuse the download instead of installing it blind.
         */
        data class UpdateAvailable(val tag: String, val asset: ReleaseAsset, val sha256: String?) : ReleaseCheck

        /** A newer tag exists, but the release has no Android/Bionic asset. */
        data class UpdateAvailableNoAsset(val tag: String) : ReleaseCheck

        /** GitHub rate limit (403/429): tell the user to try again later. */
        data object RateLimited : ReleaseCheck

        data class Error(val message: String) : ReleaseCheck
    }

    /** Steps of an install, so the UI can show honest progress text. */
    enum class InstallStep { COPYING, VERIFYING, REGISTERING, TESTING }

    data class InstallResult(
        val version: String?,
        val commit: String?,
        /** Tools the server advertised during the post-install test, null when the test failed. */
        val toolCount: Int?,
        /** Non-null when the server was installed and registered but the test failed. */
        val testError: String?,
    )

    fun dataDir(filesDir: File): File = File(filesDir, "zword")
    fun binDir(filesDir: File): File = File(filesDir, "linux/bin")
    fun stateFile(filesDir: File): File = File(dataDir(filesDir), "installed.json")

    fun storeDir(filesDir: File): File = File(dataDir(filesDir), "store")
    fun samplesDir(filesDir: File): File = File(dataDir(filesDir), "samples")

    /**
     * Creates the directories zword-mcp needs at startup. Its `--import-root`
     * is canonicalized before the server answers `initialize`, so a missing
     * `samples` dir kills the server before the handshake and the app reports
     * a 15 s timeout. Installs made before this fix never created them.
     */
    fun ensureDirs(filesDir: File) {
        dataDir(filesDir).mkdirs()
        storeDir(filesDir).mkdirs()
        samplesDir(filesDir).mkdirs()
    }

    /** MCP stdio config: plain command name, resolved via the Linux shims. */
    fun serverConfig(filesDir: File): McpServerConfig = McpServerConfig(
        name = SERVER_NAME,
        command = COMMAND,
        args = listOf(
            "--store", storeDir(filesDir).absolutePath,
            "--import-root", samplesDir(filesDir).absolutePath,
        ),
        type = "stdio",
    )

    // --- Pure helpers (unit-tested, no I/O) -----------------------------------

    /**
     * Semver-ish compare: strips a leading `v`, compares numeric segments
     * numerically (`1.10.0` > `1.9.0`), a release beats its pre-release
     * (`1.0.0` > `1.0.0-beta`). Null sorts below any version.
     */
    fun compareVersions(a: String?, b: String?): Int {
        if (a == null && b == null) return 0
        if (a == null) return -1
        if (b == null) return 1
        val (coreA, preA) = splitVersion(a)
        val (coreB, preB) = splitVersion(b)
        val len = maxOf(coreA.size, coreB.size)
        for (i in 0 until len) {
            val x = coreA.getOrNull(i) ?: "0"
            val y = coreB.getOrNull(i) ?: "0"
            val xi = x.toIntOrNull()
            val yi = y.toIntOrNull()
            val cmp = when {
                xi != null && yi != null -> xi.compareTo(yi)
                else -> x.compareTo(y)
            }
            if (cmp != 0) return cmp
        }
        return when {
            preA == null && preB == null -> 0
            preA == null -> 1
            preB == null -> -1
            else -> preA.compareTo(preB)
        }
    }

    private fun splitVersion(raw: String): Pair<List<String>, String?> {
        val stripped = raw.trim().removePrefix("v").removePrefix("V")
        val dash = stripped.indexOf('-')
        val core = if (dash >= 0) stripped.substring(0, dash) else stripped
        val pre = if (dash >= 0) stripped.substring(dash + 1) else null
        return core.split('.').filter { it.isNotEmpty() } to pre?.takeIf { it.isNotEmpty() }
    }

    /**
     * Picks the Android/Bionic asset from a release, or null. Checksum
     * sidecars (`.sha256`) are never binaries. Prefers aarch64/arm64, then
     * `.tar.gz` over `.zip`.
     */
    fun selectAndroidAsset(assets: List<ReleaseAsset>): ReleaseAsset? {
        val candidates = assets.filter {
            !it.name.endsWith(".sha256", ignoreCase = true) &&
                it.name.contains("android", ignoreCase = true)
        }
        if (candidates.isEmpty()) return null
        return candidates.sortedWith(
            compareByDescending<ReleaseAsset> {
                if (it.name.contains("aarch64", ignoreCase = true) ||
                    it.name.contains("arm64", ignoreCase = true)
                ) 1 else 0
            }.thenByDescending { if (it.name.endsWith(".tar.gz", ignoreCase = true)) 1 else 0 },
        ).first()
    }

    /** Parses `zword-mcp --version` output into (version, commit, target). */
    fun parseVersionOutput(text: String): Triple<String, String, String>? {
        val m = VERSION_REGEX.find(text) ?: return null
        return Triple(m.groupValues[1], m.groupValues[2], m.groupValues[3].trim())
    }

    /** First 64-hex token in a `.sha256` sidecar file (plain hex or `<hex>  <name>`). */
    fun parseSha256Sidecar(text: String): String? =
        Regex("[0-9a-fA-F]{64}").find(text)?.value?.lowercase()

    fun parseReleaseJson(body: String): ReleaseInfo? = runCatching {
        val root = json.parseToJsonElement(body).jsonObject
        val tag = root["tag_name"]?.jsonPrimitive?.content ?: return null
        val assets = root["assets"]?.jsonArray?.mapNotNull { el ->
            val o = runCatching { el.jsonObject }.getOrNull() ?: return@mapNotNull null
            val name = o["name"]?.jsonPrimitive?.content ?: return@mapNotNull null
            val url = o["browser_download_url"]?.jsonPrimitive?.content ?: return@mapNotNull null
            val size = o["size"]?.jsonPrimitive?.longOrNull ?: 0L
            ReleaseAsset(name, url, size)
        } ?: emptyList()
        ReleaseInfo(tag, assets)
    }.getOrNull()

    /**
     * Pure decision over a `releases/latest` response. Network-free, so the
     * UI's honest messages are unit-tested against canned responses.
     */
    fun decideReleaseCheck(statusCode: Int, body: String?, installedVersion: String?): ReleaseCheck {
        if (statusCode == 404) return ReleaseCheck.NoRelease
        if (statusCode == 403 || statusCode == 429) return ReleaseCheck.RateLimited
        if (statusCode != 200) return ReleaseCheck.Error("GitHub returned HTTP $statusCode.")
        val release = body?.let { parseReleaseJson(it) }
            ?: return ReleaseCheck.Error("Could not read the latest release.")
        if (installedVersion != null && compareVersions(release.tag, installedVersion) <= 0) {
            return ReleaseCheck.UpToDate(release.tag)
        }
        val asset = selectAndroidAsset(release.assets)
            ?: return ReleaseCheck.UpdateAvailableNoAsset(release.tag)
        return ReleaseCheck.UpdateAvailable(release.tag, asset, sha256 = null)
    }

    /** True when [header] starts an aarch64 ELF (magic + 64-bit + EM_AARCH64). */
    fun isAarch64Elf(header: ByteArray): Boolean {
        if (header.size < 20) return false
        if (!(header[0] == 0x7f.toByte() && header[1] == 'E'.code.toByte() &&
                header[2] == 'L'.code.toByte() && header[3] == 'F'.code.toByte())
        ) return false
        if (header[4] != 2.toByte()) return false // ELFCLASS64
        val machine = (header[18].toInt() and 0xFF) or ((header[19].toInt() and 0xFF) shl 8)
        return machine == 183 // EM_AARCH64
    }

    fun sha256HexOf(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buf = ByteArray(1024 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun verifySha256(file: File, expectedHex: String): Boolean =
        runCatching { sha256HexOf(file).equals(expectedHex.trim().lowercase(), ignoreCase = true) }
            .getOrDefault(false)
}

/**
 * Install/remove/update orchestration for the Zword card. All blocking work
 * runs on Dispatchers.IO; callers are main-safe.
 */
class ZwordSetupManager(
    private val context: Context,
    private val linuxEnv: LinuxEnvironmentManager,
    private val mcp: McpManager,
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build(),
) {
    private val filesDir: File get() = context.filesDir

    fun isInstalled(): Boolean {
        val bin = ZwordSetup.binDir(filesDir)
        return File(bin, ZwordSetup.MCP_BINARY).canExecute() &&
            File(bin, ZwordSetup.CLI_BINARY).canExecute()
    }

    fun installedState(): ZwordSetup.Installed? = runCatching {
        val file = ZwordSetup.stateFile(filesDir)
        if (!file.isFile) return null
        Json { ignoreUnknownKeys = true }.decodeFromString<ZwordSetup.Installed>(file.readText())
    }.getOrNull()

    /** Repairs installs made before the store/samples dirs were created at install time. */
    suspend fun ensureServerDirs() = withContext(Dispatchers.IO) {
        ZwordSetup.ensureDirs(filesDir)
    }

    /** Checks GitHub for a newer release; never throws. */
    suspend fun checkUpdate(): ZwordSetup.ReleaseCheck = withContext(Dispatchers.IO) {
        val installedVersion = installedState()?.version
        val request = Request.Builder()
            .url(ZwordSetup.RELEASES_LATEST_URL)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "AndroidHarness-Zword-Setup")
            .build()
        val (code, body) = try {
            client.newCall(request).execute().use { resp ->
                resp.code to runCatching { resp.body?.string() }.getOrNull()
            }
        } catch (e: Exception) {
            return@withContext ZwordSetup.ReleaseCheck.Error(e.message ?: "Network error.")
        }
        val decision = ZwordSetup.decideReleaseCheck(code, body, installedVersion)
        if (decision !is ZwordSetup.ReleaseCheck.UpdateAvailable) return@withContext decision
        // Fetch the .sha256 sidecar for the chosen asset; without a matching
        // checksum the card refuses the download, so a missing sidecar is a
        // null sha, not an error.
        val release = body?.let { ZwordSetup.parseReleaseJson(it) }
        val sidecar = release?.assets?.firstOrNull { it.name == decision.asset.name + ".sha256" }
        val sha = sidecar?.let { fetchText(it.downloadUrl)?.let(ZwordSetup::parseSha256Sidecar) }
        decision.copy(sha256 = sha)
    }

    private fun fetchText(url: String): String? = try {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "AndroidHarness-Zword-Setup")
            .build()
        client.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) null else resp.body?.string()
        }
    } catch (_: Exception) {
        null
    }

    /**
     * Installs from two user-picked local binaries (zword-mcp first, then
     * zword). Both must be aarch64 ELFs. Never executes an unverified file:
     * the ELF check runs before anything is moved into `linux/bin/`.
     */
    suspend fun installFromLocalBinaries(
        resolver: ContentResolver,
        mcpUri: Uri,
        cliUri: Uri,
        onStep: (ZwordSetup.InstallStep) -> Unit = {},
    ): Result<ZwordSetup.InstallResult> = withContext(Dispatchers.IO) {
        runCatching {
            if (linuxEnv.bashExecutable() == null) {
                throw IllegalStateException("Linux environment is not installed.")
            }
            onStep(ZwordSetup.InstallStep.COPYING)
            val tmp = File(ZwordSetup.dataDir(filesDir), "tmp").apply {
                deleteRecursively()
                mkdirs()
            }
            val stagedMcp = File(tmp, ZwordSetup.MCP_BINARY)
            val stagedCli = File(tmp, ZwordSetup.CLI_BINARY)
            copyUri(resolver, mcpUri, stagedMcp)
            copyUri(resolver, cliUri, stagedCli)
            finishInstall(stagedMcp, stagedCli, onStep)
        }
    }

    /**
     * Installs from a GitHub release asset. Downloads it, verifies the
     * published `.sha256` (refuses without a match), extracts it, and hands
     * the two binaries to [finishInstall]. Only `.tar.gz`/`.zip` assets are
     * accepted; anything else is refused before download.
     */
    suspend fun installFromRelease(
        asset: ZwordSetup.ReleaseAsset,
        expectedSha256: String,
        onStep: (ZwordSetup.InstallStep) -> Unit = {},
    ): Result<ZwordSetup.InstallResult> = withContext(Dispatchers.IO) {
        runCatching {
            if (linuxEnv.bashExecutable() == null) {
                throw IllegalStateException("Linux environment is not installed.")
            }
            val lower = asset.name.lowercase()
            if (!lower.endsWith(".tar.gz") && !lower.endsWith(".zip")) {
                throw IllegalStateException("Unsupported release asset: ${asset.name}")
            }
            onStep(ZwordSetup.InstallStep.COPYING)
            val tmp = File(ZwordSetup.dataDir(filesDir), "tmp").apply {
                deleteRecursively()
                mkdirs()
            }
            val archive = File(tmp, asset.name)
            downloadTo(asset.downloadUrl, archive)
            onStep(ZwordSetup.InstallStep.VERIFYING)
            if (!ZwordSetup.verifySha256(archive, expectedSha256)) {
                throw IllegalStateException("Checksum mismatch for ${asset.name}; refusing to install.")
            }
            val extracted = File(tmp, "extracted").apply { mkdirs() }
            PluginArchives.extract(archive, extracted)
            val stagedMcp = findBinary(extracted, ZwordSetup.MCP_BINARY)
                ?: throw IllegalStateException("Release archive has no ${ZwordSetup.MCP_BINARY} binary.")
            val stagedCli = findBinary(extracted, ZwordSetup.CLI_BINARY)
                ?: throw IllegalStateException("Release archive has no ${ZwordSetup.CLI_BINARY} binary.")
            finishInstall(stagedMcp, stagedCli, onStep)
        }
    }

    /** Removes the binaries and unregisters the MCP server. Imported data in `zword/store` stays. */
    suspend fun remove(): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            mcp.removeServer(ZwordSetup.SERVER_NAME)
            File(ZwordSetup.binDir(filesDir), ZwordSetup.MCP_BINARY).delete()
            File(ZwordSetup.binDir(filesDir), ZwordSetup.CLI_BINARY).delete()
            linuxEnv.ensureShims(force = true)
            ZwordSetup.stateFile(filesDir).delete()
            File(ZwordSetup.dataDir(filesDir), "tmp").deleteRecursively()
            Unit
        }
    }

    // --- internals ------------------------------------------------------------

    private fun copyUri(resolver: ContentResolver, uri: Uri, dest: File) {
        resolver.openInputStream(uri)?.use { input ->
            dest.outputStream().use { output -> input.copyTo(output) }
        } ?: throw IllegalStateException("Could not read the picked file.")
    }

    private fun downloadTo(url: String, dest: File) {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "AndroidHarness-Zword-Setup")
            .build()
        client.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Download failed: HTTP ${resp.code}")
            val body = resp.body ?: throw IllegalStateException("Download failed: empty response.")
            body.byteStream().use { input ->
                dest.outputStream().use { output -> input.copyTo(output) }
            }
        }
    }

    private fun findBinary(root: File, name: String): File? =
        root.walkTopDown().firstOrNull { it.isFile && it.name == name }

    /**
     * Shared tail of every install: ELF check, move into `linux/bin/`,
     * chmod +x, rescan shims, detect the version, record state, register the
     * MCP server and test the connection. The test failure is reported, not
     * thrown: the server stays registered so the user can retry from the MCP
     * list.
     */
    private suspend fun finishInstall(
        stagedMcp: File,
        stagedCli: File,
        onStep: (ZwordSetup.InstallStep) -> Unit,
    ): ZwordSetup.InstallResult {
        onStep(ZwordSetup.InstallStep.VERIFYING)
        for ((file, label) in listOf(stagedMcp to ZwordSetup.MCP_BINARY, stagedCli to ZwordSetup.CLI_BINARY)) {
            val header = ByteArray(20)
            val read = file.inputStream().use { it.read(header) }
            if (read < 20 || !ZwordSetup.isAarch64Elf(header)) {
                throw IllegalStateException("'$label' is not an aarch64 (ARM64) binary.")
            }
        }
        val mcpSha = ZwordSetup.sha256HexOf(stagedMcp)
        val cliSha = ZwordSetup.sha256HexOf(stagedCli)
        val bin = ZwordSetup.binDir(filesDir).apply { mkdirs() }
        val destMcp = File(bin, ZwordSetup.MCP_BINARY)
        val destCli = File(bin, ZwordSetup.CLI_BINARY)
        moveFile(stagedMcp, destMcp)
        moveFile(stagedCli, destCli)
        if (!destMcp.setExecutable(true, false) || !destCli.setExecutable(true, false)) {
            throw IllegalStateException("Could not mark the binaries executable.")
        }
        // The shim file must be rescanned, or `zword-mcp` does not resolve.
        linuxEnv.ensureShims(force = true)
        val (version, commit, target) = detectVersion() ?: Triple(null, null, null)
        val state = ZwordSetup.Installed(
            version = version,
            commit = commit,
            target = target,
            zwordSha256 = cliSha,
            mcpSha256 = mcpSha,
            installedAt = System.currentTimeMillis(),
        )
        ZwordSetup.dataDir(filesDir).mkdirs()
        ZwordSetup.stateFile(filesDir).writeText(
            Json { prettyPrint = true }.encodeToString(ZwordSetup.Installed.serializer(), state),
        )
        onStep(ZwordSetup.InstallStep.REGISTERING)
        // zword-mcp canonicalizes --import-root at startup; without these
        // dirs the server dies before answering `initialize`.
        ZwordSetup.ensureDirs(filesDir)
        val config = ZwordSetup.serverConfig(filesDir)
        mcp.addServer(config)
        onStep(ZwordSetup.InstallStep.TESTING)
        val test = withTimeoutOrNull(60_000) { mcp.testConnection(config) }
        val toolCount = test?.getOrNull()
        val testError = when {
            test == null -> "Connection test timed out."
            test.isFailure -> test.exceptionOrNull()?.message ?: "Connection test failed."
            else -> null
        }
        File(ZwordSetup.dataDir(filesDir), "tmp").deleteRecursively()
        return ZwordSetup.InstallResult(version, commit, toolCount, testError)
    }

    private fun moveFile(source: File, dest: File) {
        if (source.renameTo(dest)) return
        source.copyTo(dest, overwrite = true)
        source.delete()
    }

    /** Best-effort `zword-mcp --version` via the Linux shell; null when it cannot run. */
    private fun detectVersion(): Triple<String, String, String>? {
        if (linuxEnv.bashExecutable() == null) return null
        return try {
            val process = linuxEnv.shellProcessBuilder("${ZwordSetup.COMMAND} --version").start()
            val finished = process.waitFor(15, TimeUnit.SECONDS)
            if (!finished) {
                process.destroy()
                return null
            }
            val out = process.inputStream.bufferedReader().readText() +
                process.errorStream.bufferedReader().readText()
            ZwordSetup.parseVersionOutput(out)
        } catch (_: Exception) {
            null
        }
    }
}
