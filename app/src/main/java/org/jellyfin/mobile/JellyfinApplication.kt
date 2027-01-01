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
import org.jellyfin.mobile.webapp.WebViewImageCache
import org.koin.android.ext.koin.androidContext
import org.koin.androidx.fragment.koin.fragmentFactory
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import timber.log.Timber
import java.net.ProxySelector

@Suppress("unused")
class JellyfinApplication : Application(), SingletonImageLoader.Factory {
    var cacheResetId: String? = null
        private set
    var resetImagesOnly = false
        private set
    private var startupCacheToast: Int? = null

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
        val clearImagesOnly = BuildConfig.DEBUG && preferences.clearOnlyImageCacheOnStartup
        val clearCacheOnStartup = BuildConfig.DEBUG && !clearImagesOnly && preferences.clearCacheOnStartup
        if (clearImagesOnly || clearCacheOnStartup) cacheResetId = java.util.UUID.randomUUID().toString()
        if (clearImagesOnly) {
            resetImagesOnly = true
            koin.get<WebViewImageCache>().clear()
            startupCacheToast = R.string.toast_webview_image_cache_cleared
        } else if (clearCacheOnStartup) {
            for (directory in externalCacheDirs + cacheDir) {
                directory?.listFiles()?.forEach { it.deleteRecursively() }
            }
            startupCacheToast = R.string.toast_startup_cache_cleared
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
    }

    internal fun showStartupCacheToast() {
        val message = startupCacheToast ?: return
        startupCacheToast = null
        toast(message)
    }
}
