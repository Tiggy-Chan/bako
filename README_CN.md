<p align="center">
  <img src="site/bako.run/assets/bako-chan/bako-logo-winter.webp" width="120" height="120" alt="Bako 酱冬装头像" />
</p>

<h1 align="center">Bako</h1>

<p align="center">
  <strong>Agent-First · 八大全模态，装进一个本地 AI 盒子。全端本地离线，零云端依赖。</strong><br />
  运行在 Android 手机端（<code>arm64-v8a</code>）的 <strong>Agent-First 全模态本地 AI 工作台</strong> —— 以端侧自主 Agent 为核心，自然语言统一编排对话、代码、决策、图像与精修、音乐、视频、语音（TTS）、转写（ASR）、文档扫描（OCR）、离线语音通话与官方伙伴 <strong>Bako 酱</strong>。
</p>

<p align="center">
  <a href="https://github.com/Tiggy-Chan/bako/releases"><img src="https://img.shields.io/badge/release-v0.2.10-3A6FE0?style=flat-square" alt="Releases" /></a>
  <img src="https://img.shields.io/badge/核心范式-Agent--First%20全模态-2E64DC?style=flat-square" alt="Agent-First 全模态" />
  <a href="https://bako.run"><img src="https://img.shields.io/badge/官网-bako.run-111318?style=flat-square" alt="Bako 官网" /></a>
  <a href="https://logs.bako.run"><img src="https://img.shields.io/badge/公开日志与许愿墙-logs.bako.run-2E7D32?style=flat-square" alt="公开日志与许愿墙" /></a>
  <img src="https://img.shields.io/badge/Android-9%2B%20(arm64--v8a)-1F2328?style=flat-square" alt="Android 9+ arm64-v8a" />
  <img src="https://img.shields.io/badge/推理方式-100%25%20手机本地-2E7D32?style=flat-square" alt="100% 手机本地" />
  <img src="https://img.shields.io/badge/界面语言-14%20种-5B6678?style=flat-square" alt="14 种语言" />
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-PolyForm--Noncommercial--1.0.0-3A6FE0?style=flat-square" alt="PolyForm Noncommercial 1.0.0 许可" /></a>
</p>

<p align="center">
  <a href="README.md">English</a> · <a href="README_CN.md"><strong>简体中文</strong></a> · <a href="https://bako.run">官方网站</a> · <a href="https://logs.bako.run">公开日志与许愿墙</a> · <a href="https://github.com/Tiggy-Chan/bako/releases">下载安装包</a>
</p>

<p align="center">
  <img src="docs/assets/showcase/hero-zh.png" width="100%" alt="Bako — Agent-First 全模态本地 AI 实机运行界面" />
</p>

**Bako**（原 Omni Pocket）是一款面向 Android 的 **Agent-First 全模态端侧 AI 工作台**。不同于把不同模型割裂在独立页面里的传统工具，Bako 以 **端侧自主 Agent** 作为统一中枢：用一句自然语言即可自主规划并串联本机全部 **8 大原生 AI 模态**（流式对话与离线语音通话、校准概率决策、生图与 4× 超分/发丝抠图、无时长上限音乐创作、Wan2.2 视频生成、热驻留流式语音 TTS、离线转写 ASR 与文档 OCR），同时支持沙盒代码读写与离线 HTML/SVG 实时渲染、应用自控与模型管理、标准 **Streamable HTTP MCP 服务端（`POST /mcp`）**、**手机间零配置 NFC/mDNS 算力互联**，以及官方伙伴 **Bako 酱** 全程陪伴。每一段推理、每一幅画作、每一首 48 kHz 乐曲与每一帧视频都直接在你的手机芯片上完成 —— **无需云端账号、不设人为软件上限，下载权重后开飞行模式即可全程使用**。

---

## 官方伙伴 · Bako 酱与伙伴生态

