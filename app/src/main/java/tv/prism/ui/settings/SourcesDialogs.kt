package tv.prism.ui.settings

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import tv.prism.remote.PhoneInput
import tv.prism.remote.PrismQr
import tv.prism.ui.widgets.PrismQrImage
import tv.prism.sources.Plugins
import tv.prism.sources.SyncResult
import tv.prism.ui.LocalDeviceProfile
import tv.prism.ui.LocalPrismViewport
import tv.prism.ui.rememberInTouchMode
import tv.prism.ui.requestKeyboardModeIfRemote
import tv.prism.ui.widgets.ApplyPrismDialogWindow
import tv.prism.ui.widgets.Input
import tv.prism.ui.widgets.LocalAuraMotion
import tv.prism.ui.widgets.LocalFocusRevealInScroll
import tv.prism.ui.widgets.LocalPrismColors
import tv.prism.ui.widgets.PrismAction
import tv.prism.ui.widgets.PrismConfirmDialog
import tv.prism.ui.widgets.PrismContentDialog
import tv.prism.ui.widgets.PrismDialog
import tv.prism.ui.widgets.PrismQrFrame
import tv.prism.ui.widgets.PrismQrState
import tv.prism.ui.widgets.RestoreFocusAfterDialog
import tv.prism.ui.widgets.SettingsButton
import tv.prism.ui.widgets.keepFocusVisible
import tv.prism.ui.widgets.prismDialogMotion
import tv.prism.ui.widgets.prismOpticalSurface
import tv.prism.ui.widgets.rememberEdgeBringIntoViewSpec
import tv.prism.ui.widgets.rememberPrismDialogReveal
import tv.prism.ui.widgets.viewportScrollFade

/** One reversible transition for the form, its helper text and the optional phone QR. */
@Composable
internal fun imeFormExpansion(compact: Boolean): Float {
    val target = if (compact) 0f else 1f
    if (!LocalAuraMotion.current) return target
    return animateFloatAsState(target, tween(200), label = "IME form expansion").value
}

