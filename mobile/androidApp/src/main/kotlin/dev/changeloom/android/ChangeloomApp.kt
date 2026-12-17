package dev.changeloom.android

import android.app.Application
import android.os.StrictMode
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.crossfade
import dev.changeloom.android.ads.AdsConfig
import dev.changeloom.android.ads.ConsentManager
import dev.changeloom.android.ads.NativeAdRepository
import dev.changeloom.android.auth.FirebaseAppCheckTokens
import dev.changeloom.android.auth.FirebaseAuthRepository
import dev.changeloom.android.auth.SessionManager
import dev.changeloom.android.data.AvatarLoader
import dev.changeloom.android.data.FileStoryCache
import dev.changeloom.android.data.FollowSuggester
import dev.changeloom.android.push.DeviceRegistrar
import dev.changeloom.android.play.AppPreferences
import dev.changeloom.android.play.InAppUpdater
import dev.changeloom.android.play.ReviewPrompter
import dev.changeloom.android.push.createNotificationChannels
import dev.changeloom.android.push.scheduleDailyDigest
import dev.changeloom.android.telemetry.Analytics
import dev.changeloom.android.telemetry.FirebaseAnalyticsTracker
import dev.changeloom.android.ui.AndroidStrings
import dev.changeloom.android.ui.BookmarksViewModel
import dev.changeloom.android.ui.IntroViewModel
import dev.changeloom.android.ui.ProfileViewModel
import dev.changeloom.android.ui.SearchViewModel
import dev.changeloom.android.ui.SignInViewModel
import dev.changeloom.android.ui.StoryDetailViewModel
import dev.changeloom.android.ui.Strings
import dev.changeloom.android.ui.TimelineViewModel
import dev.changeloom.android.ui.TopicCatalog
import dev.changeloom.android.ui.TopicPickerViewModel
import dev.changeloom.android.ui.theme.ThemePreferences
import dev.changeloom.shared.auth.AuthRepository
import dev.changeloom.shared.data.AppCheckTokens
import dev.changeloom.shared.data.ChangeloomApi
import dev.changeloom.shared.data.StoryCache
import dev.changeloom.shared.di.sharedModule
import io.ktor.client.engine.okhttp.OkHttp
import okhttp3.Cache
import okhttp3.OkHttpClient
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.startKoin
import org.koin.core.module.dsl.viewModelOf
import org.koin.core.module.dsl.viewModel
import org.koin.dsl.bind
import org.koin.dsl.module
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.time.TimeSource

private const val HTTP_CACHE_DIR = "http"
private const val HTTP_CACHE_BYTES = 10L * 1024 * 1024

class ChangeloomApp : Application(), SingletonImageLoader.Factory {
    /**
     * One client for the api and the avatar: a shared connection pool, and a disk cache that serves what the server
     * marks cacheable (`/v1/topics`, the profile photo); `no-store` responses are never stored. Built on first use.
     */
    private val httpClient by lazy {
        OkHttpClient.Builder()
            .cache(Cache(File(cacheDir, HTTP_CACHE_DIR), HTTP_CACHE_BYTES))
            .connectTimeout(ChangeloomApi.CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .callTimeout(ChangeloomApi.REQUEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .build()
    }

    override fun onCreate() {
        super.onCreate()
        if (BuildConfig.DEBUG) enableStrictMode()
        createNotificationChannels(this)
        scheduleDailyDigest(this)
        startKoin {
            androidContext(this@ChangeloomApp)
            modules(
                sharedModule(BuildConfig.API_BASE_URL) { OkHttp.create { preconfigured = httpClient } },
                module {
                    single<TimeSource> { TimeSource.Monotonic }
                    single { AvatarLoader(httpClient) }
                    single { FirebaseAuthRepository() } bind AuthRepository::class
                    single { FirebaseAppCheckTokens() } bind AppCheckTokens::class
                    single { AndroidStrings(androidContext()) } bind Strings::class
                    single { AppPreferences(androidContext()) }
                    single { ReviewPrompter(get<AppPreferences>()) }
                    single { InAppUpdater(androidContext()) }
                    single { ThemePreferences(androidContext()) }
                    single { FirebaseAnalyticsTracker(androidContext()) } bind Analytics::class
                    single { ConsentManager(androidContext(), get()) }
                    single { AdsConfig() }
                    single { NativeAdRepository(androidContext(), BuildConfig.ADMOB_NATIVE_AD_UNIT_ID, get(), get()) }
                    // Created at start so it is listening for expired sessions before the first request.
                    single { FollowSuggester(androidContext()) }
                    single(createdAtStart = true) { SessionManager(get(), get(), get(), get(), get()) }
                    viewModelOf(::SignInViewModel)
                    viewModel { IntroViewModel(get<AppPreferences>()) }
                    single { FileStoryCache(File(androidContext().filesDir, "changeloom")) } bind StoryCache::class
                    single { TopicCatalog(get()) }
                    viewModelOf(::TopicPickerViewModel)
                    viewModelOf(::TimelineViewModel)
                    single { DeviceRegistrar(get(), get(), get<AppPreferences>()) }
                    viewModelOf(::ProfileViewModel)
                    viewModelOf(::SearchViewModel)
                    viewModelOf(::BookmarksViewModel)
                    viewModel { (id: Long) -> StoryDetailViewModel(id, get(), get(), get(), get(), get(), get()) }
                },
            )
        }
    }

    override fun newImageLoader(context: PlatformContext): ImageLoader =
        ImageLoader.Builder(context)
            .components { add(OkHttpNetworkFetcherFactory(callFactory = { httpClient })) }
            .crossfade(true)
            .build()

    /** Debug only: logs main-thread disk/network access and leaked resources (tag StrictMode). */
    private fun enableStrictMode() {
        StrictMode.setThreadPolicy(StrictMode.ThreadPolicy.Builder().detectAll().penaltyLog().build())
        StrictMode.setVmPolicy(StrictMode.VmPolicy.Builder().detectAll().penaltyLog().build())
    }
}
