package com.androidharness.app.browser.linux

import com.androidharness.app.data.env.LinuxEnvironmentManager
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

/**
 * One setup progress event: which phase, how many bytes downloaded (when a
 * download is running), and an optional log line. Delivered on whatever
 * thread the download runs on; the host funnels it into a StateFlow.
 */
data class LinuxBrowserSetupProgress(
    val phase: String,
    val downloadedBytes: Long? = null,
    val totalBytes: Long? = null,
    val log: String? = null,
)

/** Durable setup state, stored as JSON in `linux-browser/setup.json`. */
data class LinuxBrowserSetupState(
    val prootInstalled: Boolean = false,
    val rootfsExtracted: Boolean = false,
    val rootfsDigest: String? = null,
    val lightpandaInstalled: Boolean = false,
    val lightpandaVersion: String? = null,
    val updatedAtMillis: Long = 0,
) {
    val isReady: Boolean get() = prootInstalled && rootfsExtracted && lightpandaInstalled
}

/** JSON (de)serialisation for [LinuxBrowserSetupState]; pure, unit-tested. */
internal object LinuxBrowserSetupStateJson {
    fun serialize(state: LinuxBrowserSetupState): String = buildJsonObject {
        put("prootInstalled", state.prootInstalled)
        put("rootfsExtracted", state.rootfsExtracted)
        state.rootfsDigest?.let { put("rootfsDigest", it) }
        put("lightpandaInstalled", state.lightpandaInstalled)
        state.lightpandaVersion?.let { put("lightpandaVersion", it) }
        put("updatedAtMillis", state.updatedAtMillis)
    }.toString()

