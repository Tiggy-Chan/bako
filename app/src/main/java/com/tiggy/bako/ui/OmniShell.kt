package com.tiggy.bako.ui

import androidx.compose.animation.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Chat
import androidx.compose.material.icons.automirrored.outlined.FactCheck
import androidx.compose.material.icons.automirrored.outlined.LibraryBooks
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.Devices
import androidx.compose.material.icons.outlined.Face
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.DocumentScanner
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.MoreHoriz
import androidx.compose.material.icons.outlined.MusicNote
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material.icons.outlined.RecordVoiceOver
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Videocam
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.tiggy.bako.peer.ComputeTargetManager
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import com.tiggy.bako.LlmPhase
import com.tiggy.bako.LlmUiState
import com.tiggy.bako.LlmViewModel
import com.tiggy.bako.R
import com.tiggy.bako.data.*

/** Top-level destinations outside the modal workspaces. */
enum class AppPage { Workspace, KnowledgeBase, Library, Models, Settings, About }

/** What is running in each workspace, shown as an active indicator dot. */
data class WorkspaceActivity(val running: Set<AppDomain> = emptySet())

val SidebarWidth: Dp = 320.dp

fun AppDomain.icon(): ImageVector = when (this) {
    AppDomain.Conversation -> Icons.AutoMirrored.Outlined.Chat; AppDomain.Decision -> Icons.AutoMirrored.Outlined.FactCheck; AppDomain.ImageStudio -> Icons.Outlined.Image
    AppDomain.MusicStudio -> Icons.Outlined.MusicNote; AppDomain.VideoStudio -> Icons.Outlined.Videocam; AppDomain.VoiceStudio -> Icons.Outlined.RecordVoiceOver
    AppDomain.TranscribeStudio -> Icons.Outlined.GraphicEq; AppDomain.OcrStudio -> Icons.Outlined.DocumentScanner; AppDomain.CompanionRoom -> Icons.Outlined.Face
}

@Composable
private fun SidebarLayout(modifier: Modifier, expanded: Boolean, content: @Composable ColumnScope.(Modifier) -> Unit) {
    BoxWithConstraints(modifier.fillMaxHeight().width(SidebarWidth).statusBarsPadding().navigationBarsPadding().padding(horizontal = 12.dp)) {
        // In a short window let the whole drawer scroll. The nested history still needs a finite
        // viewport; a weighted LazyColumn under verticalScroll would receive infinite height.
        val short = maxHeight < (if (expanded) 620.dp else 410.dp) * androidx.compose.ui.platform.LocalDensity.current.fontScale
        val viewport = maxHeight
        val scroll = rememberScrollState()
        Column(Modifier.fillMaxSize().then(if (short) Modifier.verticalScroll(scroll) else Modifier)) {
            content(if (short) Modifier.height((viewport * 0.55f).coerceAtLeast(160.dp)) else Modifier.weight(1f))
        }
    }
}

