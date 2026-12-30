package org.jellyfin.mobile

import android.app.Application
import android.webkit.WebView
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import org.jellyfin.mobile.app.AppPreferences
import org.jellyfin.mobile.app.apiModule
import org.jellyfin.mobile.app.applicationModule
import org.jellyfin.mobile.data.databaseModule
import org.jellyfin.mobile.network.AppProxySelector
import org.jellyfin.mobile.utils.JellyTree
import org.jellyfin.mobile.utils.isWebViewSupported
import org.jellyfin.mobile.utils.toast
import org.jellyfin.mobile.webapp.webViewImageCacheDirectory
import org.koin.android.ext.koin.androidContext
import org.koin.androidx.fragment.koin.fragmentFactory
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import timber.log.Timber
import java.net.ProxySelector

@Suppress("unused")
class JellyfinApplication : Application(), SingletonImageLoader.Factory {
    private var startupCacheToastPending = false

    override fun newImageLoader(context: PlatformContext): ImageLoader =
        GlobalContext.get().get()

    override fun onCreate() {
        super.onCreate()

        // Setup logging
        Timber.plant(JellyTree())

        val koin = startKoin {
            androidContext(this@JellyfinApplication)
            fragmentFactory()

            modules(
                applicationModule,
                apiModule,
                databaseModule,
            )
        }.koin

        ProxySelector.setDefault(AppProxySelector(koin.get(), koin.get(), koin.get(), ProxySelector.getDefault()))

        val preferences = koin.get<AppPreferences>()
        val clearCacheOnStartup = BuildConfig.DEBUG && preferences.clearCacheOnStartup
        if (clearCacheOnStartup) {
            val imageCache = if (preferences.keepImageCacheOnStartup) webViewImageCacheDirectory(this) else null
            for (directory in externalCacheDirs + cacheDir) {
                directory?.listFiles()?.forEach { entry ->
                    if (entry != imageCache) entry.deleteRecursively()
                }
            }
        }

        if (BuildConfig.WEBVIEW_DEBUGGING_ENABLED && isWebViewSupported()) {
            if (clearCacheOnStartup) {
                WebView(this).apply {
                    clearCache(true)
                    destroy()
                }
            }
            WebView.setWebContentsDebuggingEnabled(true)
        }

        startupCacheToastPending = clearCacheOnStartup
    }

    internal fun showStartupCacheToast() {
        if (startupCacheToastPending) {
            startupCacheToastPending = false
            toast(R.string.toast_startup_cache_cleared)
        }
    }
}