    fun deserialize(text: String): LinuxBrowserSetupState {
        val obj = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull()
            ?: return LinuxBrowserSetupState()
        return LinuxBrowserSetupState(
            prootInstalled = obj["prootInstalled"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: false,
            rootfsExtracted = obj["rootfsExtracted"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: false,
            rootfsDigest = obj["rootfsDigest"]?.jsonPrimitive?.content,
            lightpandaInstalled = obj["lightpandaInstalled"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: false,
            lightpandaVersion = obj["lightpandaVersion"]?.jsonPrimitive?.content,
            updatedAtMillis = obj["updatedAtMillis"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0,
        )
    }
}

/** One OCI layer: its digest (sha256:hex) and compressed size in bytes. */
data class OciLayer(val digest: String, val size: Long)

/** Pure OCI registry helpers: challenge parsing, manifest selection, digests. */
internal object OciPull {
    const val REGISTRY_HOST = "registry-1.docker.io"
    const val REPOSITORY = "library/debian"
    const val TAG = "trixie"
    const val ARCHITECTURE = "arm64"

    private val challengeRegex =
        Regex("""Bearer\s+realm="([^"]+)",\s*service="([^"]+)",\s*scope="([^"]+)"""")

    data class BearerChallenge(val realm: String, val service: String, val scope: String)

    fun parseBearerChallenge(header: String?): BearerChallenge? {
        if (header == null) return null
        val match = challengeRegex.find(header) ?: return null
        return BearerChallenge(match.groupValues[1], match.groupValues[2], match.groupValues[3])
    }

    /** Picks the linux/arm64 manifest digest out of an OCI index document. */
    fun selectManifestDigest(indexJson: String): String? {
        val root = runCatching { Json.parseToJsonElement(indexJson).jsonObject }.getOrNull() ?: return null
        val manifests = root["manifests"]?.jsonArray ?: return null
        for (entry in manifests) {
            val obj = entry.jsonObject
            val platform = obj["platform"]?.jsonObject ?: continue
            val os = platform["os"]?.jsonPrimitive?.content
            val arch = platform["architecture"]?.jsonPrimitive?.content
            if (os == "linux" && arch == ARCHITECTURE) {
                return obj["digest"]?.jsonPrimitive?.content
            }
        }
        return null
    }

    /** Layers (in apply order) out of an OCI manifest document. */
    fun parseLayers(manifestJson: String): List<OciLayer> {
        val root = runCatching { Json.parseToJsonElement(manifestJson).jsonObject }.getOrNull() ?: return emptyList()
        return root["layers"]?.jsonArray?.mapNotNull { entry ->
            val obj = entry.jsonObject
            val digest = obj["digest"]?.jsonPrimitive?.content ?: return@mapNotNull null
            val size = obj["size"]?.jsonPrimitive?.content?.toLongOrNull() ?: return@mapNotNull null
            OciLayer(digest, size)
        }.orEmpty()
    }

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    /** "Range" header value resuming [existingBytes], or null to start over. */
    fun resumeRangeHeader(existingBytes: Long): String? =
        if (existingBytes > 0) "bytes=$existingBytes-" else null

    /** "sha256:<hex>" → "<hex>", or null when the digest is not sha256. */
    fun digestHex(digest: String): String? =
        digest.removePrefix("sha256:").takeIf { digest.startsWith("sha256:") && it.length == 64 }

    /**
     * Registry URLs. Built here (not inline at the call site) so a test can
     * pin the exact host: `$OciPull.REGISTRY_HOST` in a template would
     * interpolate the OciPull object itself, not the constant.
     */
    fun manifestUrl(ref: String): String =
        "https://$REGISTRY_HOST/v2/$REPOSITORY/manifests/$ref"

    fun blobUrl(digest: String): String =
        "https://$REGISTRY_HOST/v2/$REPOSITORY/blobs/$digest"
}

/**
 * First-run setup for the headless Linux browser: proot binary (from the
 * Termux package repo, installed into the app's Linux prefix at setup time —
 * never bundled in the APK), a Debian trixie arm64 rootfs (OCI image
 * `debian:trixie` pulled from Docker Hub, exactly the source current
 * proot-distro uses — its old GitHub-release tarballs are gone since v5),
 * and a Lightpanda nightly binary downloaded into the guest (trixie ships
 * glibc 2.41, which the arm64 Lightpanda binary needs; bookworm's 2.36 is
 * too old). The binary is a separate program downloaded at setup, never
 * bundled — Lightpanda is AGPL-3.0 and its code must not be embedded in
 * this MIT fork.
 *
 * Idempotent: every step is skipped when its durable state says it already
 * succeeded, so an interrupted setup resumes instead of restarting. Runs on
 * Dispatchers.IO; callers report progress through [onProgress].
 */
class LinuxBrowserSetup(
    private val linuxEnv: LinuxEnvironmentManager,
    private val httpClient: OkHttpClient,
    rootDir: File,
) {
    val rootDir: File = rootDir.apply { mkdirs() }
    val rootfsDir: File = File(rootDir, "debian")
    private val stagingDir: File = File(rootDir, "debian-staging")
    private val cacheDir: File = File(rootDir, "cache").apply { mkdirs() }
    private val stateFile: File = File(rootDir, "setup.json")

    val prootBin: File get() = File(linuxEnv.prefix, "bin/proot")

    fun loadState(): LinuxBrowserSetupState =
        runCatching { LinuxBrowserSetupStateJson.deserialize(stateFile.readText()) }
            .getOrDefault(LinuxBrowserSetupState())

    private fun saveState(state: LinuxBrowserSetupState) {
        runCatching {
            stateFile.writeText(LinuxBrowserSetupStateJson.serialize(state.copy(updatedAtMillis = System.currentTimeMillis())))
        }
    }

    fun isReady(): Boolean {
        val state = loadState()
        return state.isReady &&
            rootfsDir.isDirectory &&
            File(rootfsDir, "etc/debian_version").isFile &&
            File(rootfsDir, "root/lightpanda").isFile
    }

    fun statusText(): String {
        val state = loadState()
        return when {
            isReady() -> "Ready — Debian trixie + Lightpanda ${state.lightpandaVersion.orEmpty()}".trim()
            state.lightpandaInstalled -> "Lightpanda installed, verifying"
            state.rootfsExtracted -> "Debian rootfs ready, Lightpanda not installed yet"
            state.prootInstalled -> "proot ready, Debian rootfs not downloaded yet"
            else -> "Not installed — setup downloads about 200–250 MB (use Wi-Fi)"
        }
    }

    /**
     * Runs every missing setup step in order. Safe to call repeatedly.
     * Throws IOException with a clear message on the first failing step.
     */
    suspend fun runSetup(onProgress: (LinuxBrowserSetupProgress) -> Unit) {
        ensureProot(onProgress)
        if (!loadState().rootfsExtracted || !rootfsDir.isDirectory) {
            val layers = downloadRootfs(onProgress)
            extractRootfs(layers, onProgress)
        }
        if (!loadState().lightpandaInstalled || !File(rootfsDir, "root/lightpanda").isFile) {
            installLightpanda(onProgress)
        }
        verify(onProgress)
        onProgress(LinuxBrowserSetupProgress("Ready", log = "Linux browser is ready."))
    }

    /** Installs the `proot` package from the Termux repo into the prefix. */
    suspend fun ensureProot(onProgress: (LinuxBrowserSetupProgress) -> Unit) {
        if (prootBin.canExecute()) {
            onProgress(LinuxBrowserSetupProgress("proot", log = "proot already installed."))
            saveState(loadState().copy(prootInstalled = true))
            return
        }
        onProgress(LinuxBrowserSetupProgress("proot", log = "Installing proot from the Termux package repo…"))
        val result = linuxEnv.install(listOf("proot"), requester = "Linux browser setup") { status ->
            val doing = status.currentPackage ?: "proot"
            onProgress(LinuxBrowserSetupProgress("proot", log = "Installing $doing (${status.phase})…"))
        }
        if (result.isFailure) {
            throw IOException("Installing proot failed: ${result.exceptionOrNull()?.message}")
        }
        if (!prootBin.canExecute()) {
            throw IOException("proot installed but ${prootBin.absolutePath} is not executable.")
        }
        saveState(loadState().copy(prootInstalled = true))
    }

    /**
     * Pulls `debian:trixie` (linux/arm64) from Docker Hub and returns the
     * downloaded layer files. Each blob is verified against its manifest
     * digest (SHA-256) before it is trusted.
     */
    suspend fun downloadRootfs(onProgress: (LinuxBrowserSetupProgress) -> Unit): List<File> {
        val token = fetchRegistryToken(onProgress)
        val indexJson = registryGet(
            OciPull.manifestUrl(OciPull.TAG),
            "application/vnd.oci.image.index.v1+json, application/vnd.docker.distribution.manifest.list.v2+json",
            token,
        )
        val manifestDigest = OciPull.selectManifestDigest(indexJson)
            ?: throw IOException("Docker Hub index for debian:trixie has no linux/arm64 manifest.")
        val manifestJson = registryGet(
            OciPull.manifestUrl(manifestDigest),
            "application/vnd.oci.image.manifest.v1+json, application/vnd.docker.distribution.manifest.v2+json",
            token,
        )
        val layers = OciPull.parseLayers(manifestJson)
        if (layers.isEmpty()) throw IOException("Docker Hub manifest for debian:trixie lists no layers.")
        saveState(loadState().copy(rootfsDigest = manifestDigest))
        val total = layers.sumOf { it.size }
        var downloaded = 0L
        val files = mutableListOf<File>()
        for (layer in layers) {
            val hex = OciPull.digestHex(layer.digest)
                ?: throw IOException("Unexpected layer digest: ${layer.digest}")
            val target = File(cacheDir, "$hex.tar.gz")
            downloadBlob(layer, target, token) { done, _ ->
                onProgress(LinuxBrowserSetupProgress("rootfs", downloaded + done, total))
            }
            downloaded += target.length()
            onProgress(LinuxBrowserSetupProgress("rootfs", downloaded, total))
            files += target
        }
        return files
    }

    private fun fetchRegistryToken(onProgress: (LinuxBrowserSetupProgress) -> Unit): String? {
        // Probe without auth first: public images still answer 401 with the
        // token endpoint in WWW-Authenticate.
        val probe = Request.Builder()
            .url(OciPull.manifestUrl(OciPull.TAG))
            .header("Accept", "application/vnd.oci.image.index.v1+json")
            .get().build()
        httpClient.newCall(probe).execute().use { response ->
            if (response.isSuccessful) return null // No auth needed.
            val challenge = OciPull.parseBearerChallenge(response.header("WWW-Authenticate"))
                ?: throw IOException("Docker Hub refused the manifest request (HTTP ${response.code}) without a token challenge.")
            onProgress(LinuxBrowserSetupProgress("rootfs", log = "Asking Docker Hub for an anonymous pull token…"))
            val tokenUrl = "${challenge.realm}?service=${challenge.service}&scope=${challenge.scope}"
            val tokenRequest = Request.Builder().url(tokenUrl).get().build()
            return httpClient.newCall(tokenRequest).execute().use { tokenResponse ->
                if (!tokenResponse.isSuccessful) {
                    throw IOException("Docker Hub token request failed (HTTP ${tokenResponse.code}).")
                }
                val body = tokenResponse.body?.string().orEmpty()
                val obj = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull()
                obj?.get("access_token")?.jsonPrimitive?.content
                    ?: obj?.get("token")?.jsonPrimitive?.content
                    ?: throw IOException("Docker Hub token response has no access token.")
            }
        }
    }

    private fun registryGet(url: String, accept: String, token: String?): String {
        val builder = Request.Builder().url(url).header("Accept", accept).get()
        if (token != null) builder.header("Authorization", "Bearer $token")
        return httpClient.newCall(builder.build()).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("Docker Hub request failed (HTTP ${response.code}) for $url")
            }
            response.body?.string() ?: throw IOException("Docker Hub returned an empty body for $url")
        }
    }

    /**
     * Downloads one layer blob with resume. A partial file is continued
     * when the server answers 206; otherwise the download restarts.
     * The finished file must match its manifest SHA-256, or it is deleted
     * and the download is refused.
     */
    private fun downloadBlob(
        layer: OciLayer,
        target: File,
        token: String?,
        onProgress: (downloaded: Long, total: Long?) -> Unit,
    ) {
        val hex = OciPull.digestHex(layer.digest)
            ?: throw IOException("Unexpected layer digest: ${layer.digest}")
        if (target.isFile && verifyFileSha256(target, hex)) {
            onProgress(target.length(), layer.size)
            return
        }
        val existing = if (target.isFile) target.length() else 0L
        httpClient.newCall(buildBlobRequest(layer.digest, existing, token)).execute().use { response ->
            if (response.code != 200 && response.code != 206) {
                throw IOException("Docker Hub blob download failed (HTTP ${response.code}).")
            }
            val resume = response.code == 206 && existing > 0
            if (!resume && target.isFile) target.delete()
            val body = response.body ?: throw IOException("Docker Hub returned an empty blob.")
            val digest = MessageDigest.getInstance("SHA-256")
            if (resume) {
                // Seed the digest with the bytes already on disk.
                target.inputStream().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    var read: Int
                    while (input.read(buffer).also { read = it } != -1) digest.update(buffer, 0, read)
                }
            }
            var downloaded = if (resume) existing else 0L
            val fileOut = java.io.FileOutputStream(target, resume)
            fileOut.use { output ->
                body.byteStream().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    var read: Int
                    while (input.read(buffer).also { read = it } != -1) {
                        output.write(buffer, 0, read)
                        digest.update(buffer, 0, read)
                        downloaded += read
                        onProgress(downloaded, layer.size)
                    }
                    output.flush()
                }
            }
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            if (actual != hex) {
                target.delete()
                throw IOException("Layer blob checksum mismatch (expected $hex, got $actual). Deleted; retry setup.")
            }
            if (target.length() != layer.size) {
                target.delete()
                throw IOException("Layer blob size mismatch (expected ${layer.size}, got ${target.length()}). Deleted; retry setup.")
            }
        }
    }

    private fun verifyFileSha256(file: File, expectedHex: String): Boolean {
        if (!file.isFile) return false
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            var read: Int
            while (input.read(buffer).also { read = it } != -1) digest.update(buffer, 0, read)
        }
        return digest.digest().joinToString("") { "%02x".format(it) } == expectedHex
    }

