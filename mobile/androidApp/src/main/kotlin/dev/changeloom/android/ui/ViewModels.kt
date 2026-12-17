package dev.changeloom.android.ui

import android.graphics.Bitmap
import androidx.compose.runtime.Immutable
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.changeloom.android.R
import dev.changeloom.android.auth.SessionManager
import dev.changeloom.android.play.ReviewPrompter
import dev.changeloom.android.data.AvatarLoader
import dev.changeloom.android.telemetry.Analytics
import dev.changeloom.android.data.FollowSuggester
import dev.changeloom.android.telemetry.AppLog
import dev.changeloom.android.ui.theme.ThemeMode
import dev.changeloom.android.ui.theme.ThemePreferences
import dev.changeloom.shared.auth.AuthRepository
import dev.changeloom.shared.auth.ReauthRequiredException
import dev.changeloom.shared.auth.SignInMethod
import dev.changeloom.shared.data.ApiException
import dev.changeloom.shared.data.ChangeloomApi
import dev.changeloom.shared.data.CheckState
import dev.changeloom.shared.data.CreateFeedback
import dev.changeloom.shared.data.MeStats
import dev.changeloom.shared.data.PagerState
import dev.changeloom.shared.data.Profession
import dev.changeloom.shared.data.SignalTracker
import dev.changeloom.shared.data.Story
import dev.changeloom.shared.data.StoryCache
import dev.changeloom.shared.data.StoryPager
import dev.changeloom.shared.data.StorySummary
import dev.changeloom.shared.data.TimelineFilter
import dev.changeloom.shared.data.TimelineRepository
import dev.changeloom.shared.data.TimelineState
import dev.changeloom.shared.data.TopicList
import dev.changeloom.shared.data.TopicRequest
import dev.changeloom.shared.data.TopicSelection
import dev.changeloom.shared.data.TopicTree
import dev.changeloom.shared.data.ViewTracker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.util.Locale
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource

internal const val VIEW_FLUSH_INTERVAL_MS = 30_000L

/** How long a tab reuses what it loaded when shown again; reads and saves elsewhere reload it sooner. */
private val TAB_DATA_MAX_AGE = 10.minutes
private const val TAG_SIGN_IN = "SignIn"
private const val TAG_TOPICS = "Topics"
private const val TAG_STORY = "Story"
private const val TAG_PROFILE = "Profile"
private const val TAG_TIMELINE = "Timeline"
internal const val REQUEST_MIN_LENGTH = 2
internal const val REQUEST_MAX_LENGTH = 100
internal const val FEEDBACK_MIN_LENGTH = 5
internal const val FEEDBACK_MAX_LENGTH = 2000
internal val FEEDBACK_CATEGORIES = listOf("idea", "bug", "praise", "other")

private const val KEY_AUTH_MODE = "auth_mode"
private const val KEY_EMAIL = "email"
private const val KEY_QUERY = "query"
private const val KEY_SEARCHED = "searched"

data class SignInState(val busy: Boolean = false, val error: String? = null)

enum class AuthMode {
    SignIn,
    Register,
    ;

    val other: AuthMode get() = if (this == SignIn) Register else SignIn
}

/** The form's mode and email survive process death; the password is kept in memory only, never in saved state. */
class SignInViewModel(
    private val auth: AuthRepository,
    private val analytics: Analytics,
    private val strings: Strings,
    private val saved: SavedStateHandle,
) : ViewModel() {
    private val _state = MutableStateFlow(SignInState())
    val state: StateFlow<SignInState> = _state.asStateFlow()

    val mode: StateFlow<AuthMode> = saved.getStateFlow(KEY_AUTH_MODE, AuthMode.SignIn)
    val email: StateFlow<String> = saved.getStateFlow(KEY_EMAIL, "")
    private val _password = MutableStateFlow("")
    val password: StateFlow<String> = _password.asStateFlow()

    fun setMode(mode: AuthMode) {
        saved[KEY_AUTH_MODE] = mode
    }

    fun setEmail(text: String) {
        saved[KEY_EMAIL] = text
    }

    fun setPassword(text: String) {
        _password.value = text
    }

    fun submit() {
        val email = email.value.trim()
        val password = _password.value
        if (mode.value == AuthMode.SignIn) {
            run {
                auth.signInWithEmail(email, password)
                analytics.login(Analytics.METHOD_PASSWORD)
            }
        } else {
            run {
                auth.registerWithEmail(email, password)
                analytics.signUp(Analytics.METHOD_PASSWORD)
            }
        }
    }

    fun googleToken(token: String) = run {
        if (auth.signInWithGoogleIdToken(token)) analytics.signUp(Analytics.METHOD_GOOGLE) else analytics.login(Analytics.METHOD_GOOGLE)
    }

    /** The Google account picker failed before there was a token to sign in with. */
    fun googleFailed(error: Exception) {
        AppLog.w(TAG_SIGN_IN, "Google sign-in failed", error)
        _state.update { it.copy(error = strings.errorText(error, R.string.google_sign_in_failed)) }
    }

    private fun run(block: suspend () -> Unit) {
        _state.value = SignInState(busy = true)
        viewModelScope.launch {
            _state.value = try {
                block()
                SignInState()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.w(TAG_SIGN_IN, "Sign-in failed", e)
                SignInState(error = strings.errorText(e, R.string.sign_in_failed))
            }
        }
    }
}