/**
 * Compact primary navigation pane (modal drawer on phones, permanent pane on wide screens).
 * Keeps all workspace modes folded into a single expandable switcher card and compresses utility
 * pages into a 5-slot bottom dock so conversation history owns the majority of the viewport.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable fun OmniSidebar(domain: AppDomain, page: AppPage, activity: WorkspaceActivity, llmState: LlmUiState, llmViewModel: LlmViewModel, onDomain: (AppDomain) -> Unit, onPage: (AppPage) -> Unit,
    onNavigated: () -> Unit, appVersion: String = "", hasAppUpdate: Boolean = false, onVersionClick: () -> Unit = {}, modifier: Modifier = Modifier) {
    var searchQuery by remember { mutableStateOf("") }; var modesExpanded by remember { mutableStateOf(false) }; var selecting by remember { mutableStateOf(false) }
    var selectedIds by remember { mutableStateOf(setOf<String>()) }; var menuFor by remember { mutableStateOf<String?>(null) }
    var renameFor by remember { mutableStateOf<LlmConversation?>(null) }; var deleteFor by remember { mutableStateOf<LlmConversation?>(null) }
    var confirmBatchDelete by remember { mutableStateOf(false) }; val listState = rememberLazyListState(); val defaultNewChatTitle = tr(R.string.sidebar_new_chat)
    val groups = remember(llmState.conversations, searchQuery, defaultNewChatTitle) {
        ConversationOrganizer.organize(conversations = llmState.conversations, query = searchQuery, defaultNewChatTitle = defaultNewChatTitle)
    }
    val visibleIds = remember(groups) { groups.flatMap { group -> group.entries.map { it.conversation.id } }.toSet() }
    LaunchedEffect(llmState.conversations) {
        val valid = llmState.conversations.map { it.id }.toSet(); selectedIds = selectedIds.intersect(valid)
        if (selecting && llmState.conversations.isEmpty()) selecting = false
    }
    var modesExpandedByTour by remember { mutableStateOf(false) }; val spotlightDest = LocalSpotlightController.current?.currentStep?.destination
    LaunchedEffect(spotlightDest) {
        when (spotlightDest) {
            SpotlightDestination.SidebarModesExpanded -> { modesExpanded = true; modesExpandedByTour = true }
            SpotlightDestination.Sidebar -> { modesExpanded = false; modesExpandedByTour = false }
            null -> { if (modesExpandedByTour) { modesExpanded = false; modesExpandedByTour = false } }
            else -> Unit
        }
    }
    LaunchedEffect(searchQuery, llmState.conversations.firstOrNull()?.id) { if (groups.isNotEmpty()) listState.scrollToItem(0) }
    SidebarLayout(modifier, modesExpanded) { historyHeight ->
        // Top controls zone: Brand + New Chat + Search/Selection slot
        Column(Modifier.fillMaxWidth().spotlightAnchor(SpotlightAnchor.SidebarTopControls)) {
            Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(horizontal = 4.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                OmniBrandMark(modifier = Modifier.size(38.dp), cornerRadius = 11.dp); Spacer(Modifier.width(11.dp))
                Column(Modifier.weight(1f)) {
                    Text("Bako", color = OmniColors.Ink, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (appVersion.isNotBlank()) {
                        Row(modifier = Modifier.clip(RoundedCornerShape(6.dp)).clickable { onVersionClick(); onNavigated() }, verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("v$appVersion", color = if (hasAppUpdate) OmniColors.Accent else OmniColors.Dim, style = MaterialTheme.typography.labelSmall, fontSize = 10.sp)
                            if (hasAppUpdate) UpdateNewBadge()
                        }
                    }
                }
                LiquidGlassPill(
                    kind = GlassSurfaceKind.Tinted,
                    tintColor = liquidGlassAccentInk(LocalOmniPalette.current),
                    enabled = llmState.ready,
                    onClick = { searchQuery = ""; selecting = false; selectedIds = emptySet(); llmViewModel.createConversation(); onPage(AppPage.Workspace); onDomain(AppDomain.Conversation); onNavigated() },
                    contentPadding = PaddingValues(horizontal = 11.dp, vertical = 7.dp)
                ) {
                    Icon(Icons.Outlined.Add, null, tint = if (llmState.ready) OmniColors.OnAccent else OmniColors.Muted, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(tr(R.string.sidebar_new_chat), color = if (llmState.ready) OmniColors.OnAccent else OmniColors.Muted, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Medium)
                }
            }
            Spacer(Modifier.height(4.dp))
            // Utility slot: Search field or Batch Selection bar (grows gracefully under large fonts)
            Box(Modifier.fillMaxWidth().heightIn(min = 40.dp)) {
                if (selecting) {
                    val allVisibleSelected = visibleIds.isNotEmpty() && visibleIds.all { it in selectedIds }
                    Surface(shape = RoundedCornerShape(10.dp), color = OmniColors.AccentSoft, modifier = Modifier.fillMaxWidth().heightIn(min = 40.dp)) {
                        Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                            IconButton(onClick = { selecting = false; selectedIds = emptySet() }, modifier = Modifier.size(32.dp)) {
                                Icon(Icons.Outlined.Close, tr(R.string.common_close), tint = OmniColors.Ink, modifier = Modifier.size(18.dp))
                            }
                            Text(tr(R.string.sidebar_selected_count_fmt, selectedIds.size), color = OmniColors.Ink, style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f).padding(start = 4.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            TextButton(onClick = { selectedIds = if (allVisibleSelected) selectedIds - visibleIds else selectedIds + visibleIds }, enabled = visibleIds.isNotEmpty()) {
                                Text(if (allVisibleSelected) tr(R.string.sidebar_unselect_all) else tr(R.string.sidebar_select_all), style = MaterialTheme.typography.labelMedium, color = OmniColors.Accent)
                            }
                        }
                    }
                } else { SidebarSearchField(query = searchQuery, onQueryChange = { searchQuery = it }, placeholder = tr(R.string.sidebar_search_chats), modifier = Modifier.fillMaxWidth().heightIn(min = 40.dp)) }
            }
        }
        Spacer(Modifier.height(8.dp))
        // Unified compact Workspace Mode switcher (single row collapsed, grid expanded)
        CompactModeSwitcher(domain = domain, inWorkspace = page == AppPage.Workspace, activity = activity, expanded = modesExpanded, onToggleExpanded = { modesExpanded = !modesExpanded },
            onSelectDomain = { picked -> modesExpanded = false; selecting = false; selectedIds = emptySet(); onPage(AppPage.Workspace); onDomain(picked); onNavigated() },
            modifier = Modifier.spotlightAnchor(SpotlightAnchor.SidebarModeSwitcher))
        Spacer(Modifier.height(10.dp))
        // Conversation list section header + history viewport (~60-68% of sidebar height)
        Column(historyHeight.fillMaxWidth().spotlightAnchor(SpotlightAnchor.SidebarConversations)) {
            val matchedCount = visibleIds.size
            Row(Modifier.fillMaxWidth().padding(start = 6.dp, end = 2.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(if (searchQuery.isNotBlank()) tr(R.string.sidebar_search_count_fmt, matchedCount) else tr(R.string.sidebar_chats_count_fmt, llmState.conversations.size),
                    color = OmniColors.Dim, style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f))
                if (llmState.conversations.size > 1 || selecting) {
                    Surface(onClick = { if (selecting) { selecting = false; selectedIds = emptySet() } else { selecting = true; selectedIds = emptySet() } }, shape = RoundedCornerShape(8.dp), color = Color.Transparent) {
                        Text(if (selecting) tr(R.string.sidebar_done) else tr(R.string.sidebar_manage), color = if (selecting) OmniColors.Accent else OmniColors.Muted,
                            style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
                    }
                }
            }
            LazyColumn(state = listState, modifier = Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                if (groups.isEmpty() && searchQuery.isNotBlank()) {
                    item(key = "search-empty") {
                        Column(Modifier.fillMaxWidth().padding(vertical = 28.dp, horizontal = 12.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(tr(R.string.sidebar_search_empty), color = OmniColors.Dim, style = MaterialTheme.typography.bodySmall)
                            TextButton(onClick = { searchQuery = "" }) { Text(tr(R.string.common_clear), style = MaterialTheme.typography.labelMedium) }
                        }
                    }
                } else {
                    groups.forEach { group ->
                        item(key = "bucket-${group.bucket.name}") {
                            Text(group.bucket.localizedLabel(), color = OmniColors.Dim, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(start = 10.dp, top = 8.dp, bottom = 3.dp))
                        }
                        items(group.entries, key = { it.conversation.id }) { entry ->
                            val conversation = entry.conversation; val isActive = page == AppPage.Workspace && domain == AppDomain.Conversation && conversation.id == llmState.selectedId
                            val isChecked = conversation.id in selectedIds
                            val isRunning = llmState.phase == LlmPhase.Generating && llmState.workingModelId != null && conversation.messages.lastOrNull()?.status == LlmMessageStatus.Streaming
                            ConversationSidebarRow(
                                entry = entry,
                                searchQuery = searchQuery,
                                defaultNewChatTitle = defaultNewChatTitle,
                                selected = isActive,
                                running = isRunning,
                                selecting = selecting,
                                checked = isChecked,
                                menuExpanded = menuFor == conversation.id,
                                onClick = {
                                    if (selecting) {
                                        selectedIds = if (isChecked) selectedIds - conversation.id else selectedIds + conversation.id
                                    } else { llmViewModel.selectConversation(conversation.id); onPage(AppPage.Workspace); onDomain(AppDomain.Conversation); onNavigated() }
                                },
                                onLongClick = { if (!selecting) { selecting = true; selectedIds = setOf(conversation.id) } },
                                onOpenMenu = { menuFor = conversation.id },
                                onDismissMenu = { menuFor = null },
                                onTogglePin = { llmViewModel.togglePinConversation(conversation.id); menuFor = null },
                                onRename = { renameFor = conversation; menuFor = null },
                                onDelete = { deleteFor = conversation; menuFor = null }
                            )
                        }
                    }
                }
                item(key = "list-bottom-pad") { Spacer(Modifier.height(6.dp)) }
            }
        }
        // Quiet Compute Device switcher row ("运行设备：本机 / 远端 <设备名>")
        val computeState by ComputeTargetManager.state.collectAsStateWithLifecycle()
        val openComputeSheet = LocalOpenComputeTargetSheet.current
        if (!selecting && openComputeSheet != null) {
            val activePeer = computeState.activeRemotePeer
            LiquidGlassControl(
                kind = if (activePeer != null) GlassSurfaceKind.Tinted else GlassSurfaceKind.Clear,
                shape = RoundedCornerShape(14.dp),
                radiusDp = 14.dp,
                tintColor = if (activePeer != null) OmniColors.AccentSoft.copy(alpha = if (LocalOmniPalette.current.dark) 0.85f else 0.90f) else Color.Unspecified,
                modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp).liquidGlassInteractive(swellAmount = 0.02f).clickable(onClick = openComputeSheet)
            ) {
                Row(Modifier.padding(horizontal = 11.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.Outlined.Devices, contentDescription = null, tint = if (activePeer != null) OmniColors.Accent else OmniColors.Muted, modifier = Modifier.size(16.dp))
                    Text(tr(R.string.peer_sidebar_label), color = OmniColors.Dim, style = MaterialTheme.typography.labelSmall)
                    Text(if (activePeer != null) { tr(R.string.peer_sidebar_remote_fmt, activePeer.deviceName) } else { tr(R.string.peer_sidebar_local) }, color = OmniColors.Ink,
                        style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    if (activePeer != null) { Box(Modifier.size(7.dp).clip(CircleShape).background(if (computeState.activeRemoteOnline) OmniColors.Success else OmniColors.Warning)) }
                    Icon(Icons.Outlined.ChevronRight, contentDescription = null, tint = OmniColors.Dim, modifier = Modifier.size(15.dp))
                }
            }
        }
        // Bottom Context Bar: Batch Action Bar while selecting, or Compact 5-item Utility Dock
        if (selecting) {
            val selectedConversations = llmState.conversations.filter { it.id in selectedIds }; val shouldPin = selectedConversations.isEmpty() || selectedConversations.any { !it.pinned }
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min).padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Surface(onClick = { llmViewModel.setConversationsPinned(selectedIds, shouldPin); selecting = false; selectedIds = emptySet() }, enabled = selectedIds.isNotEmpty(), shape = RoundedCornerShape(10.dp),
                    color = OmniColors.Raised, border = BorderStroke(0.5.dp, OmniColors.Line), modifier = Modifier.weight(1f).heightIn(min = 46.dp)) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
                        Icon(Icons.Outlined.PushPin, null, tint = if (selectedIds.isNotEmpty()) OmniColors.Ink else OmniColors.Dim, modifier = Modifier.size(16.dp)); Spacer(Modifier.width(6.dp))
                        Text(if (shouldPin) tr(R.string.sidebar_pin) else tr(R.string.sidebar_unpin), color = if (selectedIds.isNotEmpty()) OmniColors.Ink else OmniColors.Dim,
                            style = MaterialTheme.typography.labelMedium, maxLines = 1)
                    }
                }
                Surface(onClick = { confirmBatchDelete = true }, enabled = selectedIds.isNotEmpty(), shape = RoundedCornerShape(10.dp), color = OmniColors.Raised, border = BorderStroke(0.5.dp, OmniColors.Line),
                    modifier = Modifier.weight(1f).heightIn(min = 46.dp)) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
                        Icon(Icons.Outlined.DeleteOutline, null, tint = if (selectedIds.isNotEmpty()) OmniColors.Danger else OmniColors.Dim, modifier = Modifier.size(17.dp)); Spacer(Modifier.width(5.dp))
                        Text(if (selectedIds.isNotEmpty()) "${tr(R.string.common_delete)} (${selectedIds.size})" else tr(R.string.common_delete),
                            color = if (selectedIds.isNotEmpty()) OmniColors.Danger else OmniColors.Dim, style = MaterialTheme.typography.labelMedium, maxLines = 1)
                    }
                }
            }
        } else {
            val palette = LocalOmniPalette.current
            LiquidGlassControl(
                kind = GlassSurfaceKind.Hybrid,
                shape = RoundedCornerShape(26.dp),
                radiusDp = 26.dp,
                tintColor = if (palette.dark) palette.raised.copy(alpha = 0.72f) else Color.White.copy(alpha = 0.58f),
                shadowElevation = if (palette.dark) 6.dp else 8.dp,
                modifier = Modifier.fillMaxWidth().spotlightAnchor(SpotlightAnchor.SidebarBottomDock).padding(top = 4.dp, bottom = 8.dp)
            ) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(2.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    BottomDockItem(label = tr(R.string.nav_dock_kb), icon = Icons.AutoMirrored.Outlined.LibraryBooks, selected = page == AppPage.KnowledgeBase,
                        onClick = { onPage(AppPage.KnowledgeBase); onNavigated() }, modifier = Modifier.weight(1f))
                    BottomDockItem(label = tr(R.string.nav_dock_library), icon = Icons.Outlined.FolderOpen, selected = page == AppPage.Library,
                        onClick = { onPage(AppPage.Library); onNavigated() }, modifier = Modifier.weight(1f))
                    BottomDockItem(label = tr(R.string.nav_dock_models), icon = Icons.Outlined.Memory, selected = page == AppPage.Models, onClick = { onPage(AppPage.Models); onNavigated() }, modifier = Modifier.weight(1f))
                    val trackedFeedback by com.tiggy.bako.diagnostics.DiagnosticsSubmissionStore.items.collectAsStateWithLifecycle()
                    val hasUnreadFeedback = remember(trackedFeedback) { com.tiggy.bako.diagnostics.DiagnosticsSubmissionStore.unreadCount(trackedFeedback) > 0 }
                    BottomDockItem(label = tr(R.string.nav_dock_settings), icon = Icons.Outlined.Settings, selected = page == AppPage.Settings, badgeDot = hasUnreadFeedback,
                        onClick = { onPage(AppPage.Settings); onNavigated() }, modifier = Modifier.weight(1f))
                    BottomDockItem(label = tr(R.string.nav_dock_about), icon = Icons.Outlined.Info, selected = page == AppPage.About, badgeDot = hasAppUpdate,
                        onClick = { onPage(AppPage.About); onNavigated() }, modifier = Modifier.weight(1f))
                }
            }
        }
    }
    renameFor?.let { conversation ->
        val initialTitle = if (conversation.title == "新对话") defaultNewChatTitle else conversation.title; var title by remember(conversation.id) { mutableStateOf(initialTitle) }
        OmniGlassDialog(
            onDismissRequest = { renameFor = null },
            title = { Text(tr(R.string.sidebar_rename_title)) },
            text = { OutlinedTextField(value = title, onValueChange = { title = it.take(60) }, singleLine = true, shape = RoundedCornerShape(14.dp)) },
            confirmButton = { LiquidGlassPill(selected = true, onClick = { llmViewModel.renameConversation(conversation.id, title); renameFor = null }) { Text(tr(R.string.common_save), color = liquidGlassAccentInk(LocalOmniPalette.current), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold) } },
            dismissButton = { TextButton(onClick = { renameFor = null }) { Text(tr(R.string.common_cancel), color = OmniColors.Muted) } }
        )
    }
    deleteFor?.let { conversation ->
        val displayTitle = if (conversation.title == "新对话") defaultNewChatTitle else conversation.title
        OmniGlassDialog(
            onDismissRequest = { deleteFor = null },
            title = { Text(tr(R.string.sidebar_delete_chat_title)) },
            text = { Text(displayTitle, maxLines = 2, overflow = TextOverflow.Ellipsis) },
            confirmButton = { LiquidGlassPill(tintColor = OmniColors.Danger.copy(alpha = 0.16f), onClick = { llmViewModel.deleteConversation(conversation.id); deleteFor = null }) { Text(tr(R.string.common_delete), color = liquidGlassDangerInk(LocalOmniPalette.current), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold) } },
            dismissButton = { TextButton(onClick = { deleteFor = null }) { Text(tr(R.string.common_cancel), color = OmniColors.Muted) } }
        )
    }
    if (confirmBatchDelete && selectedIds.isNotEmpty()) {
        OmniGlassDialog(
            onDismissRequest = { confirmBatchDelete = false },
            title = { Text(tr(R.string.sidebar_delete_selected_title, selectedIds.size)) },
            text = { Text(tr(R.string.sidebar_delete_selected_detail), color = OmniColors.Muted) },
            confirmButton = {
                LiquidGlassPill(tintColor = OmniColors.Danger.copy(alpha = 0.16f), onClick = {
                    llmViewModel.deleteConversations(selectedIds); confirmBatchDelete = false; selecting = false; selectedIds = emptySet()
                }) {
                    Text(tr(R.string.common_delete), color = liquidGlassDangerInk(LocalOmniPalette.current), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = { TextButton(onClick = { confirmBatchDelete = false }) { Text(tr(R.string.common_cancel), color = OmniColors.Muted) } }
        )
    }
}

@Composable private fun SidebarSearchField(query: String, onQueryChange: (String) -> Unit, placeholder: String, modifier: Modifier = Modifier) {
    val palette = LocalOmniPalette.current
    LiquidGlassControl(
        kind = GlassSurfaceKind.Frosted,
        shape = CircleShape,
        radiusDp = 999.dp,
        tintColor = if (palette.dark) Color(0x78081222) else Color(0x8ED0DEF2),
        modifier = modifier
    ) {
        Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).padding(start = 15.dp, end = 6.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.Search, null, tint = OmniColors.Dim, modifier = Modifier.size(17.dp)); Spacer(Modifier.width(7.dp))
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                if (query.isEmpty()) { Text(placeholder, color = OmniColors.Dim, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                BasicTextField(value = query, onValueChange = onQueryChange, singleLine = true, textStyle = MaterialTheme.typography.bodySmall.copy(color = OmniColors.Ink),
                    cursorBrush = SolidColor(OmniColors.Accent), modifier = Modifier .fillMaxWidth() .semantics { contentDescription = placeholder })
            }
            if (query.isNotEmpty()) {
                IconButton(onClick = { onQueryChange("") }, modifier = Modifier.size(30.dp)) { Icon(Icons.Outlined.Close, tr(R.string.common_clear), tint = OmniColors.Dim, modifier = Modifier.size(15.dp)) }
            }
        }
    }
}

@Composable private fun CompactModeSwitcher(domain: AppDomain, inWorkspace: Boolean, activity: WorkspaceActivity, expanded: Boolean, onToggleExpanded: () -> Unit, onSelectDomain: (AppDomain) -> Unit,
    modifier: Modifier = Modifier) {
    val activeRunningCount = activity.running.size
    val palette = LocalOmniPalette.current
    LiquidGlassControl(
        kind = GlassSurfaceKind.Frosted,
        shape = RoundedCornerShape(16.dp),
        radiusDp = 16.dp,
        tintColor = if (palette.dark) palette.raised.copy(alpha = 0.76f) else Color.White.copy(alpha = 0.56f),
        shadowElevation = if (palette.dark) 3.dp else 4.dp,
        modifier = modifier.fillMaxWidth()
    ) {
        Column(Modifier.fillMaxWidth()) {
            Row(Modifier.fillMaxWidth().heightIn(min = 50.dp).clickable(onClick = onToggleExpanded).padding(horizontal = 10.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(32.dp).clip(RoundedCornerShape(9.dp)).background(if (inWorkspace) OmniColors.AccentSoft else OmniColors.Field), contentAlignment = Alignment.Center) {
                    Icon(domain.icon(), contentDescription = null, tint = if (inWorkspace) OmniColors.Accent else OmniColors.Muted, modifier = Modifier.size(18.dp))
                }
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        Text(tr(R.string.sidebar_mode_label), color = OmniColors.Dim, style = MaterialTheme.typography.labelSmall, fontSize = 10.sp)
                        if (activeRunningCount > 0) {
                            Box(Modifier.size(5.dp).clip(CircleShape).background(OmniColors.Accent))
                            Text(tr(R.string.sidebar_running_count_fmt, activeRunningCount), color = OmniColors.Accent, style = MaterialTheme.typography.labelSmall, fontSize = 10.sp, maxLines = 1)
                        }
                    }
                    Text(domain.localizedTitle(), color = OmniColors.Ink, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(if (expanded) tr(R.string.common_collapse) else tr(R.string.sidebar_mode_switch), color = OmniColors.Muted, style = MaterialTheme.typography.labelSmall)
                    Icon(if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, contentDescription = null, tint = OmniColors.Muted, modifier = Modifier.size(17.dp))
                }
            }
            AnimatedVisibility(visible = expanded, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
                Column(Modifier.fillMaxWidth()) {
                    HorizontalDivider(thickness = 0.5.dp, color = OmniColors.Line)
                    Column(Modifier.fillMaxWidth().padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        AppDomain.entries.chunked(3).forEach { rowItems ->
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                rowItems.forEach { item ->
                                    val selected = inWorkspace && domain == item
                                    val lastUsed = !inWorkspace && domain == item
                                    val running = item in activity.running
                                    LiquidGlassControl(
                                        kind = if (selected) GlassSurfaceKind.Tinted else GlassSurfaceKind.Clear,
                                        shape = RoundedCornerShape(17.dp),
                                        radiusDp = 17.dp,
                                        tintColor = if (selected) palette.accentSoft else Color.Unspecified,
                                        alertRimColor = when {
                                            selected -> palette.accent.copy(alpha = 0.6f)
                                            lastUsed -> palette.muted.copy(alpha = 0.36f)
                                            else -> Color.Unspecified
                                        },
                                        modifier = Modifier.weight(1f).heightIn(min = 56.dp).liquidGlassInteractive(),
                                        onClick = { onSelectDomain(item) }
                                    ) {
                                        Box(Modifier.fillMaxWidth()) {
                                            Column(Modifier.fillMaxWidth().padding(horizontal = 3.dp, vertical = 8.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                                                Icon(item.icon(), contentDescription = null, tint = if (selected) liquidGlassAccentInk(palette) else OmniColors.Muted, modifier = Modifier.size(19.dp)); Spacer(Modifier.height(3.dp))
                                                Text(item.localizedTitle(), color = if (selected) liquidGlassAccentInk(palette) else OmniColors.Ink, style = MaterialTheme.typography.labelSmall,
                                                    fontSize = 11.sp, fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            }
                                            if (running) { Box(Modifier.align(Alignment.TopEnd).padding(5.dp).size(5.dp).clip(CircleShape).background(OmniColors.Accent)) }
                                        }
                                    }
                                }
                                repeat(3 - rowItems.size) { Spacer(Modifier.weight(1f)) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable private fun ConversationSidebarRow(entry: ConversationListEntry, searchQuery: String, defaultNewChatTitle: String, selected: Boolean, running: Boolean, selecting: Boolean, checked: Boolean,
    menuExpanded: Boolean, onClick: () -> Unit, onLongClick: () -> Unit, onOpenMenu: () -> Unit, onDismissMenu: () -> Unit, onTogglePin: () -> Unit, onRename: () -> Unit, onDelete: () -> Unit) {
    val conversation = entry.conversation; val displayTitle = if (conversation.title == "新对话") defaultNewChatTitle else conversation.title
    val bgColor = when {
        selecting && checked -> OmniColors.AccentSoft
        !selecting && selected -> OmniColors.Selected
        else -> Color.Transparent
    }
    val highlight by animateColorAsState(bgColor, label = "conversation-highlight")
    Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(highlight)
        .combinedClickable(onClick = onClick, onLongClick = onLongClick)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).padding(start = 10.dp, end = if (selecting) 10.dp else 2.dp, top = 5.dp, bottom = 5.dp), verticalAlignment = Alignment.CenterVertically) {
            if (selecting) {
                Icon(if (checked) Icons.Filled.CheckCircle else Icons.Outlined.RadioButtonUnchecked, contentDescription = null, tint = if (checked) OmniColors.Accent else OmniColors.Dim, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(9.dp))
            } else if (conversation.pinned) {
                Icon(Icons.Outlined.PushPin, contentDescription = null, tint = OmniColors.Accent, modifier = Modifier.size(13.dp)); Spacer(Modifier.width(6.dp))
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(displayTitle, color = if (selected && !selecting) OmniColors.Ink else OmniColors.Muted, style = MaterialTheme.typography.bodyMedium,
                    fontWeight = if (selected && !selecting) FontWeight.Medium else FontWeight.Normal, maxLines = 1, overflow = TextOverflow.Ellipsis)
                entry.matchSnippet?.takeIf { it.isNotBlank() }?.let { snippet ->
                    Text(highlightMatch(snippet, searchQuery, OmniColors.Accent), color = OmniColors.Dim, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (running) RunningDot()
            if (!selecting) {
                Box {
                    IconButton(onClick = onOpenMenu, modifier = Modifier.size(36.dp)) {
                        Icon(Icons.Outlined.MoreHoriz, tr(R.string.sidebar_chat_actions), tint = if (selected) OmniColors.Muted else OmniColors.Dim, modifier = Modifier.size(17.dp))
                    }
                    DropdownMenu(expanded = menuExpanded, onDismissRequest = onDismissMenu) {
                        DropdownMenuItem(text = { Text(if (conversation.pinned) tr(R.string.sidebar_unpin) else tr(R.string.sidebar_pin)) }, onClick = onTogglePin)
                        DropdownMenuItem(text = { Text(tr(R.string.sidebar_rename_title)) }, onClick = onRename)
                        DropdownMenuItem(text = { Text(tr(R.string.common_delete), color = OmniColors.Danger) }, onClick = onDelete)
                    }
                }
            }
        }
    }
}

@Composable private fun BottomDockItem(label: String, icon: ImageVector, selected: Boolean, badgeDot: Boolean = false, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val palette = LocalOmniPalette.current
    val itemMod = modifier.heightIn(min = 52.dp).liquidGlassInteractive(swellAmount = 0.04f)
    val content: @Composable BoxScope.() -> Unit = {
        Column(Modifier.fillMaxWidth().padding(horizontal = 2.dp, vertical = 6.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            Box {
                Icon(icon, contentDescription = label, tint = if (selected) liquidGlassAccentInk(palette) else OmniColors.Muted, modifier = Modifier.size(19.dp))
                if (badgeDot) { Box(Modifier.align(Alignment.TopEnd).size(6.dp).clip(CircleShape).background(OmniColors.Danger)) }
            }
            Spacer(Modifier.height(3.dp))
            Text(label, color = if (selected) liquidGlassAccentInk(palette) else OmniColors.Muted, style = MaterialTheme.typography.labelSmall, fontSize = 11.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
    if (selected) {
        LiquidGlassControl(
            kind = GlassSurfaceKind.Clear,
            shape = RoundedCornerShape(20.dp),
            radiusDp = 20.dp,
            tintColor = if (palette.dark) Color.White.copy(alpha = 0.12f) else palette.accentSoft.copy(alpha = 0.88f),
            shadowElevation = if (palette.dark) 2.dp else 3.dp,
            onClick = onClick,
            modifier = itemMod,
            content = content
        )
    } else {
        Box(modifier = itemMod.clip(RoundedCornerShape(14.dp)).clickable(onClick = onClick), contentAlignment = Alignment.Center, content = content)
    }
}

/**
 * Clean bottom sheet allowing 1-tap switching across all on-device workspaces from any top bar.
 */