    /**
     * Extracts the layers into a staging dir with plain Java (no binary is
     * executed: direct exec of prefix binaries is denied on targetSdk 29+
     * (W^X)), rewrites absolute symlinks to relative ones (what proot
     * --link2symlink does at creation), drops OCI whiteout markers, then
     * renames the staging dir into place. The old rootfs, if any, is
     * removed first.
     */
    suspend fun extractRootfs(
        layers: List<File>,
        onProgress: (LinuxBrowserSetupProgress) -> Unit,
    ) {
        if (stagingDir.exists()) stagingDir.deleteRecursively()
        stagingDir.mkdirs()
        for ((index, layer) in layers.withIndex()) {
            onProgress(LinuxBrowserSetupProgress("rootfs", log = "Extracting layer ${index + 1}/${layers.size}…"))
            val result = extractTarGz(layer, stagingDir)
            onProgress(LinuxBrowserSetupProgress("rootfs", log = "Layer ${index + 1}/${layers.size} extracted: ${result.files} files, ${result.symlinks} symlinks, ${result.skipped} skipped."))
        }
        val fixed = ProotDriver.fixupSymlinks(stagingDir)
        val whiteouts = ProotDriver.removeWhiteouts(stagingDir)
        onProgress(LinuxBrowserSetupProgress("rootfs", log = "Rootfs extracted ($fixed absolute symlinks rewritten, $whiteouts whiteouts dropped)."))
        if (!File(stagingDir, "etc/debian_version").isFile) {
            throw IOException("Extracted rootfs has no etc/debian_version — the download is not a Debian rootfs.")
        }
        if (rootfsDir.exists()) rootfsDir.deleteRecursively()
        if (!stagingDir.renameTo(rootfsDir)) {
            throw IOException("Could not move the extracted rootfs into place.")
        }
        saveState(loadState().copy(rootfsExtracted = true))
    }

