package com.androidharness.app.tools.mcp

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ZwordSetupTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // --- version compare -------------------------------------------------------

    @Test
    fun `compareVersions orders releases numerically`() {
        assertEquals(0, ZwordSetup.compareVersions("v0.1.0", "0.1.0"))
        assertEquals(0, ZwordSetup.compareVersions("1.0.0", "1.0.0"))
        assertTrue(ZwordSetup.compareVersions("v0.2.0", "0.1.0") > 0)
        assertTrue(ZwordSetup.compareVersions("0.1.0", "v0.2.0") < 0)
        assertTrue(ZwordSetup.compareVersions("1.10.0", "1.9.0") > 0)
        assertTrue(ZwordSetup.compareVersions("1.0.0", "1.0.0-beta") > 0)
        assertTrue(ZwordSetup.compareVersions("1.0.0-beta", "1.0.0") < 0)
        assertEquals(0, ZwordSetup.compareVersions(null, null))
        assertTrue(ZwordSetup.compareVersions(null, "0.1.0") < 0)
        assertTrue(ZwordSetup.compareVersions("0.1.0", null) > 0)
    }

    // --- asset selection -------------------------------------------------------

    private fun asset(name: String) =
        ZwordSetup.ReleaseAsset(name, "https://example.invalid/$name", 100L)

    @Test
    fun `selectAndroidAsset picks the Android build over glibc`() {
        val assets = listOf(
            asset("zword-v0.2.0-aarch64-unknown-linux-gnu.tar.gz"),
            asset("zword-v0.2.0-aarch64-linux-android.tar.gz"),
            asset("zword-v0.2.0-x86_64-unknown-linux-gnu.tar.gz"),
        )
        assertEquals(
            "zword-v0.2.0-aarch64-linux-android.tar.gz",
            ZwordSetup.selectAndroidAsset(assets)?.name,
        )
    }

    @Test
    fun `selectAndroidAsset ignores checksum sidecars and glibc-only releases`() {
        assertNull(
            ZwordSetup.selectAndroidAsset(
                listOf(asset("zword-v0.2.0-aarch64-unknown-linux-gnu.tar.gz")),
            ),
        )
        assertNull(
            ZwordSetup.selectAndroidAsset(
                listOf(asset("zword-v0.2.0-aarch64-linux-android.tar.gz.sha256")),
            ),
        )
        assertNull(ZwordSetup.selectAndroidAsset(emptyList()))
    }

    // --- version output --------------------------------------------------------

    @Test
    fun `parseVersionOutput reads the real zword-mcp format`() {
        val parsed = ZwordSetup.parseVersionOutput(
            "zword-mcp 0.1.0 (commit 13399e63690f, aarch64-linux-android)",
        )
        assertEquals(Triple("0.1.0", "13399e63690f", "aarch64-linux-android"), parsed)
        assertNull(ZwordSetup.parseVersionOutput("zword-mcp 0.1.0"))
        assertNull(ZwordSetup.parseVersionOutput("not a version line"))
        assertNull(ZwordSetup.parseVersionOutput(""))
    }

    // --- sha256 ----------------------------------------------------------------

    @Test
    fun `sha256 verify matches case-insensitively and rejects wrong digests`() {
        val file = tmp.newFile("hello.bin").apply { writeText("hello") }
        val expected = "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824"
        assertEquals(expected, ZwordSetup.sha256HexOf(file))
        assertTrue(ZwordSetup.verifySha256(file, expected))
        assertTrue(ZwordSetup.verifySha256(file, expected.uppercase()))
        assertTrue(ZwordSetup.verifySha256(file, "  $expected\n"))
        assertFalse(ZwordSetup.verifySha256(file, "0".repeat(64)))
        assertFalse(ZwordSetup.verifySha256(File(tmp.root, "missing"), expected))
    }

    @Test
    fun `parseSha256Sidecar reads plain hex and hash-plus-name lines`() {
        val hex = "a".repeat(64)
        assertEquals(hex, ZwordSetup.parseSha256Sidecar(hex))
        assertEquals(hex, ZwordSetup.parseSha256Sidecar("$hex  zword-v0.2.0-aarch64-linux-android.tar.gz\n"))
        assertNull(ZwordSetup.parseSha256Sidecar("no hash here"))
    }

    // --- release JSON + decision ----------------------------------------------

    private val releaseJson = """
        {
          "tag_name": "v0.2.0",
          "assets": [
            {"name": "zword-v0.2.0-aarch64-unknown-linux-gnu.tar.gz",
             "browser_download_url": "https://example.invalid/glibc.tar.gz", "size": 10},
            {"name": "zword-v0.2.0-aarch64-linux-android.tar.gz",
             "browser_download_url": "https://example.invalid/android.tar.gz", "size": 20},
            {"name": "zword-v0.2.0-aarch64-linux-android.tar.gz.sha256",
             "browser_download_url": "https://example.invalid/android.tar.gz.sha256", "size": 80}
          ]
        }
    """.trimIndent()

    @Test
    fun `parseReleaseJson reads tag and assets`() {
        val release = ZwordSetup.parseReleaseJson(releaseJson)
        assertEquals("v0.2.0", release?.tag)
        assertEquals(3, release?.assets?.size)
        assertEquals(
            "zword-v0.2.0-aarch64-linux-android.tar.gz",
            release?.assets?.get(1)?.name,
        )
        assertNull(ZwordSetup.parseReleaseJson("not json"))
        assertNull(ZwordSetup.parseReleaseJson("""{"assets": []}"""))
    }

    @Test
    fun `decideReleaseCheck reports no release, up to date, and updates honestly`() {
        assertEquals(
            ZwordSetup.ReleaseCheck.NoRelease,
            ZwordSetup.decideReleaseCheck(404, null, null),
        )
        assertEquals(
            ZwordSetup.ReleaseCheck.RateLimited,
            ZwordSetup.decideReleaseCheck(403, null, null),
        )
        assertEquals(
            ZwordSetup.ReleaseCheck.RateLimited,
            ZwordSetup.decideReleaseCheck(429, null, null),
        )
        assertTrue(
            ZwordSetup.decideReleaseCheck(500, null, null) is ZwordSetup.ReleaseCheck.Error,
        )
        assertEquals(
            ZwordSetup.ReleaseCheck.UpToDate("v0.2.0"),
            ZwordSetup.decideReleaseCheck(200, releaseJson, "0.2.0"),
        )
        val update = ZwordSetup.decideReleaseCheck(200, releaseJson, "0.1.0")
        assertTrue(update is ZwordSetup.ReleaseCheck.UpdateAvailable)
        val available = update as ZwordSetup.ReleaseCheck.UpdateAvailable
        assertEquals("v0.2.0", available.tag)
        assertEquals(
            "zword-v0.2.0-aarch64-linux-android.tar.gz",
            available.asset.name,
        )
        assertNull(available.sha256)
        // No installed version yet: any release with an Android asset is an update.
        assertTrue(
            ZwordSetup.decideReleaseCheck(200, releaseJson, null)
                is ZwordSetup.ReleaseCheck.UpdateAvailable,
        )
    }

    @Test
    fun `decideReleaseCheck says no Android asset when the release is glibc-only`() {
        val glibcOnly = """
            {"tag_name": "v0.2.0", "assets": [
              {"name": "zword-v0.2.0-aarch64-unknown-linux-gnu.tar.gz",
               "browser_download_url": "https://example.invalid/g.tar.gz", "size": 10}
            ]}
        """.trimIndent()
        assertEquals(
            ZwordSetup.ReleaseCheck.UpdateAvailableNoAsset("v0.2.0"),
            ZwordSetup.decideReleaseCheck(200, glibcOnly, "0.1.0"),
        )
    }

    // --- server config ----------------------------------------------------------

    @Test
    fun `serverConfig is a stdio server with the store and samples dirs`() {
        val filesDir = File("/data/data/com.androidharness.app/files")
        val config = ZwordSetup.serverConfig(filesDir)
        assertEquals("zword", config.name)
        assertEquals("zword-mcp", config.command)
        assertEquals("stdio", config.type)
        assertEquals(
            listOf(
                "--store", "/data/data/com.androidharness.app/files/zword/store",
                "--import-root", "/data/data/com.androidharness.app/files/zword/samples",
            ),
            config.args,
        )
    }

    // --- server dirs ------------------------------------------------------------

    @Test
    fun `ensureDirs creates the store and samples dirs zword-mcp needs`() {
        val filesDir = tmp.newFolder("files")
        ZwordSetup.ensureDirs(filesDir)
        assertTrue(ZwordSetup.dataDir(filesDir).isDirectory)
        assertTrue(ZwordSetup.storeDir(filesDir).isDirectory)
        assertTrue(ZwordSetup.samplesDir(filesDir).isDirectory)
        // Idempotent: a second call on the existing install changes nothing.
        ZwordSetup.ensureDirs(filesDir)
        assertTrue(ZwordSetup.storeDir(filesDir).isDirectory)
        assertTrue(ZwordSetup.samplesDir(filesDir).isDirectory)
    }

    // --- ELF check ---------------------------------------------------------------

    private fun elfHeader(machine: Int, elfClass: Int = 2): ByteArray {
        val header = ByteArray(20)
        header[0] = 0x7f
        header[1] = 'E'.code.toByte()
        header[2] = 'L'.code.toByte()
        header[3] = 'F'.code.toByte()
        header[4] = elfClass.toByte()
        header[5] = 1 // little-endian
        header[18] = (machine and 0xFF).toByte()
        header[19] = ((machine shr 8) and 0xFF).toByte()
        return header
    }

    @Test
    fun `isAarch64Elf accepts only 64-bit aarch64 ELFs`() {
        assertTrue(ZwordSetup.isAarch64Elf(elfHeader(183)))
        assertFalse(ZwordSetup.isAarch64Elf(elfHeader(62))) // x86-64
        assertFalse(ZwordSetup.isAarch64Elf(elfHeader(183, elfClass = 1))) // 32-bit
        assertFalse(ZwordSetup.isAarch64Elf("not an elf at all....".toByteArray()))
        assertFalse(ZwordSetup.isAarch64Elf(ByteArray(10)))
        assertFalse(ZwordSetup.isAarch64Elf(ByteArray(0)))
    }

    // --- installed state ----------------------------------------------------------

    @Test
    fun `installed state survives a JSON round trip`() {
        val state = ZwordSetup.Installed(
            version = "0.1.0",
            commit = "13399e63690f",
            target = "aarch64-linux-android",
            zwordSha256 = "a".repeat(64),
            mcpSha256 = "b".repeat(64),
            installedAt = 1_234_567_890L,
        )
        val json = Json { prettyPrint = true; ignoreUnknownKeys = true }
        val text = json.encodeToString(ZwordSetup.Installed.serializer(), state)
        val parsed = json.decodeFromString<ZwordSetup.Installed>(text)
        assertEquals(state, parsed)
    }
}
