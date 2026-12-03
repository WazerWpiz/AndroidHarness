package com.androidharness.app.browser.linux

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test

class MarionetteClientTest {
    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Loopback TCP in this dev VM is broken: a connect to a closed port
     * "succeeds" and bytes never arrive (the same reason the Gradle daemon
     * cannot run here). Tests that need real TCP skip instead of failing
     * when the loopback cannot echo one byte; on CI and on the phone they
     * run for real.
     */
    private fun assumeLoopbackWorks() {
        var ok = false
        try {
            ServerSocket(0).use { server ->
                val port = server.localPort
                val serverThread = Thread {
                    runCatching {
                        server.accept().use { peer ->
                            peer.soTimeout = 2_000
                            val b = peer.getInputStream().read()
                            if (b >= 0) {
                                peer.getOutputStream().write(b)
                                peer.getOutputStream().flush()
                            }
                        }
                    }
                }.apply { isDaemon = true; start() }
                Socket().use { client ->
                    client.connect(InetSocketAddress("127.0.0.1", port), 2_000)
                    client.soTimeout = 2_000
                    client.getOutputStream().write(0x41)
                    client.getOutputStream().flush()
                    ok = client.getInputStream().read() == 0x41
                }
                serverThread.join(2_000)
            }
        } catch (_: Exception) {
            ok = false
        }
        Assume.assumeTrue("loopback TCP does not transfer bytes in this environment", ok)
    }

    @Test fun `frame encode decode round-trips`() {
        val message = "[0, 1, \"WebDriver:Navigate\", {\"url\": \"https://example.com\"}]"
        val encoded = MarionetteFrames.encode(message)
        val decoded = MarionetteFrames.decode(ByteArrayInputStream(encoded))
        assertEquals(message, decoded)
    }

    @Test fun `frame starts with decimal length and colon`() {
        val encoded = MarionetteFrames.encode("{}")
        assertEquals("2:{}".toByteArray(Charsets.UTF_8).toList(), encoded.toList())
    }

    @Test fun `decode rejects a non-numeric length`() {
        assertThrows(MarionetteError::class.java) {
            MarionetteFrames.decode(ByteArrayInputStream("x:{}".toByteArray(Charsets.UTF_8)))
        }
    }

    @Test fun `command json has the documented shape`() {
        val built = MarionetteClient.commandJson(
            7,
            "WebDriver:Navigate",
            buildJsonObject { put("url", "https://example.com") },
        )
        assertEquals(0, built[0].jsonPrimitive.content.toInt())
        assertEquals(7, built[1].jsonPrimitive.content.toInt())
        assertEquals("WebDriver:Navigate", built[2].jsonPrimitive.content)
        assertEquals("https://example.com", built[3].jsonObject["url"]?.jsonPrimitive?.content)
    }

    /**
     * A fake Marionette server on localhost: reads each command frame,
     * answers from a script, and records what the client sent.
     */
    private inner class FakeMarionetteServer : AutoCloseable {
        val serverSocket = ServerSocket(0)
        val port: Int get() = serverSocket.localPort
        val receivedNames = mutableListOf<String>()
        val receivedParams = mutableListOf<JsonObject>()
        @Volatile var running = true

        private val thread = Thread {
            val socket: Socket = serverSocket.accept()
            val input = BufferedInputStream(socket.getInputStream())
            val output = BufferedOutputStream(socket.getOutputStream())
            fun send(text: String) {
                output.write(MarionetteFrames.encode(text))
                output.flush()
            }
            // Hello first, as every real server does.
            send("""{"applicationType":"browser","marionetteProtocol":3}""")
            try {
                while (running) {
                    val raw = MarionetteFrames.decode(input)
                    val command = json.parseToJsonElement(raw).jsonArray
                    val id = command[1].jsonPrimitive.content.toInt()
                    val name = command[2].jsonPrimitive.content
                    val params = command[3].jsonObject
                    receivedNames += name
                    receivedParams += params
                    val result: String = when (name) {
                        "WebDriver:NewSession" -> """{"sessionId":"session-1","capabilities":{}}"""
                        "WebDriver:Navigate" -> "null"
                        "WebDriver:GetCurrentURL" -> """"https://example.com/""""
                        "WebDriver:GetTitle" -> """"Example Page""""
                        "WebDriver:TakeScreenshot" -> {
                            val png = Base64.getEncoder().encodeToString(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte()))
                            """"$png""""
                        }
                        "Addon:Install" -> """"addon@example.com""""
                        "Addon:Uninstall" -> "null"
                        "WebDriver:DeleteSession" -> "null"
                        else -> throw IllegalStateException("unexpected command $name")
                    }
                    val response = buildJsonArray {
                        add(JsonPrimitive(1))
                        add(JsonPrimitive(id))
                        add(JsonNull)
                        add(Json.parseToJsonElement(result))
                    }
                    send(response.toString())
                }
            } catch (_: Exception) {
                // Client closed the socket; the test ends.
            } finally {
                runCatching { socket.close() }
            }
        }.apply { isDaemon = true; start() }

