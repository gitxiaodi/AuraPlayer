// SPDX-License-Identifier: AGPL-3.0-or-later
@file:Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")

package btm.m.auraplayer.ui

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import btm.m.auraplayer.lx.LxResolveMode
import btm.m.auraplayer.lx.LxScriptState
import btm.m.auraplayer.lx.LxScriptStore
import btm.m.auraplayer.lx.LxSourceInfo
import btm.m.auraplayer.lx.LxStoredScript
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import ui.feice.mochi.basic.MochiActivityIndicator
import ui.feice.mochi.basic.MochiButton
import ui.feice.mochi.basic.MochiButtonStyle
import ui.feice.mochi.basic.MochiSwitch
import ui.feice.mochi.basic.Text as MochiText
import ui.feice.mochi.theme.MochiTheme
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LxWorkshopEntryCard(
    state: LxScriptState,
    onToggle: (Boolean) -> Unit,
    onOpenManager: () -> Unit,
) {
    val scheme = MiuixTheme.colorScheme
    val active = state.activeScript
    val isActiveEnabled = state.enabled && active != null

    SeamlessCard(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = 26.dp,
        insideMargin = PaddingValues(horizontal = 18.dp, vertical = 14.dp),
        onClick = onOpenManager,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = tr("lx_script_title", "自定义脚本音源（LX）"),
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Medium,
                        color = scheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    LxMiuixBadge(
                        text = if (isActiveEnabled) {
                            tr("lx_status_enabled", "已启用")
                        } else {
                            tr("lx_status_disabled", "未启用")
                        },
                        accent = isActiveEnabled,
                    )
                    if (active != null && active.version.isNotBlank()) {
                        LxMiuixBadge(
                            text = lxFormatVersion(active.version),
                            accent = false,
                        )
                    }
                }

                if (active != null) {
                    val modeLabel = lxModeShortLabel(state.mode)
                    Text(
                        text = "${active.name.ifBlank { active.id }} · $modeLabel",
                        fontSize = 13.sp,
                        color = scheme.onSurfaceVariantSummary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!active.initOk && active.initError.isNotBlank()) {
                        Text(
                            text = tr("lx_init_error_short", "初始化失败：%s").format(active.initError),
                            fontSize = 12.sp,
                            color = scheme.error,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    } else if (active.supportedSources.isNotEmpty()) {
                        val platforms = remember(active.supportedSources) {
                            lxOrderedPlatformCodes(active.supportedSources)
                        }
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            platforms.forEach { code ->
                                LxMiuixBadge(
                                    text = lxPlatformLabel(code),
                                    accent = isActiveEnabled,
                                )
                            }
                        }
                    }
                } else {
                    Text(
                        text = tr("lx_entry_empty_desc", "导入通用 LX 脚本，在网易云/QQ音乐播放与下载时使用"),
                        fontSize = 13.sp,
                        color = scheme.onSurfaceVariantSummary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            Switch(
                checked = state.enabled,
                onCheckedChange = { checked ->
                    if (state.scripts.isEmpty() && state.activeScript == null) {
                        onOpenManager()
                    } else {
                        onToggle(checked)
                    }
                },
            )
        }
    }
}

