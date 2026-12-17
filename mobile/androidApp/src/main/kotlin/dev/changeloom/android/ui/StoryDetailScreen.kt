package dev.changeloom.android.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.BookmarkBorder
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.DoneAll
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.MarkEmailUnread
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.NotInterested
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.ThumbUp
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.changeloom.android.BuildConfig
import dev.changeloom.android.R
import dev.changeloom.android.telemetry.AppLog
import dev.changeloom.android.ui.components.BannerTone
import dev.changeloom.android.ui.components.EmptyState
import dev.changeloom.android.ui.components.Eyebrow
import dev.changeloom.android.ui.components.KeyPoints
import dev.changeloom.android.ui.components.KindPill
import dev.changeloom.android.ui.components.PrimaryButton
import dev.changeloom.android.ui.components.ScreenBackdrop
import dev.changeloom.android.ui.components.SeverityDot
import dev.changeloom.android.ui.components.SkeletonBlock
import dev.changeloom.android.ui.components.StatusBanner
import dev.changeloom.android.ui.components.StoryImage
import dev.changeloom.android.ui.components.TopicChip
import dev.changeloom.android.ui.components.enter
import dev.changeloom.android.ui.theme.ChangeloomTextStyles
import dev.changeloom.android.ui.theme.ChangeloomTheme
import dev.changeloom.android.ui.theme.Durations
import dev.changeloom.android.ui.theme.Radius
import dev.changeloom.android.ui.theme.Spacing
import dev.changeloom.android.ui.theme.ThemeMode
import dev.changeloom.android.ui.theme.expoTween
import dev.changeloom.android.ui.theme.kindColor
import dev.changeloom.android.ui.theme.severityColor
import dev.changeloom.shared.data.Story
import dev.changeloom.shared.data.StorySource
import dev.changeloom.shared.data.StorySummary
import dev.changeloom.shared.data.StoryThreadItem
import org.koin.androidx.compose.koinViewModel
import org.koin.core.parameter.parametersOf
import java.net.URI
import java.net.URISyntaxException
import java.time.Instant
import java.time.format.DateTimeParseException

private val LONG_FORM_KINDS = setOf("article", "research", "policy")

@Composable
internal fun StoryDetailScreen(id: Long, onBack: () -> Unit, onOpenStory: (Long) -> Unit, paneMode: Boolean = false) {
    val vm: StoryDetailViewModel = koinViewModel(key = "story-$id") { parametersOf(id) }
    val state by vm.state.collectAsStateWithLifecycle()
    val cached by vm.cached.collectAsStateWithLifecycle()
    val context = LocalContext.current

    // Report foreground reading dwell time when leaving the story so the ranker learns deep reads.
    DisposableEffect(id) {
        val startedAt = SystemClock.elapsedRealtime()
        onDispose {
            val dwellMs = (SystemClock.elapsedRealtime() - startedAt).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            if (dwellMs >= MIN_DWELL_MS) vm.recordDwell(dwellMs)
        }
    }

    StoryDetailContent(
        state = state,
        placeholder = cached,
        isRead = cached?.isRead,
        onBack = onBack,
        onOpenStory = onOpenStory,
        paneMode = paneMode,
        onRetry = vm::load,
        onToggleSave = { state.story?.let { vm.setBookmarked(!it.isBookmarked) } },
        onToggleRead = { cached?.let { vm.setRead(!it.isRead) } },
        onShare = {
            context.shareStory(it)
            vm.shared()
        },
        onSourceOpen = { vm.sourceClicked() },
        onMoreLikeThis = {
            vm.moreLikeThis()
            Toast.makeText(context, R.string.more_like_this_story, Toast.LENGTH_SHORT).show()
        },
        onNotInterested = if (cached != null) {
            {
                vm.notInterested()
                onBack()
            }
        } else {
            null
        },
    )
}