<table>
  <tr>
    <td align="center" width="32%">
      <img src="app/src/main/assets/pets/bako-chan/portrait.webp" width="210" alt="Bako 酱官方立绘" /><br />
      <strong>Bako 酱（Bako-chan）</strong><br />
      <sub>Bako 官方伙伴 · 全渠道内置</sub>
    </td>
    <td valign="top" width="68%">
      <p><strong>Bako 酱</strong> 是 Bako 的原创口袋终端伙伴，全渠道（<code>community</code> 社区版与 <code>playStore</code> 商店版）原生内置全身立绘与 6 态 Q 版动态精灵，实时呼应你的思考、工具调用、内联审批、任务完成与小憩状态：</p>
      <p align="center">
        <img src="app/src/main/assets/pets/bako-chan/idle.webp" width="15%" alt="待机" />
        <img src="app/src/main/assets/pets/bako-chan/thinking.webp" width="15%" alt="思考" />
        <img src="app/src/main/assets/pets/bako-chan/working.webp" width="15%" alt="执行中" />
        <img src="app/src/main/assets/pets/bako-chan/happy.webp" width="15%" alt="开心" />
        <img src="app/src/main/assets/pets/bako-chan/approval.webp" width="15%" alt="等待审批" />
        <img src="app/src/main/assets/pets/bako-chan/sleepy.webp" width="15%" alt="小憩" />
      </p>
      <ul>
        <li><strong>Bako</strong>：独立互动陪伴空间，支持立绘轻触互动、本地好感度成长、可编辑本机记忆、道具互动与可选自动本地 TTS 语音播报。</li>
        <li><strong>应用内角色伙伴 + 可选桌面悬浮伙伴 + 桌面小组件</strong>：后台跑 Wan2.2 视频 / YuE2 作曲 / Agent 时贴边实时反馈，支持径向快捷菜单、离线快速语音提问与内联工具审批。</li>
        <li><strong>开放角色包体系</strong>：支持导入 <code>.zip</code> 自定义角色包或用本机生图自制角色；<code>community</code> 社区版额外内置社区非商 AI 角色包（完整保留画师署名），<code>playStore</code> 版严格仅包含官方 Bako 酱以符合商店合规要求。</li>
      </ul>
    </td>
  </tr>
</table>

### Bako 酱原初生成提示词

以下为官方伙伴 **Bako 酱** 诞生时的完整原初提示词（已内置于生图空态页与新对话「帮我画一张图」快捷入口，欢迎直接用于本机生图测试与二创）：

<details open>
<summary><strong>Prompt 1：Bako 酱全身立绘 &amp; Prompt 2：Q 版 6 态动作精灵表（3×2）</strong></summary>

#### Prompt 1：Bako 酱全身立绘
```text
Full-body anime character design sheet of "Bako-chan", a personified mascot girl for an offline on-device AI studio named Bako (meaning "box" in Japanese). Clean modern Japanese anime cel-shading with crisp fine dark-blue lineart on a pure solid white background (#FFFFFF), matching the clean editorial style of contemporary AI-girl character illustrations.

Visual motifs derived directly from a frosted-glass pocket holding a luminous sapphire orb:
- Hair & Face: Soft silver-white to pale ice-blue shoulder-length bob hair with subtle translucent highlights, gentle intelligent expression, clear sapphire-blue eyes (#366ADE) with crisp white catchlights, wearing two tiny translucent frosted-glass cube hairpins on her left temple.
- Outfit: Minimalist Apple/iOS-inspired quiet high-fashion tech-academic outfit — a tailored frost-white short coat (#F5F7FC) over a pale slate-blue pleated dress (#E2EAF8), clean silver trim, white thigh-high socks, and sleek frost-white Mary Jane shoes. On the front of her coat/apron is a semi-transparent frosted-glass rounded pocket with a softly glowing sapphire-blue core orb (#4880F5) floating gently inside it.
- Prop & Pose: Standing front-facing three-quarter pose, holding a tiny sleek translucent frosted-glass box with a glowing sapphire-blue orb nestled inside near her chest.
- Strict constraints: Quiet, restrained, refined aesthetic; NO neon purple/green/pink glow, NO busy cyberpunk clutter, NO text, NO watermark, pure white background (#FFFFFF).
```

#### Prompt 2：Bako 酱 Q 版 6 态动作精灵表（3×2）
```text
Chibi (2.5-head proportion) companion sprite sheet of "Bako-chan" (silver-white to ice-blue bob hair, two tiny frosted-glass cube hairpins, sapphire-blue eyes, frost-white minimalist coat with a translucent glass pocket holding a tiny glowing blue orb).

Layout: Clean 3x2 grid (6 evenly spaced poses, no overlapping, no grid borders, pure solid white background #FFFFFF) in crisp cel-shaded anime chibi style with clean outlines:
1. Idle: standing peacefully hugging a tiny frosted-glass box with a glowing blue orb, gentle smile.
2. Thinking: tilting head with one finger on chin, small translucent blue orb hovering above her head.
3. Working: focused expression typing on a tiny floating translucent glass tablet.
4. Happy: cheerful wink with both hands raised slightly, tiny blue sparkle inside her glass box.
5. Surprised / Approval Needed: wide curious eyes holding up a tiny polite frosted-glass check card.
6. Sleepy: sitting curled gently beside her frosted-glass box with closed peaceful eyes.

Consistent character proportions and colors (#F5F7FC, #E2EAF8, #366ADE) across all 6 poses. No text, no watermarks.
```

</details>

---

## v0.2.10 及近期核心进展

