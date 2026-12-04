package com.androidharness.app.browser.linux

import java.io.File
import java.nio.file.Files
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.zip.GZIPOutputStream

class LinuxBrowserSetupTest {
    @Test fun `bearer challenge parses realm service scope`() {
        val challenge = OciPull.parseBearerChallenge(
            """Bearer realm="https://auth.docker.io/token",service="registry.docker.io",scope="repository:library/debian:pull"""",
        )
        assertEquals("https://auth.docker.io/token", challenge?.realm)
        assertEquals("registry.docker.io", challenge?.service)
        assertEquals("repository:library/debian:pull", challenge?.scope)
    }

    @Test fun `bearer challenge rejects a non-bearer header`() {
        assertNull(OciPull.parseBearerChallenge("Basic realm=\"x\""))
        assertNull(OciPull.parseBearerChallenge(null))
    }

    @Test fun `arm64 manifest wins over amd64 in the index`() {
        val index = """
            {"schemaVersion":2,"mediaType":"application/vnd.oci.image.index.v1+json","manifests":[
              {"mediaType":"application/vnd.oci.image.manifest.v1+json","digest":"sha256:aaaa","size":100,"platform":{"architecture":"amd64","os":"linux"}},
              {"mediaType":"application/vnd.oci.image.manifest.v1+json","digest":"sha256:bbbb","size":100,"platform":{"architecture":"arm64","os":"linux"}},
              {"mediaType":"application/vnd.oci.image.manifest.v1+json","digest":"sha256:cccc","size":100,"platform":{"architecture":"arm64","os":"windows"}}
            ]}
        """.trimIndent()
        assertEquals("sha256:bbbb", OciPull.selectManifestDigest(index))
    }

    @Test fun `no arm64 manifest returns null`() {
        val index = """
            {"manifests":[
              {"digest":"sha256:aaaa","platform":{"architecture":"amd64","os":"linux"}}
            ]}
        """.trimIndent()
        assertNull(OciPull.selectManifestDigest(index))
    }

    @Test fun `layers parse in order with digests and sizes`() {
        val manifest = """
            {"schemaVersion":2,"layers":[
              {"mediaType":"application/vnd.oci.image.layer.v1.tar+gzip","digest":"sha256:1111","size":46000000},
              {"mediaType":"application/vnd.oci.image.layer.v1.tar+gzip","digest":"sha256:2222","size":1200}
            ]}
        """.trimIndent()
        val layers = OciPull.parseLayers(manifest)
        assertEquals(2, layers.size)
        assertEquals(OciLayer("sha256:1111", 46_000_000), layers[0])
        assertEquals(OciLayer("sha256:2222", 1_200), layers[1])
    }

    @Test fun `empty manifest has no layers`() {
        assertTrue(OciPull.parseLayers("{}").isEmpty())
        assertTrue(OciPull.parseLayers("not json").isEmpty())
    }

