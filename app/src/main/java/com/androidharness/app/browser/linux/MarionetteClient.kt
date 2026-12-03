package com.androidharness.app.browser.linux

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger

/**
 * Thrown when the Marionette server answers with an error object, or the
 * wire protocol itself breaks (bad frame, wrong message id, EOF).
 */
class MarionetteError(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * Wire framing for the Marionette protocol, exactly as the reference client
 * (testing/marionette/client/marionette_driver/transport.py) does it:
 *
 *     packet = digit+ ":" body
 *
 * where the digits are the decimal byte length of the JSON body. This is NOT
 * a 4-byte binary length prefix. Frames are JSON arrays for commands and
 * responses; the first packet after connect is a JSON object ("hello") with
 * the protocol level.
 *
 * Pure functions, covered by MarionetteClientTest.
 */
internal object MarionetteFrames {
    fun encode(json: String): ByteArray {
        val body = json.toByteArray(Charsets.UTF_8)
        val prefix = "${body.size}:".toByteArray(Charsets.US_ASCII)
        return prefix + body
    }

    /**
     * Reads one frame from [input]. Blocks until the full frame arrives.
     * Throws [MarionetteError] on EOF, a non-numeric length, or a length
     * larger than [maxBytes].
     */
    fun decode(input: InputStream, maxBytes: Int = 64 * 1024 * 1024): String {
        val lengthBytes = ByteArrayOutputStream()
        while (true) {
            val byte = input.read()
            if (byte == -1) throw MarionetteError("Marionette connection closed while reading a frame")
            if (byte == ':'.code) break
            if (byte < '0'.code || byte > '9'.code) {
                throw MarionetteError("Invalid Marionette frame: expected a decimal length before ':'")
            }
            lengthBytes.write(byte)
            if (lengthBytes.size() > 10) throw MarionetteError("Invalid Marionette frame length")
        }
        val length = lengthBytes.toString(Charsets.US_ASCII).toIntOrNull()
            ?: throw MarionetteError("Invalid Marionette frame length")
        if (length <= 0 || length > maxBytes) throw MarionetteError("Invalid Marionette frame length: $length")
        val body = ByteArray(length)
        var read = 0
        while (read < length) {
            val n = input.read(body, read, length - read)
            if (n == -1) throw MarionetteError("Marionette connection closed inside a frame")
            read += n
        }
        return body.toString(Charsets.UTF_8)
    }
}

/**
 * Minimal Marionette client: the native remote protocol of Firefox, spoken
 * over loopback TCP (default port 2828) by the headless Linux Firefox.
 *
 * Protocol (firefox-source-docs.mozilla.org/remote/marionette/Protocol.html):
 * a command is `[0, id, name, params]`, its response `[1, id, error, result]`.
 * Commands MUST be sent one at a time — this client serialises them with a
 * lock and waits for each response before sending the next.
 *
 * Blocking I/O: callers run every method on Dispatchers.IO. Pure
 * java.net + kotlinx.serialization, no Android types, so the framing and the
 * command shapes are unit-testable on the JVM (MarionetteClientTest runs a
 * fake TCP server on localhost).
 */
class MarionetteClient(
    private val host: String = "127.0.0.1",
    private val port: Int = 2828,
    private val socketTimeoutMs: Int = 60_000,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val nextId = AtomicInteger(0)
    private val sendLock = Any()

    private var socket: Socket? = null
    private var input: InputStream? = null
    private var output: OutputStream? = null

    /** Protocol level announced by the server hello, if it sent one. */
    var protocolLevel: Int? = null
        private set

    /** Session id returned by WebDriver:NewSession, null before it runs. */
    var sessionId: String? = null
        private set

    val isConnected: Boolean get() = socket?.isConnected == true && socket?.isClosed == false

    /**
     * Opens the socket and reads the server hello (a JSON object sent first
     * by every Marionette server). Throws [MarionetteError] on failure.
     */
    fun connect() {
        if (isConnected) return
        val sock = Socket()
        try {
            sock.connect(InetSocketAddress(host, port), socketTimeoutMs)
            sock.soTimeout = socketTimeoutMs
            sock.tcpNoDelay = true
        } catch (e: IOException) {
            runCatching { sock.close() }
            throw MarionetteError("Cannot reach Marionette at $host:$port: ${e.message}", e)
        }
        socket = sock
        input = BufferedInputStream(sock.getInputStream())
        output = BufferedOutputStream(sock.getOutputStream())
        try {
            val hello = json.parseToJsonElement(MarionetteFrames.decode(input!!))
            if (hello is JsonObject) {
                protocolLevel = hello["marionetteProtocol"]?.jsonPrimitive?.int
            }
        } catch (e: Exception) {
            close()
            throw MarionetteError("Marionette at $host:$port did not send a hello: ${e.message}", e)
        }
    }

    fun close() {
        runCatching { socket?.close() }
        socket = null
        input = null
        output = null
        sessionId = null
    }

    /**
     * Sends one command and returns its `result`. Throws [MarionetteError]
     * when the server answers with an error object.
     */
    fun command(name: String, params: JsonObject = buildJsonObject {}): JsonElement {
        synchronized(sendLock) {
            if (!isConnected) throw MarionetteError("Marionette is not connected")
            val id = nextId.incrementAndGet()
            val message = buildJsonArray {
                add(JsonPrimitive(0))
                add(JsonPrimitive(id))
                add(JsonPrimitive(name))
                add(params)
            }
            val out = output!!
            try {
                out.write(MarionetteFrames.encode(message.toString()))
                out.flush()
                val raw = MarionetteFrames.decode(input!!)
                val response = json.parseToJsonElement(raw).jsonArray
                if (response.size != 4 || response[0].jsonPrimitive.int != 1) {
                    throw MarionetteError("Bad Marionette response for $name: ${raw.take(200)}")
                }
                if (response[1].jsonPrimitive.int != id) {
                    throw MarionetteError("Marionette response id mismatch for $name")
                }
                val error = response[2]
                if (error !is JsonNull) {
                    val errorObj = error.jsonObject
                    val code = errorObj["error"]?.jsonPrimitive?.content ?: "error"
                    val detail = errorObj["message"]?.jsonPrimitive?.content.orEmpty()
                    throw MarionetteError("Marionette $name failed: $code $detail".trim())
                }
                return response[3]
            } catch (e: MarionetteError) {
                throw e
            } catch (e: Exception) {
                throw MarionetteError("Marionette $name failed: ${e.message}", e)
            }
        }
    }

    /** Creates a session. Must run before any other command. */
    fun newSession(capabilities: JsonObject = buildJsonObject {}): String {
        val result = command(
            "WebDriver:NewSession",
            buildJsonObject { put("capabilities", capabilities) },
        )
        val id = (result as? JsonObject)?.get("sessionId")?.jsonPrimitive?.content
            ?: throw MarionetteError("WebDriver:NewSession returned no sessionId")
        sessionId = id
        return id
    }

    fun deleteSession() {
        if (sessionId == null) return
        runCatching { command("WebDriver:DeleteSession") }
        sessionId = null
    }

    fun navigate(url: String) {
        command("WebDriver:Navigate", buildJsonObject { put("url", url) })
    }

    fun getCurrentUrl(): String {
        val result = command("WebDriver:GetCurrentURL")
        return result.jsonPrimitive.content
    }

    fun getTitle(): String {
        val result = command("WebDriver:GetTitle")
        return result.jsonPrimitive.content
    }

    /**
     * Screenshot of the current top-level browsing context as PNG bytes.
     * The result is a base64 string per the WebDriver spec; an object with a
     * "value" string is accepted too.
     */
    fun takeScreenshot(): ByteArray {
        val result = command("WebDriver:TakeScreenshot")
        val base64 = when (result) {
            is JsonPrimitive -> result.content
            is JsonObject -> result["value"]?.jsonPrimitive?.content
            else -> null
        } ?: throw MarionetteError("WebDriver:TakeScreenshot returned no image")
        return try {
            Base64.getDecoder().decode(base64)
        } catch (e: IllegalArgumentException) {
            throw MarionetteError("WebDriver:TakeScreenshot returned invalid base64", e)
        }
    }

    /**
     * Installs an extension from a .xpi file. [guestPath] is the path as
     * Firefox inside the guest sees it. Returns the addon id.
     * `temporary=true` installs an unsigned .xpi for this session only
     * (removed on shutdown, no signature needed).
     */
    fun installAddon(guestPath: String, temporary: Boolean = false): String {
        val result = command(
            "Addon:Install",
            buildJsonObject {
                put("path", guestPath)
                put("temporary", temporary)
            },
        )
        return result.jsonPrimitive.content
    }

    /** Uninstalls the addon installed by [installAddon]. */
    fun uninstallAddon(id: String) {
        command("Addon:Uninstall", buildJsonObject { put("id", id) })
    }

    companion object {
        const val DEFAULT_PORT = 2828

        /** Builds the exact JSON array a command sends, for tests. */
        internal fun commandJson(id: Int, name: String, params: JsonObject): JsonArray =
            buildJsonArray {
                add(JsonPrimitive(0))
                add(JsonPrimitive(id))
                add(JsonPrimitive(name))
                add(params)
            }
    }
}