- **冬日圣诞套装、主题同步快启开屏与对话界面精修**：新增三套官方冬日/圣诞套装（默认红圣诞 `bako-christmas-santa`，含 `elf` 与 `snow`），配套更新红圣诞大头照图标与关于页头像；去 Logo 化清理侧边栏与空白对话背景立绘；重构冷启动将 9 个 ViewModel 与原生库加载延后至首帧 `BakoLaunchSplash` 之后（实机冷启动提速超 2 倍），并同步 Android 12+ `UiModeManager.setApplicationNightMode` 消除深浅主题错配闪烁；右下角小 Bako 酱默认 `160%`、左上角模型卡贴合文字（`12.5sp`）、空对话居中展示 GitHub Star 与 4 个快捷词、微缩对话与 Markdown 字号（`14.5sp`）并修复表格底色铺满。
- **社区版 GUI 自动化与 Coding Agent 工具集**：上线社区版可选无障碍 GUI 自动化（仅本机模型、逐次确认读屏/操作、敏感页面阻断与保持急停状态，`playStore` 物理隔离）；接入 L1 工作区 Coding Agent 工具集与 L3 远端编程桥接。
- **流式 TTS 解耦优化、LFM3-Audio 离线 TTS 与默认语音选择**：解耦 `StreamingPcmPlayer` 并增加自适应预缓冲以改善 `Ming-3.0-tts` 朗读卡顿；新增 `LFM3-Audio 2B` 离线 TTS 支持、设置页默认语音模型选择与删模型自动回退，并在首次 PCM 写入前播放异常时回退到已生成 WAV，避免部分播放后重复朗读。
- **统一下载队列、实时性能遥测与稳定性加固**：全部内置模型下载收归 `ModelDownloadManager` 队列弹窗；硬件探测移出主线程；上线实时性能遥测胶囊；合入无损 `PUP_T2` 内核、4× Hexagon 会话、Muse Glimmer 适配、ARMv8.0 `libomni_decision.so` 懒加载、`MINIMAX_H3_VIDEO_VAE` 默认 `fp16`、`TtsStreamCallback` R8 保活与 `ServiceCompat.startForeground` 前台服务规范修复。
- **关于页官方 QQ 交流群**：支持一键打开入群链接、复制群号及查看官方二维码。
- **官网（[`bako.run`](https://bako.run)）与透明公示台（[`logs.bako.run`](https://logs.bako.run)）冬日换装**：精简双语首页并前置问题追踪与许愿墙、拓展日志检索字段，全站同步冬日雪装 Bako 酱插画与冬装大头照 Logo。

### 核心平台架构（v0.2.6+）

<table>
  <tr>
    <td align="center" width="22%">
      <img src="docs/assets/showcase/demo-v026-tour-zh.gif" width="100%" alt="Bako v0.2.6 动态交互演示" /><br />
      <strong>v0.2.6 动态实录</strong><br />
      <sub>Bako · 互联 · 本机 API</sub>
    </td>
    <td align="center" width="19.5%">
      <img src="docs/assets/showcase/ui-companion-room-zh.png" width="100%" alt="Bako：Bako 酱全身立绘与互动" /><br />
      <strong>Bako</strong><br />
      <sub>Bako 酱 · 好感度 · 本机记忆</sub>
    </td>
    <td align="center" width="19.5%">
      <img src="docs/assets/showcase/ui-pet-switcher-zh.png" width="100%" alt="角色切换器与社区角色包" /><br />
      <strong>角色切换器</strong><br />
      <sub>Bako 酱 · 社区角色 · 自制包</sub>
    </td>
    <td align="center" width="19.5%">
      <img src="docs/assets/showcase/ui-local-api-mcp-zh.png" width="100%" alt="本机 API、MCP 接入与扫码配对二维码" /><br />
      <strong>本机 API &amp; MCP</strong><br />
      <sub>配对二维码 · <code>POST /mcp</code></sub>
    </td>
    <td align="center" width="19.5%">
      <img src="docs/assets/showcase/ui-agent-workbench-zh.png" width="100%" alt="Omni Agent 多模态编排与 17 项本地工具" /><br />
      <strong>Agent 工作台</strong><br />
      <sub>17 项本地工具 · 离线/外脑</sub>
    </td>
  </tr>
</table>

<p align="center">
  <img src="docs/assets/showcase/ui-peer-connect-zh.png" width="22%" alt="远端运行设备切换器：mDNS 发现与 NFC 碰一碰/扫码配对" />
  <br />
  <sub><strong>零配置远端算力互联</strong> — 局域网 mDNS 自动发现、NFC 碰一碰与扫码一键切换「本机 / 远端设备」</sub>
</p>

- **标准 Streamable HTTP MCP 服务端（`POST /mcp`）与统一本机 API**：复用统一工具注册表对外暴露全部 8 种本地模态与沙盒工作区代码工具（并存 OpenAI `/v1/*` 与 Anthropic `/v1/messages` SSE），内置一行接入配置示例与 [`docs/skills/bako-local-multimodal/SKILL.md`](docs/skills/bako-local-multimodal/SKILL.md)，支持 `Origin` 跨站 CSRF 防护与可撤销对端 Token。
- **零 PRoot 的 Agent-First 代码与多模态工作台**：内置沙盒工作区文件工具（`list_files`、`read_file`、`write_file`、`edit_file`、`grep_search`、`delete_file`）、删文件/高耗时模态内联审批卡、紧凑 Diff 卡片、离线 HTML/SVG/JS WebView 沙盒预览、`SKILL.md` 加载器、轻量化外部 HTTP MCP 客户端，以及支持流式思考与多轮 `tool_result` 的外部大脑（Anthropic / OpenAI 兼容 / Gemini）与一键离线切回本地 `Qwen4-35B-A3B`（1M 原生上下文）/ `Inkling-2-Mini`。
- **Bako 远端设备零配置算力互联**：另一台零模型手机无需手输 IP/端口/Key，可通过 **mDNS 局域网自动发现**、**NFC 碰一碰（HCE Type 4 NDEF）** 或 **扫码 / `bako://connect` 口令** 一键直连主机 Bako，无缝使用主机全部 8 种模态，并支持顶部/侧栏「运行设备：本机 / 远端」切换与随时撤销授权。
- **神经离线语音通话与移动端体验升级**：离线语音通话升级 **Silero VAD v6.2 + Smart-Turn v3.2** 智能语义断句防抢话；新增生成中指令插队排队（Steering/Queue）、小米澎湃 OS 焦点通知、平板双栏布局、分享卡生成与脱敏诊断 ZIP 导出。
- **双渠道构建与跨平台内核骨架**：正式拆分 `community` 与 `playStore` 双渠道，抽离共享 C++17 [`runtime/core/`](runtime/core/) 核心，新增 macOS Metal [`desktop/`](desktop/) 桌面 MVP 与 [`ios/`](ios/) SwiftUI 骨架，详见 [`docs/architecture.md`](docs/architecture.md)。
- **核心热路径提速、形式化证明与安全加固**：C++ N-gram 推测起草加速高达 **227×**（零拷贝 `PromptNgramIndex`）、本地知识库词法检索提速 **116×**（精确双层索引）、新增 **27/27** 项 Z3 SMT 机器核验不变量证明（[`docs/formal-invariants.md`](docs/formal-invariants.md)）与覆盖全部 38 个历史修复提交的性质测试（[`docs/bug-property-ledger.md`](docs/bug-property-ledger.md)），并彻底根治骁龙 8 Gen 3 HTP 单会话 KV IOVA 溢出问题。

---

## 真实手机端实跑演示

下方所有动图、界面截图、图片与视频作品均在零售 Android 手机（`arm64-v8a`，Snapdragon 8 Gen 3，24 GB 内存）上通过 Bako **100% 本机离线运行**实时录制与直出。

<table>
  <tr>
    <td align="center" width="25%">
      <img src="docs/assets/showcase/demo-chat-zh.gif" width="100%" alt="手机本地流式对话与深度思考实录" /><br />
      <strong>本地流式对话</strong><br />
      <sub><code>Qwen3-0.6B GGUF</code> · 折叠 <code>&lt;think&gt;</code> · ~29.5 tok/s</sub>
    </td>
    <td align="center" width="25%">
      <img src="docs/assets/showcase/output-qwen-image.jpg" width="100%" alt="手机本地 Qwen-Image 2.1 真实直出画作" /><br />
      <strong>手机本机生图直出</strong><br />
      <sub><code>Qwen-Image 2.1</code> · 512×512 OpenCL 本地渲染</sub>
    </td>
    <td align="center" width="25%">
      <img src="docs/assets/showcase/demo-video-wan22.gif" width="100%" alt="手机本地 Wan2.2-TI2V-5B 真实生成日落海浪视频" /><br />
      <strong>手机本机视频生成</strong><br />
      <sub><code>Wan2.2-TI2V-5B</code> · 480×832 · 25 帧实机渲染</sub>
    </td>
    <td align="center" width="25%">
      <img src="docs/assets/showcase/demo-hub-zh.gif" width="100%" alt="模型中心与 Artificial Analysis 实时排行榜演示" /><br />
      <strong>模型中心与实时榜单</strong><br />
      <sub>直连 Artificial Analysis · 国内镜像一键拉取</sub>
    </td>
  </tr>
</table>

---

## 八大本地模态与推理引擎

| 模态 | 内置与社区模型生态 | 本机推理引擎与加速 | 核心能力 |
| :--- | :--- | :--- | :--- |
| **对话与语音通话** | 内置 **Nanbeige4.3-3B**（Hexagon NPU 默认）、**Qwen4-35B-A3B**（1M 上下文 + 识图 + HTP）、`Inkling-2-Mini`（MoE · 识图）、**LFM3-Audio 2B**（原生 S2S）+ 任意单文件 **GGUF**（`Qwen3.5`、`Qwen3-VL`、`MiniCPM5`、`Gemma 4`、`Qwen3`、`Llama 3`、`DeepSeek-R1`）及 **`mmproj`**、社区 MNN 包与 GGUF 嵌入模型 | `libMNN.so` + `llama.cpp`（`mtmd` 识图 + **Arm KleidiAI** + 4× Hexagon NPU / Vulkan / OpenCL）+ `libyue2_jni.so`（`audio.cpp`）+ `Silero VAD v6.2` / `Smart-Turn v3.2` | 流式输出、`<think>` 折叠、**Agent-First 代码与多模态工作台**（沙盒文件工具 + 离线 HTML/SVG 预览 + MCP 客户端 + 统一云端/本地切换）、**离线语音通话**、**本地知识库 RAG**、Markdown / PDF / 分享卡导出 |
| **决策** | 内置 [`baselabs/elephant-1`](https://huggingface.co/baselabs/elephant-1) 9B（`Q4_K_M`）+ 社区 **OneJev 1.6（0.8B / 4B / 9B）** 与 **Elephant-1** 单文件 GGUF（`qev-labels-v2`） | `llama.cpp` + Arm KleidiAI（块双向全注意力、ARMv8.2 dotprod+fp16、可调 CPU 线程） | 单次前向输出 **选择（Choice）**、**判断（Yes/No）**、**评分（Score）** 的校准概率分布与置信度，支持 Markdown / PDF 导出 |
| **图像与精修** | **Qwen-Image 2.1**、**MOSS-Image SFT**、**Real-ESRGAN 4×**（17 MB）、**BiRefNet-lite**（109 MB · MIT），以及社区 **FLUX.3/2-Klein**、**ERNIE-Image-Turbo**、**Z-Image-Turbo**、**SD 1.5 / SDXL** | MNN + 统一 16KB 页对齐 `libsd_jni.so`（`stable-diffusion.cpp` OpenCL + `--mmap` + 磁盘流式 + ESRGAN 超分）+ 16KB 页对齐 `onnxruntime-android` | 文生图、图生图与参考图编辑、**4× 超分放大**、**离线发丝级智能抠图（透明 PNG）**、**局部涂抹重绘（Inpaint Mask）**、**线稿控制（ControlNet Canny）**、多区域布局 |
| **音乐** | 内置 **YuE2-3B** + 可下载 **ACE-Step 1.5 Turbo/Base**、**HeartMuLa 3B**、**Stable Audio 3 Small/Medium** GGUF | 统一 16KB 页对齐 `libyue2_jni.so`（[audio.cpp](https://github.com/0xShug0/audio.cpp)，`armv8.2-a+dotprod` CPU + **Vulkan GPU**，独立 `:engine` 进程运行） | 48 kHz 立体声 WAV 合成，支持人声/纯音乐/音效，**不设人为软件时长上限**，旋律思考链同步输出可读 **ABC 乐谱** 并支持一键导出 **`.abc` 与标准 MIDI（`.mid`）** 进 DAW 二次编曲，支持原生 `MediaCodec` 导出 `.m4a` |
| **视频** | 内置 **Wan2.2-TI2V-5B-Turbo** + 社区 **MiniMax-H3（pi-H3 2/4 步音画同步）**、**Wan2.2-5B**、**Wan2.1-1.3B** GGUF DiT 权重 | 统一 16KB 页对齐 `libsd_jni.so`（`SD_WEBM=ON`、`pi-Flow` 调度器、**全架构 `--mmap` + 磁盘流式加载** 与 12GB/16GB 内存预算自适应、`diffusion=GPUOpenCL, te=CPU, vae=CPU`，独立 `:engine` 进程） | 文生视频与首帧/参考图生视频（`FL2VA` / `Ref2VA`）、原生 24 fps 音画同步 WebM、原生 `MediaCodec` 转 `.mp4`（H.264/AAC）分享、VAE 分块解码 |
| **语音（TTS）** | 内置 **Ming-3.0-tts 0.5B**（MIT，44.1 kHz，Q8_0 1.62 GB）+ 可下载 **MOSS-TTS-Nano 100M**（184 MB）、**Breeze TTS 2**、**VoxCPM2**、**Qwen3-TTS 12Hz** 与 **Phonon 31M（英文 81 MB）** 单文件 GGUF | 统一 16KB 页对齐 `libyue2_jni.so`（[audio.cpp](https://github.com/0xShug0/audio.cpp)，`armv8.2-a+dotprod` CPU + **Vulkan GPU**，独立 `:engine` 进程，零 `espeak-ng`/Python 依赖） | 全端离线语音合成、**零样本声音克隆**（自动通过 `MediaCodec` 解码 WAV/MP3/M4A 参考音）、**自然语言捏声音（Voice Design）**、14 种副语言标签、情绪/语速/粤语/川渝话控制、**对话页一键本地朗读**，支持 `.wav` / `.m4a` 导出分享 |
| **转写（ASR）** | 内置 **SenseVoice-Small**（Apache-2.0 · 242 MB · 23 语种）+ 可下载 **Qwen3-ASR 0.6B/1.7B**、**MOSS-Transcribe-Diarize**（说话人分离+时间戳）、**Parakeet-TDT 0.6B v3**、**Nemotron 3.5 ASR** 与 **Fun-ASR-Nano** GGUF | 统一 16KB 页对齐 `libyue2_jni.so`（`audio.cpp`，CPU NEON + Vulkan GPU，独立 `:engine` 进程）+ 原生 `AudioRecord` 与 `MediaCodec` 音视频解码 | 离线实时录音转文字、音视频导入生成 **SRT 字幕**、说话人分离分段、**一键交由本地对话模型整理会议纪要**、支持 `.txt` / `.srt` / `.md` 导出 |
| **扫描（OCR）** | 内置 **PaddleOCR-VL 1.5**（0.9B · Q8_0 + FP16 · 1.28 GB · Apache-2.0 · 109 语种）+ 可下载 **PaddleOCR-VL 1.8**、**DeepSeek-OCR-2** 或复用任意已装 `mmproj` 识图模型 | 零新增引擎，直接复用仓内 `llama.cpp`（`mtmd` 视觉投影 + Vulkan GPU / CPU 自动降级）+ Android 原生 `PdfRenderer` | 离线拍照扫描、图片与 **PDF 页面解析**，本机直出干净 **Markdown、复杂表格、LaTeX 公式与图表**，支持**一键发往对话追问**与**一键存入本地知识库（RAG）** |

---

## 界面体验与开放生态

<p align="center">
  <img src="docs/assets/showcase/ui-decision-zh.png" width="19%" alt="决策工作区：Elephant-1 9B 校准概率分布" />
  <img src="docs/assets/showcase/ui-music-score-zh.png" width="19%" alt="音乐工作区：YuE2-3B 生成歌曲与 ABC 乐谱" />
  <img src="docs/assets/showcase/ui-leaderboard-zh.png" width="19%" alt="能力参考：Artificial Analysis 全模态实时榜单" />
  <img src="docs/assets/showcase/ui-discover-zh.png" width="19%" alt="发现模型：OneJev 1.6 与 Elephant-1 决策模型" />
  <img src="docs/assets/showcase/ui-dark-zh.png" width="19%" alt="深色主题下的本地对话界面" />
</p>

- **全模态实时能力榜单（`能力参考`）**：直接拉取并展示 [Artificial Analysis](https://artificialanalysis.ai/) 9 大赛道公开排行榜（`开源 LLM`、`Decision Index v2.1`、`图像 T2I` 与 `图像编辑`、`视频 T2V`、`音乐人声与纯音乐`、`语音 TTS 同音色克隆与原生音色`、`端到端语音通话 S2S`、`语音转写 STT AA-WER`），同时接入 [Jev Decision Index](https://huggingface.co/spaces/multimodalart/jev-decision-index) 与 [Hugging Face Open LLM Leaderboard (≤10B)](https://huggingface.co/spaces/open-llm-leaderboard/open_llm_leaderboard)；清晰标注原始数据来源与原文链接，支持本地磁盘缓存、离线端侧精选降级、按当前手机内存实时评估流畅度，并可一键跳转到 Hugging Face 搜索下载。
- **Hugging Face 与国内镜像无缝切换**：在 **模型 → 切换源** 或 **设置 → 模型下载镜像** 中一键切换 `Hugging Face (https://huggingface.co)`、`HF-Mirror 国内镜像 (https://hf-mirror.com)`（中国大陆语言环境默认启用）或自定义 HTTPS 镜像，支持填写受限仓库 Access Token 与延迟测速。数 GB 权重通过 `ModelDownloadService` 前台服务后台稳定下载，支持断点续传、严格 `Content-Range` 校验与 SHA-256 / LFS OID 完整性校验。
- **自定义共享模型目录、零复制外部挂载与原生导出分享**：默认免权限使用应用私有目录，也可在 **模型 → 存储目录** 或 **设置 → 模型存储与共享目录** 切换至 `/sdcard/Download/Bako/models` 或自定义文件夹（卸载不丢失，自动兼容读取旧版 `Download/OmniPocket/models`），并支持**零复制扫描挂载**其他本地 AI 应用（如 IRIDIS / Nightmare / Local Dream）的共享目录（自动配对同目录 `mmproj*.gguf`，移除不删源文件）；同时保留 SAF 零权限导入、本地 RAG、文档摘要，以及原生 `MediaCodec` / `PdfDocument` / MIDI 导出（`.mp4`、`.m4a`、`.abc`、`.mid`、Markdown、PDF）。
- **合规 16KB 原生架构、双渠道构建与 Android 16 实时胶囊**：全部推理引擎封装为 16KB ELF 页对齐原生 JNI 动态库，无任何命令行子进程调用，隔离运行于私有 `:engine` 进程，经 R8 裁剪后包体约 70 MB（社区版）/ 68 MB（Play Store 版），支持 APK v1 + v2 + v3 完整签名与后台保活通知（适配 Android 16+ Live Updates 与小米澎湃 OS 焦点胶囊）。
- **安静克制的玻璃界面、分页设置与 14 种语言**：采用真实 backdrop blur 与高光折射的浅色/深色玻璃界面（老版本 Android 平滑降级），按模态清晰分页的设置页，默认跟随系统并支持即时切换 **14 种常用语言**（`English`、`简体中文`、`繁體中文`、`日本語`、`한국어`、`Deutsch`、`Français`、`Español`、`Italiano`、`Português (Brasil)`、`Русский`、`Nederlands`、`Polski`、`Türkçe`）。

---

## 快速上手

1. 下载正式签名版 `bako-<version>-arm64-v8a.apk`，安装到 `arm64-v8a` Android 9+ 手机：
   - **GitHub 官方下载**：[GitHub Releases](https://github.com/Tiggy-Chan/bako/releases/latest)（安装后应用内置多镜像自动检查更新）
2. 打开 **模型 → 本地模型**，可根据顶部 **本机内存起步推荐** 一键拉取适合 8 GB / 12 GB / 16 GB+ 手机的首选模型，或点击 **存储目录** 挂载 `/sdcard/Download/` 下的已有共享权重。
3. 权重就绪后即可随时离线使用，全部工作区零云端请求。

> **从旧版 Omni Pocket（`v0.2.5`）迁移提示**：Bako 采用新包名 `com.tiggy.bako`，安装后会与旧版 `com.tiggy.omnipocket` 并存。卸载旧版前请先在旧版「模型 → 存储目录」将模型移至 `Download/OmniPocket/models`（或 `Download/Bako/models`），Bako 会自动兼容识别两个共享目录，无需重新下载模型。

---

## 从源码编译

环境要求：JDK 17+、Android SDK 35、Android NDK `28.2.13676358`、CMake、Ninja。

```bash
git submodule update --init --depth 1 third_party/stable-diffusion.cpp third_party/llama.cpp
git -C third_party/stable-diffusion.cpp submodule update --init --depth 1 ggml thirdparty/libwebp thirdparty/libwebm

# 编译统一 stable-diffusion.cpp（Wan2.2 + MOSS + 通用 SD）与 audio.cpp（音乐 + 语音 TTS）
ANDROID_HOME=<sdk> JOBS=4 bash scripts/build_sd_android.sh
ANDROID_HOME=<sdk> JOBS=4 bash scripts/build_yue2_android.sh

# 运行双渠道单元测试并打包社区版 Debug APK
./gradlew :app:testCommunityDebugUnitTest :app:testPlayStoreDebugUnitTest :app:assembleCommunityDebug
adb install -r app/build/outputs/apk/community/debug/app-community-debug.apk
```

### 正式签名打包与 GitHub Actions 自动发布

创建发布标签前须遵守[发版说明规范](docs/releases/README.md)：中英双语摘要各 1–6 条、最多 600 个 UTF-16 单元，覆盖全部实质更新，详细变更置于摘要之后。CI 校验不通过不得发版。

```bash
OMNI_KEYSTORE_PATH=/path/to/release.jks \
OMNI_KEYSTORE_PASSWORD='...' \
OMNI_KEY_ALIAS='...' \
OMNI_KEY_PASSWORD='...' \
./gradlew :app:testCommunityDebugUnitTest :app:testPlayStoreDebugUnitTest \
  :app:assembleCommunityRelease :app:bundlePlayStoreRelease
```

推送 `v*` 版本标签后，[`.github/workflows/build.yml`](.github/workflows/build.yml) 会基于锁定版本自动编译全部原生推理引擎、执行 C++17 ASan/UBSan 性质测试、多语言校验与双渠道单测，使用仓库 Secrets（`RELEASE_KEYSTORE_BASE64`、`RELEASE_KEYSTORE_PASSWORD`、`RELEASE_KEY_ALIAS`、`RELEASE_KEY_PASSWORD`）签发社区版 `bako-<tag>-arm64-v8a.apk`、`SHA256SUMS.txt` 与 Play Store AAB，并将社区版自动上传至 GitHub Release。

<details>
<summary><strong>可选：电脑端 USB 推送模型与主机校验脚本</strong></summary>

所有模态均支持在手机 App 内直接下载；如需在电脑端拉取再通过 USB 推送，国内可加 `HF_ENDPOINT=https://hf-mirror.com`：

```bash
HF_ENDPOINT=https://hf-mirror.com bash scripts/download_llm_models.sh qwen35-0.8b
bash scripts/push_llm_models.sh qwen35-0.8b

HF_ENDPOINT=https://hf-mirror.com bash scripts/download_moss_models.sh
bash scripts/push_moss_models.sh <serial>

HF_ENDPOINT=https://hf-mirror.com bash scripts/push_music_models.sh <serial>
bash scripts/push_video_models.sh <serial>
```

主机与导出校验：

```bash
python3 tools/verify/verify_invariants.py
python3 tools/check_l10n.py
python3 -m unittest discover -s tools/export -p 'test_conversion_utils.py'
clang++ -std=c++17 -O2 -Wall -Wextra -Werror -fsanitize=address,undefined \
  -I runtime/core/include runtime/core/tests/LlamaRuntimePlanPropertyTest.cpp \
  -o /tmp/bako_core_plan_test && /tmp/bako_core_plan_test
bash scripts/test_llm_host.sh
bash scripts/test_decision_host.sh
```

</details>

---

## 上游项目与许可

- [MNN](https://github.com/alibaba/MNN) — Apache-2.0（`24c6cb21`）
- [Qwen-Image 运行时](https://github.com/scsonic/libQwenImage21) — Apache-2.0
- [MOSS-Image](https://github.com/OpenMOSS/MOSS-Image) — Apache-2.0
- [stable-diffusion.cpp](https://github.com/leejet/stable-diffusion.cpp) 与 [ggml](https://github.com/leejet/ggml) — MIT（`95ff7623` + `patches/sd-opencl-conv3d-bias.patch` + `patches/sd-piflow-h3.patch`，集成 [pi-Flow / pi-H3](https://github.com/Lakonik/ComfyUI-piFlow)）
- [llama.cpp](https://github.com/ggml-org/llama.cpp) — MIT（`6d8a8886` + `patches/llama-elephant-decision.patch`）与 [Arm KleidiAI](https://github.com/ARM-software/kleidiai) — Apache-2.0（`v1.32.0`）
- [audio.cpp](https://github.com/0xShug0/audio.cpp) — Apache-2.0（`3a0dd44`）；[Ming-3.0-tts](https://github.com/inclusionAI/Ming-3.0-tts) 权重 — MIT；[YuE2](https://github.com/multimodal-art-projection/YuE) 权重 — CC-BY-NC-4.0（仅限非商业）
- [Elephant-1](https://huggingface.co/baselabs/elephant-1) — MIT；[OneJev](https://github.com/OmniJev/OneJev) 协议 — Apache-2.0
- [Haze](https://github.com/chrisbanes/haze) — Apache-2.0；[ONNX Runtime](https://github.com/microsoft/onnxruntime) — MIT
- **Bako** 应用代码 — **[PolyForm Noncommercial License 1.0.0](LICENSE)**（`PolyForm-Noncommercial-1.0.0`，源码可用）：允许个人、学习研究、教育及非营利机构免费使用、修改与非商业分发；任何商业用途需另行获得版权人书面商业授权（版权人保留官方商店收费与商业发行权利）。
  - `Required Notice: Copyright 2026 Tiggy-Chan (https://github.com/Tiggy-Chan/bako)`
  - 完整上游开源版权与许可清单见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)，品牌名称与视觉素材授权边界见 [ASSETS.md](ASSETS.md)。
  - 注：此前已按 Apache-2.0 发布的旧版本不受追溯影响，本协议自切换后的提交及新版本起生效。

---

## 支持项目

如果 Bako 让你在设备上更自由地体验本地 AI，欢迎前往 GitHub 给本仓库点一颗 **Star**（[`Tiggy-Chan/bako`](https://github.com/Tiggy-Chan/bako)）—— 你的支持会让更多开发者看到这个项目。

---

## 社区交流群

欢迎加入 Bako QQ 交流群，获取版本更新、手机端实测进展、模型适配信息并参与用户讨论。

<p align="center">
  <img src="docs/assets/community-qr.jpg" width="280" alt="Bako QQ 群二维码：Bako酱的小盒子（群号 1128661823）" />
</p>

<p align="center">
  <strong><a href="https://qm.qq.com/q/NdwB1f1muq">QQ群：Bako酱的小盒子 · 1128661823</a></strong><br />
  扫描上方二维码加入交流群。
</p>
