package com.tiggy.bako.agent

import com.tiggy.bako.BuildConfig
import com.tiggy.bako.gui.GuiSafetyPolicy
import com.tiggy.bako.gui.GuiAutomationGate
import com.tiggy.bako.gui.UiScreenSnapshot
import com.tiggy.bako.gui.UiNodeSnapshot
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class V029RoadmapFeaturesTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun guiSafetyPolicyRedactsPasswordsAndFlagsSensitiveScreens() {
        assertEquals("[PASSWORD]", GuiSafetyPolicy.redactNodeText("s3cr3t!", isPassword = true))
        assertEquals("Submit", GuiSafetyPolicy.redactNodeText("  Submit  ", isPassword = false))

        assertNotNull(GuiSafetyPolicy.detectSensitiveScreen("com.eg.android.AlipayGphone", listOf("Home"), hasPasswordField = false))
        assertNotNull(GuiSafetyPolicy.detectSensitiveScreen("com.android.packageinstaller", listOf("App info"), hasPasswordField = false))
        assertNotNull(GuiSafetyPolicy.detectSensitiveScreen("com.example.shop", listOf("确认支付 ¥99.00"), hasPasswordField = false))
        assertNotNull(GuiSafetyPolicy.detectSensitiveScreen("com.example.login", listOf("Sign in"), hasPasswordField = true))
        assertNull(GuiSafetyPolicy.detectSensitiveScreen("com.example.notes", listOf("Grocery list", "Milk"), hasPasswordField = false))
    }

    @Test
    fun sensitiveSnapshotSerializationDropsEverythingExceptGenericBlock() {
        val node = UiNodeSnapshot(1, "example account label", "example account balance", "android.widget.TextView",
            "example:id/account", "[1,2][3,4]", 2, 3, true, false, false)
        val blocked = listOf(
            UiScreenSnapshot("com.example.bank", listOf(node)),
            UiScreenSnapshot("com.example.shopping", listOf(node), "warning with private details"),
            UiScreenSnapshot("com.example.login", listOf(node.copy(isPassword = true))),
            UiScreenSnapshot("com.example.web", listOf(node.copy(text = "Verification code")))
        )
        blocked.forEach { snapshot ->
            val json = JSONObject(snapshot.toCompactJson())
            assertTrue(json.getBoolean("blocked"))
            assertFalse(json.has("package"))
            assertEquals(0, json.getInt("node_count"))
            assertEquals(0, json.getJSONArray("nodes").length())
            assertEquals(GuiSafetyPolicy.SENSITIVE_SCREEN_BLOCKED, json.getString("sensitive_warning"))
            assertFalse(json.toString().contains("example account"))
        }
        val normal = JSONObject(UiScreenSnapshot("com.example.notes", listOf(node.copy(text = "Groceries"))).toCompactJson())
        assertEquals(1, normal.getInt("node_count"))
        assertEquals("Groceries", normal.getJSONArray("nodes").getJSONObject(0).getString("text"))
    }

    @Test
    fun emergencyGateStaysPausedAndInvalidatesOutstandingActionsAcrossResume() {
        val gate = GuiAutomationGate()
        assertTrue(gate.isPaused())
        assertNull(gate.activeEpoch())
        gate.resume()
        val initial = gate.activeEpoch()!!
        var dispatches = 0
        assertTrue(gate.dispatchIfAllowed(initial) { dispatches++; true })
        gate.stop()
        repeat(3) {
            assertNull(gate.activeEpoch())
            assertFalse(gate.dispatchIfAllowed(initial) { dispatches++; true })
        }
        gate.resume()
        assertFalse(gate.dispatchIfAllowed(initial) { dispatches++; true })
        assertTrue(gate.dispatchIfAllowed(gate.activeEpoch()!!) { dispatches++; true })
        assertEquals(2, dispatches)
    }

    @Test
    fun classifierBlocksSensitiveHintsBeforeOutputTruncation() {
        assertNotNull(GuiSafetyPolicy.detectSensitiveScreen("com.example.normal", listOf("x".repeat(200) + " Verification code"), false))
        assertNotNull(GuiSafetyPolicy.detectSensitiveScreen("com.example.normal", listOf("example:id/otp_code"), false))
        assertNotNull(GuiSafetyPolicy.detectSensitiveScreen("com.example.authenticator", emptyList(), false))
        assertNull(GuiSafetyPolicy.detectSensitiveScreen("com.example.shopping", listOf("Product list", "Add to cart"), false))
    }

    @Test
    fun codingAgentToolkitPlanSymbolsAndStaticChecksWorkDeterministically() {
        val ws = tempFolder.newFolder("proj")

        // Plan round-trip
        val emptyMsg = CodingAgentToolkit.updateOrReadPlan(ws, "read", null)
        assertTrue(emptyMsg.contains("尚未创建"))

        val steps = JSONArray()
            .put(JSONObject().put("title", "Read architecture").put("status", "done"))
            .put(JSONObject().put("title", "Implement parser").put("status", "in_progress"))
            .put(JSONObject().put("title", "Run tests").put("status", "pending"))
        val saved = CodingAgentToolkit.updateOrReadPlan(ws, "set", steps)
        assertTrue(saved.contains("[x] Read architecture"))
        assertTrue(saved.contains("[~] Implement parser"))
        assertTrue(saved.contains("[ ] Run tests"))

        val cleared = CodingAgentToolkit.updateOrReadPlan(ws, "clear", null)
        assertTrue(cleared.contains("已清空"))
        assertFalse(File(ws, ".bako_plan.json").exists())

        // Symbols extraction
        val ktFile = File(ws, "Demo.kt")
        ktFile.writeText(
            """
            package demo
            class Greeter {
                fun hello(name: String): String {
                    return "Hi, ${'$'}name"
                }
            }
            """.trimIndent(),
            Charsets.UTF_8
        )
        val symbols = CodingAgentToolkit.extractSymbols(ws, "Demo.kt")
        assertTrue(symbols.contains("class Greeter"))
        assertTrue(symbols.contains("fun hello"))
        assertTrue(CodingAgentToolkit.checkWorkspaceFile(ws, "Demo.kt").startsWith("[PASS]"))

        // Static checks catch broken JSON, unbalanced braces, and broken HTML
        File(ws, "bad.json").writeText("{ \"a\": 1, }", Charsets.UTF_8)
        assertTrue(CodingAgentToolkit.checkWorkspaceFile(ws, "bad.json").startsWith("[FAIL]"))

        File(ws, "good.json").writeText("{\"ok\":true,\"items\":[1,2]}", Charsets.UTF_8)
        assertTrue(CodingAgentToolkit.checkWorkspaceFile(ws, "good.json").startsWith("[PASS]"))

        File(ws, "broken.kt").writeText("fun oops() { val x = listOf(1, 2 }", Charsets.UTF_8)
        assertTrue(CodingAgentToolkit.checkWorkspaceFile(ws, "broken.kt").startsWith("[FAIL]"))

        File(ws, "page.html").writeText("<!doctype html><html><body><div><p>Hello</p><img src=\"a.png\"></div></body></html>", Charsets.UTF_8)
        assertTrue(CodingAgentToolkit.checkWorkspaceFile(ws, "page.html").startsWith("[PASS]"))

        File(ws, "broken.html").writeText("<html><body><div><span>Mismatch</div></body></html>", Charsets.UTF_8)
        assertTrue(CodingAgentToolkit.checkWorkspaceFile(ws, "broken.html").startsWith("[FAIL]"))

        // Path traversal is blocked
        assertTrue(CodingAgentToolkit.checkWorkspaceFile(ws, "../escape.kt").startsWith("路径非法"))
    }

    @Test
    fun remoteCodingBridgeEnforcesHttpsForPublicAndAllowsPrivateDevHosts() {
        assertEquals("https://coding.example.com/rpc", RemoteCodingBridge.validateEndpointUrl("https://coding.example.com/rpc"))
        assertEquals("http://127.0.0.1:8787/rpc", RemoteCodingBridge.validateEndpointUrl("http://127.0.0.1:8787/rpc"))
        assertEquals("http://192.168.1.42:8787/rpc", RemoteCodingBridge.validateEndpointUrl("http://192.168.1.42:8787/rpc"))
        assertEquals("http://100.80.12.3:8787/rpc", RemoteCodingBridge.validateEndpointUrl("http://100.80.12.3:8787/rpc"))
        assertEquals("http://devbox.tail1234.ts.net:8787/mcp", RemoteCodingBridge.validateEndpointUrl("http://devbox.tail1234.ts.net:8787/mcp"))

        val rejected = runCatching { RemoteCodingBridge.validateEndpointUrl("http://example.com/rpc") }.isFailure
        assertTrue("Public plaintext HTTP must be rejected", rejected)
    }

    @Test
    fun toolRouterAndFlavorGateRespectGuiAndCodingTools() {
        val allTools = OmniAgentTools.allToolSpecs(includeWorkspace = true, includeAppControl = true)
        val hasGuiInCatalog = allTools.any { it.name == "gui_inspect_screen" }
        assertEquals(BuildConfig.ENABLE_GUI_AUTOMATION, hasGuiInCatalog)

        val codingRouted = AgentToolRouter.selectToolsForTurn(
            allTools = allTools,
            isLocalBrain = true,
            userText = "帮我校验这个代码的语法并整理工作区计划",
            hasAttachedImage = false,
            stepIndex = 0
        ).map { it.name }.toSet()
        assertTrue("workspace_plan" in codingRouted)
        assertTrue("workspace_symbols" in codingRouted)
        assertTrue("workspace_check" in codingRouted)
        assertTrue("remote_coding_exec" in codingRouted)

        val guiRouted = AgentToolRouter.selectToolsForTurn(
            allTools = allTools,
            isLocalBrain = true,
            userText = "帮我读取屏幕并点击设置按钮",
            hasAttachedImage = false,
            stepIndex = 0
        ).map { it.name }.toSet()
        if (BuildConfig.ENABLE_GUI_AUTOMATION) {
            assertTrue("gui_inspect_screen" in guiRouted)
            assertTrue("gui_tap" in guiRouted)
            assertTrue(OmniAgentTools.requiresApproval("gui_inspect_screen"))
            assertTrue(OmniAgentTools.requiresApproval("gui_tap"))
            assertTrue(OmniAgentTools.requiresApproval("gui_input_text"))
            assertTrue(OmniAgentTools.requiresApproval("gui_navigate"))
        } else {
            assertFalse("gui_inspect_screen" in guiRouted)
        }
        assertTrue(OmniAgentTools.requiresApproval("remote_coding_exec"))
    }
}