        override fun close() {
            running = false
            runCatching { serverSocket.close() }
        }
    }

    @Test fun `client speaks the protocol end to end against a fake server`() {
        assumeLoopbackWorks()
        FakeMarionetteServer().use { server ->
            val client = MarionetteClient(port = server.port, socketTimeoutMs = 5_000)
            client.connect()
            assertEquals(3, client.protocolLevel)
            assertEquals("session-1", client.newSession())
            client.navigate("https://example.com/")
            assertEquals("https://example.com/", client.getCurrentUrl())
            assertEquals("Example Page", client.getTitle())
            assertArrayEquals(
                byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte()),
                client.takeScreenshot(),
            )
            assertEquals("addon@example.com", client.installAddon("/root/linux-browser-extensions/u.xpi", false))
            client.uninstallAddon("addon@example.com")
            client.deleteSession()
            client.close()
            assertEquals(
                listOf(
                    "WebDriver:NewSession",
                    "WebDriver:Navigate",
                    "WebDriver:GetCurrentURL",
                    "WebDriver:GetTitle",
                    "WebDriver:TakeScreenshot",
                    "Addon:Install",
                    "Addon:Uninstall",
                    "WebDriver:DeleteSession",
                ),
                server.receivedNames,
            )
            val installParams = server.receivedParams[5]
            assertEquals("/root/linux-browser-extensions/u.xpi", installParams["path"]?.jsonPrimitive?.content)
            assertEquals(false, installParams["temporary"]?.jsonPrimitive?.content?.toBooleanStrictOrNull())
        }
    }

    @Test fun `server error object becomes MarionetteError`() {
        assumeLoopbackWorks()
        val serverSocket = ServerSocket(0)
        val thread = Thread {
            val socket = serverSocket.accept()
            val input = BufferedInputStream(socket.getInputStream())
            val output = BufferedOutputStream(socket.getOutputStream())
            output.write(MarionetteFrames.encode("""{"applicationType":"browser","marionetteProtocol":3}"""))
            output.flush()
            val raw = MarionetteFrames.decode(input)
            val id = Json.parseToJsonElement(raw).jsonArray[1].jsonPrimitive.content.toInt()
            val errorResponse = buildJsonArray {
                add(JsonPrimitive(1))
                add(JsonPrimitive(id))
                add(buildJsonObject {
                    put("error", "invalid argument")
                    put("message", "bad url")
                    put("stacktrace", "")
                })
                add(JsonNull)
            }
            output.write(MarionetteFrames.encode(errorResponse.toString()))
            output.flush()
            socket.close()
        }.apply { isDaemon = true; start() }
        try {
            val client = MarionetteClient(port = serverSocket.localPort, socketTimeoutMs = 5_000)
            client.connect()
            val error = assertThrows(MarionetteError::class.java) { client.navigate("not a url") }
            assertTrue(error.message!!.contains("invalid argument"))
            client.close()
        } finally {
            serverSocket.close()
            thread.join(2_000)
        }
    }

    @Test fun `connect to a closed port fails with a clear message`() {
        assumeLoopbackWorks()
        val probe = ServerSocket(0).apply { close() }
        val client = MarionetteClient(port = probe.localPort, socketTimeoutMs = 2_000)
        val error = assertThrows(MarionetteError::class.java) { client.connect() }
        assertTrue(error.message!!.contains("Cannot reach Marionette"))
    }
}