    /**
     * Downloads the Lightpanda nightly aarch64 binary into the guest
     * (`/root/lightpanda`) and verifies it runs with `lightpanda version`.
     * No apt is involved: the binary only needs the guest's glibc, which
     * trixie provides.
     */
    suspend fun installLightpanda(onProgress: (LinuxBrowserSetupProgress) -> Unit) {
        val runner = prootRunner()
        onProgress(LinuxBrowserSetupProgress("lightpanda", log = "Downloading Lightpanda (nightly aarch64)…"))
        val hostFile = File(cacheDir, "lightpanda-aarch64-linux")
        downloadLightpanda(hostFile, onProgress)
        val guestFile = File(rootfsDir, "root/lightpanda")
        guestFile.parentFile?.mkdirs()
        hostFile.copyTo(guestFile, overwrite = true)
        guestFile.setExecutable(true, false)
        onProgress(LinuxBrowserSetupProgress("lightpanda", log = "Verifying Lightpanda (`lightpanda version`)…"))
        val version = runner.runGuest(
            listOf("/root/lightpanda", "version"),
            env = ProotDriver.guestEnv,
            timeoutMs = 120_000,
        )
        if (!version.ok) {
            throw IOException("Lightpanda does not run inside Debian: `lightpanda version` failed (exit ${version.exitCode}): ${version.stderr.takeLast(300)}")
        }
        val versionText = version.stdout.trim().takeIf { it.isNotEmpty() }
            ?: throw IOException("Lightpanda installed but `lightpanda version` produced no output.")
        saveState(loadState().copy(lightpandaInstalled = true, lightpandaVersion = versionText))
        onProgress(LinuxBrowserSetupProgress("lightpanda", log = "Lightpanda installed: $versionText"))
    }