// Keep the QR composed so restoring the form doesn't replay the scan entrance animation.
internal fun Modifier.imeAccessory(expansion: Float, sidePanel: Boolean = false) = layout { child, constraints ->
    if (expansion == 0f) return@layout layout(0, 0) {}
    val panel = child.measure(constraints)
    val width = if (sidePanel) (panel.width * expansion).roundToInt() else panel.width
    val height = (panel.height * expansion).roundToInt()
    layout(width, height) {
        if (expansion == 1f) panel.placeRelative(0, 0)
        else panel.placeRelativeWithLayer((width - panel.width) / 2, (height - panel.height) / 2) {
            alpha = expansion
            scaleX = expansion
            scaleY = expansion
        }
    }
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
internal fun SourceAddDialog(
    address: String,
    addressError: String,
    addProgress: String,
    theme: String,
    addressFocus: FocusRequester,
    addFocus: FocusRequester,
    onEditAddress: (String) -> Unit,
    onClearAddressError: () -> Unit,
    onSubmitAdd: () -> Unit,
    onDismiss: () -> Unit,
) {
    PrismDialog(onDismissRequest = onDismiss, resizeForImeOnTv = true) {
        ApplyPrismDialogWindow()
        val c = LocalPrismColors.current
        val reveal by rememberPrismDialogReveal()
        val context = LocalContext.current
        val motion = LocalAuraMotion.current
        val viewport = LocalPrismViewport.current
        val dialogProfile = LocalDeviceProfile.current
        val inTouchMode = rememberInTouchMode()
        val latestInTouchMode by rememberUpdatedState(inTouchMode)
        val latestAddress by rememberUpdatedState(address)
        val density = LocalDensity.current
        val keyboard = LocalSoftwareKeyboardController.current
        var pendingAddFocus by remember { mutableStateOf(false) }
        var qrAttempt by remember { mutableIntStateOf(0) }
        var inlineUrl by remember { mutableStateOf<String?>(null) }
        var inlineError by remember { mutableStateOf("") }
        var formOpened by remember { mutableStateOf(false) }
        var formSubmitted by remember { mutableStateOf(false) }
        val cancelFocus = remember { FocusRequester() }

        DisposableEffect(qrAttempt, theme, dialogProfile.isHandset) {
            formOpened = false
            formSubmitted = false
            inlineError = ""
            if (dialogProfile.isHandset) {
                inlineUrl = null
                return@DisposableEffect onDispose { }
            }
            val session = runCatching {
                PhoneInput(
                    context = context,
                    fields = listOf("url" to "插件或订阅地址"),
                    initialValues = mapOf("url" to latestAddress),
                    formTitle = "填写音源地址",
                    formMessage = "粘贴插件（.js）或订阅（.json）地址后发送，电视将自动填入。",
                    theme = theme,
                    allowRepeatSubmit = true,
                    onClientActivity = { _, kind ->
                        if (kind == "page") formOpened = true
                    },
                ) { values ->
                    val raw = values["url"].orEmpty().trim()
                    val extracted = (
                        Regex("https?://[^\\s\"'<>，。；：！？、（）【】《》]+", RegexOption.IGNORE_CASE)
                            .find(raw)?.value ?: raw
                        ).trimEnd(')', '】', ']', '}', ',', '.', ';', ':', '!', '?')
                    if (extracted.isNotBlank()) {
                        formSubmitted = true
                        onEditAddress(extracted)
                        onClearAddressError()
                        if (!latestInTouchMode) pendingAddFocus = true
                    }
                }
            }.onFailure {
                inlineUrl = null
                inlineError = it.message ?: "局域网不可用，请直接输入"
            }.getOrNull()
            inlineUrl = session?.url
            onDispose { session?.close() }
        }

        val windowFocused = LocalWindowInfo.current.isWindowFocused
        val inputMode = LocalInputModeManager.current
        val view = LocalView.current
        var didInitialFocus by remember { mutableStateOf(false) }
        LaunchedEffect(windowFocused) {
            if (!windowFocused || didInitialFocus) return@LaunchedEffect
            inputMode.requestKeyboardModeIfRemote(dialogProfile, view.isInTouchMode)
            if (latestInTouchMode) {
                didInitialFocus = true
                return@LaunchedEffect
            }
            val target = if (latestAddress.isNotBlank()) addFocus else addressFocus
            repeat(4) {
                withFrameNanos { }
                inputMode.requestKeyboardModeIfRemote(dialogProfile, view.isInTouchMode)
                if (latestInTouchMode) {
                    didInitialFocus = true
                    return@LaunchedEffect
                }
                if (runCatching { target.requestFocus() }.getOrDefault(false)) {
                    didInitialFocus = true
                    return@LaunchedEffect
                }
            }
        }

        val qrState = when {
            inlineUrl == null && inlineError.isNotBlank() -> PrismQrState.Failed
            inlineUrl == null -> PrismQrState.Loading
            formSubmitted -> PrismQrState.Confirmed
            formOpened -> PrismQrState.Scanned
            else -> PrismQrState.Waiting
        }
        val liveStatus = when (qrState) {
            PrismQrState.Confirmed -> if (inTouchMode) "已填入地址 · 点添加导入" else "已填入地址 · 按确定添加"
            PrismQrState.Scanned -> "手机已打开 · 等待发送…"
            PrismQrState.Failed -> "暂无法生成二维码"
            else -> "手机扫码直接粘贴地址"
        }
        val dotTarget = when (qrState) {
            PrismQrState.Confirmed -> Color(0xFF6DD486)
            PrismQrState.Scanned -> c.accent
            PrismQrState.Failed -> c.danger
            else -> c.muted.copy(alpha = .7f)
        }
        val dotColor by animateColorAsState(dotTarget, tween(if (motion) 240 else 0), label = "add qr dot")
        val qrArtwork = remember(inlineUrl) {
            inlineUrl?.let { runCatching { PrismQr(it) }.getOrNull() }
        }
        val dialogShape = RoundedCornerShape(20.dp)
        var showQr by remember(dialogProfile.touchFirst) {
            mutableStateOf(!dialogProfile.touchFirst)
        }

        val shortWindow = viewport.isShortHeight
        val imeBottom = WindowInsets.ime.getBottom(density)
        val imeOpen = imeBottom > 0 || viewport.imeOpen
        val compactForIme = viewport.shouldCompactForIme()
        val expansion = imeFormExpansion(compactForIme)
        val qrExpansion = if (showQr) expansion else 0f
        val expandedViewport = viewport.copy(availableHeight = viewport.windowHeight, imeOpen = false)
        // Request the final button after the IME has finished moving the form.
        LaunchedEffect(pendingAddFocus, imeOpen, windowFocused) {
            if (!pendingAddFocus || !windowFocused) return@LaunchedEffect
            if (imeOpen) {
                keyboard?.hide()
                return@LaunchedEffect
            }
            withFrameNanos { }
            addFocus.requestFocus()
            pendingAddFocus = false
        }
        val stackQr = viewport.windowWidth < 500.dp || viewport.isPortrait
        val qrImageSize = when {
            !stackQr && expandedViewport.isShortHeight -> 112.dp
            !stackQr && viewport.windowWidth < 700.dp -> 136.dp
            stackQr -> if (expandedViewport.isShortHeight) 116.dp else 152.dp
            else -> 184.dp
        }
        val qrOuterSize = qrImageSize + 12.dp

        val inputSubmitBringIntoView = remember { BringIntoViewRequester() }
        var inputFocused by remember { mutableStateOf(false) }
        // Reveal the field again once a stacked QR has returned to its full height.
        val qrAboveForm = stackQr && qrExpansion == 1f
        LaunchedEffect(imeBottom, imeOpen, inputFocused, qrAboveForm) {
            if (inputFocused && (imeOpen || qrAboveForm)) {
                withFrameNanos { }
                runCatching { inputSubmitBringIntoView.bringIntoView() }
            }
        }

        val statusCapsuleMax = if (stackQr) 360.dp else qrOuterSize + 36.dp
        val qrPanel = @Composable { panelMod: Modifier ->
            QrCodeStatusPanel(
                qrState = qrState,
                qrArtwork = qrArtwork,
                qrOuterSize = qrOuterSize,
                qrInnerSize = qrImageSize,
                fallbackMessage = inlineError.ifBlank { "局域网未连接" },
                liveStatus = liveStatus,
                dotColor = dotColor,
                contentDescription = "手机代填音源地址",
                showCapsule = true,
                statusCapsuleMax = statusCapsuleMax,
                spacing = if (expandedViewport.isShortHeight) 6.dp else 10.dp,
                modifier = Modifier.imeAccessory(qrExpansion, sidePanel = !stackQr).then(panelMod),
            )
        }

        val formPanel = @Composable { formMod: Modifier ->
            Column(formMod) {
                val headingGap = if (expandedViewport.isShortHeight) 10.dp else 14.dp
                Column(
                    Modifier.imeAccessory(expansion).padding(bottom = headingGap),
                    verticalArrangement = Arrangement.spacedBy(headingGap),
                ) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "添加音源",
                            color = c.foreground,
                            fontSize = if (viewport.isCompactWidth || expandedViewport.isShortHeight) 18.sp else 20.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (dialogProfile.touchFirst && !dialogProfile.isHandset && !compactForIme) {
                            Spacer(Modifier.width(8.dp))
                            SettingsButton(
                                if (showQr) "收起扫码" else "扫码填写",
                                { showQr = !showQr },
                                icon = "qr",
                            )
                        }
                    }
                    Text(
                        when {
                            dialogProfile.isHandset -> "直接在此输入或粘贴插件（.js）或订阅（.json）地址。"
                            !showQr -> "直接在此输入或粘贴插件（.js）或订阅（.json）地址；也可点右上角用手机扫码代填。"
                            else -> "同一 Wi-Fi 下用手机扫${if (stackQr) "上方" else "左侧"}二维码粘贴插件或订阅地址，提交后自动回填；也可直接在此输入。"
                        },
                        color = c.muted,
                        fontSize = if (expandedViewport.isShortHeight) 12.sp else 13.sp,
                        lineHeight = if (expandedViewport.isShortHeight) 17.sp else 19.sp,
                    )
                }
                Column(
                    Modifier.fillMaxWidth().bringIntoViewRequester(inputSubmitBringIntoView),
                    verticalArrangement = Arrangement.spacedBy(if (shortWindow) 10.dp else 12.dp),
                ) {
                    AddressInputAndActions(
                        inline = if (viewport.isTightBody) 0f else 1f - expansion,
                        gap = if (expandedViewport.isShortHeight) 10.dp else 12.dp,
                    ) {
                        Input(
                            address,
                            onEditAddress,
                            "插件 .js 或订阅 .json 地址",
                            Modifier.fillMaxWidth()
                                .focusRequester(addressFocus)
                                .onFocusChanged { inputFocused = it.hasFocus }
                                .focusProperties { down = addFocus },
                            keyboardType = KeyboardType.Uri,
                            manualKeyboard = true,
                            onSubmit = { pendingAddFocus = true },
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            PrismAction(
                                if (addProgress.isNotBlank()) "添加中…" else if (addressError.isNotBlank()) "重试添加" else "添加",
                                onSubmitAdd,
                                Modifier.focusRequester(addFocus).focusProperties { up = addressFocus; right = cancelFocus },
                                primary = true,
                                icon = "plus",
                                compact = shortWindow || viewport.isCompactWidth,
                            )
                            PrismAction(
                                "取消",
                                onDismiss,
                                Modifier.focusRequester(cancelFocus).focusProperties { up = addressFocus; left = addFocus },
                                compact = shortWindow || viewport.isCompactWidth,
                            )
                        }
                    }
                    if (addProgress.isNotBlank()) Text(addProgress, color = c.muted, fontSize = 12.sp, maxLines = 2)
                    if (addressError.isNotBlank()) {
                        Text(
                            addressError,
                            color = c.danger,
                            fontSize = 12.sp,
                            lineHeight = 16.sp,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }

        val dialogScroll = rememberScrollState()
        val expandedPad = when {
            expandedViewport.isShortHeight || viewport.isCompactWidth -> 18.dp
            showQr && !stackQr -> 26.dp
            else -> 24.dp
        }
        val dialogPad = lerp(18.dp, expandedPad, expansion)
        val dialogModifier = Modifier.padding(horizontal = 16.dp)
            .widthIn(max = lerp(560.dp, if (stackQr) 620.dp else 740.dp, qrExpansion))
            .fillMaxWidth()
            .heightIn(max = (viewport.availableHeight - 16.dp).coerceAtLeast(112.dp))
            .prismDialogMotion(reveal)
            .prismOpticalSurface(dialogShape, c, isDialog = true)
            .viewportScrollFade(dialogScroll)
            .verticalScroll(dialogScroll)
        CompositionLocalProvider(
            LocalBringIntoViewSpec provides rememberEdgeBringIntoViewSpec(12.dp),
            LocalFocusRevealInScroll provides true,
        ) {
            // Keep the input in the same parent when the IME hides the QR panel.
            if (stackQr) {
                Column(
                    dialogModifier.padding(dialogPad),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(14.dp * qrExpansion),
                ) {
                    if (showQr) qrPanel(Modifier.fillMaxWidth())
                    formPanel(Modifier.fillMaxWidth())
                }
            } else {
                Row(
                    dialogModifier.padding(dialogPad),
                    horizontalArrangement = Arrangement.spacedBy(dialogPad * qrExpansion),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (showQr) qrPanel(Modifier.widthIn(max = statusCapsuleMax))
                    formPanel(Modifier.weight(1f))
                }
            }
        }
    }
}

// Measure both controls once. Changing their parent when the IME moves would drop remote focus.
@Composable
private fun AddressInputAndActions(inline: Float, gap: Dp, content: @Composable () -> Unit) {
    Layout(content = content) { (field, actions), constraints ->
        val width = constraints.maxWidth
        val buttons = actions.measure(constraints.copy(minWidth = 0))
        val reserve = ((buttons.width + 8.dp.roundToPx()) * inline).roundToInt()
        val input = field.measure(constraints.copy(minWidth = 0, maxWidth = (width - reserve).coerceAtLeast(0)))
        val rowHeight = maxOf(input.height, buttons.height)
        val below = input.height + gap.roundToPx()
        val height = rowHeight + ((below + buttons.height - rowHeight) * (1f - inline)).roundToInt()
        layout(width, height) {
            input.placeRelative(0, ((rowHeight - input.height) * inline / 2).roundToInt())
            // Fade through at the midpoint instead of sliding buttons over the text field.
            val beside = inline >= .5f
            val x = if (beside) width - buttons.width else 0
            val y = if (beside) (rowHeight - buttons.height) / 2 else below
            if (inline == 0f || inline == 1f) buttons.placeRelative(x, y)
            else buttons.placeRelativeWithLayer(x, y) {
                alpha = abs(2f * inline - 1f)
                transformOrigin = if (beside) TransformOrigin(1f, .5f) else TransformOrigin(0f, 0f)
                scaleX = if (beside) inline else 1f - inline
                scaleY = scaleX
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SourcesSubscriptionListContent(
    subscriptions: List<String>,
    plugins: Plugins,
    tracker: tv.prism.sources.SyncNoticeTracker,
    busyState: MutableState<Boolean>,
    updateProgress: MutableState<Pair<String, String>?>,
    operationScope: CoroutineScope,
    subRemoveFocusMap: MutableMap<String, FocusRequester>,
    onSourceNotice: (String) -> Unit,
    onImport: (SyncResult) -> Unit,
    onStatus: (String) -> Unit,
    onRequestRemove: (String) -> Unit,
    firstRowSyncFocus: FocusRequester? = null,
    sectionHint: String? = null,
    emptyPaddingVertical: Dp = 8.dp,
    emptyPaddingHorizontal: Dp = 0.dp,
) {
    val c = LocalPrismColors.current
    val compactWidth = LocalPrismViewport.current.isCompactWidth
    var busy by busyState
    var subscriptionUpdateProgress by updateProgress
    if (subscriptions.isEmpty()) {
        Text(
            text = "还没有保存的订阅源",
            color = c.muted,
            fontSize = 13.sp,
            modifier = Modifier.padding(horizontal = emptyPaddingHorizontal, vertical = emptyPaddingVertical),
        )
        return
    }
    Column(
        Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (!sectionHint.isNullOrBlank()) {
            Text(
                text = sectionHint,
                color = c.muted,
                fontSize = 12.sp,
                lineHeight = 17.sp,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
            )
        }
        val currentSubUrls = subscriptions.toSet()
        SideEffect {
            subRemoveFocusMap.keys.retainAll(currentSubUrls)
        }
        subscriptions.forEachIndexed { idx, url ->
            key(url) {
                val title = plugins.subscriptionLabel(url)
                val activeProgressForRow = subscriptionUpdateProgress?.takeIf { it.first == url }?.second
                val syncingThis = activeProgressForRow != null
                val rowNotice = if (!syncingThis) tracker.subscriptionNotices[url] else null
                val syncBtnFocus = remember(url) { FocusRequester() }
                val effectiveSyncFocus = if (idx == 0 && firstRowSyncFocus != null) firstRowSyncFocus else syncBtnFocus
                val removeBtnFocus = remember(url) { FocusRequester().also { subRemoveFocusMap[url] = it } }
                val syncReady = !busy && subscriptionUpdateProgress == null
                val subtitleText = when {
                    activeProgressForRow != null -> activeProgressForRow
                    rowNotice != null -> rowNotice.message
                    else -> url
                }
                val subtitleColor = when {
                    syncingThis -> c.accent
                    rowNotice != null -> if (rowNotice.failed) c.danger else c.accent
                    else -> c.muted
                }
                val syncButton = @Composable {
                    PrismAction(
                        if (syncingThis) "同步中…" else "同步",
                        {
                            if (!busy && subscriptionUpdateProgress == null) {
                                operationScope.launch {
                                    busy = true
                                    tracker.clearSubscriptionNotice(url)
                                    subscriptionUpdateProgress = url to "正在获取订阅清单…"
                                    try {
                                        val result = plugins.importUrl(url) { current, total, itemLabel ->
                                            val detail = itemLabel.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
                                            subscriptionUpdateProgress = url to "同步进度 $current/$total$detail"
                                        }
                                        val tagged = if (result.subscriptionUrl.isNullOrBlank()) result.copy(subscriptionUrl = url) else result
                                        tracker.recordImportResult(tagged)
                                        onSourceNotice(tagged.message)
                                        onImport(tagged)
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        val errText = "同步失败：${e.message}"
                                        tracker.setSubscriptionNotice(url, errText, failed = true)
                                        onSourceNotice(errText)
                                        onStatus(errText)
                                    } finally {
                                        subscriptionUpdateProgress = null
                                        busy = false
                                    }
                                }
                            }
                        },
                        Modifier.keepFocusVisible()
                            .focusRequester(effectiveSyncFocus)
                            .focusProperties { right = removeBtnFocus },
                        enabled = syncReady,
                        compact = compactWidth,
                    )
                }
                val removeButton = @Composable {
                    PrismAction(
                        "移除",
                        { if (syncReady) onRequestRemove(url) },
                        Modifier.keepFocusVisible()
                            .focusRequester(removeBtnFocus)
                            .focusProperties { left = effectiveSyncFocus },
                        enabled = syncReady,
                        destructive = true,
                        compact = compactWidth,
                    )
                }
                val cardModifier = Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(c.panel.copy(alpha = .55f))
                    .border(
                        1.dp,
                        if (syncingThis) c.accent.copy(alpha = .38f) else c.line,
                        RoundedCornerShape(12.dp),
                    )
                    .padding(horizontal = 14.dp, vertical = 10.dp)
                if (compactWidth) {
                    Column(cardModifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(title, color = c.foreground, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(subtitleText, color = subtitleColor, fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                        FlowRow(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            syncButton()
                            removeButton()
                        }
                    }
                } else {
                    Row(
                        cardModifier,
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(title, color = c.foreground, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(subtitleText, color = subtitleColor, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        syncButton()
                        removeButton()
                    }
                }
            }
        }
    }
}

@Composable
internal fun RemoveSubscriptionConfirmDialog(
    url: String,
    subscriptions: List<String>,
    plugins: Plugins,
    tracker: tv.prism.sources.SyncNoticeTracker,
    operationScope: CoroutineScope,
    onNextFocusUrl: (String?) -> Unit,
    onStatus: (String) -> Unit,
    onDismiss: () -> Unit,
    dismissParentWhenEmpty: Boolean = false,
    onDismissParent: () -> Unit = {},
) {
    PrismConfirmDialog(
        "移除订阅？",
        "仅移除此订阅地址，已安装的音源、歌单和收藏都会保留",
        "移除订阅",
        destructive = true,
        onDismiss = onDismiss,
        onConfirm = {
            val removeIdx = subscriptions.indexOf(url)
            val nextUrl = if (removeIdx >= 0) {
                subscriptions.getOrNull(removeIdx + 1) ?: subscriptions.getOrNull(removeIdx - 1)
            } else {
                subscriptions.firstOrNull { it != url }
            }
            operationScope.launch {
                try {
                    plugins.removeSubscription(url)
                    tracker.clearSubscriptionNotice(url)
                    onNextFocusUrl(nextUrl)
                    onStatus("已移除订阅")
                    if (dismissParentWhenEmpty && plugins.state.value.subscriptions.isEmpty()) {
                        onDismissParent()
                    }
                } catch (e: Exception) {
                    onStatus(e.message ?: "移除失败")
                } finally {
                    onDismiss()
                }
            }
        },
    )
}

@Composable
internal fun SourceSubscriptionsDialog(
    subscriptions: List<String>,
    plugins: Plugins,
    busyState: MutableState<Boolean>,
    updateProgress: MutableState<Pair<String, String>?>,
    operationScope: CoroutineScope,
    onSourceNotice: (String) -> Unit,
    onImport: (SyncResult) -> Unit,
    onStatus: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val activity = androidx.compose.ui.platform.LocalContext.current as? tv.prism.MainActivity
    val tracker = remember(activity) { activity?.syncNoticeTracker ?: tv.prism.sources.SyncNoticeTracker() }
    val closeSubsFocus = remember { FocusRequester() }
    val firstSubFocus = remember { FocusRequester() }
    val subRemoveFocusMap = remember { mutableMapOf<String, FocusRequester>() }
    var removingSubscription by remember { mutableStateOf<String?>(null) }
    var lastRemovingSubscriptionUrl by remember { mutableStateOf<String?>(null) }

    PrismContentDialog(
        title = "订阅源管理",
        subtitle = "移除订阅仅删除订阅地址，不会删除已安装的音源",
        onDismiss = onDismiss,
        initialFocus = if (subscriptions.isNotEmpty()) firstSubFocus else closeSubsFocus,
        width = 620.dp,
        closeFocus = closeSubsFocus,
    ) {
        RestoreFocusAfterDialog(
            open = removingSubscription != null,
            origin = lastRemovingSubscriptionUrl?.let { subRemoveFocusMap[it] } ?: firstSubFocus,
            fallback = {
                if (subscriptions.isNotEmpty()) firstSubFocus else closeSubsFocus
            },
        )
        SourcesSubscriptionListContent(
            subscriptions = subscriptions,
            plugins = plugins,
            tracker = tracker,
            busyState = busyState,
            updateProgress = updateProgress,
            operationScope = operationScope,
            subRemoveFocusMap = subRemoveFocusMap,
            onSourceNotice = onSourceNotice,
            onImport = onImport,
            onStatus = onStatus,
            onRequestRemove = { url ->
                lastRemovingSubscriptionUrl = url
                removingSubscription = url
            },
            firstRowSyncFocus = firstSubFocus,
        )
    }

    removingSubscription?.let { url ->
        RemoveSubscriptionConfirmDialog(
            url = url,
            subscriptions = subscriptions,
            plugins = plugins,
            tracker = tracker,
            operationScope = operationScope,
            onNextFocusUrl = { lastRemovingSubscriptionUrl = it },
            onStatus = onStatus,
            onDismiss = { removingSubscription = null },
            dismissParentWhenEmpty = true,
            onDismissParent = onDismiss,
        )
    }
}

/**
 * Shared QR + status capsule column for wide and stacked QR-assisted dialogs.
 *
 * When QR generation fails, the full error reason is shown legibly inside the QR
 * placeholder box (centered, multi-line, scrollable fallback for extreme lengths)
 * while the status capsule stays short and bounded so it never squeezes the form.
 */
@Composable
internal fun QrCodeStatusPanel(
    qrState: PrismQrState,
    qrArtwork: PrismQr?,
    qrOuterSize: Dp,
    qrInnerSize: Dp,
    fallbackMessage: String,
    liveStatus: String,
    dotColor: Color,
    contentDescription: String,
    showCapsule: Boolean,
    statusCapsuleMax: Dp,
    spacing: Dp,
    modifier: Modifier = Modifier,
) {
    val c = LocalPrismColors.current
    Column(
        modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(spacing),
    ) {
        PrismQrFrame(
            state = qrState,
            dimOnUnavailable = qrArtwork != null,
            onConfirmationFinished = null,
        ) {
            Box(
                Modifier.size(qrOuterSize)
                    .clip(RoundedCornerShape(16.dp))
                    .background(if (qrArtwork != null) Color.White else c.background.copy(alpha = .6f))
                    .padding(6.dp)
                    .semantics { this.contentDescription = contentDescription },
                contentAlignment = Alignment.Center,
            ) {
                if (qrArtwork != null) {
                    PrismQrImage(
                        qrArtwork,
                        contentDescription = contentDescription,
                        modifier = Modifier.size(qrInnerSize),
                    )
                } else {
                    val compactError = qrOuterSize < 140.dp
                    val innerMinHeight = (qrOuterSize - 12.dp).coerceAtLeast(60.dp)
                    val errorScroll = rememberScrollState()
                    Box(Modifier.fillMaxSize().verticalScroll(errorScroll)) {
                        Box(
                            Modifier.fillMaxWidth().heightIn(min = innerMinHeight),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                fallbackMessage,
                                color = if (qrState == PrismQrState.Failed) c.foreground.copy(alpha = .86f) else c.muted,
                                fontSize = if (compactError) 10.5.sp else 12.sp,
                                lineHeight = if (compactError) 14.5.sp else 17.5.sp,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.padding(if (compactError) 4.dp else 8.dp),
                            )
                        }
                    }
                }
            }
        }
        if (showCapsule) {
            Row(
                Modifier.widthIn(max = statusCapsuleMax)
                    .clip(RoundedCornerShape(999.dp))
                    .background(c.background.copy(alpha = .55f))
                    .border(1.dp, dotColor.copy(alpha = .35f), RoundedCornerShape(999.dp))
                    .padding(horizontal = 10.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                Box(Modifier.size(6.dp).clip(CircleShape).background(dotColor))
                Text(
                    liveStatus,
                    color = c.foreground,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
            }
        }
    }
}