    @Test fun `sha256 of abc matches the known vector`() {
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            OciPull.sha256Hex("abc".toByteArray(Charsets.UTF_8)),
        )
    }

    @Test fun `resume header is absent at zero and a range above it`() {
        assertNull(OciPull.resumeRangeHeader(0))
        assertEquals("bytes=100-", OciPull.resumeRangeHeader(100))
    }

    @Test fun `digest hex accepts only 64-char sha256`() {
        val hex = "a".repeat(64)
        assertEquals(hex, OciPull.digestHex("sha256:$hex"))
        assertNull(OciPull.digestHex("sha256:short"))
        assertNull(OciPull.digestHex("md5:$hex"))
    }

    @Test fun `manifest and blob urls use the real registry host`() {
        assertEquals(
            "https://registry-1.docker.io/v2/library/debian/manifests/trixie",
            OciPull.manifestUrl(OciPull.TAG),
        )
        assertEquals(
            "https://registry-1.docker.io/v2/library/debian/manifests/sha256:bbbb",
            OciPull.manifestUrl("sha256:bbbb"),
        )
        assertEquals(
            "https://registry-1.docker.io/v2/library/debian/blobs/sha256:bbbb",
            OciPull.blobUrl("sha256:bbbb"),
        )
    }

    @Test fun `blob request carries the bearer token and resume range`() {
        val request = buildBlobRequest("sha256:bbbb", 100, "tok123")
        assertEquals(
            "https://registry-1.docker.io/v2/library/debian/blobs/sha256:bbbb",
            request.url.toString(),
        )
        assertEquals("Bearer tok123", request.header("Authorization"))
        assertEquals("bytes=100-", request.header("Range"))
    }

    @Test fun `blob request without a token has no authorization header`() {
        val request = buildBlobRequest("sha256:bbbb", 0, null)
        assertNull(request.header("Authorization"))
        assertNull(request.header("Range"))
    }

    @Test fun `pure-java extractor keeps files modes symlinks and skips devices and escapes`() {
        val parent = Files.createTempDirectory("extract-test").toFile()
        val archive = File(parent, "layer.tar.gz")
        val dest = File(parent, "rootfs").apply { mkdirs() }
        try {
            GZIPOutputStream(archive.outputStream().buffered()).use { gz ->
                TarArchiveOutputStream(gz).use { tar ->
                    tar.putArchiveEntry(TarArchiveEntry("usr/bin/tool").apply { mode = 0x1ED; size = 4 })
                    tar.write("tool".toByteArray())
                    tar.closeArchiveEntry()
                    tar.putArchiveEntry(TarArchiveEntry("etc/note.txt").apply { mode = 0x1A4; size = 5 })
                    tar.write("hello".toByteArray())
                    tar.closeArchiveEntry()
                    tar.putArchiveEntry(TarArchiveEntry("var/lib/"))
                    tar.closeArchiveEntry()
                    tar.putArchiveEntry(
                        TarArchiveEntry("usr/bin/alias", TarArchiveEntry.LF_SYMLINK).apply { linkName = "tool" },
                    )
                    tar.closeArchiveEntry()
                    tar.putArchiveEntry(
                        TarArchiveEntry("dev/null", TarArchiveEntry.LF_CHR).apply { devMajor = 1; devMinor = 3 },
                    )
                    tar.closeArchiveEntry()
                    tar.putArchiveEntry(TarArchiveEntry("../escape.txt").apply { mode = 0x1A4; size = 1 })
                    tar.write("x".toByteArray())
                    tar.closeArchiveEntry()
                }
            }
            val result = extractTarGz(archive, dest)
            assertEquals(TarExtractResult(files = 2, directories = 1, symlinks = 1, skipped = 2), result)
            assertEquals("tool", File(dest, "usr/bin/tool").readText())
            assertTrue(File(dest, "usr/bin/tool").canExecute())
            assertEquals("hello", File(dest, "etc/note.txt").readText())
            assertFalse(File(dest, "etc/note.txt").canExecute())
            assertTrue(File(dest, "var/lib").isDirectory)
            assertEquals("tool", Files.readSymbolicLink(File(dest, "usr/bin/alias").toPath()).toString())
            assertFalse(File(dest, "dev/null").exists())
            assertFalse(File(parent, "escape.txt").exists())
        } finally {
            parent.deleteRecursively()
        }
    }

    @Test fun `setup state json round-trips`() {
        val state = LinuxBrowserSetupState(
            prootInstalled = true,
            rootfsExtracted = true,
            rootfsDigest = "sha256:bbbb",
            lightpandaInstalled = true,
            lightpandaVersion = "lightpanda 0.1.0-nightly",
            updatedAtMillis = 1_700_000_000_000,
        )
        val restored = LinuxBrowserSetupStateJson.deserialize(LinuxBrowserSetupStateJson.serialize(state))
        assertEquals(state, restored)
        assertTrue(restored.isReady)
    }

    @Test fun `setup state json tolerates garbage`() {
        val restored = LinuxBrowserSetupStateJson.deserialize("not json at all")
        assertEquals(LinuxBrowserSetupState(), restored)
    }

    @Test fun `not-ready state reports not ready`() {
        assertEquals(false, LinuxBrowserSetupState(prootInstalled = true).isReady)
    }
}