/** The topic tree only changes on backend deploys, so it is fetched once per process. */
class TopicCatalog(private val api: ChangeloomApi) {
    private val mutex = Mutex()
    private var cached: TopicList? = null

    private suspend fun list(): TopicList = mutex.withLock { cached ?: api.topicList().also { cached = it } }

    suspend fun tree(): TopicTree = TopicTree(list().items)

    suspend fun professions(): List<Profession> = list().professions

    suspend fun interests(): List<Profession> = list().interests
}

/** The picker's steps: pick professions, then interests, then topics (their areas come first). */
enum class PickerStep { Professions, Interests, Topics }

/** The most interests a user can pick; the server rejects more. */
const val MAX_INTERESTS = 5

private fun List<String>.toggled(slug: String): List<String> = if (slug in this) this - slug else this + slug

@Immutable
data class TopicPickerState(
    val loading: Boolean = true,
    val saving: Boolean = false,
    val selection: TopicSelection? = null,
    /** What the server has saved for this user, minimised; empty means onboarding is still needed. */
    val followed: List<String> = emptyList(),
    val query: String = "",
    val expanded: Set<String> = emptySet(),
    val step: PickerStep = PickerStep.Topics,
    val professions: List<Profession> = emptyList(),
    /** Chosen profession slugs, in the order they were picked. */
    val selectedProfessions: List<String> = emptyList(),
    /** The professions the server has saved. */
    val savedProfessions: List<String> = emptyList(),
    val interests: List<Profession> = emptyList(),
    /** Chosen interest slugs, in the order they were picked (at most [MAX_INTERESTS]). */
    val selectedInterests: List<String> = emptyList(),
    /** The interests the server has saved. */
    val savedInterests: List<String> = emptyList(),
    /** Set after an edit (not onboarding) is saved; the screen closes and calls [TopicPickerViewModel.savedHandled]. */
    val saved: Boolean = false,
    val error: String? = null,
) {
    val dirty: Boolean
        get() = selection != null &&
            (selection.toFollowed() != followed || selectedProfessions != savedProfessions || selectedInterests != savedInterests)

    /** Where onboarding starts: the first pick step that has something to pick, else the topics. */
    val firstStep: PickerStep
        get() = when {
            professions.isNotEmpty() -> PickerStep.Professions
            interests.isNotEmpty() -> PickerStep.Interests
            else -> PickerStep.Topics
        }

    /** The step after [step], skipping pick steps with nothing to pick. */
    fun stepAfter(step: PickerStep): PickerStep = when {
        step == PickerStep.Professions && interests.isNotEmpty() -> PickerStep.Interests
        else -> PickerStep.Topics
    }
}

/**
 * Followed topics for both onboarding (it also gates the main UI on [TopicPickerState.followed]) and
 * editing. Scoped to the signed-in account (see [SessionViewModels]), so it loads once per sign-in.
 * The cached topics open the main UI at once, so a cold or offline start never waits on (or falls back to)
 * onboarding; the server copy replaces them when it arrives.
 */