    /** Downloads the Lightpanda nightly binary (follows GitHub's redirect). */
    private fun downloadLightpanda(target: File, onProgress: (LinuxBrowserSetupProgress) -> Unit) {
        val request = Request.Builder().url(LIGHTPANDA_DOWNLOAD_URL).get().build()
        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("Lightpanda download failed (HTTP ${response.code}).")
            val body = response.body ?: throw IOException("Lightpanda download returned an empty body.")
            val total = body.contentLength().takeIf { it > 0 }
            var downloaded = 0L
            target.parentFile?.mkdirs()
            if (target.isFile) target.delete()
            FileOutputStream(target).use { out ->
                body.byteStream().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    var read: Int
                    while (input.read(buffer).also { read = it } != -1) {
                        out.write(buffer, 0, read)
                        downloaded += read
                        onProgress(LinuxBrowserSetupProgress("lightpanda", downloaded, total))
                    }
                    out.flush()
                }
            }
            if (target.length() == 0L) {
                target.delete()
                throw IOException("Lightpanda download produced an empty file.")
            }
        }
    }

    /** Smoke test: /bin/true runs, debian_version exists, Lightpanda answers. */
    suspend fun verify(onProgress: (LinuxBrowserSetupProgress) -> Unit) {
        val runner = prootRunner()
        val smoke = runner.runGuest(listOf("/bin/true"), timeoutMs = 60_000)
        if (!smoke.ok) throw IOException("Debian rootfs does not boot: /bin/true failed (exit ${smoke.exitCode}).")
        if (!File(rootfsDir, "etc/debian_version").isFile) {
            throw IOException("Debian rootfs is missing etc/debian_version.")
        }
        val version = runner.runGuest(
            listOf("/root/lightpanda", "version"),
            env = ProotDriver.guestEnv,
            timeoutMs = 120_000,
        )
        if (!version.ok || version.stdout.isBlank()) {
            throw IOException("Lightpanda does not run inside Debian: `lightpanda version` failed (exit ${version.exitCode}): ${version.stderr.takeLast(300)}")
        }
        saveState(loadState().copy(lightpandaInstalled = true, lightpandaVersion = version.stdout.trim()))
        onProgress(LinuxBrowserSetupProgress("verify", log = "Verified: ${version.stdout.trim()}"))
    }

    fun prootRunner(): ProotRunner {
        if (!prootBin.canExecute()) throw IOException("proot is not installed yet. Run setup first.")
        if (!rootfsDir.isDirectory) throw IOException("Debian rootfs is not installed yet. Run setup first.")
        return ProotRunner(linuxEnv, prootBin, rootfsDir)
    }
}