@Composable
internal fun StoryDetailContent(
    state: StoryDetailState,
    placeholder: StorySummary?,
    isRead: Boolean?,
    onBack: () -> Unit,
    onOpenStory: (Long) -> Unit,
    onRetry: () -> Unit,
    onToggleSave: () -> Unit,
    onToggleRead: () -> Unit,
    onShare: (Story) -> Unit,
    paneMode: Boolean = false,
    onSourceOpen: () -> Unit = {},
    onMoreLikeThis: (() -> Unit)? = null,
    onNotInterested: (() -> Unit)? = null,
) {
    val c = ChangeloomTheme.colors
    val story = state.story
    val hero = story?.asSummary() ?: placeholder
    val scroll = rememberScrollState()
    val uriHandler = LocalUriHandler.current
    val context = LocalContext.current
    val thread = remember(story) { story?.let(::threadEntries).orEmpty() }
    val topicName = LocalTopicName.current

    Box(Modifier.fillMaxSize().background(c.bg)) {
        ScreenBackdrop(Modifier.matchParentSize(), glow = hero?.let { kindColor(it.kind) } ?: c.primary, gridFade = DETAIL_GRID_FADE)
        if (hero == null && !state.loading) {
            EmptyState(
                title = stringResource(R.string.story_load_failed),
                message = state.error ?: stringResource(R.string.check_connection),
                modifier = Modifier.align(Alignment.Center),
                action = { PrimaryButton(stringResource(R.string.retry), onRetry, icon = Icons.Rounded.Refresh) },
            )
        } else {
            // App rule: the page scrolls between the status bar and the navigation bar, never under them.
            Column(
                Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Bottom))
                    .testTag("story_detail")
                    .verticalScroll(scroll),
            ) {
                Column(Modifier.readableWidth()) {
                    // Zone 1: Calm, focused header (optional 16:9 photo, kind + time, title).
                    if (hero != null) {
                        DetailHero(hero, showLoadingSummary = story == null && state.loading)
                    } else {
                        HeroSkeleton()
                    }
                    // Zone 2 & 3: Cohesive story body + quiet footer (sources, thread, topics).
                    Column(Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)).padding(horizontal = Spacing.gutter)) {
                        when {
                            story != null -> {
                                if (story.actionRequired) {
                                    ActionCallout(
                                        note = story.actionNote?.takeIf { it.isNotBlank() }
                                            ?: stringResource(R.string.action_needed_fallback),
                                        modifier = Modifier.padding(bottom = 20.dp).enter(LEDE_ENTER_DELAY),
                                    )
                                }
                                if (story.kind in LONG_FORM_KINDS && story.keyPoints.isNotEmpty()) {
                                    AtAGlanceCard(
                                        points = story.keyPoints,
                                        modifier = Modifier.padding(bottom = 20.dp).enter(LEDE_ENTER_DELAY),
                                    )
                                }
                                MarkdownText(story.bodyMd, Modifier.enter(BODY_ENTER_DELAY))

                                // Quiet footer: sources, optional thread, and topics.
                                if (story.sources.isNotEmpty() || thread.isNotEmpty() || story.topics.isNotEmpty()) {
                                    HorizontalDivider(Modifier.padding(top = 28.dp, bottom = 20.dp), color = c.line)
                                }
                                if (story.sources.isNotEmpty()) {
                                    SourceChips(
                                        sources = story.sources,
                                        onOpen = { url ->
                                            onSourceOpen()
                                            uriHandler.openOrToast(url, context)
                                        },
                                        modifier = Modifier.enter(SOURCES_ENTER_DELAY),
                                    )
                                }
                                if (thread.isNotEmpty()) {
                                    StoryThread(
                                        entries = thread,
                                        onOpen = onOpenStory,
                                        modifier = Modifier.padding(top = 24.dp).enter(SOURCES_ENTER_DELAY),
                                    )
                                }
                                if (story.topics.isNotEmpty()) {
                                    FlowRow(
                                        Modifier.padding(top = 24.dp).enter(SOURCES_ENTER_DELAY),
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) { story.topics.forEach { TopicChip(topicName(it)) } }
                                }
                            }
                            state.loading -> BodySkeleton()
                            else -> StatusBanner(
                                state.error ?: stringResource(R.string.story_load_failed),
                                Icons.Rounded.ErrorOutline,
                                tone = BannerTone.Error,
                                actionLabel = stringResource(R.string.retry),
                                onAction = onRetry,
                            )
                        }
                    }
                    Spacer(Modifier.height(ACTION_BAR_SPACE))
                }
            }
        }
        DetailTopBar(
            title = hero?.title,
            scroll = scroll,
            onBack = onBack,
            showBack = !paneMode,
            boosted = state.boosted,
            onMoreLikeThis = if (story != null) onMoreLikeThis else null,
            onNotInterested = if (story != null) onNotInterested else null,
            modifier = Modifier.align(Alignment.TopCenter),
        )
        AnimatedVisibility(
            story != null,
            Modifier.align(Alignment.BottomCenter),
            enter = fadeIn(expoTween(Durations.SLOW)) + slideInVertically(expoTween(Durations.SLOW)) { it },
            exit = fadeOut(expoTween(Durations.FAST)),
        ) {
            if (story != null) {
                DetailActionBar(
                    saved = story.isBookmarked,
                    read = isRead,
                    onToggleSave = onToggleSave,
                    onToggleRead = onToggleRead,
                    onShare = { onShare(story) },
                )
            }
        }
    }
}