class TopicPickerViewModel(
    private val api: ChangeloomApi,
    private val catalog: TopicCatalog,
    private val repo: TimelineRepository,
    private val cache: StoryCache,
    private val analytics: Analytics,
    private val strings: Strings,
) : ViewModel() {
    private val _state = MutableStateFlow(TopicPickerState())
    val state: StateFlow<TopicPickerState> = _state.asStateFlow()
    private var loadJob: Job? = null

    init {
        load()
    }

    fun load() {
        loadJob?.cancel()
        _state.update { it.copy(loading = true, error = null) }
        loadJob = viewModelScope.launch {
            if (_state.value.followed.isEmpty()) {
                val cached = cache.loadFollowed()
                _state.update { if (it.followed.isEmpty()) it.copy(followed = cached) else it }
            }
            // Nothing cached (a fresh sign-in): fetch the timeline alongside the account so the feed doesn't wait for it.
            // Launched outside loadJob, so a retry can't cancel it mid-refresh.
            if (_state.value.followed.isEmpty()) viewModelScope.launch { repo.refresh() }
            try {
                val (loaded, me) = coroutineScope {
                    val loaded = async { Triple(catalog.tree(), catalog.professions(), catalog.interests()) }
                    val me = api.me()
                    // The account alone decides between the feed and onboarding; only the picker needs the catalog.
                    _state.update { if (it.followed.isEmpty()) it.copy(followed = me.topics) else it }
                    loaded.await() to me
                }
                val (tree, professions, interests) = loaded
                val known = professions.mapTo(mutableSetOf()) { it.slug }
                val mine = me.professions.filter { it in known }
                val knownInterests = interests.mapTo(mutableSetOf()) { it.slug }
                val myInterests = me.interests.filter { it in knownInterests }
                val selection = TopicSelection.fromFollowed(tree, me.topics)
                val partial = tree.roots.map { it.slug }.filter { selection.stateOf(it) == CheckState.Partial }
                val followed = selection.toFollowed()
                cache.saveFollowed(followed)
                _state.update {
                    it.copy(
                        loading = false,
                        selection = selection,
                        followed = followed,
                        expanded = partial.toSet(),
                        professions = professions,
                        selectedProfessions = mine,
                        savedProfessions = mine,
                        interests = interests,
                        selectedInterests = myInterests,
                        savedInterests = myInterests,
                    ).let { s ->
                        // Onboarding starts with the picks; an edit goes straight to the topics.
                        s.copy(step = if (followed.isEmpty()) s.firstStep else PickerStep.Topics)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.failure(TAG_TOPICS, "Couldn't load topics", e)
                _state.update { it.copy(loading = false, error = strings.errorText(e, R.string.topics_load_failed)) }
            }
        }
    }

    /** Toggles a profession (on the professions step) or an interest (on the interests step). */
    fun togglePick(step: PickerStep, slug: String) = _state.update { s ->
        when (step) {
            PickerStep.Professions -> s.copy(selectedProfessions = s.selectedProfessions.toggled(slug), saved = false)
            // At the limit only unpicking works; the screen shows the count.
            PickerStep.Interests ->
                if (slug in s.selectedInterests || s.selectedInterests.size < MAX_INTERESTS) {
                    s.copy(selectedInterests = s.selectedInterests.toggled(slug), saved = false)
                } else {
                    s
                }
            PickerStep.Topics -> s
        }
    }

    fun setStep(step: PickerStep) = _state.update { it.copy(step = step, query = "") }

    fun toggle(slug: String) = edit { it.toggle(slug) }
    fun selectAll() = edit { it.selectAll() }
    fun clear() = edit { it.clear() }

    fun toggleExpanded(slug: String) = _state.update {
        it.copy(expanded = if (slug in it.expanded) it.expanded - slug else it.expanded + slug)
    }

    fun setQuery(text: String) = _state.update { it.copy(query = text) }

    /** Drops unsaved edits, e.g. when leaving the edit screen without saving. */
    fun discard() = _state.update { s ->
        s.copy(
            selection = s.selection?.let { TopicSelection.fromFollowed(it.tree, s.followed) },
            selectedProfessions = s.savedProfessions,
            selectedInterests = s.savedInterests,
            step = if (s.followed.isEmpty()) s.firstStep else PickerStep.Topics,
            query = "",
            error = null,
        )
    }

    fun savedHandled() = _state.update { it.copy(saved = false) }

    fun save() {
        val selection = _state.value.selection ?: return
        val slugs = selection.toFollowed()
        val onboarding = _state.value.followed.isEmpty()
        val professions = _state.value.selectedProfessions
        val interests = _state.value.selectedInterests
        _state.update { it.copy(saving = true, error = null) }
        viewModelScope.launch {
            try {
                // Picks first: if the topics call then fails, a retry only repeats the idempotent writes.
                if (professions != _state.value.savedProfessions) {
                    api.putMyProfessions(professions)
                    _state.update { it.copy(savedProfessions = professions) }
                }
                if (interests != _state.value.savedInterests) {
                    api.putMyInterests(interests)
                    _state.update { it.copy(savedInterests = interests) }
                }
                api.putMyTopics(slugs)
                cache.saveFollowed(slugs)
                analytics.topicsUpdate(slugs.size, onboarding)
                // A new timeline view model refreshes on its own after onboarding; an edit must refresh the existing one.
                if (!onboarding) viewModelScope.launch { repo.refresh() }
                _state.update { it.copy(saving = false, followed = slugs, query = "", saved = !onboarding) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.failure(TAG_TOPICS, "Couldn't save topics", e)
                _state.update { it.copy(saving = false, error = strings.errorText(e, R.string.topics_save_failed)) }
            }
        }
    }

    /** Follows one more topic (a feed suggestion), keeping the rest; the timeline reloads to rank its stories. */
    fun follow(slug: String) {
        val s = _state.value
        if (s.saving) return
        val slugs = s.selection?.let { TopicSelection.fromFollowed(it.tree, s.followed + slug).toFollowed() } ?: (s.followed + slug).distinct().sorted()
        _state.update { it.copy(saving = true, error = null) }
        viewModelScope.launch {
            try {
                val followed = api.putMyTopics(slugs).topics
                cache.saveFollowed(followed)
                analytics.topicsUpdate(followed.size, onboarding = false)
                viewModelScope.launch { repo.refresh() }
                _state.update { st ->
                    st.copy(saving = false, followed = followed, selection = st.selection?.let { TopicSelection.fromFollowed(it.tree, followed) })
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.failure(TAG_TOPICS, "Couldn't follow a suggested topic", e)
                _state.update { it.copy(saving = false, error = strings.errorText(e, R.string.topics_save_failed)) }
            }
        }
    }

    private fun edit(change: (TopicSelection) -> TopicSelection) = _state.update { s ->
        s.selection?.let { s.copy(selection = change(it), saved = false) } ?: s
    }
}

/** The last "Not interested", "Less about" or "More like this" on the feed, which a snackbar offers to undo. */
@Immutable
sealed interface FeedUndo {
    data class Dismissed(val story: StorySummary) : FeedUndo

    /** [topic] is the story's most specific topic, which the snackbar names; null when it has none. */
    data class Boosted(val storyId: Long, val topic: String?) : FeedUndo

    /** [hidden] are the stories the mute took off the feed, which an undo puts back. */
    data class Muted(val topic: String, val hidden: List<StorySummary>) : FeedUndo
}

class TimelineViewModel(
    private val repo: TimelineRepository,
    private val analytics: Analytics,
    private val views: ViewTracker,
    private val suggester: FollowSuggester,
    private val review: ReviewPrompter,
) : ViewModel() {
    val state: StateFlow<TimelineState> = repo.state

    private val _undo = MutableStateFlow<FeedUndo?>(null)
    val undo: StateFlow<FeedUndo?> = _undo.asStateFlow()

    private val _topicSuggestions = MutableStateFlow<List<String>>(emptyList())

    /** Slugs of the topics the server suggests following, best first, for the caught-up card; empty until they load. */
    val topicSuggestions: StateFlow<List<String>> = _topicSuggestions.asStateFlow()

    init {
        // After a sign-in the topic picker has already started the first refresh.
        if (!repo.state.value.refreshing) refresh() else loadTopicSuggestions()
        viewModelScope.launch { suggester.load() }
    }

    /**
     * Reports seen stories every [VIEW_FLUSH_INTERVAL_MS] until cancelled, then once more. The feed runs it while it
     * is started, so nothing is sent from the background and leaving (a tab switch, the app) sends what is queued.
     */
    suspend fun trackViews(): Nothing {
        try {
            views.run(VIEW_FLUSH_INTERVAL_MS)
        } finally {
            flushViews()
        }
    }

    private val _seenInSession = MutableStateFlow<Set<Long>>(emptySet())

    /**
     * Stories seen in this session (the feed or catch-up). The server's `seen` flags only change on a refresh, so
     * catch-up leaves these out rather than offering them again.
     */
    val seenInSession: StateFlow<Set<Long>> = _seenInSession.asStateFlow()

    /** A story was on screen long enough to count as seen. */
    fun storySeen(id: Long) {
        _seenInSession.update { it + id }
        viewModelScope.launch { views.seen(id) }
    }

    fun flushViews() {
        viewModelScope.launch { views.flush() }
    }

    /** Reloads the timeline and, beside it, the topic suggestions. */
    fun refresh() {
        viewModelScope.launch { repo.refresh() }
        loadTopicSuggestions()
    }

    /** A failed load keeps the previous suggestions: the caught-up card works without them. */
    private fun loadTopicSuggestions() {
        viewModelScope.launch {
            try {
                _topicSuggestions.value = repo.topicSuggestions().map { it.slug }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.failure(TAG_TIMELINE, "Couldn't load topic suggestions", e)
            }
        }
    }

    fun loadMore() {
        viewModelScope.launch { repo.loadMore() }
    }

    fun setFilter(filter: TimelineFilter) {
        viewModelScope.launch { repo.setFilter(filter) }
    }

    fun setRead(id: Long, read: Boolean) {
        viewModelScope.launch { repo.setRead(id, read) }
    }

    fun setBookmarked(id: Long, on: Boolean) {
        if (on) {
            analytics.bookmarkAdd(id)
            review.storySaved()
        }
        viewModelScope.launch { repo.setBookmarked(id, on) }
    }

    /** "Not interested": the story leaves the feed; once the server has it, the undo is offered. */
    fun dismiss(id: Long) {
        val story = repo.state.value.items.firstOrNull { it.id == id } ?: return
        viewModelScope.launch { if (repo.dismiss(id)) _undo.value = FeedUndo.Dismissed(story) }
    }

    /** "More like this": the story's topics rank higher; once the server has it, the undo is offered. */
    fun boost(id: Long) {
        val story = repo.state.value.items.firstOrNull { it.id == id } ?: return
        // Slugs nest with "/", so the one with the most segments is the most specific.
        val topic = story.topics.maxByOrNull { slug -> slug.count { it == '/' } }
        viewModelScope.launch { if (repo.boost(id)) _undo.value = FeedUndo.Boosted(id, topic) }
    }

    /** "Less about [slug]": its stories leave the feed; once the server has it, the undo is offered. */
    fun muteTopic(slug: String) {
        viewModelScope.launch {
            repo.muteTopic(slug)?.let {
                _undo.value = FeedUndo.Muted(slug, it)
                suggester.decline(slug)
            }
        }
    }

    /** "Not now" on a follow suggestion: it isn't offered again. */
    fun declineSuggestion(slug: String) {
        viewModelScope.launch { suggester.decline(slug) }
    }

    fun undo(action: FeedUndo) {
        _undo.compareAndSet(action, null)
        viewModelScope.launch {
            when (action) {
                is FeedUndo.Dismissed -> repo.undismiss(action.story)
                is FeedUndo.Boosted -> repo.unboost(action.storyId)
                is FeedUndo.Muted -> repo.undoMute(action.topic, action.hidden)
            }
        }
    }

    /** The snackbar closed without an undo. */
    fun undoExpired(action: FeedUndo) {
        _undo.compareAndSet(action, null)
    }

    fun dismissError() = repo.clearError()
}

data class StoryDetailState(
    val loading: Boolean = true,
    val story: Story? = null,
    val error: String? = null,
    val boosted: Boolean = false,
)

class StoryDetailViewModel(
    private val id: Long,
    private val repo: TimelineRepository,
    private val analytics: Analytics,
    private val strings: Strings,
    private val review: ReviewPrompter,
    private val suggester: FollowSuggester,
    private val signalTracker: SignalTracker = SignalTracker {},
) : ViewModel() {
    private val _state = MutableStateFlow(StoryDetailState())
    val state: StateFlow<StoryDetailState> = _state.asStateFlow()

    /** This story's card in the timeline, or null when it isn't there; nothing else in the timeline reaches the screen. */
    val cached: StateFlow<StorySummary?> = repo.state
        .map { timeline -> timeline.items.firstOrNull { it.id == id } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(), repo.state.value.items.firstOrNull { it.id == id })

    init {
        load()
    }

    fun load() {
        _state.value = StoryDetailState(boosted = id in repo.state.value.boosted)
        viewModelScope.launch {
            try {
                val story = repo.story(id)
                _state.value = StoryDetailState(loading = false, story = story, boosted = id in repo.state.value.boosted)
                analytics.storyOpen(id)
                review.storyRead()
                suggester.recordOpen(story.topics)
                signalTracker.record(id, opened = true)
                repo.setRead(id, true) // opening a story marks it read
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.failure(TAG_STORY, "Couldn't load a story", e)
                _state.value = StoryDetailState(loading = false, error = strings.errorText(e, R.string.story_load_failed))
            }
        }
    }

    fun setRead(read: Boolean) {
        viewModelScope.launch { repo.setRead(id, read) }
    }

    fun setBookmarked(on: Boolean) {
        if (_state.value.story == null) return
        if (on) {
            analytics.bookmarkAdd(id)
            review.storySaved()
        }
        _state.update { s -> s.copy(story = s.story?.copy(isBookmarked = on)) }
        viewModelScope.launch { repo.setBookmarked(id, on) }
    }

    fun shared() {
        analytics.share(id)
        viewModelScope.launch {
            signalTracker.record(id, shared = true)
            signalTracker.flush()
        }
    }

    fun sourceClicked() {
        viewModelScope.launch {
            signalTracker.record(id, sourceClicked = true)
            signalTracker.flush()
        }
    }

    fun recordDwell(dwellMs: Int) {
        if (dwellMs <= 0) return
        viewModelScope.launch {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                signalTracker.record(id, dwellMs = dwellMs)
                signalTracker.flush()
            }
        }
    }

    fun moreLikeThis() {
        if (_state.value.boosted) return
        _state.update { it.copy(boosted = true) }
        viewModelScope.launch { repo.boost(id) }
    }

    fun notInterested() {
        viewModelScope.launch { repo.dismiss(id) }
    }
}

/**
 * Whether a screen shown again needs a reload: it never loaded, its last load failed, the user read or saved a story
 * since ([changes]), or what it has is older than [maxAge]. Main thread only.
 */
internal class ReloadPolicy(
    private val time: TimeSource,
    private val changes: StateFlow<Int>,
    private val maxAge: Duration = TAB_DATA_MAX_AGE,
) {
    private var loadedAt: TimeMark? = null
    private var version = 0

    val due: Boolean get() = loadedAt.let { it == null || it.elapsedNow() >= maxAge || changes.value != version }

    /** A load starts; changes made while it runs still count, so they reload the next showing. */
    fun started() {
        loadedAt = time.markNow()
        version = changes.value
    }

    fun failed() {
        loadedAt = null
    }
}

/** Bookmarked stories. Reloaded when the screen is shown if a bookmark changed since, or the list is old. */
class BookmarksViewModel(
    api: ChangeloomApi,
    private val repo: TimelineRepository,
    private val analytics: Analytics,
    time: TimeSource,
) : ViewModel() {
    private val pager = StoryPager { cursor -> api.bookmarks(cursor) }
    val state: StateFlow<PagerState> = pager.state
    private val reload = ReloadPolicy(time, repo.changes)

    /** The screen is shown: reloads unless the list loaded earlier is still current. */
    fun shown() {
        if (reload.due) refresh()
    }

    /** Syncs queued changes first (only if there are any), since the list is read from the server. */
    fun refresh() {
        reload.started()
        viewModelScope.launch {
            repo.flushBookmarks()
            pager.refresh()
            if (pager.state.value.error != null) reload.failed()
        }
    }

    fun loadMore() {
        viewModelScope.launch { pager.loadMore() }
    }

    fun setBookmarked(id: Long, on: Boolean) {
        if (on) analytics.bookmarkAdd(id)
        pager.setBookmarked(id, on)
        viewModelScope.launch { repo.setBookmarked(id, on) }
    }

    /** Unsaves and drops the story from the list. */
    fun remove(id: Long) {
        pager.remove(id)
        viewModelScope.launch { repo.setBookmarked(id, false) }
    }

    fun dismissError() = pager.clearError()
}

/** The query, and the last search run, survive process death; the search runs again on restore. */
class SearchViewModel(
    private val api: ChangeloomApi,
    private val repo: TimelineRepository,
    private val analytics: Analytics,
    private val review: ReviewPrompter,
    private val saved: SavedStateHandle,
) : ViewModel() {
    val query: StateFlow<String> = saved.getStateFlow(KEY_QUERY, "")

    private val pager = MutableStateFlow<StoryPager?>(null)

    @OptIn(ExperimentalCoroutinesApi::class)
    val state: StateFlow<PagerState> = pager
        .flatMapLatest { it?.state ?: flowOf(PagerState()) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, PagerState())

    init {
        saved.get<String>(KEY_SEARCHED)?.let(::startSearch)
    }

    fun setQuery(text: String) {
        saved[KEY_QUERY] = text
        // Clearing the field drops the results, which brings the suggestions back.
        if (text.isEmpty()) {
            saved[KEY_SEARCHED] = null
            pager.value = null
        }
    }

    fun search() {
        val text = query.value.trim()
        saved[KEY_SEARCHED] = text.ifEmpty { null }
        if (text.isEmpty()) {
            pager.value = null
            return
        }
        analytics.search()
        startSearch(text)
    }

    private fun startSearch(text: String) {
        val next = StoryPager { cursor -> api.search(text, cursor) }
        pager.value = next
        viewModelScope.launch { next.refresh() }
    }

    fun loadMore() {
        val current = pager.value ?: return
        viewModelScope.launch { current.loadMore() }
    }

    fun setBookmarked(id: Long, on: Boolean) {
        val current = pager.value ?: return
        if (on) {
            analytics.bookmarkAdd(id)
            review.storySaved()
        }
        current.setBookmarked(id, on)
        viewModelScope.launch { repo.setBookmarked(id, on) }
    }

    fun dismissError() {
        pager.value?.clearError()
    }
}

enum class DeleteStep { Confirm, Password, Google, Deleting }

/** Account deletion in progress; [step] is what the dialog asks for, [error] why the last attempt failed. */
data class DeleteState(val step: DeleteStep, val error: String? = null)

/** The feedback form on the profile screen. */
data class FeedbackState(
    val category: String = FEEDBACK_CATEGORIES.first(),
    /** 1-5, or null when the user didn't rate. */
    val rating: Int? = null,
    val text: String = "",
    val sending: Boolean = false,
    val error: String? = null,
    /** The sheet shows a thank-you until it closes. */
    val sent: Boolean = false,
)

data class ProfileState(
    /** Null until the first `/v1/me` load succeeds. */
    val stats: MeStats? = null,
    /** ISO 3166-1 alpha-2 code the server has saved; null until set. */
    val country: String? = null,
    val error: String? = null,
    /** The user's topic requests, newest first; null until the first load succeeds. */
    val requests: List<TopicRequest>? = null,
    val requestText: String = "",
    val submittingRequest: Boolean = false,
    val requestError: String? = null,
    val feedback: FeedbackState = FeedbackState(),
    /** Muted topic slugs; null until the first `/v1/me` load succeeds. */
    val muted: List<String>? = null,
    /** Null unless the user is deleting their account. */
    val delete: DeleteState? = null,
)

class ProfileViewModel(
    private val api: ChangeloomApi,
    private val timeline: TimelineRepository,
    private val auth: AuthRepository,
    private val session: SessionManager,
    private val theme: ThemePreferences,
    private val analytics: Analytics,
    private val strings: Strings,
    avatars: AvatarLoader,
    time: TimeSource,
) : ViewModel() {
    val email: String? = auth.currentUser.value?.email
    val displayName: String? = auth.currentUser.value?.displayName
    val themeMode: StateFlow<ThemeMode> = theme.mode

    private val _state = MutableStateFlow(ProfileState())
    val state: StateFlow<ProfileState> = _state.asStateFlow()

    /** The profile photo, or null while loading or when there isn't one (the avatar shows initials). */
    private val _photo = MutableStateFlow<Bitmap?>(null)
    val photo: StateFlow<Bitmap?> = _photo.asStateFlow()

    init {
        auth.currentUser.value?.photoUrl?.let { url ->
            viewModelScope.launch {
                try {
                    _photo.value = avatars.load(url)
                } catch (e: IOException) {
                    AppLog.w(TAG_PROFILE, "Couldn't load the profile photo; showing initials", e)
                }
            }
        }
    }

    private val reload = ReloadPolicy(time, timeline.changes)

    /** The screen is shown: reloads unless what it loaded earlier is still current (no reads or saves since). */
    fun shown() {
        if (reload.due) refresh()
    }

    /** The stats and the topic requests load side by side. */
    fun refresh() {
        reload.started()
        viewModelScope.launch {
            try {
                val me = api.me()
                _state.update { it.copy(stats = me.stats, country = me.country, muted = me.mutedTopics, error = null) }
                if (me.country == null) deviceCountry()?.let(::setCountry)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reload.failed()
                AppLog.failure(TAG_PROFILE, "Couldn't load stats", e)
                _state.update { it.copy(error = strings.errorText(e, R.string.stats_load_failed)) }
            }
        }
        viewModelScope.launch {
            try {
                val requests = api.topicRequests()
                _state.update { it.copy(requests = requests) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reload.failed()
                AppLog.failure(TAG_PROFILE, "Couldn't load topic requests", e)
            }
        }
    }

    /** Saves the user's country; it scopes deal stories. */
    fun setCountry(code: String) {
        val previous = _state.value.country
        _state.update { it.copy(country = code) }
        viewModelScope.launch {
            try {
                api.putMyCountry(code)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.failure(TAG_PROFILE, "Couldn't save the country", e)
                _state.update { it.copy(country = previous, error = strings.errorText(e, R.string.country_save_failed)) }
            }
        }
    }

    /** Unmutes a topic; the timeline reloads to bring its stories back. A failure puts it back in the list. */
    fun unmute(slug: String) {
        val before = _state.value.muted ?: return
        _state.update { it.copy(muted = before - slug) }
        viewModelScope.launch {
            try {
                val saved = timeline.unmuteTopic(slug)
                _state.update { it.copy(muted = saved) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.failure(TAG_PROFILE, "Couldn't unmute a topic", e)
                _state.update { it.copy(muted = before, error = strings.errorText(e, R.string.unmute_failed)) }
            }
        }
    }

    fun setRequestText(text: String) = _state.update { it.copy(requestText = text, requestError = null) }

    fun submitRequest() {
        val text = _state.value.requestText.trim()
        if (text.length < REQUEST_MIN_LENGTH || _state.value.submittingRequest) return
        _state.update { it.copy(submittingRequest = true, requestError = null) }
        viewModelScope.launch {
            try {
                val created = api.requestTopic(text)
                analytics.topicRequest()
                _state.update { it.copy(submittingRequest = false, requestText = "", requests = listOf(created) + it.requests.orEmpty()) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val message = when ((e as? ApiException)?.status) {
                    400 -> strings.get(R.string.request_length, REQUEST_MIN_LENGTH, REQUEST_MAX_LENGTH)
                    409 -> strings.get(R.string.request_duplicate)
                    429 -> strings.get(R.string.request_too_many)
                    else -> {
                        AppLog.failure(TAG_PROFILE, "Couldn't send a topic request", e)
                        strings.errorText(e, R.string.request_send_failed)
                    }
                }
                _state.update { it.copy(submittingRequest = false, requestError = message) }
            }
        }
    }

    fun setFeedbackText(text: String) = _state.update { it.copy(feedback = it.feedback.copy(text = text, error = null)) }

    fun setFeedbackCategory(category: String) = _state.update { it.copy(feedback = it.feedback.copy(category = category)) }

    /** Tapping the star that is already chosen clears the rating. */
    fun setFeedbackRating(rating: Int) = _state.update {
        it.copy(feedback = it.feedback.copy(rating = rating.takeIf { r -> r != it.feedback.rating }))
    }

    /** After a send the form starts over; an unsent draft is kept for next time. */
    fun dismissFeedback() = _state.update { if (it.feedback.sent) it.copy(feedback = it.feedback.copy(sent = false)) else it }

    fun sendFeedback(appVersion: String) {
        val form = _state.value.feedback
        val message = form.text.trim()
        if (message.length < FEEDBACK_MIN_LENGTH || form.sending) return
        _state.update { it.copy(feedback = it.feedback.copy(sending = true, error = null)) }
        viewModelScope.launch {
            try {
                api.sendFeedback(CreateFeedback(form.category, message, form.rating, appVersion))
                analytics.feedbackSent(form.category)
                _state.update { it.copy(feedback = FeedbackState(category = form.category, sent = true)) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val text = when ((e as? ApiException)?.status) {
                    400 -> strings.get(R.string.request_length, FEEDBACK_MIN_LENGTH, FEEDBACK_MAX_LENGTH)
                    429 -> strings.get(R.string.feedback_too_many)
                    else -> {
                        AppLog.failure(TAG_PROFILE, "Couldn't send feedback", e)
                        strings.errorText(e, R.string.feedback_send_failed)
                    }
                }
                _state.update { it.copy(feedback = it.feedback.copy(sending = false, error = text)) }
            }
        }
    }

    fun setThemeMode(mode: ThemeMode) = theme.setMode(mode)

    fun signOut() = session.signOut()

    fun startDelete() = _state.update { it.copy(delete = DeleteState(DeleteStep.Confirm)) }

    fun cancelDelete() = _state.update { if (it.delete?.step == DeleteStep.Deleting) it else it.copy(delete = null) }

    /** Deletes right away when the sign-in is recent enough; otherwise asks the user to confirm it's them first. */
    fun confirmDelete() = if (auth.needsReauth()) askToReauth() else delete {}

    fun deleteWithPassword(password: String) = delete { auth.reauthenticateWithPassword(password) }

    fun deleteWithGoogle(token: String) = delete { auth.reauthenticateWithGoogleIdToken(token) }

    /** The Google account picker failed before there was a token. */
    fun googleReauthFailed(error: Exception) {
        AppLog.w(TAG_PROFILE, "Google re-authentication failed", error)
        askToReauth(strings.errorText(error, R.string.reauth_failed))
    }

    private fun askToReauth(error: String? = null) {
        val step = if (auth.currentUser.value?.signInMethod == SignInMethod.Google) DeleteStep.Google else DeleteStep.Password
        _state.update { it.copy(delete = DeleteState(step, error)) }
    }

    /** Re-authenticates with [reauth], then deletes everything; success signs out, which clears this view model. */
    private fun delete(reauth: suspend () -> Unit) {
        _state.update { it.copy(delete = DeleteState(DeleteStep.Deleting)) }
        viewModelScope.launch {
            try {
                reauth()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.w(TAG_PROFILE, "Re-authentication failed", e)
                askToReauth(strings.errorText(e, R.string.reauth_failed))
                return@launch
            }
            try {
                session.deleteAccount()
            } catch (e: ReauthRequiredException) {
                askToReauth()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.failure(TAG_PROFILE, "Couldn't delete the account", e)
                _state.update { it.copy(delete = DeleteState(DeleteStep.Confirm, strings.errorText(e, R.string.delete_failed))) }
            }
        }
    }
}

/** The device locale's region when it is a known country code; the default until the user picks one. */
private fun deviceCountry(): String? =
    Locale.getDefault().country.takeIf { it in Locale.getISOCountries() }