@Composable fun WorkspaceModeSheet(currentDomain: AppDomain, activity: WorkspaceActivity, onSelect: (AppDomain) -> Unit, onDismiss: () -> Unit) {
    OmniSheet(title = tr(R.string.mode_switcher_title), onDismiss = onDismiss) {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            AppDomain.entries.chunked(2).forEach { rowItems ->
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    rowItems.forEach { item ->
                        val selected = item == currentDomain; val running = item in activity.running
                        val palette = LocalOmniPalette.current
                        LiquidGlassControl(
                            kind = if (selected) GlassSurfaceKind.Tinted else GlassSurfaceKind.Frosted,
                            shape = RoundedCornerShape(16.dp),
                            radiusDp = 16.dp,
                            tintColor = if (selected) palette.accentSoft.copy(alpha = if (palette.dark) 0.85f else 0.92f) else Color.Unspecified,
                            alertRimColor = if (selected) palette.accent.copy(alpha = 0.45f) else Color.Unspecified,
                            shadowElevation = if (selected) 4.dp else 2.dp,
                            modifier = Modifier.weight(1f).fillMaxHeight().liquidGlassInteractive(swellAmount = 0.024f).clickable { onSelect(item) }
                        ) {
                            Column(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Box(Modifier.size(30.dp).clip(RoundedCornerShape(8.dp)).background(if (selected) OmniColors.Surface else OmniColors.Field), contentAlignment = Alignment.Center) {
                                        Icon(item.icon(), contentDescription = null, tint = if (selected) OmniColors.Accent else OmniColors.Ink, modifier = Modifier.size(17.dp))
                                    }
                                    Spacer(Modifier.width(8.dp))
                                    Text(item.localizedTitle(), color = if (selected) OmniColors.Accent else OmniColors.Ink, style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                    if (running) { Box(Modifier.size(6.dp).clip(CircleShape).background(OmniColors.Accent)) }
                                }
                                Text(item.localizedDescription(), color = OmniColors.Muted, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                    if (rowItems.size == 1) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}

@Composable internal fun UpdateNewBadge() {
    Surface(shape = RoundedCornerShape(6.dp), color = OmniColors.Danger) {
        Text(text = "NEW", color = Color.White, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp))
    }
}

@Composable internal fun OmniBrandMark(modifier: Modifier = Modifier, cornerRadius: Dp = 7.dp) {
    val dark = LocalOmniPalette.current.dark; val bgRes = if (dark) R.drawable.ic_brand_dark_bg else R.drawable.ic_brand_light_bg
    val fgRes = R.drawable.ic_bako_mark; val shape = RoundedCornerShape(cornerRadius)
    Box(modifier = modifier.clip(shape).border(0.5.dp, OmniColors.Line, shape)) {
        Image(painter = painterResource(bgRes), contentDescription = null, modifier = Modifier.fillMaxSize().scale(1.5f))
        Image(painter = painterResource(fgRes), contentDescription = null, modifier = Modifier.fillMaxSize().scale(1.5f))
    }
}

@Composable private fun RunningDot() { Box(Modifier.padding(horizontal = 6.dp).size(6.dp).clip(CircleShape).background(OmniColors.Accent)) }

private fun highlightMatch(text: String, query: String, highlightColor: Color): AnnotatedString {
    val needle = query.trim()
    if (needle.isEmpty()) return AnnotatedString(text)
    return buildAnnotatedString {
        var cursor = 0
        while (cursor < text.length) {
            val found = text.indexOf(needle, startIndex = cursor, ignoreCase = true)
            if (found < 0) { append(text.substring(cursor)); break }
            if (found > cursor) append(text.substring(cursor, found))
            withStyle(SpanStyle(color = highlightColor, fontWeight = FontWeight.Medium)) { append(text.substring(found, found + needle.length)) }; cursor = found + needle.length
        }
    }
}
