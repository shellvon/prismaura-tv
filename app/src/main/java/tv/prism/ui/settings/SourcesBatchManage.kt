package tv.prism.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import tv.prism.ui.LocalDeviceProfile
import tv.prism.ui.widgets.Glyph
import tv.prism.ui.widgets.LocalPrismColors
import tv.prism.ui.widgets.PrismAction
import tv.prism.ui.widgets.PrismConfirmDialog
import tv.prism.ui.widgets.rememberFocus

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SourcesBatchToolbar(
    totalCount: Int,
    selectedCount: Int,
    disabledCount: Int,
    canEnableSelected: Boolean,
    canDisableSelected: Boolean,
    busy: Boolean,
    selectAllFocus: FocusRequester,
    doneFocus: FocusRequester,
    edgeToRail: Modifier,
    bodyFocusMemory: MutableState<FocusRequester?>,
    onToggleSelectAll: () -> Unit,
    onSelectDisabled: () -> Unit,
    onEnableSelected: () -> Unit,
    onDisableSelected: () -> Unit,
    onRequestRemoveSelected: () -> Unit,
    onDone: () -> Unit,
) {
    val c = LocalPrismColors.current
    val touchFirst = LocalDeviceProfile.current.touchFirst
    val allSelected = totalCount > 0 && selectedCount >= totalCount
    val hasSelection = selectedCount > 0
    var enableFocused by remember { mutableStateOf(false) }
    var disableFocused by remember { mutableStateOf(false) }
    LaunchedEffect(canEnableSelected, canDisableSelected, hasSelection) {
        if ((enableFocused && !canEnableSelected) || (disableFocused && !canDisableSelected)) {
            enableFocused = false
            disableFocused = false
            if (!touchFirst) {
                runCatching { selectAllFocus.requestFocus() }
                    .onFailure { runCatching { doneFocus.requestFocus() } }
            }
        }
    }
    Column(
        Modifier.fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                if (hasSelection) "已选 $selectedCount / $totalCount" else "批量管理",
                color = if (hasSelection) c.accent else c.foreground,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                when {
                    touchFirst && hasSelection -> "轻点下方音源调整勾选"
                    touchFirst -> "轻点下方音源进行勾选"
                    hasSelection -> "按确定键调整勾选 · 返回键退出"
                    else -> "按确定键勾选下方音源 · 返回键退出"
                },
                color = c.muted,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            PrismAction(
                "完成",
                onDone,
                Modifier.focusRequester(doneFocus)
                    .then(edgeToRail)
                    .rememberFocus(bodyFocusMemory),
                primary = !hasSelection,
            )
        }
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            PrismAction(
                if (allSelected) "取消全选" else "全选",
                onToggleSelectAll,
                Modifier.focusRequester(selectAllFocus)
                    .then(edgeToRail)
                    .rememberFocus(bodyFocusMemory),
                icon = "check",
                active = allSelected,
            )
            if (disabledCount > 0) {
                PrismAction(
                    "选已停用 ($disabledCount)",
                    onSelectDisabled,
                    Modifier.rememberFocus(bodyFocusMemory),
                )
            }
            if (!hasSelection) {
                Box(Modifier.height(36.dp), contentAlignment = Alignment.CenterStart) {
                    Text(
                        "勾选后可批量启停或移除",
                        color = c.muted,
                        fontSize = 12.sp,
                        maxLines = 1,
                    )
                }
            } else {
                if (canEnableSelected) {
                    PrismAction(
                        "启用",
                        { if (!busy) onEnableSelected() },
                        Modifier.onFocusChanged { enableFocused = it.isFocused }
                            .rememberFocus(bodyFocusMemory),
                    )
                }
                if (canDisableSelected) {
                    PrismAction(
                        "停用",
                        { if (!busy) onDisableSelected() },
                        Modifier.onFocusChanged { disableFocused = it.isFocused }
                            .rememberFocus(bodyFocusMemory),
                    )
                }
                PrismAction(
                    "移除 ($selectedCount)",
                    { if (!busy) onRequestRemoveSelected() },
                    Modifier.rememberFocus(bodyFocusMemory),
                    destructive = true,
                    icon = "trash",
                )
            }
        }
    }
}

@Composable
internal fun SourceBatchCheckbox(
    checked: Boolean,
    modifier: Modifier = Modifier,
) {
    val c = LocalPrismColors.current
    val shape = RoundedCornerShape(6.dp)
    Box(
        modifier.size(22.dp)
            .clip(shape)
            .background(if (checked) c.accent else c.foreground.copy(alpha = .08f))
            .border(1.dp, if (checked) c.accent else c.line.copy(alpha = .75f), shape),
        contentAlignment = Alignment.Center,
    ) {
        if (checked) Glyph("check", Modifier.size(14.dp), c.onAccent)
    }
}

@Composable
internal fun SourcesBatchRemoveConfirmDialog(
    count: Int,
    busy: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    PrismConfirmDialog(
        title = "移除已选的 $count 个音源？",
        message = "移除后将清理这些音源的登录配置与缓存；歌单、收藏和播放记录都会保留。",
        confirmLabel = if (busy) "正在移除…" else "确认移除",
        destructive = true,
        onDismiss = onDismiss,
        onConfirm = { if (!busy) onConfirm() },
    )
}