/**
 * Calm Zone 1 header: optional 16:9 photo, compact kind + time (+ high/critical severity only), and
 * the shared title. Does not repeat the feed summary once the full story has loaded.
 */
@Composable
private fun DetailHero(story: StorySummary, showLoadingSummary: Boolean) {
    val c = ChangeloomTheme.colors
    val severity = story.severity
    val showSeverity = severity == "high" || severity == "critical"
    Column(Modifier.fillMaxWidth().padding(heroPadding())) {
        if (!story.imageUrl.isNullOrBlank()) {
            StoryImage(
                imageUrl = story.imageUrl,
                contentDescription = null,
                modifier = Modifier.padding(bottom = 18.dp),
                shape = Radius.lg,
            )
        }
        Row(Modifier.enter(0), verticalAlignment = Alignment.CenterVertically) {
            KindPill(story.kind)
            Eyebrow(" · " + relativeTime(story.publishedAt), Modifier.weight(1f, fill = false))
            if (showSeverity) {
                SeverityDot(severity, Modifier.padding(start = 6.dp))
                Eyebrow(severity.orEmpty(), color = severityColor(severity))
            }
        }
        Spacer(Modifier.height(14.dp))
        Text(
            story.title,
            Modifier.sharedStoryTitle(story.id).semantics { heading() },
            style = MaterialTheme.typography.headlineMedium,
            color = c.fg,
        )
        if (showLoadingSummary) {
            Spacer(Modifier.height(12.dp))
            Text(story.summary, style = MaterialTheme.typography.bodyLarge, color = c.fgMuted)
        }
    }
}

/** Single high-signal callout replacing separate Breaking / Action / Affected sections. */
@Composable
private fun ActionCallout(note: String, modifier: Modifier = Modifier) {
    val c = ChangeloomTheme.colors
    Column(
        modifier
            .fillMaxWidth()
            .clip(Radius.lg)
            .background(c.amber.copy(alpha = 0.10f))
            .border(1.dp, c.amber.copy(alpha = 0.35f), Radius.lg)
            .padding(horizontal = 14.dp, vertical = 12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(Icons.Rounded.Build, contentDescription = null, tint = c.amber, modifier = Modifier.size(15.dp))
            Eyebrow(stringResource(R.string.action_needed), color = c.amber)
        }
        Spacer(Modifier.height(6.dp))
        Text(note, style = MaterialTheme.typography.bodyMedium, color = c.fg)
    }
}

/** Compact takeaways shown only on longer explainers (article / research / policy). */
@Composable
private fun AtAGlanceCard(points: List<String>, modifier: Modifier = Modifier) {
    val c = ChangeloomTheme.colors
    Column(
        modifier
            .fillMaxWidth()
            .clip(Radius.lg)
            .background(c.surface)
            .border(1.dp, c.line, Radius.lg)
            .padding(horizontal = 14.dp, vertical = 12.dp),
    ) {
        Eyebrow(stringResource(R.string.at_a_glance), color = c.primaryText)
        Spacer(Modifier.height(8.dp))
        KeyPoints(points)
    }
}