/**
 * Builds the blob download request. The Bearer token is required: Docker
 * Hub answers 401 to an anonymous blob GET even when the same token already
 * unlocked the manifests. Kept top-level so a unit test can pin the headers.
 */
internal fun buildBlobRequest(digest: String, existing: Long, token: String?): Request {
    val builder = Request.Builder().url(OciPull.blobUrl(digest)).get()
    if (token != null) builder.header("Authorization", "Bearer $token")
    OciPull.resumeRangeHeader(existing)?.let { builder.header("Range", it) }
    return builder.build()
}

/** Nightly aarch64 binary (downloaded at setup, never bundled — AGPL-3.0). */
internal const val LIGHTPANDA_DOWNLOAD_URL =
    "https://github.com/lightpanda-io/browser/releases/download/nightly/lightpanda-aarch64-linux"

/** Counts from one [extractTarGz] run. */
data class TarExtractResult(
    val files: Int,
    val directories: Int,
    val symlinks: Int,
    val skipped: Int,
)

/**
 * Extracts one .tar.gz layer into [dest] with plain Java (Apache Commons
 * Compress). No binary is executed: direct exec of prefix binaries is
 * denied on targetSdk 29+ (W^X). Handles regular files (the executable bit
 * is preserved), directories and symlinks; anything else (device nodes,
 * fifos, ...) is skipped and counted. Entries escaping [dest] are skipped
 * too. Kept top-level so a unit test can pin it.
 *
 * Note the explicit device guard: Commons Compress reports `isFile == true`
 * for character/block devices as well, so `isFile` alone would extract a
 * device node as a regular file.
 */
internal fun extractTarGz(archive: File, dest: File): TarExtractResult {
    var files = 0
    var directories = 0
    var symlinks = 0
    var skipped = 0
    val destCanonical = dest.canonicalPath + File.separator
    GZIPInputStream(archive.inputStream().buffered()).use { gz ->
        TarArchiveInputStream(gz).use { tar ->
            while (true) {
                val entry = tar.nextTarEntry ?: break
                val name = entry.name.removePrefix("./").removePrefix("/")
                if (name.isEmpty()) {
                    skipped++
                    continue
                }
                val target = File(dest, name)
                if (!target.canonicalPath.startsWith(destCanonical)) {
                    skipped++
                    continue
                }
                when {
                    entry.isDirectory -> {
                        target.mkdirs()
                        directories++
                    }
                    entry.isSymbolicLink -> {
                        target.parentFile?.mkdirs()
                        runCatching { Files.deleteIfExists(target.toPath()) }
                        runCatching {
                            Files.createSymbolicLink(target.toPath(), Path.of(entry.linkName))
                            symlinks++
                        }.onFailure { skipped++ }
                    }
                    entry.isCharacterDevice || entry.isBlockDevice || entry.isFIFO -> skipped++
                    entry.isFile -> {
                        target.parentFile?.mkdirs()
                        FileOutputStream(target).use { out -> tar.copyTo(out) }
                        if (entry.mode and 0x49 != 0) target.setExecutable(true, false)
                        files++
                    }
                    else -> skipped++
                }
            }
        }
    }
    return TarExtractResult(files, directories, symlinks, skipped)
}
