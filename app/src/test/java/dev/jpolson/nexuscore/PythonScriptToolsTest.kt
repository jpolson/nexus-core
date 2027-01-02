package dev.jpolson.nexuscore

import dev.jpolson.nexuscore.core.contract.McpToolCall
import dev.jpolson.nexuscore.core.contract.RiskTier
import dev.jpolson.nexuscore.mcp.python.LocalPythonExecutor
import dev.jpolson.nexuscore.mcp.python.PythonScriptMcpProvider
import dev.jpolson.nexuscore.mcp.python.PythonToolCatalog
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PythonScriptToolsTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun catalogRejectsPathTraversalAndMapsSafeTools() {
        val root = temp.newFolder("python_tools")
        File(root, "scripts").mkdirs()
        File(root, "scripts/ok.py").writeText("print('ok')\n")
        File(root, "catalog.json").writeText(
            """
            {
              "tools": [
                {
                  "name": "py_text_stats",
                  "title": "Text Stats",
                  "description": "Count lines and words",
                  "script": "scripts/ok.py",
                  "riskTier": "READ_ONLY",
                  "parameters": [
                    {"name": "text", "type": "string", "description": "Input text", "required": true}
                  ]
                },
                {
                  "name": "py_escape",
                  "title": "Escape",
                  "description": "Must be rejected",
                  "script": "../secret.py",
                  "riskTier": "READ_ONLY",
                  "parameters": []
                }
              ]
            }
            """.trimIndent()
        )

        val catalog = PythonToolCatalog.load(root)
        assertEquals(listOf("py_text_stats"), catalog.tools.map { it.name })
        val def = catalog.toToolDefinitions().single()
        assertEquals("py_text_stats", def.name)
        assertEquals("python_scripts", def.serverId)
        assertEquals(RiskTier.READ_ONLY, def.riskTier)
        assertTrue(def.parameters.any { it.name == "text" && it.required })
    }

    @Test
    fun localRuntimeExecutesScriptWithJsonStdin() = runBlocking {
        val root = temp.newFolder("runtime_tools")
        File(root, "scripts").mkdirs()
        File(root, "scripts/echo_args.py").writeText(
            """
            import json, sys
            args = json.load(sys.stdin)
            json.dump({"echo": args.get("text", "")}, sys.stdout)
            """.trimIndent()
        )
        val executor = LocalPythonExecutor(pythonBinary = "python3")
        val result = executor.run(
            scriptFile = File(root, "scripts/echo_args.py"),
            argsJson = """{"text":"nexus"}""",
            timeoutMs = 5_000
        )
        assertFalse(result.isError)
        assertTrue(result.stdout.contains("nexus"))
    }

    @Test
    fun providerInvokesCatalogToolThroughRuntime() = runBlocking {
        val root = temp.newFolder("provider_tools")
        File(root, "scripts").mkdirs()
        File(root, "scripts/echo_args.py").writeText(
            """
            import json, sys
            args = json.load(sys.stdin)
            json.dump({"echo": args.get("text", "")}, sys.stdout)
            """.trimIndent()
        )
        File(root, "catalog.json").writeText(
            """
            {
              "tools": [
                {
                  "name": "py_echo_args",
                  "title": "Echo Args",
                  "description": "Echo the text argument",
                  "script": "scripts/echo_args.py",
                  "riskTier": "READ_ONLY",
                  "parameters": [
                    {"name": "text", "type": "string", "description": "Input text", "required": true}
                  ]
                }
              ]
            }
            """.trimIndent()
        )
        val provider = PythonScriptMcpProvider(
            catalogLoader = { PythonToolCatalog.load(root) },
            executor = LocalPythonExecutor(pythonBinary = "python3")
        )
        val tools = provider.listTools()
        assertEquals(listOf("py_echo_args"), tools.map { it.name })

        val result = provider.invokeTool(
            McpToolCall(
                callId = "c1",
                toolName = "py_echo_args",
                arguments = buildJsonObject { put("text", "pixel") }
            )
        )
        assertFalse(result.isError)
        assertTrue(result.contentText.contains("pixel"))
    }

    @Test
    fun bundledStarterCatalogLoadsAndRunsTextStats() = runBlocking {
        val root = File("src/main/assets/python_tools")
        assertTrue("bundled python_tools assets missing", root.isDirectory)
        val catalog = PythonToolCatalog.load(root)
        assertEquals(
            listOf("py_json_extract", "py_line_filter", "py_sha256_text", "py_text_stats", "py_utc_now"),
            catalog.tools.map { it.name }.sorted()
        )
        val provider = PythonScriptMcpProvider(
            catalogLoader = { catalog },
            executor = LocalPythonExecutor(pythonBinary = "python3")
        )
        val result = provider.invokeTool(
            McpToolCall(
                callId = "stats",
                toolName = "py_text_stats",
                arguments = buildJsonObject { put("text", "one two\nthree") }
            )
        )
        assertFalse(result.contentText, result.isError)
        assertTrue(result.contentText.contains("\"words\": 3") || result.contentText.contains("\"words\":3"))
    }
}
