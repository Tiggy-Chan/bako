package com.tiggy.bako.agent

import com.tiggy.bako.api.ParsedToolSpec
import java.util.Locale

/**
 * Progressive tool disclosure router for compact on-device LLMs (e.g. Nanbeige4.3-3B).
 *
 * Injecting all 22+ full JSON schemas on every turn inflates prompt tokens and lowers tool
 * selection accuracy on 3B-4B models. This router keeps a lean core set always available and
 * dynamically adds domain groups matching the user's message, attachment, or prior tool traces,
 * while cloud brains receive the complete unfiltered catalog.
 */
object AgentToolRouter {
    private val CORE_ALWAYS = setOf(
        "list_local_capabilities",
        "generate_image",
        "synthesize_speech",
        "search_knowledge_base",
        "inspect_app_settings",
        "update_app_settings",
        "read_skill"
    )
    private val IMAGE_EDIT_TOOLS = setOf("upscale_image", "remove_background", "scan_document_ocr")
    private val WORKSPACE_TOOLS = setOf(
        "list_files", "read_file", "write_file", "edit_file", "grep_search", "delete_file",
        "workspace_plan", "workspace_symbols", "workspace_check", "remote_coding_exec"
    )
    private val GUI_TOOLS = setOf("gui_inspect_screen", "gui_tap", "gui_input_text", "gui_navigate")
    private val MODEL_MGMT_TOOLS = setOf("list_downloadable_models", "download_model")
    private val DIAGNOSTIC_TOOLS = setOf("prepare_diagnostics_report")

    val HEAVY_EVICTING_TOOLS: Set<String> = setOf(
        "generate_image",
        "upscale_image",
        "compose_music",
        "generate_video",
        "scan_document_ocr",
        "synthesize_speech",
        "transcribe_audio",
        "run_decision_analysis"
    )

    fun toolDisplayLabel(toolName: String): String = when (toolName) {
        "generate_image" -> "本地生图"
        "upscale_image" -> "4× 图像超分"
        "remove_background" -> "智能抠图"
        "synthesize_speech" -> "本地语音合成"
        "transcribe_audio" -> "离线语音转写"
        "scan_document_ocr" -> "文档 OCR 扫描"
        "compose_music" -> "本地音乐生成"
        "generate_video" -> "本地视频生成"
        "run_decision_analysis" -> "概率决策分析"
        "download_model" -> "后台模型下载"
        "prepare_diagnostics_report" -> "脱敏诊断打包"
        "workspace_plan" -> "编码任务计划"
        "workspace_symbols" -> "代码符号大纲"
        "workspace_check" -> "静态语法校验"
        "remote_coding_exec" -> "远程编码工作站"
        "gui_inspect_screen" -> "读取屏幕节点"
        "gui_tap" -> "点击屏幕元素"
        "gui_input_text" -> "界面文本输入"
        "gui_navigate" -> "系统导航/应用切换"
        else -> toolName
    }

    fun selectToolsForTurn(
        allTools: List<ParsedToolSpec>,
        isLocalBrain: Boolean,
        userText: String,
        hasAttachedImage: Boolean,
        stepIndex: Int,
        externalMcpNames: Set<String> = emptySet()
    ): List<ParsedToolSpec> {
        if (!isLocalBrain || stepIndex > 0 || allTools.size <= 10) return allTools
        val lower = userText.lowercase(Locale.ROOT)
        val wanted = LinkedHashSet<String>(CORE_ALWAYS)
        wanted.addAll(externalMcpNames)

        if (hasAttachedImage || containsAny(lower, "图", "照片", "扫描", "ocr", "表格", "公式", "放大", "超分", "清晰", "抠图", "去背景", "透明", "upscale", "cutout", "background", "scan", "receipt", "pdf")) {
            wanted.addAll(IMAGE_EDIT_TOOLS)
        }
        if (containsAny(lower, "音频", "录音", "转写", "字幕", "听写", "transcribe", "asr", "audio", ".wav", ".mp3", ".m4a")) {
            wanted += "transcribe_audio"
        }
        if (containsAny(lower, "音乐", "作曲", "写歌", "歌曲", "旋律", "配乐", "bgm", "music", "song", "compose", "yue", "ace-step")) {
            wanted += "compose_music"
        }
        if (containsAny(lower, "视频", "短片", "动画", "图生视频", "video", "wan2", "clip")) {
            wanted += "generate_video"
        }
        if (containsAny(lower, "概率", "决策", "判断", "评估", "风险", "胜率", "decision", "probability", "elephant")) {
            wanted += "run_decision_analysis"
        }
        if (containsAny(lower, "文件", "代码", "工作区", "项目", "脚本", "网页", "html", "svg", "css", "json", "markdown", "读取", "写入", "修改", "编辑", "搜索", "删除", "计划", "符号", "大纲", "语法", "校验", "codex", "dsh", "pi", "远程编码", "工作站", "file", "code", "workspace", "write", "edit", "grep", "plan", "symbol", "check")) {
            wanted.addAll(WORKSPACE_TOOLS)
        }
        if (containsAny(lower, "点击", "打开应用", "屏幕", "手机", "滑动", "返回", "无障碍", "桌面", "帮我点", "帮我开", "gui", "tap", "click", "scroll", "open app", "screen")) {
            wanted.addAll(GUI_TOOLS)
        }
        if (containsAny(lower, "下载", "模型", "安装", "推荐", "有哪些模型", "download", "model", "install")) {
            wanted.addAll(MODEL_MGMT_TOOLS)
        }
        if (containsAny(lower, "报错", "错误", "崩溃", "闪退", "日志", "诊断", "排障", "反馈", "bug", "crash", "error", "log", "diagnostics", "permission denied", "devicelost")) {
            wanted.addAll(DIAGNOSTIC_TOOLS)
        }
        return allTools.filter { it.name in wanted }
    }

    private fun containsAny(text: String, vararg keywords: String): Boolean = keywords.any { text.contains(it) }
}
