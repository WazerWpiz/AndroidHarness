package com.androidharness.app.tools

import com.androidharness.app.agent.LivePairBuffer
import com.androidharness.app.agent.LivePairBufferRegistry
import com.androidharness.app.core.ChatExperience
import com.androidharness.app.core.ChatMessage
import com.androidharness.app.core.ImageRef
import com.androidharness.app.core.Role
import com.androidharness.app.workspace.ChatWorkspaceBinding
import com.androidharness.app.workspace.ChatWorkspaceFs
import com.androidharness.app.workspace.FileFs
import com.androidharness.app.workspace.WorkspaceFs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DesignToCodeToolTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun ctx(sessionId: String? = "s1") = ToolContext(FileFs(tmp.root), sessionId = sessionId)
    private fun file(path: String) = tmp.root.resolve(path)

    private val history = listOf(
        ChatMessage(Role.USER, "Build this screen", images = listOf(ImageRef("design.png", "image/png"))),
    )
    private val imageId = ChatImageInventory.from(history).single().id

    private fun tool(livePair: LivePairBufferRegistry? = null) =
        DesignToCodeTool(livePair, images = null) { history }

    private val validSource = """
        package com.androidharness.app.ui.login

        import androidx.compose.runtime.Composable
        import androidx.compose.ui.tooling.preview.Preview
        import androidx.compose.material3.Text

        @Composable
        fun LoginScreen() {
            Text("Hello")
        }

        @Preview
        @Composable
        fun LoginScreenPreview() {
            LoginScreen()
        }
    """.trimIndent()

    private val validPath = "app/src/main/java/com/androidharness/app/ui/login/LoginScreen.kt"

    private fun args(
        image: String = imageId,
        path: String = validPath,
        composeSource: String = validSource,
        previewTitle: String? = null,
    ): JsonObject = buildJsonObject {
        put("image", JsonPrimitive(image))
        put("path", JsonPrimitive(path))
        put("composeSource", JsonPrimitive(composeSource))
        if (previewTitle != null) put("previewTitle", JsonPrimitive(previewTitle))
    }

    private suspend fun run(tool: Tool, args: JsonObject): ToolResult = tool.execute(args, ctx())

    /** Runs a tool expecting a ToolFailure; returns the failure message. */
    private suspend fun runExpectingFailure(tool: Tool, args: JsonObject): String =
        try {
            run(tool, args).let { r ->
                if (!r.ok) r.output else error("expected ToolFailure, got success: ${r.output}")
            }
        } catch (e: ToolFailure) {
            e.message ?: ""
        }

    @Test
    fun `valid source writes the screen file with the right content`() = runBlocking {
        val result = run(tool(), args(previewTitle = "Login"))
        assertTrue(result.ok)
        assertTrue(result.output, result.output.contains(validPath))
        assertTrue(result.output, result.output.contains("Build & Test"))
        assertTrue(result.output, result.output.contains("Preview title: Login"))
        assertEquals(validSource + "\n", file(validPath).readText())
    }

    @Test
    fun `image_number resolves the same design image`() = runBlocking {
        val result = run(tool(), args(image = "1"))
        assertTrue(result.ok)
        assertTrue(file(validPath).exists())
    }

    @Test
    fun `unbalanced brackets fail and write nothing`() = runBlocking {
        val broken = validSource.replace("fun LoginScreen() {\n    Text(\"Hello\")\n}", "fun LoginScreen() {\n    Text(\"Hello\")\n")
        val message = runExpectingFailure(tool(), args(composeSource = broken))
        assertTrue(message, message.contains("Unbalanced bracket"))
        assertFalse(file(validPath).exists())
    }

    @Test
    fun `a bracket inside a string does not count as unbalanced`() = runBlocking {
        val withBraceInString = validSource.replace("Text(\"Hello\")", "Text(\"Hello { world }\")")
        val result = run(tool(), args(composeSource = withBraceInString))
        assertTrue(result.ok)
    }

    @Test
    fun `missing Composable fails and writes nothing`() = runBlocking {
        val message = runExpectingFailure(tool(), args(composeSource = validSource.replace("@Composable\n", "")))
        assertTrue(message, message.contains("@Composable"))
        assertFalse(file(validPath).exists())
    }

    @Test
    fun `missing Preview fails and writes nothing`() = runBlocking {
        val message = runExpectingFailure(tool(), args(composeSource = validSource.replace("@Preview\n", "")))
        assertTrue(message, message.contains("@Preview"))
        assertFalse(file(validPath).exists())
    }

    @Test
    fun `missing package fails and writes nothing`() = runBlocking {
        val noPackage = validSource.lines().drop(1).joinToString("\n")
        val message = runExpectingFailure(tool(), args(composeSource = noPackage))
        assertTrue(message, message.contains("package"))
        assertFalse(file(validPath).exists())
    }

    @Test
    fun `package that does not match the target path fails`() = runBlocking {
        val wrongPackage = validSource.replace(
            "package com.androidharness.app.ui.login",
            "package com.androidharness.app.ui.settings",
        )
        val message = runExpectingFailure(tool(), args(composeSource = wrongPackage))
        assertTrue(message, message.contains("does not match the target path"))
        assertFalse(file(validPath).exists())
    }

    @Test
    fun `leftover TODO fails and writes nothing`() = runBlocking {
        val withTodo = validSource.replace("Text(\"Hello\")", "TODO()")
        val message = runExpectingFailure(tool(), args(composeSource = withTodo))
        assertTrue(message, message.contains("TODO"))
        assertFalse(file(validPath).exists())
    }

    @Test
    fun `hardcoded credential fails and writes nothing`() = runBlocking {
        val withKey = validSource.replace(
            "Text(\"Hello\")",
            "val apiKey = \"sk-secret\"",
        )
        val message = runExpectingFailure(tool(), args(composeSource = withKey))
        assertTrue(message, message.contains("credential"))
        assertFalse(file(validPath).exists())
    }

    @Test
    fun `missing design image fails and writes nothing`() = runBlocking {
        val noImageTool = DesignToCodeTool(images = null) { emptyList() }
        val message = runExpectingFailure(noImageTool, args())
        assertTrue(message, message.contains("Attach the design image first"))
        assertFalse(file(validPath).exists())
    }

    @Test
    fun `unknown image id fails and writes nothing`() = runBlocking {
        val message = runExpectingFailure(tool(), args(image = "invented-id"))
        assertTrue(message, message.contains("Attach the design image first"))
        assertFalse(file(validPath).exists())
    }

    @Test
    fun `source over the size limit fails and writes nothing`() = runBlocking {
        val huge = validSource + "\n// " + "x".repeat(DesignToCodeTool.MAX_SOURCE_CHARS)
        val message = runExpectingFailure(tool(), args(composeSource = huge))
        assertTrue(message, message.contains("over the ${DesignToCodeTool.MAX_SOURCE_CHARS} limit"))
        assertFalse(file(validPath).exists())
    }

    @Test
    fun `missing Preview import warns but still writes`() = runBlocking {
        val noImport = validSource.replace("import androidx.compose.ui.tooling.preview.Preview\n", "")
        val result = run(tool(), args(composeSource = noImport))
        assertTrue(result.ok)
        assertTrue(result.output, result.output.contains("Warnings:"))
        assertTrue(result.output, result.output.contains("Preview\" is missing"))
        assertTrue(file(validPath).exists())
    }

    @Test
    fun `valid path with matching package passes`() = runBlocking {
        val result = run(tool(), args())
        assertTrue(result.ok)
        assertTrue(file(validPath).exists())
        assertEquals(
            "com.androidharness.app.ui.login",
            DesignToCodeTool.expectedPackage(validPath),
        )
    }

    @Test
    fun `path without kt suffix fails and writes nothing`() = runBlocking {
        val badPath = "app/src/main/java/com/androidharness/app/ui/login/LoginScreen.txt"
        val message = runExpectingFailure(tool(), args(path = badPath))
        assertTrue(message, message.contains("must end in .kt"))
        assertFalse(badPath, file(badPath).exists())
        assertFalse(file(validPath).exists())
    }

    @Test
    fun `path with dotdot fails and writes nothing`() = runBlocking {
        val escaping = "../outside/LoginScreen.kt"
        val message = runExpectingFailure(tool(), args(path = escaping))
        assertTrue(message, message.contains(".."))
        assertFalse(tmp.root.parentFile.resolve("outside/LoginScreen.kt").exists())
        val inside = "app/src/main/java/com/androidharness/app/ui/../login/LoginScreen.kt"
        val message2 = runExpectingFailure(tool(), args(path = inside))
        assertTrue(message2, message2.contains(".."))
        assertFalse(file(validPath).exists())
    }

    @Test
    fun `absolute path fails and writes nothing`() = runBlocking {
        val absolute = tmp.root.resolve("LoginScreen.kt").absolutePath
        val message = runExpectingFailure(tool(), args(path = absolute))
        assertTrue(message, message.contains("relative"))
        assertFalse(file("LoginScreen.kt").exists())
    }

    @Test
    fun `path without java or kotlin segment passes when last package segment matches the parent dir`() = runBlocking {
        val path = "ui/login/LoginScreen.kt"
        val result = run(tool(), args(path = path))
        assertTrue(result.ok)
        assertTrue(file(path).exists())
    }

    @Test
    fun `path without java or kotlin segment fails when last package segment differs from the parent dir`() = runBlocking {
        val path = "ui/login/LoginScreen.kt"
        val wrongPackage = validSource.replace(
            "package com.androidharness.app.ui.login",
            "package com.androidharness.app.ui.settings",
        )
        val message = runExpectingFailure(tool(), args(path = path, composeSource = wrongPackage))
        assertTrue(message, message.contains("does not match the target directory"))
        assertFalse(file(path).exists())
    }

    @Test
    fun `kotlin source root derives the package the same way`() {
        assertEquals(
            "com.example.ui.home",
            DesignToCodeTool.expectedPackage("app/src/main/kotlin/com/example/ui/home/HomeScreen.kt"),
        )
        assertEquals(
            "com.example.ui.home",
            DesignToCodeTool.expectedPackage("app/src/main/java/com/other/java/com/example/ui/home/HomeScreen.kt"),
        )
        assertEquals(null, DesignToCodeTool.expectedPackage("ui/login/LoginScreen.kt"))
    }

    @Test
    fun `chat never gets the tool`() {
        assertFalse(ChatExperience.tools.contains(DesignToCodeTool.NAME))
    }

    @Test
    fun `multi-workspace chats never get the tool`() {
        val a = tmp.newFolder("ws-a")
        val b = tmp.newFolder("ws-b")
        val selection = ChatWorkspaceFs(
            "a",
            listOf(
                ChatWorkspaceBinding("a", "Alpha", true, FileFs(a)),
                ChatWorkspaceBinding("b", "Beta", true, FileFs(b)),
            ),
        )
        val designTool = DesignToCodeTool()
        assertFalse(WorkspaceToolRouting.available(designTool, ToolContext(selection)))
        assertTrue(
            runCatching {
                WorkspaceToolRouting.route(designTool, buildJsonObject { }, selection)
            }.isFailure,
        )
    }

    /** In-memory stand-in for EditorBuffer: text + a fake disk with version checks. */
    private class FakeBuffer(var text: String) : LivePairBuffer {
        var disk = text
        var diskVersionValue = "v1"

        override fun currentText(): String? = text
        override fun replaceRange(oldStart: Int, oldEnd: Int, newStart: Int, newEnd: Int, newText: String): Boolean {
            text = text.substring(0, oldStart) + newText.substring(newStart, newEnd) + text.substring(oldEnd)
            return true
        }

        override fun encode(text: String): ByteArray? = text.toByteArray(Charsets.UTF_8)
        override fun diskVersion(): String? = diskVersionValue
        override fun writeDisk(workspace: WorkspaceFs, path: String, expectedVersion: String, bytes: ByteArray): String? {
            if (expectedVersion != diskVersionValue) return null
            disk = bytes.toString(Charsets.UTF_8)
            diskVersionValue = "v2"
            return diskVersionValue
        }

        override fun markSaved(version: String, text: String) {}
    }

    @Test
    fun `write lands in the open editor buffer like write_file`() = runBlocking {
        file("app/src/main/java/com/androidharness/app/ui/login").mkdirs()
        file(validPath).writeText("old\n")
        val registry = LivePairBufferRegistry(Dispatchers.Unconfined)
        val buffer = FakeBuffer("old\n")
        registry.register("s1", validPath, buffer)
        val result = run(tool(registry), args())
        assertTrue(result.ok)
        assertEquals(validSource + "\n", buffer.text)
        assertEquals(validSource + "\n", buffer.disk)
    }
}