/** Room for the floating top bar above the hero (the page already starts below the status bar), and side insets. */
@Composable
private fun heroPadding(): PaddingValues {
    val safe = WindowInsets.safeDrawing.asPaddingValues()
    val direction = LocalLayoutDirection.current
    return PaddingValues(
        start = safe.calculateStartPadding(direction) + Spacing.gutter,
        end = safe.calculateEndPadding(direction) + Spacing.gutter,
        top = TOP_BAR_HEIGHT + 8.dp,
        bottom = 18.dp,
    )
}

@Composable
private fun HeroSkeleton() {
    Column(Modifier.padding(heroPadding())) {
        SkeletonBlock(Modifier.width(96.dp).clip(Radius.pill), height = 22.dp)
        Spacer(Modifier.height(16.dp))
        SkeletonBlock(Modifier.fillMaxWidth(0.95f), height = 26.dp)
        Spacer(Modifier.height(8.dp))
        SkeletonBlock(Modifier.fillMaxWidth(0.7f), height = 26.dp)
    }
}

@Composable
private fun BodySkeleton() {
    Column(Modifier.padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        repeat(BODY_SKELETON_LINES) { i -> SkeletonBlock(Modifier.fillMaxWidth(if (i % 3 == 2) 0.7f else 1f)) }
    }
}

/**
 * Back button, collapsed title on scroll, optional feedback overflow menu, and a 2dp reading
 * progress bar drawn directly from [scroll] without recomposing.
 */
@Composable
private fun DetailTopBar(
    title: String?,
    scroll: ScrollState,
    onBack: () -> Unit,
    showBack: Boolean,
    boosted: Boolean,
    onMoreLikeThis: (() -> Unit)?,
    onNotInterested: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val c = ChangeloomTheme.colors
    val brand = ChangeloomTheme.gradients.brandHorizontal
    val collapseAt = with(LocalDensity.current) { TITLE_COLLAPSE_OFFSET.toPx() }
    val scrolled by remember { derivedStateOf { scroll.value > 0 } }
    val collapsed by remember { derivedStateOf { scroll.value > collapseAt } }
    val glass by animateFloatAsState(if (scrolled) 1f else 0f, expoTween(), label = "topBarGlass")
    var menuOpen by remember { mutableStateOf(false) }
    val hasMenu = (!boosted && onMoreLikeThis != null) || onNotInterested != null

    Column(modifier.fillMaxWidth().drawBehind { drawRect(c.navGlass, alpha = glass) }) {
        Row(
            Modifier
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top))
                .height(TOP_BAR_HEIGHT)
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (showBack) {
                Box(
                    Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(c.navGlass)
                        .border(1.dp, c.line, CircleShape)
                        .clickable(role = Role.Button, onClickLabel = stringResource(R.string.back), onClick = onBack),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.back), tint = c.fg, modifier = Modifier.size(20.dp))
                }
            }
            Box(Modifier.weight(1f)) {
                androidx.compose.animation.AnimatedVisibility(
                    visible = collapsed && title != null,
                    enter = fadeIn(expoTween()) + slideInVertically(expoTween()) { it / 2 },
                    exit = fadeOut(expoTween(Durations.FAST)),
                ) {
                    Text(
                        title.orEmpty(),
                        Modifier.padding(start = 14.dp, end = 8.dp),
                        style = MaterialTheme.typography.titleSmall,
                        color = c.fg,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (hasMenu) {
                Box {
                    Box(
                        Modifier
                            .size(40.dp)
                            .clip(CircleShape)
                            .background(c.navGlass)
                            .border(1.dp, c.line, CircleShape)
                            .clickable(role = Role.Button, onClickLabel = stringResource(R.string.story_actions)) { menuOpen = true },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(Icons.Rounded.MoreVert, contentDescription = stringResource(R.string.story_actions), tint = c.fg, modifier = Modifier.size(20.dp))
                    }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }, containerColor = c.elevated) {
                        if (!boosted && onMoreLikeThis != null) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.more_like_this), color = c.fg) },
                                onClick = {
                                    menuOpen = false
                                    onMoreLikeThis()
                                },
                                leadingIcon = { Icon(Icons.Rounded.ThumbUp, contentDescription = null, tint = c.fgMuted) },
                            )
                        }
                        if (onNotInterested != null) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.not_interested), color = c.fg) },
                                onClick = {
                                    menuOpen = false
                                    onNotInterested()
                                },
                                leadingIcon = { Icon(Icons.Rounded.NotInterested, contentDescription = null, tint = c.fgMuted) },
                            )
                        }
                    }
                }
            }
        }
        Spacer(
            Modifier
                .fillMaxWidth()
                .height(2.dp)
                .drawBehind {
                    drawRect(c.line, alpha = glass)
                    val progress = if (scroll.maxValue > 0) scroll.value.toFloat() / scroll.maxValue else 0f
                    if (progress > 0f) drawRect(brand, size = Size(size.width * progress, size.height))
                },
        )
    }
}

