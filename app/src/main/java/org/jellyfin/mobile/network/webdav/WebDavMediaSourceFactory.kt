package org.jellyfin.mobile.network.webdav

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.extractor.ExtractorsFactory

/** Only native code can attach a WebDavPlayback. An arbitrary URI cannot request credentials. */
class WebDavMediaSourceFactory(
    private val normal: MediaSource.Factory,
    private val upstream: DataSource.Factory,
    private val extractors: ExtractorsFactory,
    private val client: WebDavClient,
) : MediaSource.Factory by normal {
    override fun createMediaSource(mediaItem: MediaItem): MediaSource {
        val config = mediaItem.localConfiguration
        val playback = config?.tag as? WebDavPlayback ?: return normal.createMediaSource(mediaItem)
        val factory = DataSource.Factory { Source(config.uri, playback) }
        return DefaultMediaSourceFactory(factory, extractors)
            .setLoadErrorHandlingPolicy(WebDavLoadPolicy)
            .createMediaSource(mediaItem)
    }

    private object WebDavLoadPolicy : DefaultLoadErrorHandlingPolicy() {
        override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
            val error = loadErrorInfo.exception
            val status = (error as? HttpDataSource.InvalidResponseCodeException)?.responseCode
            if (error is WebDavFailure || (status != null && status in 400..499 && status != 408 && status != 429)) {
                return C.TIME_UNSET
            }
            return super.getRetryDelayMsFor(loadErrorInfo)
        }
    }

    private inner class Source(private val video: Uri, private val playback: WebDavPlayback) : DataSource {
        private var trace: WebDavTrace? = null
        private var delegate: DataSource? = null
        private val listeners = mutableListOf<TransferListener>()

        override fun addTransferListener(transferListener: TransferListener) {
            listeners.add(transferListener)
            delegate?.addTransferListener(transferListener)
        }

        override fun open(dataSpec: DataSpec): Long {
            check(delegate == null)
            // External subtitles still use Jellyfin's authentication and network policy.
            val (source, spec) = if (dataSpec.uri == video) {
                val (target, mount) = playback.target()
                val listener = WebDavTrace(target, dataSpec.position)
                trace = listener
                val http = OkHttpDataSource.Factory(client.http.newBuilder().eventListener(listener).build())
                    .createDataSource()
                client.authorization(mount)?.let { http.setRequestProperty("Authorization", it) }
                http to dataSpec.withUri(Uri.parse(target.toString())).withRequestHeaders(emptyMap())
            } else {
                upstream.createDataSource() to dataSpec
            }
            delegate = source
            listeners.forEach(source::addTransferListener)
            return trace?.capture { source.open(spec) } ?: source.open(spec)
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val source = checkNotNull(delegate)
            return trace?.capture { source.read(buffer, offset, length) } ?: source.read(buffer, offset, length)
        }

        override fun getUri(): Uri? = delegate?.uri
        override fun getResponseHeaders() = delegate?.responseHeaders.orEmpty()

        override fun close() {
            val source = delegate
            delegate = null
            trace = null
            source?.close()
        }
    }
}
