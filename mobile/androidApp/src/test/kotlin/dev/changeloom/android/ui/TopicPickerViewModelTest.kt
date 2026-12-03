package dev.changeloom.android.ui

import dev.changeloom.shared.data.TimelineRepository
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TopicPickerViewModelTest {
    @get:Rule val main = MainDispatcherRule()

    private val json = headersOf(HttpHeaders.ContentType, "application/json")

    @Test
    fun signInOpensTheFeedOnTheAccountWithoutWaitingForTheCatalog() = runTest {
        val catalog = CompletableDeferred<Unit>()
        val requests = mutableListOf<String>()
        val api = fakeApi(FakeAuth(), requests) { request ->
            when (request.url.encodedPath) {
                "/v1/me" -> respond("""{"id":1,"topics":["go"]}""", headers = json)
                "/v1/topics" -> {
                    catalog.await()
                    respond("""{"items":[{"slug":"go","name":"Go","description":"d"}]}""", headers = json)
                }
                else -> respond("""{"items":[]}""", headers = json)
            }
        }
        val repo = TimelineRepository(api, MemoryCache())
        val vm = TopicPickerViewModel(api, TopicCatalog(api), repo, MemoryCache(), NoAnalytics, testStrings)

        val early = vm.state.await { it.followed.isNotEmpty() }
        assertEquals(listOf("go"), early.followed)
        assertTrue(early.loading, "the catalog is still loading")
        repo.state.await { !it.refreshing }
        assertTrue(requests.any { it.startsWith("GET /v1/timeline") }, "the timeline is fetched alongside the account")

        catalog.complete(Unit)
        val loaded = vm.state.await { !it.loading }
        assertEquals(listOf("go"), loaded.followed)
    }

    @Test
    fun followingASuggestionKeepsTheOtherTopicsAndReloadsTheTimeline() = runTest {
        val requests = mutableListOf<String>()
        val bodies = mutableListOf<String>()
        val api = fakeApi(FakeAuth(), requests) { request ->
            when (request.url.encodedPath) {
                "/v1/me" -> respond("""{"id":1,"topics":["web/react"]}""", headers = json)
                "/v1/me/topics" -> {
                    bodies += (request.body as TextContent).text
                    respond("""{"id":1,"topics":["languages/go","web/react"]}""", headers = json)
                }
                "/v1/topics" -> respond(
                    """{"items":[{"slug":"web","name":"Web","description":"d"},{"slug":"web/react","name":"React","parent":"web","description":"d"},""" +
                        """{"slug":"web/vue","name":"Vue","parent":"web","description":"d"},{"slug":"languages/rust","name":"Rust","parent":"languages","description":"d"},""" +
                        """{"slug":"languages","name":"Languages","description":"d"},{"slug":"languages/go","name":"Go","parent":"languages","description":"d"}]}""",
                    headers = json,
                )
                else -> respond("""{"items":[]}""", headers = json)
            }
        }
        val cache = MemoryCache()
        val vm = TopicPickerViewModel(api, TopicCatalog(api), TimelineRepository(api, cache), cache, NoAnalytics, testStrings)
        vm.state.await { !it.loading }

        vm.follow("languages/go")
        val s = vm.state.await { !it.saving && "languages/go" in it.followed }
        assertEquals(listOf("languages/go", "web/react"), s.followed)
        assertEquals(listOf("languages/go", "web/react"), s.selection?.toFollowed())
        assertEquals(listOf("""{"topics":["languages/go","web/react"]}"""), bodies)
        vm.stop() // the timeline refreshes may still be in flight
    }

    private val picksCatalog = """{"items":[{"slug":"web","name":"Web","description":"d"},{"slug":"web/react","name":"React","parent":"web","description":"d"},""" +
        """{"slug":"gaming","name":"Gaming","description":"d"},{"slug":"gaming/pc","name":"PC","parent":"gaming","description":"d"}],""" +
        """"professions":[{"slug":"engineer","name":"Engineer","description":"d","topics":["web"]}],""" +
        """"interests":[{"slug":"gamer","name":"Gamer","description":"d","topics":["gaming"]},{"slug":"a","name":"A","description":"d"},""" +
        """{"slug":"b","name":"B","description":"d"},{"slug":"c","name":"C","description":"d"},{"slug":"d","name":"D","description":"d"},""" +
        """{"slug":"e","name":"E","description":"d"}]}"""

    @Test
    fun onboardingWalksProfessionsThenInterestsThenTopicsAndSavesEachPick() = runTest {
        val writes = mutableListOf<String>()
        val api = fakeApi(FakeAuth(), mutableListOf()) { request ->
            when (request.url.encodedPath) {
                "/v1/me" -> respond("""{"id":1,"topics":[]}""", headers = json)
                "/v1/topics" -> respond(picksCatalog, headers = json)
                "/v1/me/professions", "/v1/me/interests", "/v1/me/topics" -> {
                    writes += request.url.encodedPath + " " + (request.body as TextContent).text
                    respond("""{"id":1,"topics":["web/react"]}""", headers = json)
                }
                else -> respond("""{"items":[]}""", headers = json)
            }
        }
        val cache = MemoryCache()
        val vm = TopicPickerViewModel(api, TopicCatalog(api), TimelineRepository(api, cache), cache, NoAnalytics, testStrings)
        val loaded = vm.state.await { !it.loading }

        assertEquals(PickerStep.Professions, loaded.step)
        assertEquals(PickerStep.Interests, loaded.stepAfter(PickerStep.Professions))
        assertEquals(PickerStep.Topics, loaded.stepAfter(PickerStep.Interests))

        vm.togglePick(PickerStep.Professions, "engineer")
        vm.togglePick(PickerStep.Interests, "gamer")
        vm.toggle("web/react")
        vm.save()
        vm.state.await { !it.saving && it.followed.isNotEmpty() }
        assertEquals(
            listOf("""/v1/me/professions {"professions":["engineer"]}""", """/v1/me/interests {"interests":["gamer"]}""", """/v1/me/topics {"topics":["web"]}"""),
            writes,
        )
        vm.stop()
    }

    @Test
    fun interestsStopAtTheLimitButCanAlwaysBeUnpicked() = runTest {
        val api = fakeApi(FakeAuth(), mutableListOf()) { request ->
            when (request.url.encodedPath) {
                "/v1/me" -> respond("""{"id":1,"topics":[]}""", headers = json)
                "/v1/topics" -> respond(picksCatalog, headers = json)
                else -> respond("""{"items":[]}""", headers = json)
            }
        }
        val cache = MemoryCache()
        val vm = TopicPickerViewModel(api, TopicCatalog(api), TimelineRepository(api, cache), cache, NoAnalytics, testStrings)
        vm.state.await { !it.loading }

        listOf("gamer", "a", "b", "c", "d", "e").forEach { vm.togglePick(PickerStep.Interests, it) }
        assertEquals(listOf("gamer", "a", "b", "c", "d"), vm.state.value.selectedInterests)
        vm.togglePick(PickerStep.Interests, "a")
        vm.togglePick(PickerStep.Interests, "e")
        assertEquals(listOf("gamer", "b", "c", "d", "e"), vm.state.value.selectedInterests)
        vm.stop()
    }

    @Test
    fun anEditGoesStraightToTopicsAndKeepsSavedInterests() = runTest {
        val api = fakeApi(FakeAuth(), mutableListOf()) { request ->
            when (request.url.encodedPath) {
                "/v1/me" -> respond("""{"id":1,"topics":["web/react"],"interests":["gamer","gone"]}""", headers = json)
                "/v1/topics" -> respond(picksCatalog, headers = json)
                else -> respond("""{"items":[]}""", headers = json)
            }
        }
        val cache = MemoryCache()
        val vm = TopicPickerViewModel(api, TopicCatalog(api), TimelineRepository(api, cache), cache, NoAnalytics, testStrings)
        val loaded = vm.state.await { !it.loading }

        assertEquals(PickerStep.Topics, loaded.step)
        assertEquals(listOf("gamer"), loaded.selectedInterests, "an interest no longer in the catalog is dropped")
        assertEquals(listOf("gamer"), loaded.savedInterests)
        vm.stop()
    }
}