/** Compact tappable source pills instead of heavy numbered cards. */
@Composable
private fun SourceChips(sources: List<StorySource>, onOpen: (String) -> Unit, modifier: Modifier = Modifier) {
    val c = ChangeloomTheme.colors
    Column(modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Eyebrow(stringResource(R.string.sources_count, sources.size), heading = true)
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            sources.forEach { source ->
                Row(
                    Modifier
                        .clip(Radius.pill)
                        .background(c.surface)
                        .border(1.dp, c.line, Radius.pill)
                        .clickable(role = Role.Button, onClickLabel = stringResource(R.string.open_source, source.name)) { onOpen(source.url) }
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        source.name.ifBlank { hostOf(source.url) },
                        style = MaterialTheme.typography.labelLarge,
                        color = c.fg,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Icon(Icons.AutoMirrored.Rounded.OpenInNew, contentDescription = null, tint = c.fgSubtle, modifier = Modifier.size(14.dp))
                }
            }
        }
    }
}

/** One row of a story's thread; [current] is the open story. */
internal data class ThreadEntry(val id: Long, val title: String, val version: String?, val publishedAt: String, val current: Boolean)

/** The open story among its thread, newest first; empty when the story has no thread. */
internal fun threadEntries(story: Story): List<ThreadEntry> {
    if (story.thread.isEmpty()) return emptyList()
    val current = ThreadEntry(story.id, story.title, story.version, story.publishedAt, current = true)
    return (story.thread.map { ThreadEntry(it.id, it.title, it.version, it.publishedAt, current = false) } + current)
        .sortedWith(compareByDescending<ThreadEntry> { instantOrNull(it.publishedAt) }.thenByDescending { it.id })
}

private fun instantOrNull(timestamp: String): Instant? = try {
    Instant.parse(timestamp)
} catch (e: DateTimeParseException) {
    null
}

