package tv.prism.ui.search

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import tv.prism.sources.Plugin
import tv.prism.ui.widgets.AuraIconButton
import tv.prism.ui.widgets.AuraVisualTier
import tv.prism.ui.widgets.FocusAnchor
import tv.prism.ui.widgets.Input
import tv.prism.ui.widgets.LocalAuraVisualTier
import tv.prism.ui.widgets.LocalFocusRevealInScroll
import tv.prism.ui.widgets.LocalPageBodyWidth
import tv.prism.ui.widgets.LocalPrismColors
import tv.prism.ui.widgets.PhoneFillButton
import tv.prism.ui.widgets.PlatformAction
import tv.prism.ui.widgets.PlatformIcon
import tv.prism.ui.widgets.PrismAction
import tv.prism.ui.widgets.PrismLink
import tv.prism.ui.widgets.auraFocus
import tv.prism.ui.widgets.focusAnchor
import tv.prism.ui.widgets.horizontalStripWheelScroll
import tv.prism.ui.widgets.keepFocusVisible
import tv.prism.ui.widgets.rememberEdgeBringIntoViewSpec
import tv.prism.ui.widgets.requestIfAttached
import tv.prism.ui.widgets.tvClickable

@OptIn(ExperimentalComposeUiApi::class, ExperimentalFoundationApi::class)
@Composable
internal fun SearchInputAndFilters(
    keyword: String,
    busy: Boolean,
    actionBlocked: Boolean,
    searchFiltersOpen: Boolean,
    searchType: String,
    searchSources: Set<String>,
    searchTypeOptions: List<Pair<String, String>>,
    activePlugins: List<Plugin>,
    focus: SearchPageFocus,
    searchContentFocus: FocusAnchor,
    clearHistoryFocus: FocusAnchor,
    phoneFillFocus: FocusAnchor,
    pageScope: CoroutineScope,
    ime: SoftwareKeyboardController?,
    resultMotion: Boolean,
    shouldAutoFocus: () -> Boolean,
    chipAnchor: (String) -> FocusAnchor,
    chipRequester: (String) -> FocusRequester?,
    revealOnDown: (FocusAnchor) -> Modifier,
    onEditDraft: (String) -> Unit,
    onShowFilters: (Boolean) -> Unit,
    onSubmitSearch: (String) -> Unit,
    actions: SearchPageActions,
    includeInput: Boolean = true,
    includeFilters: Boolean = true,
    compactFilters: Boolean = false,
) {
    val c = LocalPrismColors.current
    val pageBodyWidth = LocalPageBodyWidth.current
    val mobileSearch = pageBodyWidth < 540.dp && !compactFilters
    val sourceRowState = rememberLazyListState()
    if (mobileSearch) {
        if (includeInput) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Input(
                    keyword,
                    onEditDraft,
                    "搜索歌曲、歌手、专辑或歌单",
                    Modifier.weight(1f).focusAnchor(focus.input).focusProperties {
                        val downReq = chipRequester(searchType)
                            ?: (if (searchContentFocus.attached) searchContentFocus.requester else null)
                        if (downReq != null) down = downReq
                        up = focus.nav
                    },
                    manualKeyboard = true,
                    onSubmit = { if (!busy && keyword.isNotBlank()) onSubmitSearch(keyword) },
                    downTarget =
                        if (chipAnchor(searchType).attached) chipAnchor(searchType)
                        else searchContentFocus,
                )
                val searchBtnShape = RoundedCornerShape(12.dp)
                Box(
                    Modifier.height(42.dp)
                        .focusProperties {
                            up = focus.nav
                            if (focus.input.attached) left = focus.input.requester
                            right = if (phoneFillFocus.attached) phoneFillFocus.requester else FocusRequester.Cancel
                            val downReq = chipRequester(searchType)
                                ?: (if (searchContentFocus.attached) searchContentFocus.requester else null)
                            if (downReq != null) down = downReq
                        }
                        .auraFocus(shape = searchBtnShape, scale = 1f, ring = Color(0xFFFFF8EC))
                        .clip(searchBtnShape)
                        .background(c.accent)
                        .tvClickable(
                            onClick = {
                                if (!busy) {
                                    ime?.hide()
                                    if (keyword.isBlank()) {
                                        if (shouldAutoFocus()) focus.input.requestIfAttached()
                                    } else onSubmitSearch(keyword)
                                }
                            },
                            role = Role.Button,
                        )
                        .padding(horizontal = 16.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        if (busy) "搜索中" else "搜索",
                        color = c.onAccent,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                    )
                }
                PhoneFillButton(
                    "手机代填搜索词",
                    {
                        actions.fillOnPhone(keyword) {
                            pageScope.launch {
                                repeat(2) { withFrameNanos {} }
                                if (shouldAutoFocus() && !phoneFillFocus.requestIfAttached()) focus.input.requestIfAttached()
                            }
                        }
                    },
                    Modifier.focusAnchor(phoneFillFocus).focusProperties {
                        up = focus.nav
                        val downReq = chipRequester(searchType)
                            ?: (if (searchContentFocus.attached) searchContentFocus.requester else null)
                        if (downReq != null) down = downReq
                    },
                )
            }
        }
        if (!includeFilters) return
        // Row 1: Type underline tabs (歌曲 / 歌手 / 专辑 / 歌单) — directional keys browse only, OK/tap commits
        Row(
            Modifier.fillMaxWidth().padding(top = if (includeInput) 10.dp else 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            searchTypeOptions.forEachIndexed { index, (type, label) ->
                val isSelected = searchType == type
                val tabShape = RoundedCornerShape(10.dp)
                Column(
                    Modifier.focusAnchor(chipAnchor(type))
                        .keepFocusVisible()
                        .focusProperties {
                            if (focus.input.attached) up = focus.input.requester
                            left = if (index == 0) FocusRequester.Cancel
                            else chipRequester(searchTypeOptions[index - 1].first) ?: FocusRequester.Cancel
                            right = if (index < searchTypeOptions.lastIndex)
                                chipRequester(searchTypeOptions[index + 1].first) ?: FocusRequester.Cancel
                            else FocusRequester.Cancel
                            val downReq = when {
                                focus.source.attached -> focus.source.requester
                                focus.chips.attached -> focus.chips.requester
                                searchContentFocus.attached -> searchContentFocus.requester
                                else -> null
                            }
                            if (downReq != null) down = downReq
                        }
                        .auraFocus(shape = tabShape, scale = 1f)
                        .clip(tabShape)
                        .semantics { this.selected = isSelected }
                        .tvClickable(
                            onClick = {
                                if (searchType != type && !actionBlocked) {
                                    actions.changeType(type, false)
                                }
                            },
                            role = Role.Tab,
                        )
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        label,
                        color = if (isSelected) c.foreground else c.muted,
                        fontSize = 15.sp,
                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                        maxLines = 1,
                    )
                    Spacer(Modifier.height(5.dp))
                    Box(
                        Modifier.width(20.dp)
                            .height(2.5.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .background(if (isSelected) c.accent else Color.Transparent),
                    )
                }
            }
        }
        // Row 2: Always-visible horizontal source strip (全部 / 网易云 / QQ音乐 ...)
        val chipUpDownProps = Modifier.focusProperties {
            val upReq = chipRequester(searchType) ?: (if (focus.input.attached) focus.input.requester else null)
            if (upReq != null) up = upReq
            if (searchContentFocus.attached) down = searchContentFocus.requester
        }
        CompositionLocalProvider(
            LocalBringIntoViewSpec provides rememberEdgeBringIntoViewSpec(12.dp),
            LocalFocusRevealInScroll provides true,
        ) {
            LazyRow(
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                state = sourceRowState,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(horizontal = 2.dp, vertical = 3.dp),
            ) {
                item {
                    val allSelected = searchSources.isEmpty()
                    val chipShape = RoundedCornerShape(999.dp)
                    Box(
                        Modifier.focusAnchor(focus.source)
                            .keepFocusVisible()
                            .then(chipUpDownProps)
                            .focusProperties {
                                left = FocusRequester.Cancel
                                if (activePlugins.isEmpty()) {
                                    // allow moving right to 添加音源
                                }
                            }
                            .auraFocus(shape = chipShape, scale = 1f, ring = if (allSelected) c.foreground else c.accent)
                            .clip(chipShape)
                            .background(if (allSelected) c.accent.copy(alpha = .18f) else c.panel.copy(alpha = .75f))
                            .border(1.dp, if (allSelected) c.accent.copy(alpha = .48f) else c.line.copy(alpha = .6f), chipShape)
                            .semantics { this.selected = allSelected }
                            .tvClickable(onClick = { if (!actionBlocked) actions.selectSource(null) }, role = Role.Checkbox)
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            "全部",
                            color = if (allSelected) c.accent else c.muted,
                            fontSize = 12.sp,
                            fontWeight = if (allSelected) FontWeight.SemiBold else FontWeight.Normal,
                            maxLines = 1,
                        )
                    }
                }
                itemsIndexed(activePlugins) { idx, p ->
                    val isSelected = p.id in searchSources
                    val chipShape = RoundedCornerShape(999.dp)
                    Row(
                        Modifier.then(if (idx == 0) Modifier.focusAnchor(focus.chips) else Modifier)
                            .keepFocusVisible()
                            .then(chipUpDownProps)
                            .focusProperties {
                                if (idx == activePlugins.lastIndex) right = FocusRequester.Cancel
                            }
                            .auraFocus(shape = chipShape, scale = 1f, ring = if (isSelected) c.foreground else c.accent)
                            .clip(chipShape)
                            .background(if (isSelected) c.accent.copy(alpha = .18f) else c.panel.copy(alpha = .75f))
                            .border(1.dp, if (isSelected) c.accent.copy(alpha = .48f) else c.line.copy(alpha = .6f), chipShape)
                            .semantics { this.selected = isSelected }
                            .tvClickable(onClick = { if (!actionBlocked) actions.toggleSource(p.id) }, role = Role.Checkbox)
                            .padding(horizontal = 11.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        PlatformIcon(p.platform, Modifier.size(14.dp))
                        Text(
                            p.displayName,
                            color = if (isSelected) c.foreground else c.muted,
                            fontSize = 12.sp,
                            fontWeight = if (isSelected) FontWeight.Medium else FontWeight.Normal,
                            maxLines = 1,
                        )
                    }
                }
                if (activePlugins.isEmpty()) {
                    item {
                        val chipShape = RoundedCornerShape(999.dp)
                        Box(
                            Modifier.keepFocusVisible()
                                .then(chipUpDownProps)
                                .focusProperties { right = FocusRequester.Cancel }
                                .auraFocus(shape = chipShape, scale = 1f)
                                .clip(chipShape)
                                .background(c.panel)
                                .border(1.dp, c.line, chipShape)
                                .tvClickable(onClick = actions.addSource, role = Role.Button)
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                        ) {
                            Text("添加音源", color = c.accent, fontSize = 12.sp, maxLines = 1)
                        }
                    }
                }
            }
        }
        return
    }
    /* Input first, then the source row. The source is a filter on the
       search, not a separate page — you pick it before you type, because
       switching it afterwards silently changes what you're looking at. */
    if (includeInput) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Input(
            keyword,
            onEditDraft,
            "搜索歌曲、歌手、专辑或歌单",
            Modifier.weight(1f).focusAnchor(focus.input).focusProperties {
                /* The list below changes shape, so name the first row
                   explicitly instead of trusting geometry. While a
                   search is still loading there is nothing below yet;
                   letting the geometric search run would drop focus
                   onto the mini player, which is hard to climb back
                   from. Keep the remote in the field until a list
                   exists. */
                /* 下键直达联想／结果；类型条从内容区按上回去。 */
                if (searchContentFocus.attached) down = searchContentFocus.requester
                else chipRequester(searchType)?.let { down = it }
                up = focus.nav
            },
            manualKeyboard = true,
            onSubmit = { if (!busy && keyword.isNotBlank()) onSubmitSearch(keyword) },
            downTarget =
                if (searchContentFocus.attached) searchContentFocus
                else chipAnchor(searchType),
        )
        AuraIconButton(
            "search",
            if (busy) "搜索中" else "搜索",
            {
                /* Do not clearFocus here: this button already holds focus, and
                   clearing it leaves the whole screen without a focus target.
                   Hiding the IME is enough to get it out of the way. */
                if (!busy) {
                    ime?.hide()
                    if (keyword.isBlank()) {
                        if (shouldAutoFocus()) focus.input.requestIfAttached()
                    } else onSubmitSearch(keyword)
                }
            },
            Modifier.focusProperties {
                    if (searchContentFocus.attached) down = searchContentFocus.requester
                    up = focus.nav
                }
                .then(revealOnDown(searchContentFocus)),
            primary = true,
        )
        PhoneFillButton(
            "手机代填搜索词",
            {
                actions.fillOnPhone(keyword) {
                    pageScope.launch {
                        repeat(2) { withFrameNanos {} }
                        if (shouldAutoFocus() && !phoneFillFocus.requestIfAttached()) focus.input.requestIfAttached()
                    }
                }
            },
            Modifier.focusAnchor(phoneFillFocus).focusProperties {
                up = focus.nav
                if (searchContentFocus.attached) down = searchContentFocus.requester
            }.then(revealOnDown(searchContentFocus)),
        )
    }
    }
    if (!includeFilters) return
    /* Filters are footnotes: source sits at the left edge so pressing Up -> Left
       from song results reaches it in one step, and type pills switch on OK rather than
       focus traversal so crossing 歌手 / 专辑 / 歌单 never fires unwanted searches. */
    val firstSelectedSourceIndex =
        remember(activePlugins, searchSources) {
            if (searchSources.isEmpty()) -1
            else activePlugins.indexOfFirst { it.id in searchSources }
        }
    val sourceSummary =
        when {
            searchSources.isEmpty() -> "全部音源"
            searchSources.size == 1 ->
                activePlugins.firstOrNull { it.id in searchSources }?.displayName ?: "音源 1"
            else -> "音源 ${searchSources.size}"
        }
    Row(
        Modifier.fillMaxWidth().padding(top = if (includeInput) 10.dp else 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val tier = LocalAuraVisualTier.current
        val sourceChevDeg by animateFloatAsState(
            if (searchFiltersOpen) 180f else 0f,
            tween(
                if (tier == AuraVisualTier.Lite || !resultMotion) 0 else 200,
                easing = FastOutSlowInEasing,
            ),
            label = "source filter chevron",
        )
        PrismLink(
            sourceSummary,
            {
                /* Opening the row is an invitation to use it, so hand the remote to
                   the chips — but only on the press that opened it. */
                val open = !searchFiltersOpen
                onShowFilters(open)
                if (open) actions.cancelResultsFocus()
                if (open)
                    pageScope.launch {
                        val targetChip = if (firstSelectedSourceIndex >= 0) firstSelectedSourceIndex + 1 else 0
                        repeat(2) { withFrameNanos {} }
                        sourceRowState.scrollToItem(targetChip)
                        withFrameNanos {}
                        if (shouldAutoFocus()) focus.chips.requestIfAttached()
                    }
            },
            Modifier.focusAnchor(focus.source)
                .focusProperties {
                    if (focus.input.attached) up = focus.input.requester
                    left = FocusRequester.Cancel
                    right =
                        searchTypeOptions.firstOrNull()?.let { chipRequester(it.first) }
                            ?: FocusRequester.Cancel
                    if (searchFiltersOpen && focus.chips.attached)
                        down = focus.chips.requester
                    else if (searchContentFocus.attached)
                        down = searchContentFocus.requester
                }
                .then(
                    revealOnDown(
                        if (searchFiltersOpen) focus.chips else searchContentFocus
                    )
                ),
            active = searchFiltersOpen || searchSources.isNotEmpty(),
            trailingIcon = "chev",
            trailingRotation = sourceChevDeg,
        )
        Box(
            Modifier.padding(horizontal = 8.dp)
                .width(1.dp)
                .height(14.dp)
                .background(c.foreground.copy(alpha = .14f)),
        )
        Text(
            "类型",
            color = c.muted,
            fontSize = 10.sp,
            modifier = Modifier.padding(end = 6.dp),
        )
        searchTypeOptions.forEachIndexed { index, (type, label) ->
            PrismLink(
                label,
                {
                    if (searchType != type) {
                        if (!actionBlocked) actions.changeType(type, false)
                    } else {
                        val target = if (searchFiltersOpen) focus.chips else searchContentFocus
                        target.requestIfAttached()
                    }
                },
                Modifier.focusAnchor(chipAnchor(type))
                    .focusProperties {
                        if (focus.input.attached) up = focus.input.requester
                        left =
                            if (index == 0) focus.source.requester
                            else
                                chipRequester(searchTypeOptions[index - 1].first)
                                    ?: focus.source.requester
                        right =
                            if (index < searchTypeOptions.lastIndex)
                                chipRequester(searchTypeOptions[index + 1].first)
                                    ?: FocusRequester.Cancel
                            else if (clearHistoryFocus.attached) clearHistoryFocus.requester
                            else FocusRequester.Cancel
                        val target =
                            if (searchFiltersOpen) focus.chips else searchContentFocus
                        if (target.attached) down = target.requester
                    }
                    .then(
                        revealOnDown(
                            if (searchFiltersOpen) focus.chips else searchContentFocus
                        )
                    ),
                active = searchType == type,
            )
            Spacer(Modifier.width(4.dp))
        }
        Spacer(Modifier.weight(1f))
        if (searchFiltersOpen && activePlugins.size > 1 && pageBodyWidth >= 620.dp) {
            Text(
                "可多选 · 再按一次取消",
                color = c.muted,
                fontSize = 11.sp,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
    if (searchFiltersOpen) {
        Spacer(Modifier.height(12.dp))
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("音源", color = c.muted, fontSize = 10.sp, modifier = Modifier.width(30.dp))
            LazyRow(
                modifier = Modifier.horizontalStripWheelScroll(sourceRowState, pageScope),
                state = sourceRowState,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
            ) {
                val chipVerticalEdges =
                    Modifier.focusProperties {
                            if (focus.source.attached) up = focus.source.requester
                            else if (focus.input.attached) up = focus.input.requester
                            if (searchContentFocus.attached) down = searchContentFocus.requester
                        }
                        .then(revealOnDown(searchContentFocus))
                item {
                    PrismAction(
                        "全部音源",
                        { if (!actionBlocked) actions.selectSource(null) },
                        Modifier.then(
                                if (firstSelectedSourceIndex < 0) Modifier.focusAnchor(focus.chips)
                                else Modifier
                            )
                            .then(chipVerticalEdges)
                            .focusProperties {
                                left = FocusRequester.Cancel
                                if (activePlugins.isEmpty()) right = FocusRequester.Cancel
                            },
                        trailingIcon = if (searchSources.isEmpty()) "check" else null,
                        active = searchSources.isEmpty(),
                    )
                }
                itemsIndexed(activePlugins) { chipIndex, p ->
                    val platform = p.platform
                    val name = p.displayName
                    val isSelected = p.id in searchSources
                    PlatformAction(
                        platform,
                        name,
                        Modifier.then(
                                if (chipIndex == firstSelectedSourceIndex)
                                    Modifier.focusAnchor(focus.chips)
                                else Modifier
                            )
                            .then(chipVerticalEdges)
                            .focusProperties {
                                if (chipIndex == activePlugins.lastIndex)
                                    right = FocusRequester.Cancel
                            },
                        active = isSelected,
                    ) {
                        /* Tap / OK toggles selection directly (unchecking all returns to
                           「全部音源」), matching Phone Remote multi-select with no hidden
                           long-press gesture. */
                        if (!actionBlocked) actions.toggleSource(p.id)
                    }
                }
                if (activePlugins.isEmpty()) {
                    item {
                        PrismAction(
                            "添加音源",
                            actions.addSource,
                            chipVerticalEdges.focusProperties { right = FocusRequester.Cancel },
                        )
                    }
                }
            }
        }
    }
}
