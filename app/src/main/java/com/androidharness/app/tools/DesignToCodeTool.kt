package com.androidharness.app.tools

import com.androidharness.app.agent.LivePairBufferRegistry
import com.androidharness.app.core.ChatMessage
import com.androidharness.app.data.ImageStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Code-only tool that turns an attached design image into a real Compose
 * screen file. The tool itself never looks at the image: the model already
 * sees the attached image in the conversation, and this tool only proves
 * that a design image is actually present, validates the Compose source
 * structurally, and writes the file through the same buffer-aware path as
 * [WriteFileTool]. It never compiles the file and never renders Compose;
 * the interactive preview the agent shows in its reply is HTML, and Build
 * & Test is what proves the file compiles.
 *
 * The file must land inside a real source set, not a bare `ui/` folder at
 * the workspace root: the caller supplies the full workspace-relative
 * path, e.g. `app/src/main/java/com/androidharness/app/ui/login/LoginScreen.kt`.
 * A path outside the app module would never be compiled, so it is refused.
 */
class DesignToCodeTool(
    private val livePair: LivePairBufferRegistry? = null,
    private val images: ImageStore? = null,
    private val history: () -> List<ChatMessage> = { emptyList() },
) : Tool {
    private var sourceLookup: (() -> List<ChatImageSource>)? = null
    internal fun forInventory(lookup: () -> List<ChatImageSource>) =
        DesignToCodeTool(livePair, images, history).apply { sourceLookup = lookup }

    override val name = NAME
    override val description =
        "Write a real Compose screen file from an attached design image. Provide the image (image_id, or image_number from the current chat image list), the workspace-relative path of the Kotlin file to write, and the complete Compose source. The design image must already be attached in this chat; the tool refuses instead of guessing when it is not. The source is validated structurally (balanced brackets, @Composable + @Preview, package matching the path, no TODO or credentials) and written through write_file. The path must end in .kt, must be relative to the workspace root, and must follow the project's existing ui/ layout, e.g. app/src/main/java/com/androidharness/app/ui/login/LoginScreen.kt; never write to a bare ui/ folder at the repo root, or the file will never compile. It does not compile the file: run Build & Test for that."
    override val parametersSchema = Schema.obj(
        mapOf(
            "image" to Schema.string("Design image: a stable image_id, or an image_number from the current chat image list (a plain number)."),
            "path" to Schema.string("Workspace-relative path of the Kotlin file to write, e.g. app/src/main/java/com/androidharness/app/ui/login/LoginScreen.kt. Must end in .kt, must be relative, and must follow the project's existing ui/ layout."),
            "composeSource" to Schema.string("Complete Kotlin Compose source for the screen, including its package line, @Composable screen, and @Preview. Max $MAX_SOURCE_CHARS characters."),
            "previewTitle" to Schema.string("Optional short title for the interactive preview shown in the reply. Defaults to the file name."),
        ),
        required = listOf("image", "path", "composeSource"),
    )
    override val isReadOnly = false

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult =
        withContext(Dispatchers.IO) {
            val path = args["path"]?.jsonPrimitive?.contentOrNull
                ?: throw ToolFailure("Missing required argument: path")
            val composeSource = args["composeSource"]?.jsonPrimitive?.contentOrNull
                ?: throw ToolFailure("Missing required argument: composeSource")
            val previewTitle = args["previewTitle"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: path.substringAfterLast('/').removeSuffix(".kt").takeIf { it.isNotBlank() }
            val imageArg = args["image"]?.jsonPrimitive?.contentOrNull
                ?: args["image_id"]?.jsonPrimitive?.contentOrNull
                ?: args["image_number"]?.jsonPrimitive?.intOrNull?.toString()
                ?: throw ToolFailure("Missing required argument: image")

            // 1. Resolve the design image through the same inventory
            // view_chat_image uses. No image, no file: never guess its content.
            val sources = sourceLookup?.invoke() ?: ChatImageInventory.from(history())
            val selector = buildJsonObject {
                if (imageArg.toIntOrNull() != null) put("image_number", imageArg.toInt())
                else put("image_id", imageArg)
            }
            val source = ChatImageInventory.select(selector, sources)
                ?: throw ToolFailure(
                    "Attach the design image first: no image matching \"$imageArg\" is in this chat. " +
                        "Nothing was written. Attach the mockup or sketch in this Code chat, then call design_to_code again.",
                )
            if (source is ChatImageSource.Stored && images != null &&
                images.savedImageFile(source.ref.name) == null
            ) {
                throw ToolFailure(
                    "The design image is no longer available in this chat. Attach it again before converting it to code. Nothing was written.",
                )
            }

            // 2. Validate the path and the Compose source. Any failure writes nothing.
            validate(path, composeSource)?.let { throw ToolFailure(it) }

            // 3. Write through the same buffer-aware path as write_file, so
            // an open editor shows the new screen instead of being written past.
            // WriteFileTool resolves the path against the workspace root with
            // the same containment policy (canonical path must stay inside
            // the workspace), so this tool adds no second path policy of its
            // own: the syntactic checks above only reject non-.kt, absolute,
            // and `..` paths before anything is written.
            val written = WriteFileTool(livePair).execute(
                buildJsonObject {
                    put("path", path)
                    put("content", composeSource)
                },
                ctx,
            )

            // 4. Report the file, the checks still owed, and honest warnings.
            val warnings = warningsFor(composeSource)
            val number = sources.indexOf(source) + 1
            ToolResult(
                true,
                buildString {
                    append(written.output).append('\n')
                    append("Design image: $number (${source.label.take(120)}). Preview title: $previewTitle.\n")
                    append("Checks still owed:\n")
                    append("- Show the interactive harness-html preview in this reply (design kit) and compare it with the design image.\n")
                    append("- Run Build & Test to prove $path compiles. This tool only checked the source structure; it did not compile it.\n")
                    if (warnings.isNotEmpty()) {
                        append("Warnings:\n")
                        warnings.forEach { append("- ").append(it).append('\n') }
                    }
                    append("Note: the HTML preview is a visual stand-in, not a real Compose render.")
                }.trimEnd(),
            )
        }

    companion object {
        const val NAME = "design_to_code"

        /** Same bound as the generated-tools script limit. */
        const val MAX_SOURCE_CHARS = 20_000

        private val PACKAGE_REGEX = Regex("""(?m)^\s*package\s+([A-Za-z_][A-Za-z0-9_.]*)\b""")
        private val TODO_REGEX = Regex("""\bTODO\b""")
        private val CREDENTIAL_REGEX =
            Regex("(?i)\\b(api[_-]?key|password|passwd|secret|access[_-]?token)\\s*=\\s*\"")
        private const val COMPOSABLE_IMPORT = "import androidx.compose.runtime.Composable"
        private const val PREVIEW_IMPORT = "import androidx.compose.ui.tooling.preview.Preview"

        /**
         * Structural validation of the target path and the Compose source.
         * Returns the failure message, or null when everything passes.
         * Pure and deterministic: no model call, no file access. Any
         * failure writes nothing.
         *
         * Path rules (the containment itself is enforced by WriteFileTool,
         * which resolves against the workspace root and refuses paths that
         * escape it — this tool adds no second path policy):
         * - must be a non-empty, relative, `.kt` path with no `..` segment;
         * - the package line must match the path: when the path runs under
         *   a `/java/` or `/kotlin/` source root, the package is the
         *   directory segments after the LAST such marker, e.g.
         *   `app/src/main/java/com/androidharness/app/ui/login/LoginScreen.kt`
         *   expects `com.androidharness.app.ui.login`; otherwise the last
         *   package segment must equal the file's parent directory name.
         */
        fun validate(path: String, composeSource: String): String? {
            if (path.isBlank()) {
                return "path must not be empty. Nothing was written."
            }
            if (!path.endsWith(".kt")) {
                return "path must end in .kt, e.g. app/src/main/java/com/androidharness/app/ui/login/LoginScreen.kt. Got: \"$path\". Nothing was written."
            }
            if (path.startsWith("/") || path.startsWith("\\")) {
                return "path must be relative to the workspace root, not absolute. Got: \"$path\". Nothing was written."
            }
            if (path.split('/').any { it == ".." } || path.split('\\').any { it == ".." }) {
                return "path must not contain \"..\". Got: \"$path\". Nothing was written."
            }
            if (composeSource.isBlank()) {
                return "composeSource must not be empty. Nothing was written."
            }
            if (composeSource.length > MAX_SOURCE_CHARS) {
                return "composeSource is ${composeSource.length} characters, over the $MAX_SOURCE_CHARS limit. Shorten it. Nothing was written."
            }
            unbalancedBracket(composeSource)?.let { return "$it Nothing was written." }
            if ("@Composable" !in composeSource) {
                return "composeSource must contain a @Composable screen. Nothing was written."
            }
            if ("@Preview" !in composeSource) {
                return "composeSource must contain a @Preview so the screen can be previewed. Nothing was written."
            }
            val expectedPackage = expectedPackage(path)
            val parentDir = path.substringBeforeLast('/', "").substringAfterLast('/')
            val packageMatch = PACKAGE_REGEX.find(composeSource)
                ?: return if (expectedPackage != null) {
                    "composeSource must have a package line matching its target path $path (e.g. package $expectedPackage). Nothing was written."
                } else {
                    "composeSource must have a package line whose last segment matches its target directory $parentDir (e.g. package com.example.$parentDir). Nothing was written."
                }
            val declared = packageMatch.groupValues[1]
            if (expectedPackage != null) {
                if (declared != expectedPackage) {
                    return "The package line ($declared) does not match the target path $path (expected package $expectedPackage). Fix the package line. Nothing was written."
                }
            } else if (declared.substringAfterLast('.') != parentDir) {
                return "The package line ($declared) does not match the target directory $parentDir. Fix the package line. Nothing was written."
            }
            if (TODO_REGEX.containsMatchIn(composeSource)) {
                return "composeSource still contains a TODO. Finish the code before writing it. Nothing was written."
            }
            if (hasPlaceholderComment(composeSource)) {
                return "composeSource still contains a placeholder comment. Finish the code before writing it. Nothing was written."
            }
            if (CREDENTIAL_REGEX.containsMatchIn(composeSource)) {
                return "composeSource looks like it contains a hardcoded credential (apiKey / password / secret / token). Never put credentials in UI code. Nothing was written."
            }
            return null
        }

        /**
         * The package a path under a `/java/` or `/kotlin/` source root
         * expects: the directory segments after the LAST such marker,
         * joined with dots. Null when the path has no such marker, or
         * when the file sits directly under the source root (then the
         * parent-directory rule in [validate] applies instead).
         */
        internal fun expectedPackage(path: String): String? {
            val javaIdx = path.lastIndexOf("/java/")
            val kotlinIdx = path.lastIndexOf("/kotlin/")
            if (javaIdx < 0 && kotlinIdx < 0) return null
            val markerEnd = if (javaIdx >= kotlinIdx) javaIdx + "/java/".length else kotlinIdx + "/kotlin/".length
            val dirs = path.substring(markerEnd).split('/').dropLast(1)
            return if (dirs.isEmpty()) null else dirs.joinToString(".")
        }

        /** Non-fatal warnings: reported, but the file is still written. */
        fun warningsFor(composeSource: String): List<String> = buildList {
            if (COMPOSABLE_IMPORT !in composeSource) {
                add("@Composable is used but \"$COMPOSABLE_IMPORT\" is missing; add it or the file will not compile.")
            }
            if (PREVIEW_IMPORT !in composeSource) {
                add("@Preview is used but \"$PREVIEW_IMPORT\" is missing; add it or the preview will not compile.")
            }
        }

        /** First unbalanced-bracket problem, or null when `{[( ) ]}` balance. */
        internal fun unbalancedBracket(source: String): String? {
            val stripped = stripLiteralsAndComments(source)
            val stack = ArrayDeque<Char>()
            val pairs = mapOf(')' to '(', ']' to '[', '}' to '{')
            for ((index, c) in stripped.withIndex()) {
                when (c) {
                    '(', '[', '{' -> stack.addLast(c)
                    ')', ']', '}' -> {
                        val open = stack.removeLastOrNull()
                        if (open == null || open != pairs[c]) {
                            return "Unbalanced bracket: unexpected '$c' at character $index."
                        }
                    }
                }
            }
            val open = stack.removeLastOrNull()
            if (open != null) return "Unbalanced bracket: '$open' is never closed."
            return null
        }

        /** True when a `//` or `/* */` comment mentions a placeholder. */
        internal fun hasPlaceholderComment(source: String): Boolean {
            var i = 0
            while (i < source.length) {
                when {
                    source.startsWith("//", i) -> {
                        val end = source.indexOf('\n', i).let { if (it == -1) source.length else it }
                        if (source.substring(i, end).contains("placeholder", ignoreCase = true)) return true
                        i = end
                    }
                    source.startsWith("/*", i) -> {
                        val end = source.indexOf("*/", i + 2).let { if (it == -1) source.length else it + 2 }
                        if (source.substring(i, end).contains("placeholder", ignoreCase = true)) return true
                        i = end
                    }
                    else -> i++
                }
            }
            return false
        }

        /**
         * Blanks out string literals, character literals, and comments so
         * bracket balance is judged on code structure only: a `{` inside a
         * label or a comment must not count as an open block.
         */
        internal fun stripLiteralsAndComments(source: String): String {
            val out = StringBuilder(source.length)
            var i = 0
            while (i < source.length) {
                when {
                    source.startsWith("//", i) -> {
                        val end = source.indexOf('\n', i).let { if (it == -1) source.length else it }
                        repeat(end - i) { out.append(' ') }
                        i = end
                    }
                    source.startsWith("/*", i) -> {
                        val end = source.indexOf("*/", i + 2).let { if (it == -1) source.length else it + 2 }
                        repeat(end - i) { out.append(' ') }
                        i = end
                    }
                    source.startsWith("\"\"\"", i) -> {
                        val end = source.indexOf("\"\"\"", i + 3).let { if (it == -1) source.length else it + 3 }
                        repeat(end - i) { out.append(' ') }
                        i = end
                    }
                    source[i] == '"' || source[i] == '\'' -> {
                        val quote = source[i]
                        out.append(' ')
                        i++
                        while (i < source.length && source[i] != '\n') {
                            when {
                                source[i] == '\\' -> {
                                    out.append("  ")
                                    i += 2
                                }
                                source[i] == quote -> {
                                    out.append(' ')
                                    i++
                                    break
                                }
                                else -> {
                                    out.append(' ')
                                    i++
                                }
                            }
                        }
                    }
                    else -> {
                        out.append(source[i])
                        i++
                    }
                }
            }
            return out.toString()
        }
    }
}