/** A compact vertical timeline of related stories for the same project or CVE. */
@Composable
private fun StoryThread(entries: List<ThreadEntry>, onOpen: (Long) -> Unit, modifier: Modifier = Modifier) {
    val c = ChangeloomTheme.colors
    Column(modifier) {
        Eyebrow(stringResource(R.string.earlier_on_this), heading = true)
        Spacer(Modifier.height(8.dp))
        entries.forEachIndexed { i, entry ->
            val first = i == 0
            val last = i == entries.lastIndex
            val dot = if (entry.current) c.primary else c.fgSubtle
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(Radius.md)
                    .then(
                        if (entry.current) {
                            Modifier.background(c.primary.copy(alpha = 0.08f))
                        } else {
                            Modifier.clickable(role = Role.Button, onClickLabel = stringResource(R.string.open_story)) { onOpen(entry.id) }
                        },
                    )
                    .drawBehind {
                        val x = THREAD_RAIL_X.toPx()
                        val dotY = THREAD_DOT_Y.toPx()
                        val top = if (first) dotY else 0f
                        val bottom = if (last) dotY else size.height
                        if (bottom > top) drawLine(c.line, Offset(x, top), Offset(x, bottom), strokeWidth = 2.dp.toPx())
                        drawCircle(dot, radius = (if (entry.current) 5.dp else 3.5.dp).toPx(), center = Offset(x, dotY))
                    }
                    .padding(start = THREAD_RAIL_X * 2, end = 12.dp, top = 8.dp, bottom = 8.dp),
            ) {
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (entry.version != null) {
                            Text(entry.version, style = ChangeloomTextStyles.code, color = if (entry.current) c.primaryText else c.fgMuted)
                            Spacer(Modifier.width(8.dp))
                        }
                        Eyebrow(relativeTime(entry.publishedAt))
                        if (entry.current) {
                            Spacer(Modifier.width(8.dp))
                            Eyebrow(stringResource(R.string.story_thread_current), color = c.primaryText)
                        }
                    }
                    Spacer(Modifier.height(2.dp))
                    Text(
                        entry.title,
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (entry.current) c.fg else c.fgMuted,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/** Floating glass pill with Save, Read (only when [read] is known) and Share. */
@Composable
private fun DetailActionBar(saved: Boolean, read: Boolean?, onToggleSave: () -> Unit, onToggleRead: () -> Unit, onShare: () -> Unit) {
    val c = ChangeloomTheme.colors
    Row(
        Modifier
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
            .padding(bottom = 16.dp)
            .shadow(24.dp, Radius.pill, ambientColor = Color.Black.copy(alpha = 0.2f), spotColor = Color.Black.copy(alpha = 0.35f))
            .clip(Radius.pill)
            .background(c.navGlass)
            .border(1.dp, c.lineStrong, Radius.pill)
            .padding(6.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        ActionItem(
            if (saved) Icons.Rounded.Bookmark else Icons.Rounded.BookmarkBorder,
            stringResource(if (saved) R.string.saved else R.string.save),
            actionLabel = stringResource(if (saved) R.string.remove_from_saved else R.string.save),
            active = saved,
            toggle = true,
            onClick = onToggleSave,
        )
        if (read != null) {
            ActionItem(
                if (read) Icons.Rounded.DoneAll else Icons.Rounded.MarkEmailUnread,
                stringResource(if (read) R.string.read else R.string.unread),
                actionLabel = stringResource(if (read) R.string.mark_unread else R.string.mark_read),
                active = read,
                toggle = true,
                onClick = onToggleRead,
            )
        }
        ActionItem(Icons.Rounded.Share, stringResource(R.string.share), actionLabel = stringResource(R.string.share), active = false, toggle = false, onClick = onShare)
    }
}

@Composable
private fun ActionItem(icon: ImageVector, label: String, actionLabel: String, active: Boolean, toggle: Boolean, onClick: () -> Unit) {
    val c = ChangeloomTheme.colors
    val haptics = LocalHapticFeedback.current
    val fg by animateColorAsState(if (active) c.primaryText else c.fg, expoTween(), label = "actionFg")
    val bg by animateColorAsState(if (active) c.primary.copy(alpha = 0.16f) else Color.Transparent, expoTween(), label = "actionBg")
    Row(
        Modifier
            .clip(Radius.pill)
            .background(bg)
            .clickable(role = Role.Button, onClickLabel = actionLabel) {
                if (toggle) haptics.performHapticFeedback(if (active) HapticFeedbackType.ToggleOff else HapticFeedbackType.ToggleOn)
                onClick()
            }
            .height(48.dp)
            .padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Crossfade(icon, label = "actionIcon") { Icon(it, contentDescription = null, tint = fg, modifier = Modifier.size(20.dp)) }
        Text(label, style = MaterialTheme.typography.labelLarge, color = fg)
    }
}

private fun Story.asSummary() = StorySummary(
    id, title, summary, kind, severity, importance, publishedAt, topics, isRead, readAt, isBookmarked,
    keyPoints = keyPoints,
    actionRequired = actionRequired,
    actionNote = actionNote,
    imageUrl = imageUrl,
    imageWidth = imageWidth,
    imageHeight = imageHeight,
    addedAt = addedAt,
)

/** "https://www.kotlinlang.org/docs" → "kotlinlang.org"; the raw URL if it won't parse. */
private fun hostOf(url: String): String = try {
    URI(url).host?.removePrefix("www.") ?: url
} catch (e: URISyntaxException) {
    url
}

/** Opens [url] in another app; with no app for it (or a malformed link) shows a toast instead of crashing. */
private fun UriHandler.openOrToast(url: String, context: Context) {
    try {
        openUri(url)
    } catch (e: ActivityNotFoundException) {
        cannotOpen(context, e)
    } catch (e: IllegalArgumentException) {
        // Compose's handler rethrows ActivityNotFoundException as this.
        cannotOpen(context, e)
    }
}

private fun cannotOpen(context: Context, error: Exception) {
    AppLog.w("StoryDetail", "No app could open a source link", error)
    Toast.makeText(context, R.string.cannot_open_link, Toast.LENGTH_SHORT).show()
}

private fun Context.shareStory(story: Story) {
    val text = listOf(story.title, "https://${BuildConfig.LINK_HOST}/s/${story.id}").joinToString("\n\n")
    val send = Intent(Intent.ACTION_SEND)
        .setType("text/plain")
        .putExtra(Intent.EXTRA_SUBJECT, story.title)
        .putExtra(Intent.EXTRA_TEXT, text)
    startActivity(Intent.createChooser(send, null))
}

private fun previewStory(): Story = previewStories()[0].let {
    Story(
        it.id, it.title, it.summary, it.kind, it.severity, it.importance, it.publishedAt, it.topics,
        isRead = true, bodyMd = PREVIEW_MARKDOWN, isBookmarked = true,
        actionRequired = true,
        actionNote = "Upgrade to Kotlin 2.4.0 to enable K2 incremental build fixes.",
        version = "2.4.0",
        thread = listOf(
            StoryThreadItem(it.id + 100, "Kotlin 2.4.10 fixes K2 incremental builds", "release", publishedAt = Instant.now().toString(), version = "2.4.10"),
            StoryThreadItem(it.id + 101, "Kotlin 2.3.0: guard conditions are stable", "release", publishedAt = "2026-06-12T09:00:00Z", isRead = true, version = "2.3.0"),
        ),
        sources = listOf(
            StorySource("https://kotlinlang.org/docs/whatsnew24.html", "What's new in Kotlin 2.4"),
            StorySource("https://github.com/JetBrains/kotlin/releases", "JetBrains/kotlin releases"),
        ),
    )
}

@Composable
private fun DetailPreview(state: StoryDetailState, placeholder: StorySummary? = null, isRead: Boolean? = true) = StoryDetailContent(
    state, placeholder, isRead, onBack = {}, onOpenStory = {}, onRetry = {}, onToggleSave = {}, onToggleRead = {}, onShare = {},
)

@Preview(name = "Detail, dark", heightDp = 1200)
@Composable
private fun DetailDark() = ChangeloomTheme(ThemeMode.Dark) { DetailPreview(StoryDetailState(loading = false, story = previewStory())) }

@Preview(name = "Detail, light, not in timeline", heightDp = 1200)
@Composable
private fun DetailLight() = ChangeloomTheme(ThemeMode.Light) {
    DetailPreview(StoryDetailState(loading = false, story = previewStory().copy(kind = "security", severity = "critical")), isRead = null)
}

@Preview(name = "Detail, loading from feed, dark", heightDp = 900)
@Composable
private fun DetailLoadingDark() = ChangeloomTheme(ThemeMode.Dark) { DetailPreview(StoryDetailState(), placeholder = previewStories()[1]) }

@Preview(name = "Detail, error, light", heightDp = 700)
@Composable
private fun DetailErrorLight() = ChangeloomTheme(ThemeMode.Light) {
    DetailPreview(StoryDetailState(loading = false, error = "Unable to reach changeloom.dev"), isRead = null)
}

private val TOP_BAR_HEIGHT = 56.dp
private val ACTION_BAR_SPACE = 104.dp
private val TITLE_COLLAPSE_OFFSET = 180.dp
private const val DETAIL_GRID_FADE = 0.3f
private const val LEDE_ENTER_DELAY = 220
private const val BODY_ENTER_DELAY = 300
private const val SOURCES_ENTER_DELAY = 380
private const val BODY_SKELETON_LINES = 6
private const val MIN_DWELL_MS = 1_500
private val THREAD_RAIL_X = 12.dp
private val THREAD_DOT_Y = 17.dp