@Composable
internal fun LxScriptManagerSheetContent(
    store: LxScriptStore,
    onClose: () -> Unit,
) {
    val state by store.state.collectAsState()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val colors = MochiTheme.colorScheme

    var urlDraft by remember { mutableStateOf("") }
    var localBusy by remember { mutableStateOf(false) }
    var busyMessage by remember { mutableStateOf<String?>(null) }
    var localError by remember { mutableStateOf<String?>(null) }
    var showLogs by remember { mutableStateOf(false) }

    val isBusy = state.loading || localBusy
    val errorBanner = localError?.takeIf { it.isNotBlank() } ?: state.lastError?.takeIf { it.isNotBlank() }

    val localFilePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            localBusy = true
            busyMessage = tr("lx_importing_file", "正在导入并初始化本地脚本…")
            localError = null
            try {
                val rawScript = withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                } ?: error(tr("lx_file_read_error", "无法读取所选脚本文件"))
                if (rawScript.isBlank()) {
                    error(tr("lx_file_empty_error", "所选脚本文件为空"))
                }
                store.importFromText(rawScript = rawScript)
                    .onSuccess { imported ->
                        Toast.makeText(
                            context,
                            tr("lx_import_success", "已导入脚本：%s").format(imported.name.ifBlank { imported.id }),
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                    .onFailure { err ->
                        localError = err.message.orEmpty().ifBlank { tr("lx_import_failed", "脚本导入失败") }
                    }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (err: Exception) {
                localError = err.message.orEmpty().ifBlank { tr("lx_import_failed", "脚本导入失败") }
            } finally {
                localBusy = false
                busyMessage = null
            }
        }
    }

    fun submitUrlImport() {
        val trimmed = urlDraft.trim()
        if (trimmed.isEmpty() || isBusy) return
        scope.launch {
            localBusy = true
            busyMessage = tr("lx_importing_url", "正在下载并初始化脚本…")
            localError = null
            try {
                store.importFromUrl(trimmed)
                    .onSuccess { imported ->
                        urlDraft = ""
                        Toast.makeText(
                            context,
                            tr("lx_import_success", "已导入脚本：%s").format(imported.name.ifBlank { imported.id }),
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                    .onFailure { err ->
                        localError = err.message.orEmpty().ifBlank { tr("lx_import_failed", "脚本导入失败") }
                    }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (err: Exception) {
                localError = err.message.orEmpty().ifBlank { tr("lx_import_failed", "脚本导入失败") }
            } finally {
                localBusy = false
                busyMessage = null
            }
        }
    }

    AuraMochiSheetScaffold(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        header = {
            AuraMochiSheetHeader(
                title = tr("lx_script_title", "自定义脚本音源（LX）"),
                onClose = onClose,
                onConfirm = null,
            )
        },
    ) {
        // Section 1: Master switch & resolution strategy
        AuraSheetListCard {
            MochiSheetListRow(
                title = tr("lx_enable_script", "启用脚本播放源"),
                subtitle = tr("lx_enable_script_sub", "搜索、歌单、歌词仍使用 Aura 原生平台，播放与下载时按所选策略调用已启用脚本"),
                onClick = { store.setEnabled(!state.enabled) },
                trailing = {
                    MochiSwitch(
                        checked = state.enabled,
                        onCheckedChange = { store.setEnabled(it) },
                    )
                },
            )
            MochiSheetListRow(
                title = tr("lx_auto_update_script", "自动更新网址音源"),
                subtitle = tr("lx_auto_update_script_sub", "启动时每 12 小时或收到脚本更新通知时静默拉取新版，校验失败自动保留旧版"),
                onClick = { store.setAutoUpdate(!state.autoUpdate) },
                trailing = {
                    MochiSwitch(
                        checked = state.autoUpdate,
                        onCheckedChange = { store.setAutoUpdate(it) },
                    )
                },
            )
            MochiSheetListRow(
                title = tr("lx_mode_prefer", "优先走脚本（默认）"),
                subtitle = tr("lx_mode_prefer_sub", "播放与下载支持平台的歌曲时优先用脚本解析，失败自动回退官方源"),
                checked = state.mode == LxResolveMode.PREFER_LX,
                onClick = { store.setMode(LxResolveMode.PREFER_LX) },
            )
            MochiSheetListRow(
                title = tr("lx_mode_fallback", "仅官方失败/试听时兜底"),
                subtitle = tr("lx_mode_fallback_sub", "优先使用官方源，官方无法播放或仅 30 秒试听时自动切换脚本"),
                checked = state.mode == LxResolveMode.FALLBACK_ONLY,
                onClick = { store.setMode(LxResolveMode.FALLBACK_ONLY) },
            )
        }

        // Section 2: Import script from URL or local .js file
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            LxSheetSectionLabel(tr("lx_import_section", "导入脚本"))
            AuraSheetListCard(animateHeight = false) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    MochiFormField(
                        value = urlDraft,
                        onValueChange = {
                            urlDraft = it
                            if (localError != null) localError = null
                        },
                        label = tr("lx_import_url_label", "脚本链接 (https://...)"),
                        enabled = !isBusy,
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { submitUrlImport() }),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        MochiButton(
                            onClick = { submitUrlImport() },
                            enabled = !isBusy && urlDraft.isNotBlank(),
                            style = MochiButtonStyle.Filled,
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
                        ) {
                            MochiText(
                                text = tr("lx_import_from_url", "从链接导入"),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        MochiButton(
                            onClick = {
                                localError = null
                                localFilePicker.launch(
                                    arrayOf("application/javascript", "text/javascript", "text/plain", "*/*"),
                                )
                            },
                            enabled = !isBusy,
                            style = MochiButtonStyle.Tonal,
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
                        ) {
                            MochiText(
                                text = tr("lx_import_from_file", "从本地文件导入 (.js)"),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }

                    BlurAnimatedVisibility(visible = isBusy, label = "lx-import-busy") {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            MochiActivityIndicator(size = 18.dp, color = colors.primary)
                            MochiText(
                                text = busyMessage ?: tr("lx_loading_script", "正在初始化脚本…"),
                                style = MochiTheme.textStyles.bodySmall,
                                color = colors.onSurfaceVariant,
                            )
                        }
                    }

                    BlurAnimatedVisibility(visible = errorBanner != null, label = "lx-import-error") {
                        MochiText(
                            text = errorBanner.orEmpty(),
                            style = MochiTheme.textStyles.bodySmall,
                            color = colors.error,
                        )
                    }
                }
            }
        }

        // Section 3: Imported scripts list
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            LxSheetSectionLabel(tr("lx_imported_section", "已导入脚本"))
            AuraSheetListCard(animateHeight = false) {
                if (state.scripts.isEmpty()) {
                    MochiSheetListRow(
                        title = tr("lx_scripts_empty_title", "尚未导入脚本"),
                        subtitle = tr("lx_scripts_empty_sub", "尚未导入脚本，可在上方粘贴链接或选择本地 .js 文件"),
                    )
                } else {
                    state.scripts.forEachIndexed { index, script ->
                        val isSelected = script.id == state.activeScriptId
                        LxStoredScriptRow(
                            script = script,
                            selected = isSelected,
                            busy = isBusy,
                            onSelect = {
                                localError = null
                                store.selectScript(script.id)
                            },
                            onReload = {
                                if (isBusy) return@LxStoredScriptRow
                                scope.launch {
                                    localBusy = true
                                    busyMessage = tr("lx_reloading_script", "正在重载脚本…")
                                    localError = null
                                    try {
                                        if (state.activeScriptId != script.id) {
                                            store.selectScript(script.id)
                                        }
                                        store.reinitializeActive()
                                            .onSuccess { reloaded ->
                                                Toast.makeText(
                                                    context,
                                                    tr("lx_reload_success", "已重载：%s").format(reloaded.name.ifBlank { reloaded.id }),
                                                    Toast.LENGTH_SHORT,
                                                ).show()
                                            }
                                            .onFailure { err ->
                                                localError = err.message.orEmpty().ifBlank { tr("lx_reload_failed", "脚本重载失败") }
                                            }
                                    } catch (cancel: CancellationException) {
                                        throw cancel
                                    } catch (err: Exception) {
                                        localError = err.message.orEmpty().ifBlank { tr("lx_reload_failed", "脚本重载失败") }
                                    } finally {
                                        localBusy = false
                                        busyMessage = null
                                    }
                                }
                            },
                            onUpdate = if (script.sourceUrl.isNotBlank()) {
                                {
                                    if (!isBusy) {
                                        scope.launch {
                                            localBusy = true
                                            busyMessage = tr("lx_updating_script", "正在从链接更新脚本…")
                                            localError = null
                                            try {
                                                store.updateFromUrl(script.id)
                                                    .onSuccess { updated ->
                                                        Toast.makeText(
                                                            context,
                                                            tr("lx_update_success", "已更新：%s").format(updated.name.ifBlank { updated.id }),
                                                            Toast.LENGTH_SHORT,
                                                        ).show()
                                                    }
                                                    .onFailure { err ->
                                                        localError = err.message.orEmpty().ifBlank { tr("lx_update_failed", "脚本更新失败") }
                                                    }
                                            } catch (cancel: CancellationException) {
                                                throw cancel
                                            } catch (err: Exception) {
                                                localError = err.message.orEmpty().ifBlank { tr("lx_update_failed", "脚本更新失败") }
                                            } finally {
                                                localBusy = false
                                                busyMessage = null
                                            }
                                        }
                                    }
                                }
                            } else {
                                null
                            },
                            onDelete = {
                                if (!isBusy) {
                                    localError = null
                                    store.deleteScript(script.id)
                                    Toast.makeText(
                                        context,
                                        tr("lx_deleted_script", "已删除脚本：%s").format(script.name.ifBlank { script.id }),
                                        Toast.LENGTH_SHORT,
                                    ).show()
                                }
                            },
                        )
                        if (index < state.scripts.lastIndex) {
                            HorizontalDivider(
                                modifier = Modifier.padding(horizontal = 16.dp),
                                color = colors.outlineVariant.copy(alpha = 0.55f),
                            )
                        }
                    }
                }
            }
        }

        // Optional collapsible diagnostic log section
        if (state.recentLogs.isNotEmpty()) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                LxSheetSectionLabel(tr("lx_logs_section", "脚本诊断日志"))
                AuraSheetListCard(animateHeight = false) {
                    MochiSheetListRow(
                        title = tr("lx_recent_logs_title", "最近运行日志"),
                        subtitle = if (showLogs) {
                            tr("lx_logs_hide_hint", "点击收起最近记录")
                        } else {
                            tr("lx_logs_show_hint", "共 %d 条记录，点击展开排查脚本问题").format(state.recentLogs.size)
                        },
                        value = if (showLogs) tr("collapse", "收起") else tr("expand", "展开"),
                        chevron = true,
                        onClick = { showLogs = !showLogs },
                    )
                    BlurAnimatedVisibility(visible = showLogs, label = "lx-diagnostic-logs") {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 16.dp, end = 16.dp, bottom = 14.dp)
                                .clip(RoundedCornerShape(14.dp))
                                .background(colors.surfaceVariant.copy(alpha = 0.7f))
                                .padding(12.dp),
                        ) {
                            SelectionContainer {
                                MochiText(
                                    text = state.recentLogs.takeLast(30).joinToString("\n"),
                                    style = MochiTheme.textStyles.bodySmall.copy(
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 11.sp,
                                        lineHeight = 16.sp,
                                    ),
                                    color = colors.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LxStoredScriptRow(
    script: LxStoredScript,
    selected: Boolean,
    busy: Boolean,
    onSelect: () -> Unit,
    onReload: () -> Unit,
    onUpdate: (() -> Unit)?,
    onDelete: () -> Unit,
) {
    val colors = MochiTheme.colorScheme
    val orderedCodes = remember(script.supportedSources) {
        lxOrderedPlatformCodes(script.supportedSources)
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onSelect)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // Title + badges
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            MochiText(
                text = script.name.ifBlank { script.id },
                style = MochiTheme.textStyles.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
                color = colors.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (selected) {
                LxMochiBadge(
                    text = tr("lx_current_active", "当前使用"),
                    background = colors.primary.copy(alpha = 0.16f),
                    contentColor = colors.primary,
                )
            }
            if (script.version.isNotBlank()) {
                LxMochiBadge(
                    text = lxFormatVersion(script.version),
                    background = colors.surfaceContainerHighest,
                    contentColor = colors.onSurfaceVariant,
                )
            }
        }

        // Author / description metadata
        val metaLine = buildList {
            if (script.author.isNotBlank()) {
                add(tr("lx_script_author_prefix", "作者：%s").format(script.author))
            }
            if (script.description.isNotBlank()) {
                add(script.description.trim())
            }
        }.joinToString(" · ")
        if (metaLine.isNotBlank()) {
            MochiText(
                text = metaLine,
                style = MochiTheme.textStyles.bodySmall,
                color = colors.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }

        // Init status + supported platforms & qualities
        if (script.initOk) {
            val capabilities = remember(script.supportedSources, orderedCodes) {
                lxFormatPlatformQualities(script.supportedSources, orderedCodes)
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                LxMochiBadge(
                    text = tr("lx_init_ready", "就绪"),
                    background = colors.primary.copy(alpha = 0.14f),
                    contentColor = colors.primary,
                )
                if (capabilities.isNotBlank()) {
                    MochiText(
                        text = capabilities,
                        style = MochiTheme.textStyles.bodySmall,
                        color = colors.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        } else {
            MochiText(
                text = script.initError.ifBlank { tr("lx_init_failed_generic", "初始化失败，请点击重载或检查脚本") },
                style = MochiTheme.textStyles.bodySmall,
                color = colors.error,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }

        // Compact actions row
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            LxCompactActionChip(
                text = tr("lx_action_reload", "重载"),
                enabled = !busy,
                destructive = false,
                onClick = onReload,
            )
            if (onUpdate != null) {
                LxCompactActionChip(
                    text = tr("lx_action_update", "更新"),
                    enabled = !busy,
                    destructive = false,
                    onClick = onUpdate,
                )
            }
            LxCompactActionChip(
                text = tr("lx_action_delete", "删除"),
                enabled = !busy,
                destructive = true,
                onClick = onDelete,
            )
        }
    }
}

@Composable
private fun LxMiuixBadge(
    text: String,
    accent: Boolean,
) {
    val scheme = MiuixTheme.colorScheme
    Box(
        modifier = Modifier
            .clip(CircleShape)
            .background(if (accent) scheme.primary.copy(alpha = 0.16f) else scheme.surfaceContainerHighest)
            .padding(horizontal = 8.dp, vertical = 2.dp),
    ) {
        Text(
            text = text,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            color = if (accent) scheme.primary else scheme.onSurfaceVariantSummary,
            maxLines = 1,
        )
    }
}

@Composable
private fun LxMochiBadge(
    text: String,
    background: Color,
    contentColor: Color,
) {
    Box(
        modifier = Modifier
            .clip(CircleShape)
            .background(background)
            .padding(horizontal = 8.dp, vertical = 2.dp),
    ) {
        MochiText(
            text = text,
            style = MochiTheme.textStyles.bodySmall.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
            color = contentColor,
            maxLines = 1,
        )
    }
}

@Composable
private fun LxCompactActionChip(
    text: String,
    enabled: Boolean,
    destructive: Boolean,
    onClick: () -> Unit,
) {
    val colors = MochiTheme.colorScheme
    val bg = when {
        !enabled -> colors.surfaceContainerHighest.copy(alpha = 0.5f)
        destructive -> colors.error.copy(alpha = 0.12f)
        else -> colors.surfaceContainerHighest
    }
    val fg = when {
        !enabled -> colors.onSurfaceVariant.copy(alpha = 0.55f)
        destructive -> colors.error
        else -> colors.onSurface
    }
    Box(
        modifier = Modifier
            .clip(CircleShape)
            .background(bg)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        MochiText(
            text = text,
            style = MochiTheme.textStyles.bodySmall.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
            color = fg,
            maxLines = 1,
        )
    }
}

@Composable
private fun LxSheetSectionLabel(text: String) {
    MochiText(
        text = text,
        style = MochiTheme.textStyles.bodySmall.copy(fontWeight = FontWeight.SemiBold, fontSize = 13.sp),
        color = MochiTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 4.dp),
    )
}

private val LxPlatformDisplayOrder = listOf("wy", "tx", "kg", "kw", "mg")

private fun lxOrderedPlatformCodes(sources: Map<String, LxSourceInfo>): List<String> {
    val lowerMap = sources.keys.associateBy { it.lowercase(Locale.ROOT) }
    val ordered = mutableListOf<String>()
    LxPlatformDisplayOrder.forEach { canonical ->
        lowerMap[canonical]?.let { ordered.add(it) }
    }
    sources.keys
        .filter { key -> key.lowercase(Locale.ROOT) !in LxPlatformDisplayOrder }
        .sorted()
        .forEach { ordered.add(it) }
    return ordered
}

private fun lxPlatformLabel(code: String): String = when (code.lowercase(Locale.ROOT)) {
    "wy" -> tr("lx_platform_wy", "网易云")
    "tx" -> tr("lx_platform_tx", "QQ音乐")
    "kg" -> tr("lx_platform_kg", "酷狗")
    "kw" -> tr("lx_platform_kw", "酷我")
    "mg" -> tr("lx_platform_mg", "咪咕")
    else -> code.uppercase(Locale.ROOT)
}

private fun lxModeShortLabel(mode: LxResolveMode): String = when (mode) {
    LxResolveMode.PREFER_LX -> tr("lx_mode_prefer_short", "优先脚本")
    LxResolveMode.FALLBACK_ONLY -> tr("lx_mode_fallback_short", "失败兜底")
}

private fun lxFormatVersion(version: String): String {
    val trimmed = version.trim()
    return if (trimmed.startsWith("v", ignoreCase = true)) trimmed else "v$trimmed"
}

private fun lxFormatPlatformQualities(
    sources: Map<String, LxSourceInfo>,
    orderedCodes: List<String>,
): String = orderedCodes.joinToString(" · ") { code ->
    val label = lxPlatformLabel(code)
    val qualities = sources[code]?.qualitys.orEmpty().filter { it.isNotBlank() }
    if (qualities.isEmpty()) label else "$label (${qualities.joinToString("/")})"
}
