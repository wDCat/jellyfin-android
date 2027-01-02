/**
 * Video Element Proxy for Jellyfin Android
 * 
 * This script intercepts HTML video element operations and delegates
 * actual video rendering to the native ExoPlayer through the VideoProxyBridge.
 */
(function() {
    'use strict';

    // Check if proxy is enabled
    const bridge = window.VideoProxyBridge;
    if (!bridge || !bridge.isEnabled()) {
        console.log('[VideoProxy] Video proxy is disabled');
        return;
    }

    console.log('[VideoProxy] Initializing video element proxy');

    // AVC support alone does not imply High 10 support. Keep server-transcoded
    // playback in the browser when Android cannot decode the original stream.
    const codecCapabilities = JSON.parse(window.NativeInterface.getCodecCapabilities());
    const nativeVideoCodecSet = new Set(
        (codecCapabilities.nativeVideoCodecs || []).map(codec => String(codec).toLowerCase()),
    );

    function isHigh10Stream(stream) {
        return stream?.Codec?.toLowerCase() === 'h264' &&
            (stream.Profile?.toLowerCase() === 'high 10' || stream.BitDepth === 10);
    }

    // NijiLucid imports decoded HTML video frames into WebGPU. SurfaceView
    // playback cannot supply those frames, so negotiate a browser stream while
    // enhancement is enabled, including when the preference was saved earlier.
    const enhancementSettingsKey = 'jellyfin.nijilucid.v1';
    let playbackItem = null;

    function enhancementEnabled() {
        if (bridge.supportsGpuMenu?.() && window.JellyfinWebOverlayEnhancementVersion === 1) return false;
        const seriesId = playbackItem?.SeriesId || (playbackItem?.Type === 'Series' ? playbackItem.Id : null);
        const serverId = playbackItem?.ServerId;
        // Match the web client's per-series settings. A series without a saved
        // profile starts with enhancement off, even if the global setting is on.
        const key = seriesId && serverId
            ? `${enhancementSettingsKey}.series.${encodeURIComponent(serverId)}.${encodeURIComponent(seriesId)}`
            : enhancementSettingsKey;
        try {
            const settings = JSON.parse(localStorage.getItem(key) || 'null');
            return settings && !Array.isArray(settings) && settings.enabled === true;
        } catch (_) {
            return false;
        }
    }

    let itemRequiresWebPlayer = false;
    let hardwareFallbackKey = null;
    function requiresBrowserDecoder() {
        return itemRequiresWebPlayer || hardwareFallbackKey !== null || !!enhancementEnabled();
    }

    let webPlaybackRequired = requiresBrowserDecoder();
    let reloadPlayback = null;
    let browserStatsLabels = null;
    let modeChanges = Promise.resolve();
    window.VideoProxy = Object.freeze({
        preparePlayback(item, requireWebPlayer = false) {
            // Called before the browser builds its codec profile or requests a
            // stream, so both negotiation and source assignment use one policy.
            playbackItem = item;
            itemRequiresWebPlayer = requireWebPlayer;
            if (!item?.Id || (hardwareFallbackKey && !hardwareFallbackKey.startsWith(normalizeId(item.Id) + ':'))) {
                hardwareFallbackKey = null;
            }
            webPlaybackRequired = requiresBrowserDecoder();
        },
        setPlaybackReloader(reload) {
            reloadPlayback = reload;
        },
        setBrowserStatsLabels(provider) {
            browserStatsLabels = provider;
            document.dispatchEvent(new Event('videoproxychange'));
        }
    });

    function updatePlaybackMode() {
        // Read the latest preference when each queued change starts. Changing the
        // policy during an in-flight PlaybackInfo request would mix the browser
        // profile with the native source handler (or the reverse).
        modeChanges = modeChanges.then(async () => {
            const item = playbackItem;
            const required = requiresBrowserDecoder();
            if (required === webPlaybackRequired) return;
            const previous = webPlaybackRequired;
            webPlaybackRequired = required;
            try {
                await reloadPlayback?.();
            } catch (_) {
                if (playbackItem === item) webPlaybackRequired = previous;
                console.warn('[VideoProxy] Could not switch video decoding mode');
            }
        });
    }
    window.addEventListener('android-enhancement-ready', updatePlaybackMode);
    window.addEventListener('nijilucid-settings', updatePlaybackMode);
    window.addEventListener('storage', event => {
        if (event.key === enhancementSettingsKey || event.key?.startsWith(enhancementSettingsKey + '.series.') || event.key === null) updatePlaybackMode();
    });

    // ─── Override canPlayType to report ExoPlayer audio capabilities ───
    //
    // The Jellyfin web client's HtmlVideoPlayer.getSupportedAudioStreams()
    // filters audio streams by the browser's DeviceProfile (built from
    // canPlayType results). Chrome/Android doesn't natively support codecs
    // like AC3, DTS, TrueHD, etc., so those audio tracks get filtered out.
    // When only ≤1 audio stream passes the filter,
    // setAudioStreamIndex() returns early without switching.
    //
    // By overriding canPlayType to report support for all audio codecs
    // that ExoPlayer can decode, we ensure the DeviceProfile includes them
    // and getSupportedAudioStreams() returns ALL audio tracks.
    const originalCanPlayType = HTMLMediaElement.prototype.canPlayType;
    HTMLMediaElement.prototype.canPlayType = function(type) {
        const original = originalCanPlayType.call(this, type);
        if (original || webPlaybackRequired) return original;

        // ExoPlayer-supported audio codecs that Chrome typically rejects
        const lowerType = type.toLowerCase();
        const exoPlayerAudioCodecs = [
            'ac-3', 'ec-3', 'ac3', 'eac3',       // Dolby Digital / E-AC3
            'dtse', 'dtsc', 'dtsh', 'dts',        // DTS variants
            'flac',                                 // FLAC
            'truehd', 'mlp',                        // Dolby TrueHD
            'alac',                                 // Apple Lossless
            'mp2', 'mp1',                           // MPEG audio layers
            'pcm', 'lpcm',                          // PCM variants
            'wma',                                  // Windows Media Audio
        ];

        for (const codec of exoPlayerAudioCodecs) {
            if (lowerType.includes(codec)) {
                return 'probably';
            }
        }

        return original;
    };
    console.log('[VideoProxy] canPlayType overridden for ExoPlayer audio codecs');

    // Store for proxied video elements
    const proxiedVideos = new Map();
    if (bridge.supportsGpuMenu?.()) {
        window.JellyfinAndroidEnhancement = Object.freeze({
            videoId(video) {
                for (const [id, state] of proxiedVideos) {
                    if (state.originalVideo === video && state.isProxied) return id;
                }
            },
            set(id, revision, plan) {
                if (proxiedVideos.has(id)) bridge.setGpuEnhancement(id, revision, plan);
            }
        });
    }
    let videoIdCounter = 0;
    const pageId = Date.now().toString(36) + Math.random().toString(36).slice(2);
    const playbackContexts = new Map();
    const failedNativeSources = new Set();
    const webFallbackSources = new Set();
    const transparentAncestors = new WeakMap();

    // --- Playback context capture via fetch interception ---
    // When the Jellyfin Web client calls the PlaybackInfo API before starting
    // playback, we capture the item ID, media source ID, and MediaStreams
    // so that when a blob: URL is set (from hls.js/MSE transcoding), we can
    // resolve the real direct-play URL on the native side.
    // We also capture audio stream indices for proper track mapping.
    let currentPlaybackContext = null;

    /**
     * Extract playback context from a PlaybackInfo API response.
     * Captures item ID, media source info, and audio/subtitle stream
     * indices for mapping between Jellyfin server indices and ExoPlayer
     * track group indices.
     */
    function extractPlaybackContext(itemId, data, mediaSource) {

        // Collect audio stream indices (server MediaStream.Index values)
        // in the order they appear. This establishes the mapping:
        //   audioStreamIndices[0] → ExoPlayer audio group 0
        //   audioStreamIndices[1] → ExoPlayer audio group 1
        //   etc.
        const audioStreamIndices = [];
        const subtitleStreamIndices = [];
        // Subtitle stream details for codec/delivery matching
        const subtitleStreams = [];
        if (mediaSource && mediaSource.MediaStreams) {
            for (const stream of mediaSource.MediaStreams) {
                if (stream.Type === 'Audio') {
                    audioStreamIndices.push(stream.Index);
                } else if (stream.Type === 'Subtitle') {
                    subtitleStreamIndices.push(stream.Index);
                    subtitleStreams.push({
                        index: stream.Index,
                        codec: (stream.Codec || stream.codec || '').toLowerCase(),
                        deliveryMethod: stream.DeliveryMethod || stream.deliveryMethod || '',
                        isExternal: !!(stream.IsExternal ?? stream.isExternal),
                        language: stream.Language || stream.language || '',
                        title: stream.DisplayTitle || stream.displayTitle || stream.Title || stream.title || '',
                    });
                }
            }
        }

        const videoStream = mediaSource?.MediaStreams?.find(stream => stream.Type === 'Video');
        const videoCodec = (videoStream?.Codec || videoStream?.codec || '').toLowerCase();
        const isHigh10 = isHigh10Stream(videoStream);
        const codecSupported = !videoCodec || nativeVideoCodecSet.size === 0 || nativeVideoCodecSet.has(videoCodec);
        const nativeVideoSupported = codecSupported && (!isHigh10 || codecCapabilities.h264High10Supported === true);

        const defaultSubtitleStreamIndex = mediaSource
            ? (mediaSource.DefaultSubtitleStreamIndex ?? -1) : -1;

        return {
            itemId: itemId,
            mediaSourceId: mediaSource ? mediaSource.Id : '',
            sourcePath: mediaSource?.Path || '',
            directHttp: mediaSource?.Protocol?.toLowerCase?.() === 'http' && mediaSource.SupportsDirectPlay &&
                !Object.keys(mediaSource.RequiredHttpHeaders || {}).length,
            playSessionId: data.PlaySessionId || '',
            nativeVideoSupported: nativeVideoSupported,
            audioStreamIndices: audioStreamIndices,
            subtitleStreamIndices: subtitleStreamIndices,
            subtitleStreams: subtitleStreams,
            defaultSubtitleStreamIndex: defaultSubtitleStreamIndex,
        };
    }

    const normalizeId = value => String(value || '').replace(/-/g, '').toLowerCase();
    const playbackContextKey = context => context?.itemId
        ? normalizeId(context.itemId) + ':' + normalizeId(context.mediaSourceId) : null;

    function capturePlaybackContext(itemId, data, url, body) {
        let requestedSource = new URL(url, document.baseURI).searchParams.get('MediaSourceId');
        try {
            const request = typeof body === 'string' ? JSON.parse(body) : body;
            requestedSource = request?.MediaSourceId || request?.mediaSourceId || requestedSource;
        } catch (_) { /* The request body may not be JSON. */ }
        const contexts = (data.MediaSources || []).map(source => extractPlaybackContext(itemId, data, source));
        for (const context of contexts) {
            playbackContexts.set(normalizeId(itemId) + ':' + normalizeId(context.mediaSourceId), context);
        }
        while (playbackContexts.size > 32) playbackContexts.delete(playbackContexts.keys().next().value);
        currentPlaybackContext = contexts.find(context => normalizeId(context.mediaSourceId) === normalizeId(requestedSource))
            || contexts[0] || null;
    }

    function stripUrlHash(rawUrl) {
        if (!rawUrl) return '';
        try {
            const parsed = new URL(rawUrl, document.baseURI);
            parsed.hash = '';
            return parsed.href;
        } catch (_) {
            return String(rawUrl).split('#')[0];
        }
    }

    function contextForSource(src) {
        if (src.startsWith('blob:')) return currentPlaybackContext;
        try {
            const url = new URL(src, document.baseURI);
            const itemId = url.pathname.match(/\/videos\/([^/]+)/i)?.[1];
            if (itemId) {
                const sourceId = url.searchParams.get('MediaSourceId') || url.searchParams.get('mediaSourceId');
                if (sourceId) return playbackContexts.get(normalizeId(itemId) + ':' + normalizeId(sourceId)) || null;
                return normalizeId(currentPlaybackContext?.itemId) === normalizeId(itemId) ? currentPlaybackContext : null;
            }
            const normalizedSrc = stripUrlHash(src);
            if (currentPlaybackContext?.sourcePath &&
                /^https?:\/\//i.test(currentPlaybackContext.sourcePath) &&
                stripUrlHash(currentPlaybackContext.sourcePath) === normalizedSrc) {
                return currentPlaybackContext;
            }
            for (const context of playbackContexts.values()) {
                if (context.sourcePath && /^https?:\/\//i.test(context.sourcePath) &&
                    stripUrlHash(context.sourcePath) === normalizedSrc) {
                    return context;
                }
            }
            return null;
        } catch (_) { return null; }
    }

    /**
     * Detect when the web client fetches a subtitle for an embedded SRT track.
     * Sets _activeNativeSubtitleIndex on the proxy state so the mode setter
     * can redirect to ExoPlayer native rendering instead of web DOM rendering.
     *
     * This handles the "External" delivery case: the server extracts embedded
     * SRT from the container and serves it via API, but ExoPlayer already has
     * the track embedded — it's more reliable to let ExoPlayer render it
     * natively via SubtitleView.
     */
    function handleSubtitleFetched(url) {
        const match = url.match(/\/Videos\/([^/]+)\/([^/]+)\/Subtitles\/(\d+)\//i);
        if (!match) return;
        for (const proxyState of proxiedVideos.values()) {
            const ctx = proxyState._playbackContext;
            if (!proxyState.isProxied || !ctx || normalizeId(ctx.itemId) !== normalizeId(match[1]) ||
                normalizeId(ctx.mediaSourceId) !== normalizeId(match[2])) continue;
            const stream = ctx.subtitleStreams.find(s => s.index === Number(match[3]));
            proxyState._activeNativeSubtitleIndex = -1;
            if (stream && !stream.isExternal && NATIVE_SUBTITLE_SERVER_CODECS.includes(stream.codec)) {
                const track = proxyState._textTrackList._tracks.find(t => t._source !== 'web' && t.id === String(stream.index));
                if (track) proxyState._activeNativeSubtitleIndex = track._index;
            }
        }
    }

    function preparePlaybackRequest(url, body) {
        if (typeof body !== 'string' || !/\/Items\/[^/]+\/PlaybackInfo/i.test(url)) return body;
        const itemId = String(url).match(/\/Items\/([^/]+)\/PlaybackInfo/i)?.[1];
        try {
            const request = JSON.parse(body);
            const sourceId = request.MediaSourceId || new URL(url, document.baseURI).searchParams.get('MediaSourceId') ||
                (normalizeId(currentPlaybackContext?.itemId) === normalizeId(itemId) ? currentPlaybackContext?.mediaSourceId : '');
            const sourceKey = playbackContextKey({ itemId, mediaSourceId: sourceId });
            if (failedNativeSources.has(sourceKey)) {
                // Neither the platform decoder nor the browser may accept the original audio.
                // Request fresh encoded streams instead of copying a failed track into HLS.
                return JSON.stringify({ ...request, EnableDirectPlay: false, EnableDirectStream: false,
                    AllowVideoStreamCopy: false, AllowAudioStreamCopy: false });
            }
            if (webPlaybackRequired || webFallbackSources.has(sourceKey) || !bridge.isEnabled()) return body;
            const profile = request.DeviceProfile;
            const nativeDirectPlayProfiles = codecCapabilities.nativeDirectPlayProfiles;
            if (!profile || !Array.isArray(nativeDirectPlayProfiles) || nativeDirectPlayProfiles.length === 0) return body;
            // Advertise native ExoPlayer/FFmpeg video decoders and containers before
            // negotiation so the server serves the original file for local decoding.
            profile.DirectPlayProfiles = [...(profile.DirectPlayProfiles || []), ...nativeDirectPlayProfiles];
            const filteredCodecProfiles = [];
            for (const codecProfile of profile.CodecProfiles || []) {
                if (codecProfile.Type !== 'Video' || typeof codecProfile.Codec !== 'string') {
                    filteredCodecProfiles.push(codecProfile);
                    continue;
                }
                const remainingCodecs = codecProfile.Codec
                    .split(',')
                    .map(c => c.trim())
                    .filter(c => c && !nativeVideoCodecSet.has(c.toLowerCase()));
                if (remainingCodecs.length > 0) {
                    filteredCodecProfiles.push({ ...codecProfile, Codec: remainingCodecs.join(',') });
                }
            }
            profile.CodecProfiles = [
                ...filteredCodecProfiles,
                ...(codecCapabilities.nativeVideoCodecProfiles || []),
            ];
            const nativeEmbeddedSubtitles = new Set(['pgssub', 'dvbsub']);
            const filteredSubtitleProfiles = (profile.SubtitleProfiles || []).filter(
                sub => !nativeEmbeddedSubtitles.has(String(sub?.Format || '').toLowerCase()),
            );
            profile.SubtitleProfiles = [
                ...filteredSubtitleProfiles,
                { Format: 'pgssub', Method: 'Embed' },
                { Format: 'dvbsub', Method: 'Embed' },
            ];
            return JSON.stringify(request);
        } catch (_) {
            return body;
        }
    }

    const originalFetch = window.fetch;
    window.fetch = async function(...args) {
        // Detect subtitle API fetches BEFORE awaiting response, so
        // _activeNativeSubtitleIndex is set before the web client processes
        // the response. This is critical for the mode setter to redirect
        // to ExoPlayer native rendering.
        try {
            const preUrl = typeof args[0] === 'string' ? args[0] :
                            (args[0] instanceof Request ? args[0].url : null);
            if (preUrl) {
                const subtitleMatch = preUrl.match(/\/Subtitles\/(\d+)\//);
                if (subtitleMatch) {
                    handleSubtitleFetched(preUrl);
                }
            }
        } catch (e) {
            console.warn('[VideoProxy] Error in pre-fetch subtitle detection:', e);
        }

        const requestUrl = typeof args[0] === 'string' ? args[0] : args[0]?.url;
        if (args[0] instanceof Request && !args[1]?.body && /\/PlaybackInfo/i.test(requestUrl)) {
            const body = await args[0].clone().text();
            const prepared = preparePlaybackRequest(requestUrl, body);
            if (prepared !== body) args[0] = new Request(args[0], { body: prepared });
        } else if (args[1]?.body) {
            args[1] = { ...args[1], body: preparePlaybackRequest(requestUrl, args[1].body) };
        }
        const response = await originalFetch.apply(this, args);

        try {
            const url = typeof args[0] === 'string' ? args[0] :
                         (args[0] instanceof Request ? args[0].url : null);

            if (url && url.includes('/PlaybackInfo')) {
                // Extract item ID from URL: /Items/{itemId}/PlaybackInfo
                const match = url.match(/\/Items\/([a-f0-9-]+)\/PlaybackInfo/i);
                if (match) {
                    const clonedResponse = response.clone();
                    const data = await clonedResponse.json();
                    capturePlaybackContext(match[1], data, url, args[1]?.body);
                    console.log('[VideoProxy] Captured playback context:',
                        JSON.stringify(currentPlaybackContext));
                }
            }
        } catch (e) {
            // Don't let our interception break normal fetch behavior
            console.warn('[VideoProxy] Error in fetch interception:', e);
        }

        return response;
    };

    // Also intercept XMLHttpRequest for compatibility with older web client versions
    const originalXHROpen = XMLHttpRequest.prototype.open;
    const originalXHRSend = XMLHttpRequest.prototype.send;

    XMLHttpRequest.prototype.open = function(method, url, ...rest) {
        this._videoProxyUrl = url;
        return originalXHROpen.call(this, method, url, ...rest);
    };

    XMLHttpRequest.prototype.send = function(body) {
        const xhrUrl = this._videoProxyUrl;
        body = preparePlaybackRequest(xhrUrl, body);
        if (xhrUrl && typeof xhrUrl === 'string') {
            if (xhrUrl.includes('/PlaybackInfo')) {
                this.addEventListener('load', function() {
                    try {
                        const match = xhrUrl.match(/\/Items\/([a-f0-9-]+)\/PlaybackInfo/i);
                        if (match && this.responseText) {
                            const data = JSON.parse(this.responseText);
                            capturePlaybackContext(match[1], data, xhrUrl, body);
                            console.log('[VideoProxy] Captured playback context (XHR):',
                                JSON.stringify(currentPlaybackContext));
                        }
                    } catch (e) {
                        console.warn('[VideoProxy] Error in XHR interception:', e);
                    }
                });
            }

            // Detect subtitle API fetches via XHR
            const subtitleMatch = xhrUrl.match(/\/Subtitles\/(\d+)\//);
            if (subtitleMatch) {
                handleSubtitleFetched(xhrUrl);
            }
        }
        return originalXHRSend.call(this, body);
    };

    // Generate unique video ID
    function generateVideoId() {
        return 'video_proxy_' + pageId + '_' + (++videoIdCounter);
    }

    // Debounce helper
    function debounce(func, wait) {
        let timeout;
        return function executedFunction(...args) {
            const later = () => {
                clearTimeout(timeout);
                func(...args);
            };
            clearTimeout(timeout);
            timeout = setTimeout(later, wait);
        };
    }

    /**
     * Proxy AudioTrack - mimics the HTML5 AudioTrack interface.
     * Setting 'enabled' triggers native audio track switching via the bridge.
     */
    class ProxyAudioTrack {
        constructor(trackList, info) {
            this._trackList = trackList;
            // Use the server's MediaStream.Index as the track id when available.
            // This aligns with how Safari exposes native audioTrack.id, and
            // ensures getTrackById(serverIndex) works if any code uses it.
            this.id = String(info.serverStreamIndex ?? info.index);
            this.kind = info.isDefault ? 'main' : 'alternative';
            this.label = info.label || '';
            this.language = info.language || '';
            this._enabled = info.isSelected || false;
            // _index is the ExoPlayer track group index (0-based among audio groups)
            this._index = info.index;
            this.channelCount = info.channelCount || 0;
            this.codec = info.codec || '';
        }

        get enabled() { return this._enabled; }
        set enabled(value) {
            const boolVal = !!value;
            if (boolVal === this._enabled) return;
            if (boolVal) {
                // Disable all other tracks in the list
                this._trackList._tracks.forEach(t => { t._enabled = false; });
                this._enabled = true;
                console.log(`[VideoProxy] Audio track ${this._index} (id=${this.id}) enabled for ${this._trackList._videoId}`);
                bridge.setAudioTrack(this._trackList._videoId, this._index);
                this._trackList._dispatchChange();
            } else {
                // Audio must have at least one enabled track; ignore disable
            }
        }
    }

    /**
     * Proxy AudioTrackList - mimics the HTML5 AudioTrackList interface.
     * Supports indexed access, length, getTrackById, iteration, and change events.
     */
    class ProxyAudioTrackList {
        constructor(videoId) {
            this._videoId = videoId;
            this._tracks = [];
            this._listeners = { change: [], addtrack: [], removetrack: [] };
            this.onchange = null;
            this.onaddtrack = null;
            this.onremovetrack = null;

            // Return a Proxy so that indexed access (list[0], list[1]) works
            return new Proxy(this, {
                get(target, prop, receiver) {
                    if (typeof prop === 'string' && /^\d+$/.test(prop)) {
                        return target._tracks[parseInt(prop, 10)];
                    }
                    // Support for...of iteration (Array.from also uses this)
                    if (prop === Symbol.iterator) {
                        return function() { return target._tracks[Symbol.iterator](); };
                    }
                    return Reflect.get(target, prop, receiver);
                }
            });
        }

        get length() { return this._tracks.length; }

        getTrackById(id) {
            return this._tracks.find(t => t.id === id) || null;
        }

        addEventListener(type, listener) {
            if (this._listeners[type]) this._listeners[type].push(listener);
        }

        removeEventListener(type, listener) {
            if (this._listeners[type]) {
                this._listeners[type] = this._listeners[type].filter(l => l !== listener);
            }
        }

        /**
         * Update the track list from ExoPlayer track info.
         * @param {Array} trackInfos - Track info objects from ExoPlayer
         * @param {Array} [serverStreamIndices] - Server MediaStream.Index values
         *   in the same order as the audio streams in the container. Maps
         *   ExoPlayer track group indices → server stream indices.
         */
        _update(trackInfos, serverStreamIndices) {
            this._tracks = trackInfos.map((info, i) => {
                // Enrich with server stream index for proper id/mapping
                const enriched = Object.assign({}, info, {
                    serverStreamIndex: (serverStreamIndices && serverStreamIndices[i] !== undefined)
                        ? serverStreamIndices[i]
                        : undefined,
                });
                return new ProxyAudioTrack(this, enriched);
            });
            this._dispatchChange();
        }

        _dispatchChange() {
            const event = new Event('change');
            this._listeners.change.forEach(l => l(event));
            if (typeof this.onchange === 'function') this.onchange(event);
        }
    }

    /**
     * Create a TextTrackCueList-like wrapper around an array of cues.
     * Supports indexed access, length, iteration, and getCueById.
     */
    function createCueList(cues) {
        const list = Array.isArray(cues) ? [...cues] : [];
        list.getCueById = function(id) {
            return list.find(c => c.id === id) || null;
        };
        return list;
    }

    /**
     * Subtitle codecs that ExoPlayer renders natively via SubtitleView.
     * For these codecs, ExoPlayer decodes the embedded subtitle track and
     * renders it directly — the web client's addCue is a no-op to prevent
     * dual subtitle display.
     *
     * All other codecs (ASS/SSA, VTT, PGS, etc.) are rendered by the
     * Jellyfin web client's DOM-based renderer: ExoPlayer's text tracks
     * remain disabled and the web client downloads + renders via addCue.
     */
    const NATIVE_SUBTITLE_CODECS = [
        'application/x-subrip',   // SubRip (.srt)
        'application/pgs',        // PGS (.sup / pgssub)
        'application/dvbsubs',    // DVB subtitles (dvbsub)
    ];

    /**
     * Jellyfin server-side codec names that correspond to NATIVE_SUBTITLE_CODECS.
     * Used to match PlaybackInfo stream data with ExoPlayer MIME types.
     */
    const NATIVE_SUBTITLE_SERVER_CODECS = ['srt', 'subrip', 'mov_text', 'tx3g', 'text', 'pgssub', 'pgs', 'dvbsub'];

    /**
     * Auto-enable ExoPlayer's subtitle track if the user's selected subtitle
     * is SRT/SubRip and embedded in the container.
     *
     * For embedded SRT, the web client relies on browser-native text track
     * rendering, which doesn't work with the ExoPlayer proxy (the browser
     * never decodes the container). ExoPlayer must render SRT natively via
     * SubtitleView instead.
     *
     * For external SRT files, the web client downloads them from the server
     * API and renders via its own DOM overlay — no ExoPlayer intervention.
     *
     * For non-SRT codecs, the web client downloads and renders via DOM.
     */
    function autoEnableSubtitleTrack(proxyState) {
        const ctx = proxyState._playbackContext;
        if (proxyState._subtitleSelectionInitialized || !ctx || !proxyState._textTrackList.length) return;
        proxyState._subtitleSelectionInitialized = true;
        if (ctx.defaultSubtitleStreamIndex < 0) return;

        // Find the selected subtitle stream in the server's metadata
        const selectedStream = ctx.subtitleStreams.find(
            s => s.index === ctx.defaultSubtitleStreamIndex
        );
        if (!selectedStream) return;

        // Only auto-enable for SRT/SubRip (ExoPlayer renders natively)
        if (!NATIVE_SUBTITLE_SERVER_CODECS.includes(selectedStream.codec)) {
            console.log(`[VideoProxy] Selected subtitle is ${selectedStream.codec} → web rendering`);
            return;
        }

        // External subtitle files are downloaded and rendered by the web
        // client. Only auto-enable ExoPlayer for embedded (non-external) SRT.
        if (selectedStream.isExternal) {
            console.log('[VideoProxy] Default subtitle is external SRT file → web rendering');
            return;
        }

        // Find the ProxyTextTrack by server stream index (ID-based lookup).
        // This is more reliable than positional mapping because ProxyTextTrack.id
        // is set to the server stream index during _update().
        const tracks = proxyState._textTrackList._tracks;
        const targetTrack = tracks.find(
            t => t._source !== 'web' && t.id === String(ctx.defaultSubtitleStreamIndex)
        );
        if (!targetTrack) {
            console.log('[VideoProxy] No ExoPlayer text track for server index ' +
                ctx.defaultSubtitleStreamIndex);
            return;
        }

        console.log(`[VideoProxy] Auto-enabling embedded SRT subtitle: ` +
            `server index=${ctx.defaultSubtitleStreamIndex}, ` +
            `exo group=${targetTrack._index}, codec=${targetTrack.codec}`);

        targetTrack.mode = 'showing';
    }

    /**
     * Proxy TextTrack - mimics the HTML5 TextTrack interface.
     *
     * Subtitle rendering is routed based on codec:
     * - SubRip (application/x-subrip): ExoPlayer renders natively via
     *   SubtitleView. addCue() is a no-op. The bridge is called to enable
     *   the text track in ExoPlayer.
     * - All other codecs: The web client downloads subtitle data and renders
     *   via DOM. addCue() stores cues, activeCues/cuechange drive rendering.
     *   ExoPlayer's text tracks remain disabled.
     */
    class ProxyTextTrack {
        constructor(trackList, info) {
            this._trackList = trackList;
            this.id = String(info.serverStreamIndex ?? info.index);
            this.kind = 'subtitles';
            this.label = info.label || '';
            this.language = info.language || '';
            this._mode = info.isSelected ? 'showing' : 'disabled';
            // _index is the ExoPlayer track group index (0-based among subtitle groups)
            this._index = info.index;
            // ExoPlayer MIME type (may be internal like 'application/x-media3-cues')
            this.codec = info.codec || '';
            // Server-side codec from Jellyfin API (e.g. 'srt', 'ass', 'subrip')
            this._serverCodec = info._serverCodec || '';
            // Jellyfin delivery method ('Embed', 'External', 'Encode')
            this._deliveryMethod = info._deliveryMethod || '';
            this._cues = [];
            this._lastActiveCueKey = '';
            this._nativeRendering = false;
            // 'exoplayer' for tracks reported by ExoPlayer, 'web' for addTextTrack()
            this._source = info._source || 'exoplayer';
            this._listeners = { cuechange: [] };
            this.oncuechange = null;
        }

        /**
         * Whether this track's codec is handled by ExoPlayer's native
         * subtitle renderer (SubtitleView) rather than the web client.
         *
         * Uses the server-side codec (from Jellyfin API) as the primary check
         * because Media3 reports all parsed subtitles as 'application/x-media3-cues'
         * regardless of the original format.
         */
        _isNativeRenderable() {
            if (this._serverCodec) {
                return NATIVE_SUBTITLE_SERVER_CODECS.includes(this._serverCodec);
            }
            return NATIVE_SUBTITLE_CODECS.includes(this.codec);
        }

        /** Return all cues as a TextTrackCueList-like object. */
        get cues() {
            return createCueList(this._cues);
        }

        /** Return cues active at the current playback time. */
        get activeCues() {
            // When ExoPlayer renders this track natively, cues are empty
            if (this._mode === 'disabled' || this._nativeRendering) return createCueList([]);
            const currentTime = this._trackList._getCurrentTime();
            const active = this._cues.filter(cue =>
                currentTime >= cue.startTime && currentTime < cue.endTime
            );
            return createCueList(active);
        }

        get mode() { return this._mode; }
        set mode(value) {
            const state = proxiedVideos.get(this._trackList._videoId);
            if (state) state._subtitleSelectionInitialized = true;
            if (value === this._mode) return;
            this._mode = value;

            if (value === 'showing' || value === 'hidden') {
                // Disable all other tracks
                this._trackList._tracks.forEach(t => {
                    if (t !== this) {
                        t._mode = 'disabled';
                        t._nativeRendering = false;
                    }
                });

                if (this._isNativeRenderable()) {
                    // ExoPlayer track with native-renderable codec (e.g. SRT)
                    this._nativeRendering = true;
                    bridge.setSubtitleTrack(this._trackList._videoId, this._index);
                    console.log(`[VideoProxy] Subtitle track ${this._index} (server=${this._serverCodec}) → ExoPlayer native`);
                } else {
                    // Check for native subtitle override: if the web client is
                    // loading a subtitle that maps to an embedded SRT track in
                    // ExoPlayer, redirect to native rendering via SubtitleView.
                    const proxyState = proxiedVideos.get(this._trackList._videoId);
                    let nativeIdx = proxyState?._activeNativeSubtitleIndex ?? -1;

                    if (nativeIdx >= 0) {
                        this._nativeRendering = true;
                        bridge.setSubtitleTrack(this._trackList._videoId, nativeIdx);
                        console.log(`[VideoProxy] Web track redirected → ExoPlayer group ${nativeIdx}`);
                    } else {
                        this._nativeRendering = false;
                        bridge.disableSubtitleTrack(this._trackList._videoId);
                        console.log(`[VideoProxy] Subtitle track ${this._index} → WebView DOM`);
                    }
                }
            } else if (value === 'disabled') {
                this._nativeRendering = false;
                // If no tracks are showing, disable ExoPlayer text tracks
                const anyShowing = this._trackList._tracks.some(t =>
                    t._mode === 'showing' || t._mode === 'hidden'
                );
                if (!anyShowing) {
                    bridge.disableSubtitleTrack(this._trackList._videoId);
                    // Clear native override so next selection starts fresh
                    const ps = proxiedVideos.get(this._trackList._videoId);
                    if (ps) ps._activeNativeSubtitleIndex = -1;
                }
            }

            this._trackList._dispatchChange();
        }

        /**
         * Add a cue to this text track.
         * No-op when ExoPlayer renders this track natively (prevents dual
         * subtitle display). For non-native tracks, cues are stored and
         * exposed via activeCues so the web client can render them.
         */
        addCue(cue) {
            // Jellyfin reuses existing tracks for downloaded cues, but only
            // disables tracks marked manualTrack when subtitles are turned off.
            // Mark an adopted embedded track too, including native-rendered cues.
            if (this._source === 'exoplayer' && !this.label.includes('manualTrack')) {
                this.label = this.label ? `${this.label} manualTrack` : 'manualTrack';
            }
            if (this._nativeRendering) return;
            this._cues.push(cue);
        }

        /**
         * Remove a cue from this text track.
         */
        removeCue(cue) {
            const idx = this._cues.indexOf(cue);
            if (idx >= 0) this._cues.splice(idx, 1);
        }

        /**
         * Check if the set of active cues has changed and fire cuechange
         * if so. Called periodically when currentTime updates.
         */
        _checkCueChange() {
            // Skip for native-rendered tracks (ExoPlayer handles them)
            if (this._mode === 'disabled' || this._nativeRendering || this._cues.length === 0) return;
            const currentTime = this._trackList._getCurrentTime();
            const active = this._cues.filter(cue =>
                currentTime >= cue.startTime && currentTime < cue.endTime
            );
            // Build a compact key from the active cue set for dirty-checking
            const key = active.map(c => `${c.startTime}:${c.endTime}`).join('|');
            if (key !== this._lastActiveCueKey) {
                this._lastActiveCueKey = key;
                const event = new Event('cuechange');
                this._listeners.cuechange.forEach(l => l(event));
                if (typeof this.oncuechange === 'function') this.oncuechange(event);
            }
        }

        addEventListener(type, listener) {
            if (this._listeners[type]) this._listeners[type].push(listener);
        }

        removeEventListener(type, listener) {
            if (this._listeners[type]) {
                this._listeners[type] = this._listeners[type].filter(l => l !== listener);
            }
        }
    }

    /**
     * Proxy TextTrackList - mimics the HTML5 TextTrackList interface.
     * Supports indexed access, length, getTrackById, and change events.
     */
    class ProxyTextTrackList {
        constructor(videoId) {
            this._videoId = videoId;
            this._tracks = [];
            this._cueOverlay = null;
            this._renderedCues = [];
            this._listeners = { change: [], addtrack: [], removetrack: [] };
            this.onchange = null;
            this.onaddtrack = null;
            this.onremovetrack = null;

            return new Proxy(this, {
                get(target, prop, receiver) {
                    if (typeof prop === 'string' && /^\d+$/.test(prop)) {
                        return target._tracks[parseInt(prop, 10)];
                    }
                    if (prop === Symbol.iterator) {
                        return function() { return target._tracks[Symbol.iterator](); };
                    }
                    return Reflect.get(target, prop, receiver);
                }
            });
        }

        get length() { return this._tracks.length; }

        getTrackById(id) {
            return this._tracks.find(t => t.id === id) || null;
        }

        addEventListener(type, listener) {
            if (this._listeners[type]) this._listeners[type].push(listener);
        }

        removeEventListener(type, listener) {
            if (this._listeners[type]) {
                this._listeners[type] = this._listeners[type].filter(l => l !== listener);
            }
        }

        /** Get the current playback time (seconds) from the proxied video. */
        _getCurrentTime() {
            const state = proxiedVideos.get(this._videoId);
            return state ? state._currentTime : 0;
        }

        /**
         * Check all tracks for cue changes.
         * Called after currentTime updates to fire cuechange events.
         */
        _checkCueChanges() {
            this._tracks.forEach(track => track._checkCueChange());
            this._renderCues();
        }

        // The browser cannot paint cues from our synthetic TextTrack objects.
        // Paint showing web cues above the native surface; hidden tracks remain
        // available to custom cuechange renderers without displaying twice.
        _renderCues() {
            const state = proxiedVideos.get(this._videoId);
            const video = state?.originalVideo;
            const cues = this._tracks.filter(track => track.mode === 'showing' && !track._nativeRendering)
                .flatMap(track => Array.from(track.activeCues));
            if (!state?._visible || !video?.parentElement || !cues.length) {
                this._clearCueOverlay();
                return;
            }
            if (!this._cueOverlay) {
                this._cueOverlay = document.createElement('div');
                this._cueOverlay.className = 'videoProxySubtitles';
                this._cueOverlay.style.cssText = 'position:fixed;pointer-events:none;overflow:hidden;z-index:2;';
            }
            if (this._cueOverlay.parentElement !== video.parentElement) video.parentElement.appendChild(this._cueOverlay);
            const rect = video.getBoundingClientRect();
            Object.assign(this._cueOverlay.style, {
                left: `${rect.left}px`, top: `${rect.top}px`, width: `${rect.width}px`, height: `${rect.height}px`,
                fontSize: `${Math.max(16, rect.height * 0.047)}px`,
            });
            if (cues.length === this._renderedCues.length && cues.every((cue, i) => cue === this._renderedCues[i])) return;
            this._renderedCues = cues;
            this._cueOverlay.replaceChildren();
            for (const cue of cues) {
                const line = document.createElement('div');
                line.style.cssText = 'position:absolute;left:2%;width:96%;text-align:center;white-space:pre-line;';
                line.style.textAlign = cue.align || 'center';
                if (typeof cue.line === 'number' && !cue.snapToLines) {
                    line.style.top = `${cue.line}%`;
                } else if (typeof cue.line === 'number' && cue.line >= 0) {
                    line.style.top = `${cue.line * 1.2}em`;
                } else {
                    line.style.bottom = `${typeof cue.line === 'number' ? Math.max(0, -cue.line - 1) * 1.2 + 0.5 : 0.5}em`;
                }
                const text = document.createElement('span');
                text.style.cssText = 'color:white;background:rgba(0,0,0,.8);padding:0 .15em;';
                // Jellyfin writes the user's text appearance into an inline ::cue rule.
                for (const style of document.querySelectorAll('style[id$="-cuestyle"]')) {
                    for (const rule of style.sheet?.cssRules || []) {
                        if (rule.selectorText?.includes('::cue')) text.style.cssText += rule.style.cssText;
                    }
                }
                if (typeof cue.getCueAsHTML === 'function') text.appendChild(cue.getCueAsHTML());
                else text.textContent = cue.text;
                line.appendChild(text);
                this._cueOverlay.appendChild(line);
            }
        }

        _clearCueOverlay() {
            this._cueOverlay?.remove();
            this._cueOverlay = null;
            this._renderedCues = [];
        }

        /**
         * Add a track created via video.addTextTrack().
         * Fires the addtrack event so the web client discovers it.
         */
        _addTrack(track) {
            this._tracks.push(track);
            const event = new Event('addtrack');
            event.track = track;
            this._listeners.addtrack.forEach(l => l(event));
            if (typeof this.onaddtrack === 'function') this.onaddtrack(event);
        }

        /**
         * Update the track list from ExoPlayer track info.
         * Preserves tracks created by the web client via addTextTrack().
         *
         * Mapping strategy: ExoPlayer only sees subtitle tracks embedded in the
         * container (IsExternal=false). Filter server streams to non-external
         * ones and map by position, so ExoPlayer group 0 → first embedded
         * server stream, group 1 → second embedded server stream, etc.
         *
         * @param {Array} trackInfos - Track info objects from ExoPlayer
         * @param {Array} [serverStreamIndices] - Server MediaStream.Index values
         * @param {Array} [serverSubtitleStreams] - Subtitle stream details from PlaybackInfo
         */
        _update(trackInfos, serverStreamIndices, serverSubtitleStreams) {
            const webTracks = this._tracks.filter(t => t._source === 'web');
            const oldTracks = this._tracks.filter(t => t._source !== 'web');

            // ExoPlayer only has tracks embedded in the container.
            // Filter to non-external server streams for positional mapping.
            const embeddedServerStreams = serverSubtitleStreams
                ? serverSubtitleStreams.filter(s => !s.isExternal)
                : [];

            const exoTracks = trackInfos.map((info, i) => {
                let serverStream = embeddedServerStreams[i];

                // Fallback: if embedded-stream filtering didn't produce enough
                // entries (e.g., IsExternal wasn't in the API response), try
                // the original positional mapping against all streams.
                if (!serverStream && serverStreamIndices && serverStreamIndices[i] !== undefined) {
                    const fallbackIdx = serverStreamIndices[i];
                    serverStream = serverSubtitleStreams
                        ? serverSubtitleStreams.find(s => s.index === fallbackIdx)
                        : undefined;
                }

                const serverIdx = serverStream ? serverStream.index : undefined;
                const enriched = Object.assign({}, info, {
                    serverStreamIndex: serverIdx,
                    _serverCodec: serverStream ? serverStream.codec : '',
                    _deliveryMethod: serverStream ? serverStream.deliveryMethod : '',
                });
                const existing = oldTracks.find(t => t._index === info.index && t.id === String(serverIdx ?? info.index));
                if (existing) {
                    existing._mode = info.isSelected ? 'showing' : 'disabled';
                    existing._nativeRendering = !!info.isSelected && existing._isNativeRenderable();
                    return existing;
                }
                const track = new ProxyTextTrack(this, enriched);
                track._nativeRendering = !!info.isSelected && track._isNativeRenderable();
                return track;
            });

            this._tracks = [...exoTracks, ...webTracks];

            // Fire addtrack events so the web client discovers embedded text
            // tracks (it listens for addtrack to detect native text tracks).
            exoTracks.filter(track => !oldTracks.includes(track)).forEach(track => {
                const event = new Event('addtrack');
                event.track = track;
                this._listeners.addtrack.forEach(l => l(event));
                if (typeof this.onaddtrack === 'function') this.onaddtrack(event);
            });

            this._dispatchChange();
        }

        _dispatchChange() {
            const event = new Event('change');
            this._listeners.change.forEach(l => l(event));
            if (typeof this.onchange === 'function') this.onchange(event);
            this._renderCues();
        }
    }

    // Cover ExoPlayer's three skipped 250 ms ticks after a seek plus the next tick.
    const MAX_CLOCK_PROJECTION_MS = 1000;
    const CLOCK_CORRECTION_SECONDS = 0.5;

    /** State of one proxied video element. */
    class VideoProxyState {
        constructor(videoId, originalVideo) {
            this.videoId = videoId;
            this.originalVideo = originalVideo;
            this.isProxied = false;
            this._nativeDescriptors = {};
            let prototype = originalVideo;
            while ((prototype = Object.getPrototypeOf(prototype))) {
                for (const key of Object.getOwnPropertyNames(prototype)) {
                    if (!this._nativeDescriptors[key]) this._nativeDescriptors[key] = Object.getOwnPropertyDescriptor(prototype, key);
                }
            }
            this._nativePause = originalVideo.pause.bind(originalVideo);
            this._nativeLoad = originalVideo.load.bind(originalVideo);
            this._nativeRemoveAttribute = originalVideo.removeAttribute.bind(originalVideo);
            this._playbackContext = null;
            this._subtitleSelectionInitialized = false;
            this._destroyed = false;
            this._error = null;
            this._buffering = false;
            this._playing = false;
            this._hardwareFallbackVideoId = null;
            
            // Whether the native ExoPlayer has been created for this video
            this._nativeCreated = false;
            this._pendingPlayPromises = [];
            
            this._src = '';
            // Keep the native sample separate from the clock for timeupdate and subtitle cue checks.
            this._currentTime = 0;
            this.resetClock(0);
            this._duration = 0;
            this._paused = true;
            this._ended = false;
            this._volume = 1.0;
            this._muted = false;
            this._playbackRate = 1.0;
            this._readyState = 0;
            this._buffered = 0;
            this._seekable = false;

            // Track lists
            this._audioTrackList = new ProxyAudioTrackList(videoId);
            this._textTrackList = new ProxyTextTrackList(videoId);

            // When the web client downloads a subtitle that maps to an embedded
            // SRT track in ExoPlayer, this field holds the ExoPlayer group index
            // so the mode setter can redirect to native rendering.
            this._activeNativeSubtitleIndex = -1;
            
            // Seeking state: guards against stale position updates from native
            // during the window between JS bridge.seek() and ExoPlayer processing.
            this._seeking = false;
            this._seekAcknowledged = false;

            // Post-seek guard: timestamp when the last seek completed (seeked=true
            // received). For a short window after this, reject position updates that
            // jump to 0 — ExoPlayer may transiently report position 0 before its
            // internal tracker stabilizes, especially for large files over slow networks.
            this._seekCompletedAt = -Infinity;

            // Position tracking
            this._bounds = { x: 0, y: 0, width: 0, height: 0 };
            this._visible = true;
            this._fullscreen = false;

            // Native video intrinsic dimensions (from ExoPlayer)
            this._nativeVideoWidth = 0;
            this._nativeVideoHeight = 0;
            
            // Saved ancestor styles for transparency restoration
            this._savedStyles = [];
            
            // Observers
            this._resizeObserver = null;
            this._intersectionObserver = null;
            this._mutationObserver = null;
            this._boundUpdatePosition = debounce(this.updatePosition.bind(this), 16);
        }

        clampTime(time) {
            return Math.max(0, this._duration > 0 ? Math.min(time, this._duration) : time);
        }

        resetClock(position) {
            this._clockPosition = position;
            this._clockAt = null;
            this._clockUntil = 0;
            this._clockCorrection = 0;
        }

        mediaTime(now = performance.now()) {
            if (this._clockAt === null) return this.clampTime(this._clockPosition);
            const elapsed = Math.max(0, Math.min(now, this._clockUntil) - this._clockAt) / 1000;
            return this.clampTime(this._clockPosition + elapsed * this._playbackRate +
                Math.min(elapsed, CLOCK_CORRECTION_SECONDS) * this._clockCorrection);
        }

        get playing() {
            return !this._paused && !this._ended && !this._buffering && !this._error && this._readyState >= 3;
        }

        syncClock(sample = null) {
            // Play/pause and buffering notifications repeat the last position.
            // They must neither rewind a frozen clock nor extend a stale sample.
            const running = this._clockAt !== null;
            const advancing = this.playing && !this._seeking;
            if (sample === null && running === advancing) return;

            const now = performance.now();
            const expected = this.mediaTime(now);
            const position = sample ?? expected;
            if (!advancing) return this.resetClock(position);

            const drift = position - expected;
            if (running && Math.abs(drift) <= CLOCK_CORRECTION_SECONDS) {
                // Ease small errors over half a second at up to ±10% of the
                // playback rate. A late sample never moves a frame backwards.
                const limit = this._playbackRate * 0.1;
                this._clockPosition = expected;
                this._clockCorrection = Math.max(-limit, Math.min(limit, drift / CLOCK_CORRECTION_SECONDS));
            } else {
                this._clockPosition = position;
                this._clockCorrection = 0;
            }
            this._clockAt = now;
            this._clockUntil = now + MAX_CLOCK_PROJECTION_MS;
        }

        setRate(rate) {
            rate = Math.max(0.25, Math.min(2, rate));
            if (this._clockAt !== null && rate !== this._playbackRate) {
                // Settle at the old rate without extending the native sample's lifetime.
                const now = performance.now();
                this._clockPosition = this.mediaTime(now);
                this._clockAt = now;
                this._clockCorrection = 0;
            }
            this._playbackRate = rate;
            bridge.setPlaybackRate(this.videoId, rate);
        }

        nativeGet(prop) {
            return this._nativeDescriptors[prop]?.get?.call(this.originalVideo);
        }

        nativeSet(prop, value) {
            this._nativeDescriptors[prop]?.set?.call(this.originalVideo, value);
        }

        settlePlayPromises(error = null) {
            const pending = this._pendingPlayPromises.splice(0);
            for (const promise of pending) {
                if (error) promise.reject(error);
                else promise.resolve();
            }
        }

        releaseNativePlayer() {
            clearLoadStatus(this);
            if (bitrateChipVideoId === this.videoId) updateBitrateChip(null, null);
            this.settlePlayPromises(new DOMException('Playback source changed', 'AbortError'));
            this.stopObserving();
            this._textTrackList._clearCueOverlay();
            this.restoreTransparency();
            if (this._nativeCreated) bridge.onVideoElementDestroyed(this.videoId);
            this._nativeCreated = false;
            this.resetClock(0);
            this.isProxied = false;
            proxiedVideos.delete(this.videoId);
            document.dispatchEvent(new Event('videoproxychange'));
        }

        setSource(value) {
            value = String(value);
            // Keep settings written before assigning the source.
            if (!this.isProxied && !this._destroyed) {
                this._volume = this.nativeGet('volume') ?? this._volume;
                this._muted = this.nativeGet('muted') ?? this._muted;
                this._playbackRate = this.nativeGet('playbackRate') ?? this._playbackRate;
            }
            this.releaseNativePlayer();
            this._destroyed = false;
            this.videoId = generateVideoId();
            this._src = value;
            this._playbackContext = contextForSource(value);
            this._subtitleSelectionInitialized = false;
            this._activeNativeSubtitleIndex = -1;
            this._audioTrackList = new ProxyAudioTrackList(this.videoId);
            this._textTrackList = new ProxyTextTrackList(this.videoId);
            this._currentTime = this._duration = this._readyState = this._buffered = 0;
            this._seekable = false;
            this._nativeVideoWidth = this._nativeVideoHeight = 0;
            this._bounds = { x: 0, y: 0, width: 0, height: 0 };
            this._paused = true;
            this._ended = this._seeking = this._buffering = this._playing = false;
            this._seekAcknowledged = false;
            this._seekCompletedAt = -Infinity;
            this._error = null;
            // A web retry after a native decode failure must keep its transcoded source.
            const sourceKey = playbackContextKey(this._playbackContext);
            this._webFallbackSource = false;
            const nativePlaybackAllowed = !webPlaybackRequired && this._playbackContext?.nativeVideoSupported !== false &&
                !failedNativeSources.has(sourceKey) && !webFallbackSources.has(sourceKey);
            // Test only the selected source. A WebDAV placeholder may be wrapped in
            // a static stream or a transcode even when SupportsDirectPlay is false.
            const context = this._playbackContext;
            const davSource = nativePlaybackAllowed && value && (
                (/^https?:\/\//i.test(value) && bridge.isWebDavAlias(value) && value) ||
                (context?.sourcePath && bridge.isWebDavAlias(context.sourcePath) && context.sourcePath)
            );
            const resolveBlob = nativePlaybackAllowed && value.startsWith('blob:') && this._playbackContext && bridge.isEnabled();
            const direct = nativePlaybackAllowed && value && !value.startsWith('blob:') && !value.startsWith('data:') && bridge.shouldProxyUrl(value);
            if (!davSource && !resolveBlob && !direct) {
                this._webFallbackSource = !!value && (webFallbackSources.has(sourceKey)
                    || hardwareFallbackKey === (sourceKey || '__active__'));
                this.nativeSet('src', value);
                this.nativeSet('volume', this._volume);
                this.nativeSet('muted', this._muted);
                this.nativeSet('playbackRate', this._playbackRate);
                return;
            }
            this._nativePause();
            if (this.nativeGet('src')) {
                this._nativeRemoveAttribute('src');
                this._nativeLoad();
            }
            this.isProxied = true;
            proxiedVideos.set(this.videoId, this);
            this.ensureNativePlayer();
            document.dispatchEvent(new Event('videoproxychange'));
            if (davSource) {
                bridge.setSource(this.videoId, davSource);
            } else if (resolveBlob) {
                bridge.resolveAndSetSource(this.videoId, this._playbackContext.itemId, this._playbackContext.mediaSourceId);
            } else {
                // A static Jellyfin stream can wrap the OpenList URL from PlaybackInfo.
                const useDownload = context?.directHttp && /^https?:\/\/[^?#]+\/d\//i.test(context.sourcePath) &&
                    /\/videos\/[^/?]+\/stream(?:\.\w+)?\?/i.test(value) && /[?&]static=true(?:&|$)/i.test(value);
                bridge.setSource(this.videoId, useDownload ? context.sourcePath : value);
            }
            bridge.setVolume(this.videoId, this._muted ? 0 : this._volume);
            this.setRate(this._playbackRate);
            this.startObserving();
        }

        ensureNativePlayer() {
            if (this._nativeCreated) return;
            this._nativeCreated = true;
            console.log(`[VideoProxy] Creating native player for ${this.videoId}`);
            bridge.onVideoElementCreated(this.videoId);
        }

        /**
         * Make the video area transparent so the native SurfaceView
         * beneath the WebView can show through.
         * Sets all ancestor elements' backgrounds to transparent and
         * saves original values for later restoration.
         */
        makeTransparent() {
            if (this._transparent) return;
            this._transparent = true;
            const properties = ['opacity', 'background', 'background-color'];
            this._videoStyles = properties.map(name => ({ name,
                value: this.originalVideo.style.getPropertyValue(name),
                priority: this.originalVideo.style.getPropertyPriority(name) }));
            this.originalVideo.style.setProperty('opacity', '0', 'important');
            this.originalVideo.style.setProperty('background', 'transparent', 'important');
            this.originalVideo.style.setProperty('background-color', 'transparent', 'important');
            for (let element = this.originalVideo.parentElement; element; element = element.parentElement) {
                let saved = transparentAncestors.get(element);
                if (!saved) {
                    saved = { element, count: 0, styles: ['background', 'background-color'].map(name => ({ name,
                        value: element.style.getPropertyValue(name), priority: element.style.getPropertyPriority(name) })) };
                    transparentAncestors.set(element, saved);
                    element.style.setProperty('background', 'transparent', 'important');
                    element.style.setProperty('background-color', 'transparent', 'important');
                }
                saved.count++;
                this._savedStyles.push(saved);
            }
        }

        restoreTransparency() {
            if (!this._transparent) return;
            const restore = (element, styles) => styles.forEach(({ name, value, priority }) => {
                if (value) element.style.setProperty(name, value, priority);
                else element.style.removeProperty(name);
            });
            restore(this.originalVideo, this._videoStyles);
            for (const saved of this._savedStyles) {
                if (--saved.count === 0) {
                    restore(saved.element, saved.styles);
                    transparentAncestors.delete(saved.element);
                }
            }
            this._savedStyles = [];
            this._transparent = false;
        }

        /**
         * Start observing the video element for position/size changes
         */
        startObserving() {
            this.stopObserving();
            // Resize observer for size changes
            this._resizeObserver = new ResizeObserver(() => {
                this._boundUpdatePosition();
            });
            this._resizeObserver.observe(this.originalVideo);

            // Intersection observer for visibility
            this._intersectionObserver = new IntersectionObserver((entries) => {
                for (const entry of entries) {
                    this._visible = entry.isIntersecting;
                    bridge.setVisibility(this.videoId, this._visible);
                    this._textTrackList._renderCues();
                }
            }, { threshold: [0, 0.1, 0.5, 1.0] });
            this._intersectionObserver.observe(this.originalVideo);

            // Listen for scroll events
            window.addEventListener('scroll', this._boundUpdatePosition, { passive: true });
            window.addEventListener('resize', this._boundUpdatePosition);
            document.addEventListener('fullscreenchange', this._boundUpdatePosition);
            document.addEventListener('scroll', this._boundUpdatePosition, { passive: true, capture: true });

            // Initial position update
            this.updatePosition();
        }

        /**
         * Stop observing
         */
        stopObserving() {
            if (this._resizeObserver) {
                this._resizeObserver.disconnect();
                this._resizeObserver = null;
            }
            if (this._intersectionObserver) {
                this._intersectionObserver.disconnect();
                this._intersectionObserver = null;
            }
            window.removeEventListener('scroll', this._boundUpdatePosition);
            window.removeEventListener('resize', this._boundUpdatePosition);
            document.removeEventListener('fullscreenchange', this._boundUpdatePosition);
            document.removeEventListener('scroll', this._boundUpdatePosition, { capture: true });
        }

        /**
         * Update the position of the video overlay
         */
        updatePosition() {
            const rect = this.originalVideo.getBoundingClientRect();
            const newBounds = {
                x: rect.left,
                y: rect.top,
                width: rect.width,
                height: rect.height,
                viewportWidth: window.innerWidth,
                objectFit: getComputedStyle(this.originalVideo).objectFit || 'contain'
            };

            // Only update if bounds changed
            if (this._bounds.x !== newBounds.x ||
                this._bounds.y !== newBounds.y ||
                this._bounds.width !== newBounds.width ||
                this._bounds.height !== newBounds.height ||
                this._bounds.viewportWidth !== newBounds.viewportWidth ||
                this._bounds.objectFit !== newBounds.objectFit) {
                this._bounds = newBounds;
                bridge.updateBounds(this.videoId, JSON.stringify(newBounds));
            }
            this._textTrackList._renderCues();
        }

        /**
         * Dispatch a synthetic event on the original video element
         */
        dispatchEvent(eventType, detail = null) {
            const event = new Event(eventType, { bubbles: true, cancelable: false });
            if (detail) {
                Object.assign(event, detail);
            }
            this.originalVideo.dispatchEvent(event);
        }

        /**
         * Clean up resources
         */
        destroy() {
            if (this._destroyed) return;
            this.releaseNativePlayer();
            this._destroyed = true;
            this._paused = true;
        }
    }

    /**
     * Create property descriptors for video element proxy
     */
    function createPropertyDescriptors(state) {
        return {
            // Source property
            src: {
                get() { return state.isProxied ? state._src : state.nativeGet('src'); },
                set(value) { state.setSource(value); }
            },
            currentSrc: {
                get() { return state.isProxied ? state._src : state.nativeGet('currentSrc'); }
            },
            error: {
                get() { return state.isProxied ? state._error : state.nativeGet('error'); }
            },

            // Current time
            currentTime: {
                get() { return state.isProxied ? state.mediaTime() : state.nativeGet('currentTime'); },
                set(value) {
                    if (!state.isProxied) return state.nativeSet('currentTime', value);
                    const time = Number(value);
                    if (!Number.isFinite(time)) throw new TypeError('Invalid currentTime');
                    state._currentTime = state.clampTime(time);
                    state.resetClock(state._currentTime);
                    state._seeking = true;
                    state._seekAcknowledged = false;
                    // Jellyfin commits the OSD slider synchronously in its change handler.
                    // Resume, chapter jumps and other currentTime writes must stay exact.
                    const event = window.event;
                    const slider = event?.type === 'change' && event.target?.matches?.('.osdPositionSlider');
                    state.dispatchEvent('seeking');
                    const timeMs = Math.floor(state._currentTime * 1000);
                    if (slider) bridge.seekFromSlider(state.videoId, timeMs);
                    else bridge.seek(state.videoId, timeMs);
                    state._textTrackList._checkCueChanges();
                }
            },

            // Seeking state (read-only)
            seeking: {
                get() { return state.isProxied ? state._seeking : state.nativeGet('seeking'); }
            },

            // Duration (read-only from JS perspective)
            duration: {
                get() { return state.isProxied ? state._duration : state.nativeGet('duration'); },
                set(value) { state._duration = value; }
            },

            // Paused state
            paused: {
                get() { return state.isProxied ? state._paused : state.nativeGet('paused'); },
                set(value) { state._paused = value; }
            },

            // Ended state
            ended: {
                get() { return state.isProxied ? state._ended : state.nativeGet('ended'); },
                set(value) { state._ended = value; }
            },

            // Volume
            volume: {
                get() { return state.isProxied ? state._volume : state.nativeGet('volume'); },
                set(value) {
                    state._volume = Math.max(0, Math.min(1, value));
                    if (state.isProxied) {
                        bridge.setVolume(state.videoId, state._muted ? 0 : state._volume);
                        state.dispatchEvent('volumechange');
                    } else {
                        state.nativeSet('volume', state._volume);
                    }
                }
            },

            // Muted
            muted: {
                get() { return state.isProxied ? state._muted : state.nativeGet('muted'); },
                set(value) {
                    state._muted = value;
                    if (state.isProxied) {
                        bridge.setVolume(state.videoId, value ? 0 : state._volume);
                        state.dispatchEvent('volumechange');
                    } else {
                        state.nativeSet('muted', value);
                    }
                }
            },

            // Playback rate
            playbackRate: {
                get() { return state.isProxied ? state._playbackRate : state.nativeGet('playbackRate'); },
                set(value) {
                    if (!state.isProxied) return state.nativeSet('playbackRate', value);
                    const rate = Number(value);
                    if (!Number.isFinite(rate)) throw new TypeError('Invalid playbackRate');
                    state.setRate(rate);
                    state.dispatchEvent('ratechange');
                }
            },

            // Ready state
            readyState: {
                get() { return state.isProxied ? state._readyState : state.nativeGet('readyState'); },
                set(value) { state._readyState = value; }
            },

            // Video dimensions (intrinsic video size from ExoPlayer)
            videoWidth: {
                get() { return state.isProxied ? state._nativeVideoWidth : state.nativeGet('videoWidth'); }
            },
            videoHeight: {
                get() { return state.isProxied ? state._nativeVideoHeight : state.nativeGet('videoHeight'); }
            },

            // Advertise native seeking so the web client uses currentTime instead
            // of reloading the source and destroying the SurfaceView on every seek.
            seekable: {
                get() {
                    if (!state.isProxied) return state.nativeGet('seekable');
                    const end = state._seekable && Number.isFinite(state._duration) ? state._duration : 0;
                    return {
                        length: end > 0 ? 1 : 0,
                        start(index) { if (index !== 0 || end <= 0) throw new DOMException('Invalid range', 'IndexSizeError'); return 0; },
                        end(index) { if (index !== 0 || end <= 0) throw new DOMException('Invalid range', 'IndexSizeError'); return end; }
                    };
                }
            },

            // Buffered range reported by ExoPlayer
            buffered: {
                get() {
                    if (!state.isProxied) return state.nativeGet('buffered');
                    const end = state._buffered;
                    return {
                        length: end > 0 ? 1 : 0,
                        start(index) { if (index !== 0 || end <= 0) throw new DOMException('Invalid range', 'IndexSizeError'); return 0; },
                        end(index) { if (index !== 0 || end <= 0) throw new DOMException('Invalid range', 'IndexSizeError'); return end; }
                    };
                }
            },

            // Audio tracks - proxied from ExoPlayer
            audioTracks: {
                get() { return state.isProxied ? state._audioTrackList : state.nativeGet('audioTracks'); }
            },

            // Text tracks - proxied from ExoPlayer
            textTracks: {
                get() { return state.isProxied ? state._textTrackList : state.nativeGet('textTracks'); }
            }
        };
    }

    /**
     * Wrap video element methods
     */
    function wrapVideoMethods(video, state) {
        const originalPlay = video.play.bind(video);
        const originalPause = video.pause.bind(video);
        const originalLoad = video.load.bind(video);
        const originalSetAttribute = video.setAttribute.bind(video);
        const originalRemoveAttribute = video.removeAttribute.bind(video);

        video.setAttribute = function(name, value) {
            if (String(name).toLowerCase() === 'src') state.setSource(value);
            else originalSetAttribute(name, value);
        };
        video.removeAttribute = function(name) {
            if (String(name).toLowerCase() === 'src') state.setSource('');
            originalRemoveAttribute(name);
        };

        video.play = function() {
            if (state.isProxied) {
                // Match HTMLMediaElement.play(): callers may restore pause or
                // tracks only after playback has actually started. Returning an
                // already-resolved promise skips the web player's startup seek.
                const started = state._playing && !state._paused;
                const promise = started ? Promise.resolve() : new Promise((resolve, reject) => {
                    state._pendingPlayPromises.push({ resolve, reject });
                });
                if (state._paused) {
                    state._paused = false;
                    state.dispatchEvent('play');
                }
                state._ended = false;
                bridge.play(state.videoId);
                return promise;
            }
            return originalPlay();
        };

        video.pause = function() {
            if (state.isProxied) {
                state.settlePlayPromises(new DOMException('Playback was paused', 'AbortError'));
                if (!state._paused) {
                    state._paused = true;
                    state._playing = false;
                    state.syncClock();
                    state.dispatchEvent('pause');
                }
                bridge.pause(state.videoId);
                return;
            }
            return originalPause();
        };

        video.load = function() {
            if (state.isProxied) {
                state.setSource(state._src);
                return;
            }
            return originalLoad();
        };

        // A proxied element has no browser-rendered frames. Do not advertise its
        // empty HTML counters as a measured zero-FPS native renderer.
        const originalQuality = video.getVideoPlaybackQuality?.bind(video);
        if (originalQuality) {
            Object.defineProperty(video, 'getVideoPlaybackQuality', {
                configurable: true,
                get: () => state.isProxied ? undefined : originalQuality
            });
        }

        // Request fullscreen handling
        const originalRequestFullscreen = video.requestFullscreen?.bind(video);
        if (originalRequestFullscreen) {
            video.requestFullscreen = function(options) {
                if (state.isProxied) {
                    state._fullscreen = true;
                    bridge.setFullscreen(state.videoId, true);
                    return Promise.resolve();
                }
                return originalRequestFullscreen(options);
            };
        }

        // Intercept addTextTrack so tracks created by the web client
        // (e.g., for external subtitles) go through our ProxyTextTrackList.
        const originalAddTextTrack = video.addTextTrack?.bind(video);
        video.addTextTrack = function(kind, label, language) {
            if (state.isProxied) {
                const trackInfo = {
                    index: state._textTrackList._tracks.length,
                    label: label || '',
                    language: language || '',
                    codec: '',
                    channelCount: 0,
                    isDefault: false,
                    isForced: kind === 'forced',
                    isSelected: false,
                    _source: 'web',
                };
                const track = new ProxyTextTrack(state._textTrackList, trackInfo);
                track.kind = kind || 'subtitles';
                state._textTrackList._addTrack(track);
                console.log(`[VideoProxy] addTextTrack: kind=${kind} label=${label} lang=${language}` +
                    ` (nativeOverride=${state._activeNativeSubtitleIndex})`);
                return track;
            }
            return originalAddTextTrack ? originalAddTextTrack(kind, label, language) : null;
        };
    }

    /**
     * Proxy an existing video element
     */
    function proxyVideoElement(video) {
        // Skip if already proxied
        if (video._videoProxyState) {
            const state = video._videoProxyState;
            if (state._destroyed) state.setSource(state._src);
            return video;
        }

        const videoId = generateVideoId();
        const state = new VideoProxyState(videoId, video);
        
        // Store state on video element
        video._videoProxyState = state;
        proxiedVideos.set(videoId, state);

        const existingSrc = state.nativeGet('src');

        // Apply property descriptors
        const descriptors = createPropertyDescriptors(state);
        for (const [prop, descriptor] of Object.entries(descriptors)) {
            try {
                Object.defineProperty(video, prop, { ...descriptor, configurable: true });
            } catch (e) {
                console.warn(`[VideoProxy] Failed to define property ${prop}:`, e);
            }
        }

        // Wrap methods
        wrapVideoMethods(video, state);

        // Handle removal from DOM
        const originalRemove = video.remove.bind(video);
        video.remove = function() {
            const result = originalRemove();
            if (!video.isConnected) state.destroy();
            return result;
        };

        if (existingSrc) state.setSource(existingSrc);
        console.log(`[VideoProxy] Proxied video element: ${videoId}`);
        return video;
    }

    /**
     * Intercept document.createElement to proxy video elements
     */
    const originalCreateElement = document.createElement.bind(document);
    document.createElement = function(tagName, options) {
        const element = originalCreateElement(tagName, options);
        if (tagName.toLowerCase() === 'video') {
            return proxyVideoElement(element);
        }
        return element;
    };

    /**
     * Proxy existing video elements on the page
     */
    function proxyExistingVideos() {
        const videos = document.querySelectorAll('video');
        videos.forEach(video => proxyVideoElement(video));
    }

    /**
     * Watch for dynamically added video elements
     */
    const domObserver = new MutationObserver((mutations) => {
        for (const mutation of mutations) {
            for (const node of mutation.addedNodes) {
                if (node.nodeType === Node.ELEMENT_NODE) {
                    if (node.tagName === 'VIDEO') {
                        proxyVideoElement(node);
                    }
                    // Check descendants
                    const videos = node.querySelectorAll?.('video');
                    if (videos) {
                        videos.forEach(video => proxyVideoElement(video));
                    }
                }
            }
            // A move within the document is not a player destruction.
            for (const node of mutation.removedNodes) {
                if (node.nodeType === Node.ELEMENT_NODE && !node.isConnected) {
                    // Check the node itself
                    if (node.tagName === 'VIDEO' && node._videoProxyState) {
                        node._videoProxyState.destroy();
                        proxiedVideos.delete(node._videoProxyState.videoId);
                    }
                    // Also check descendant video elements inside removed containers
                    const descendantVideos = node.querySelectorAll?.('video');
                    if (descendantVideos) {
                        descendantVideos.forEach(video => {
                            if (video._videoProxyState) {
                                video._videoProxyState.destroy();
                                proxiedVideos.delete(video._videoProxyState.videoId);
                            }
                        });
                    }
                }
            }
        }
    });

    // Start observing DOM
    domObserver.observe(document.documentElement, {
        childList: true,
        subtree: true
    });

    // The web client rewrites stage and elapsed time on every tick. Keep its
    // nodes intact so clearing the native stage immediately restores live progress.
    const statusStyle = document.createElement('style');
    statusStyle.textContent = `
        .videoProxyStatusActive > .videoPlaybackLoading-stage,
        .videoProxyStopped > .videoPlaybackLoading-metrics,
        .videoProxyStopped > .md3LoadingIndicator,
        .videoProxyStopped.videoPlaybackLoading-buttonProgress { display: none !important; }
        .videoPlaybackLoadingOverlay > .videoProxyStatusActive {
            top: 50%; bottom: auto; transform: translateY(-50%); padding: 1rem;
            background: none;
        }
        .videoProxyStopped.videoPlaybackLoading-details::before { display: none !important; }
        .videoProxyStopped.videoPlaybackLoading-floatingProgress {
            background: var(--md-sys-color-error-container, #8c1d18);
        }
        .videoProxyStopped.videoPlaybackLoading-floatingProgress::before,
        .videoProxyStatusError::before {
            content: '';
            display: block;
            background: var(--md-sys-color-on-error-container, #f9dedc);
            -webkit-mask: url("data:image/svg+xml,%3Csvg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 24 24'%3E%3Cpath fill-rule='evenodd' d='M12 2a10 10 0 1 0 0 20 10 10 0 1 0 0-20M11 7.5a1 1 0 0 1 2 0v5a1 1 0 0 1-2 0zM11 16.5a1 1 0 1 0 2 0 1 1 0 1 0-2 0'/%3E%3C/svg%3E") center / contain no-repeat;
        }
        .videoProxyStopped.videoPlaybackLoading-floatingProgress::before {
            position: absolute;
            inset: 17%;
        }
        .videoProxyStatusError::before {
            width: 32px;
            height: 32px;
            margin: 0 auto 6px;
            background: var(--md-sys-color-error, #ffb4ab);
        }
        .videoProxyStatusText { font-size: 1.125em; font-weight: 600; }
        .videoProxyStatusFallback {
            position: absolute; top: 50%; left: 50%; transform: translate(-50%, -50%);
            z-index: 2147483647; pointer-events: none; width: max-content; max-width: 94%;
            overflow-wrap: anywhere; text-align: center; color: white; text-shadow: 0 1px 4px black;
        }
    `;
    document.documentElement.append(statusStyle);

    function clearLoadStatus(state) {
        state?.loadStatus?.forEach(({ label, details, spinner }) => {
            label.remove();
            details?.classList.remove('videoProxyStatusActive', 'videoProxyStopped');
            spinner?.classList.remove('videoProxyStopped');
        });
        if (state) state.loadStatus = null;
    }

    function updateLoadStatus(videoId, text, stopped = false) {
        const state = proxiedVideos.get(videoId);
        if (text == null || !state?.isProxied || !state.originalVideo.isConnected) {
            clearLoadStatus(state);
            return;
        }
        const container = state.originalVideo.closest('.videoPlayerContainer');
        // Entry covers can coexist with the inline player during handoff.
        const surfaces = Array.from(document.querySelectorAll('.videoPlaybackLoading-details')).filter(details => {
            const owner = details.closest('.videoPlayerContainer');
            return !owner || owner === container;
        });
        if (!surfaces.length) surfaces.push(null);
        if (state.loadStatus?.length !== surfaces.length ||
            surfaces.some((details, i) => state.loadStatus[i].details !== details)) {
            clearLoadStatus(state);
            state.loadStatus = surfaces.map(details => {
                const label = document.createElement('span');
                label.setAttribute('role', 'status');
                label.className = 'videoProxyStatusText';
                const spinner = details?.closest('.videoPlaybackLoading-floatingProgress')
                    || (!details && document.querySelector('.videoPlaybackLoading-buttonProgress'));
                if (details) {
                    details.classList.add('videoProxyStatusActive');
                    details.prepend(label);
                } else {
                    label.classList.add('videoProxyStatusFallback');
                    // Button-style startup makes the player container transparent.
                    if (spinner || document.body.classList.contains('videoPlaybackLoadingActive')) {
                        label.style.position = 'fixed';
                        document.body.append(label);
                    } else {
                        (container || state.originalVideo.parentElement).append(label);
                    }
                }
                return { label, details, spinner };
            });
        }
        for (const { label, details, spinner } of state.loadStatus) {
            details?.classList.toggle('videoProxyStopped', stopped);
            spinner?.classList.toggle('videoProxyStopped', stopped);
            const floating = spinner?.classList.contains('videoPlaybackLoading-floatingProgress');
            label.classList.toggle('videoProxyStatusError', stopped && !floating);
            if (label.textContent !== text) label.textContent = text;
        }
    }

    let bitrateChip = null;
    let bitrateChipVideoId = null;
    function updateBitrateChip(videoId, text) {
        const state = proxiedVideos.get(videoId);
        if (text == null || !state?.isProxied || !state.originalVideo.isConnected) {
            bitrateChip?.remove();
            bitrateChip = null;
            bitrateChipVideoId = null;
            return;
        }
        if (!bitrateChip) {
            bitrateChip = document.createElement('div');
            bitrateChip.className = 'videoProxyBitrateChip';
            // This is passive status text, with no button semantics or live announcements.
            bitrateChip.style.cssText = `
                display: flex;
                align-items: center;
                gap: 5px;
                position: fixed;
                top: 48px;
                right: 12px;
                z-index: 2147483647;
                box-sizing: border-box;
                max-width: calc(100vw - 24px);
                padding: 6px 10px;
                border: 0;
                border-radius: 12px;
                background: var(--md-sys-color-surface-container-high, #2b2930);
                color: var(--md-sys-color-on-surface, #e6e0e9);
                font-family: sans-serif;
                font-size: 12px;
                font-weight: 400;
                line-height: normal;
                letter-spacing: normal;
                -webkit-text-size-adjust: none;
                white-space: nowrap;
                overflow: hidden;
                text-overflow: clip;
                pointer-events: none;
                user-select: none;
            `;
            const gauge = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
            gauge.setAttribute('viewBox', '0 0 24 24');
            gauge.setAttribute('aria-hidden', 'true');
            gauge.style.cssText = 'width: 16px; height: 16px; flex: none; fill: currentColor;';
            const dial = document.createElementNS(gauge.namespaceURI, 'path');
            dial.setAttribute('d', 'M4 19a10 10 0 1 1 16 0h-2.7a8 8 0 1 0-10.6 0z M10.6 13.6 18 9l-4.6 7.4a2 2 0 1 1-2.8-2.8z');
            gauge.append(dial);
            const label = document.createElement('span');
            label.className = 'videoProxyBitrateText';
            label.style.cssText = 'min-width: 0; overflow: hidden; text-overflow: ellipsis;';
            bitrateChip.append(gauge, label);
        }
        bitrateChipVideoId = videoId;
        const label = bitrateChip.querySelector('.videoProxyBitrateText');
        if (label.textContent !== text) label.textContent = text;
        const parent = document.fullscreenElement || document.body;
        if (parent && bitrateChip.parentNode !== parent) parent.appendChild(bitrateChip);
    }

    /**
     * API for native code to call back into JavaScript
     */
    window.VideoProxyCallback = {
        onBitrateIndicator: updateBitrateChip,
        onLoadStatus: updateLoadStatus,
        onDecodingModeChanged() {
            // A source rejected by the previous decoder may now play. Allow the
            // rebuilt player to update the HTML clock and future sources to retry.
            failedNativeSources.clear();
            webFallbackSources.clear();
            hardwareFallbackKey = null;
            webPlaybackRequired = requiresBrowserDecoder();
            for (const state of proxiedVideos.values()) {
                if (state._error?.code === 3 || state._error?.code === 4) state._error = null;
            }
        },
        onEnhancement(id, revision, state, reason, fps, diagnostics) {
            proxiedVideos.get(id)?.originalVideo.dispatchEvent(new CustomEvent('android-enhancement-status', {
                detail: { revision, state, reason, fps, diagnostics }
            }));
        },

        /**
         * Called when native player state changes
         */
        onStateChange(videoId, state) {
            const proxyState = proxiedVideos.get(videoId);
            if (!proxyState || !proxyState.isProxied) return;
            // CSS fit modes can change without resizing the video element.
            proxyState._boundUpdatePosition();
            const previousTime = proxyState._currentTime;
            const previousReadyState = proxyState._readyState;
            const previousDuration = proxyState._duration;
            const previousBuffered = proxyState._buffered;
            const previousPaused = proxyState._paused;
            const ended = state.ended && !proxyState._ended;
            if (state.seekable !== undefined) proxyState._seekable = state.seekable;
            if (state.duration !== undefined) proxyState._duration = state.duration / 1000;
            if (state.buffered !== undefined) proxyState._buffered = state.buffered / 1000;
            if (state.paused !== undefined) proxyState._paused = state.paused;
            if (state.readyState !== undefined) proxyState._readyState = state.readyState;

            let seekCompleted = false;
            if (proxyState._seeking) {
                // seekTo echoes the requested milliseconds before asking ExoPlayer
                // to seek. Ignore completions still queued for an earlier request.
                if (state.currentTime === Math.floor(previousTime * 1000)) proxyState._seekAcknowledged = true;
                const becameReady = previousReadyState <= 2 && state.readyState >= 4;
                if (proxyState._seekAcknowledged && (state.seeked || becameReady || ended)) {
                    // A slider seek can land on a nearby sync frame. Publish its actual time
                    // before seeked, including when paused and no progress ticks will follow.
                    if (state.seeked && Number.isFinite(state.currentTime)) {
                        proxyState._currentTime = proxyState.clampTime(state.currentTime / 1000);
                    }
                    proxyState._seeking = false;
                    proxyState._seekCompletedAt = performance.now();
                    seekCompleted = true;
                }
            } else if (!state.seeked && !proxyState._error && !proxyState._ended && Number.isFinite(state.currentTime)) {
                const time = state.currentTime / 1000;
                const rejectZero = performance.now() - proxyState._seekCompletedAt < 1500 && time < 1 && previousTime > 5;
                if (!rejectZero) proxyState._currentTime = proxyState.clampTime(time);
            }
            if (ended) {
                proxyState._ended = true;
                proxyState._paused = true;
                if (proxyState._duration > 0) proxyState._currentTime = proxyState._duration;
            }
            // Publish the clock before any synchronous listener can read it or seek again.
            const timeChanged = previousTime !== proxyState._currentTime;
            proxyState.syncClock(timeChanged ? proxyState._currentTime : null);
            if (previousDuration !== proxyState._duration) proxyState.dispatchEvent('durationchange');
            if (previousBuffered !== proxyState._buffered) proxyState.dispatchEvent('progress');
            if (previousPaused !== proxyState._paused) {
                if (proxyState._paused) {
                    proxyState.settlePlayPromises(new DOMException('Playback was paused', 'AbortError'));
                }
                proxyState.dispatchEvent(proxyState._paused ? 'pause' : 'play');
            }
            if (ended) proxyState.dispatchEvent('ended');
            if (state.readyState !== undefined) {
                if (previousReadyState < 1 && state.readyState >= 1) proxyState.dispatchEvent('loadedmetadata');
                if (previousReadyState < 2 && state.readyState >= 2) proxyState.dispatchEvent('loadeddata');
                if (previousReadyState < 3 && state.readyState >= 3) proxyState.dispatchEvent('canplay');
                if (previousReadyState < 4 && state.readyState >= 4) proxyState.dispatchEvent('canplaythrough');
            }
            if (seekCompleted) proxyState.dispatchEvent('seeked');
            if (seekCompleted || timeChanged) {
                proxyState.dispatchEvent('timeupdate');
                proxyState._textTrackList._checkCueChanges();
            }
            const playing = proxyState.playing;
            if (playing && !proxyState._playing) {
                proxyState.dispatchEvent('playing');
                proxyState.settlePlayPromises();
            }
            proxyState._playing = playing;
        },

        onBuffering(videoId, isBuffering) {
            const proxyState = proxiedVideos.get(videoId);
            if (!proxyState || !proxyState.isProxied) return;
            const waiting = isBuffering && !proxyState._buffering && !proxyState._paused;
            proxyState._buffering = isBuffering;
            if (isBuffering) proxyState._playing = false;
            proxyState.syncClock();
            if (waiting) proxyState.dispatchEvent('waiting');
        },

        /**
         * Called when an error occurs
         */
        onError(videoId, errorCode, errorMessage, details) {
            const proxyState = proxiedVideos.get(videoId);
            if (!proxyState || proxyState._hardwareFallbackVideoId === videoId) return;

            const isHardwareDecodeFailure = details?.hardwareDecodeFailed === true;
            if (isHardwareDecodeFailure) {
                const fallbackEnabled = bridge.isForceHardwareWebFallbackEnabled?.() === true;
                if (fallbackEnabled) {
                    const key = playbackContextKey(proxyState._playbackContext);
                    if (key) {
                        webFallbackSources.add(key);
                        while (webFallbackSources.size > 32) webFallbackSources.delete(webFallbackSources.values().next().value);
                    }
                    hardwareFallbackKey = key || '__active__';
                    webPlaybackRequired = requiresBrowserDecoder();
                    console.log('[VideoProxy] Hardware decoding failed, falling back to web player');
                    if ((proxyState._playing || proxyState._readyState >= 1 || proxyState._src.startsWith('blob:')) &&
                        typeof reloadPlayback === 'function') {
                        // Jellyfin reads paused and currentTime from this proxy before replacing the source.
                        // The source change releases the native player after that state has been captured.
                        proxyState._hardwareFallbackVideoId = videoId;
                        Promise.resolve(reloadPlayback()).catch(err => {
                            console.warn('[VideoProxy] Could not reload stream for web fallback:', err);
                        }).finally(() => {
                            if (proxyState._hardwareFallbackVideoId === videoId) {
                                proxyState._hardwareFallbackVideoId = null;
                            }
                        });
                        return;
                    }
                }
            } else if (errorCode === 3 || errorCode === 4) {
                const key = playbackContextKey(proxyState._playbackContext);
                if (key) {
                    failedNativeSources.add(key);
                    while (failedNativeSources.size > 32) failedNativeSources.delete(failedNativeSources.values().next().value);
                    console.log('[VideoProxy] Keeping web playback retries for failed native source');
                }
            }
            const frozenDetails = details && typeof details === 'object' ? Object.freeze({ ...details }) : null;
            proxyState._error = Object.freeze({
                code: errorCode,
                message: errorMessage,
                ...(frozenDetails ? { details: frozenDetails } : {}),
            });
            const rejection = new DOMException(
                errorMessage,
                errorCode === 2 ? 'AbortError' : 'NotSupportedError',
            );
            try {
                Object.defineProperty(rejection, 'mediaError', {
                    value: proxyState._error,
                    configurable: true,
                });
            } catch {
                // Keep rejection intact if the runtime prevents defining extra properties on DOMException.
            }
            proxyState.settlePlayPromises(rejection);
            proxyState._playing = false;
            proxyState._seeking = false;
            proxyState.syncClock();
            proxyState.dispatchEvent('error');
        },

        /**
         * Called when fullscreen state changes from native
         */
        onFullscreenChange(videoId, isFullscreen) {
            const proxyState = proxiedVideos.get(videoId);
            if (!proxyState) return;

            proxyState._fullscreen = isFullscreen;
            document.dispatchEvent(new Event('fullscreenchange'));
        },

        /**
         * Called when ExoPlayer has rendered its first video frame.
         * This is the signal to make the web content transparent so the
         * native video can show through, ensuring the episode backdrop
         * image stays visible until there's actual video content to display.
         * @param {string} videoId - The video element ID
         */
        onFirstFrameRendered(videoId) {
            const proxyState = proxiedVideos.get(videoId);
            if (!proxyState) return;

            if (proxyState.isProxied && proxyState._savedStyles.length === 0) {
                console.log(`[VideoProxy] First frame rendered for ${videoId}, making transparent`);
                proxyState.makeTransparent();
            }
        },

        /**
         * Called when the native video size changes (from ExoPlayer).
         * Updates the proxied videoWidth and videoHeight properties.
         * @param {string} videoId - The video element ID
         * @param {number} width - Video intrinsic width in pixels
         * @param {number} height - Video intrinsic height in pixels
         * @param {number} pixelWidthHeightRatio - Pixel aspect ratio
         */
        onVideoSizeChanged(videoId, width, height, pixelWidthHeightRatio) {
            const proxyState = proxiedVideos.get(videoId);
            if (!proxyState) return;

            // Apply pixel aspect ratio to get display width
            proxyState._nativeVideoWidth = Math.round(width * (pixelWidthHeightRatio || 1));
            proxyState._nativeVideoHeight = height;
            proxyState.dispatchEvent('resize');
            console.log(`[VideoProxy] Video size for ${videoId}: ${proxyState._nativeVideoWidth}x${proxyState._nativeVideoHeight}`);
        },

        /**
         * Called when ExoPlayer track information changes.
         * Updates the proxied audioTracks and textTracks lists.
         * @param {string} videoId - The video element ID
         * @param {string} tracksJson - JSON string with audioTracks and subtitleTracks arrays
         */
        onTracksChanged(videoId, tracksJson) {
            const proxyState = proxiedVideos.get(videoId);
            if (!proxyState) return;

            try {
                const tracks = typeof tracksJson === 'string' ? JSON.parse(tracksJson) : tracksJson;

                if (tracks.audioTracks && proxyState._audioTrackList) {
                    // Pass server stream indices so ProxyAudioTrack.id matches
                    // the server's MediaStream.Index (used by the web client's
                    // setAudioStreamIndex for track matching).
                    const serverAudioIndices = proxyState._playbackContext?.audioStreamIndices;
                    proxyState._audioTrackList._update(tracks.audioTracks, serverAudioIndices);
                    console.log(`[VideoProxy] Updated ${tracks.audioTracks.length} audio tracks for ${videoId}` +
                        (serverAudioIndices ? ` (server indices: [${serverAudioIndices.join(',')}])` : ''));
                }

                if (tracks.subtitleTracks && proxyState._textTrackList) {
                    const serverSubtitleIndices = proxyState._playbackContext?.subtitleStreamIndices;
                    const serverSubtitleStreams = proxyState._playbackContext?.subtitleStreams;
                    proxyState._textTrackList._update(tracks.subtitleTracks, serverSubtitleIndices, serverSubtitleStreams);

                    const embeddedCount = serverSubtitleStreams
                        ? serverSubtitleStreams.filter(s => !s.isExternal).length : 0;
                    const externalCount = serverSubtitleStreams
                        ? serverSubtitleStreams.filter(s => s.isExternal).length : 0;
                    console.log(`[VideoProxy] Updated ${tracks.subtitleTracks.length} subtitle tracks for ${videoId}` +
                        ` (server: ${embeddedCount} embedded + ${externalCount} external` +
                        (serverSubtitleIndices ? `, indices: [${serverSubtitleIndices.join(',')}]` : '') + ')');

                    // Log individual track mappings for debugging
                    proxyState._textTrackList._tracks.forEach(t => {
                        if (t._source !== 'web') {
                            console.log(`[VideoProxy]   Track ${t._index}: id=${t.id} lang=${t.language}` +
                                ` serverCodec=${t._serverCodec} delivery=${t._deliveryMethod}`);
                        }
                    });

                    autoEnableSubtitleTrack(proxyState);
                }
            } catch (e) {
                console.error('[VideoProxy] Failed to parse tracks JSON:', e);
            }
        }
    };

    // ─── Define audioTracks on HTMLMediaElement.prototype ───
    //
    // Some web client code checks browser capabilities at the prototype level
    // (e.g., 'audioTracks' in HTMLMediaElement.prototype) to determine if
    // native audio track switching is available. Chrome doesn't have this
    // property natively, so we add it. The getter delegates to the proxy
    // state if available, ensuring both feature detection and runtime access
    // work correctly.
    if (!('audioTracks' in HTMLMediaElement.prototype)) {
        Object.defineProperty(HTMLMediaElement.prototype, 'audioTracks', {
            get() {
                const state = this._videoProxyState;
                if (state) {
                    return state._audioTrackList;
                }
                return undefined;
            },
            configurable: true,
            enumerable: true,
        });
        console.log('[VideoProxy] Defined audioTracks on HTMLMediaElement.prototype');
    }

    // Proxy existing videos when DOM is ready
    if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', proxyExistingVideos);
    } else {
        proxyExistingVideos();
    }

    // Handle fullscreen exit
    document.addEventListener('fullscreenchange', () => {
        if (!document.fullscreenElement) {
            proxiedVideos.forEach((state) => {
                if (state._fullscreen && state.isProxied) {
                    state._fullscreen = false;
                    bridge.setFullscreen(state.videoId, false);
                }
            });
        }
    });

    /** Add overlay controls to Jellyfin's playback settings menu. */
    (function integrateOverlayControls() {
        const language = (document.documentElement.lang || navigator.language || '').toLowerCase();
        const chinese = language.startsWith('zh');
        const traditional = /^zh-(tw|hk|mo|hant)(-|$)/.test(language);
        const controls = [
            {
                id: 'org.jellyfin.android.decoding-mode',
                name: chinese ? (traditional ? '影片解碼模式' : '视频解码模式') : 'Video decoding mode',
                icon: 'memory',
                className: 'videoProxyDecodingMenuItem',
                content: decodingChoices,
                show: () => bridge.showDecodingMode()
            },
            {
                id: 'org.jellyfin.android.audio-boost',
                name: chinese ? (traditional ? '音量增強' : '音量增强') : 'Audio boost',
                icon: 'volume_up',
                className: 'videoProxyVolumeMenuItem',
                content: volumeControls,
                show: () => bridge.showVolumeControl()
            }
        ];
        let pendingSync = false;

        function decodingChoices(settings, videoId, back) {
            const list = document.createElement('div');
            list.className = 'playerSettingsChoices';
            const help = document.createElement('p');
            list.append(help);
            for (const mode of settings.modes) {
                const selected = mode.id === settings.mode;
                if (selected) help.textContent = mode.summary;
                const button = document.createElement('button');
                button.type = 'button';
                button.className = 'playerSettingsChoice';
                button.setAttribute('aria-pressed', String(selected));
                button.title = mode.summary;
                const icon = document.createElement('span');
                icon.className = 'material-icons ' + (selected ? 'check' : mode.id === 'FORCE_SOFTWARE' ? 'code' : 'memory');
                icon.setAttribute('aria-hidden', 'true');
                button.append(icon, mode.title);
                button.addEventListener('click', () => {
                    if (!selected) bridge.setDecodingMode(videoId, mode.id);
                    back();
                });
                list.append(button);
            }
            return list;
        }

        function volumeControls(settings, videoId) {
            const panel = document.createElement('div');
            panel.className = 'videoVolumeControls';
            panel.innerHTML = `
                <p id="videoProxyVolumeHelp"></p>
                <div class="videoVolumeValue" aria-hidden="true"></div>
                <div class="videoVolumeStatus"></div>
                <input type="range" min="0" step="1" aria-describedby="videoProxyVolumeHelp">
                <div class="videoVolumeScale" aria-hidden="true" style="grid-template-columns:1fr 2fr 1fr">
                    <span>0%</span><span>100%</span><span></span>
                </div>`;
            panel.querySelector('p').textContent = settings.volumeHelp;
            panel.querySelector('.videoVolumeScale span:last-child').textContent = settings.maxVolume + '%';
            const slider = panel.querySelector('input');
            slider.max = settings.maxVolume;
            slider.value = settings.volume;
            slider.setAttribute('aria-label', settings.boosted);
            const value = panel.querySelector('.videoVolumeValue');
            const status = panel.querySelector('.videoVolumeStatus');
            function render(percent) {
                value.textContent = percent + '%';
                status.textContent = percent === 0 ? settings.muted : percent < 100 ? settings.reduced
                    : percent > 100 ? settings.boosted : settings.normal;
                panel.classList.toggle('videoVolumeBoosted', percent > 100);
                slider.setAttribute('aria-valuetext', value.textContent + ' · ' + status.textContent);
            }
            render(settings.volume);
            slider.addEventListener('input', () => {
                render(slider.valueAsNumber);
                bridge.setVolumeBoost(videoId, slider.valueAsNumber);
            });
            return panel;
        }

        // The extension API normally closes the sheet before calling onSelect. Open a child
        // page inside the same dialog when the web player supports its own navigation stack.
        function openSettingsPage(event) {
            const row = event.target.closest?.('.actionSheetMenuItem');
            if (!row) return;
            const control = controls.find(item => row.dataset.id === 'extension:' + item.id || row.classList.contains(item.className));
            if (!control) return;
            const dialog = row.closest('.actionSheet[data-player-menu="video-settings"]');
            const close = dialog?.querySelector('.actionSheetHeaderClose, .btnCloseActionSheet');
            const root = row.closest('.actionSheetContent');
            if (!close || !root || root.hidden || !dialog.pushPage || !dialog.backToRoot) return;
            const video = window.JellyfinPlayerIntegration?.getState?.().videoElement;
            const state = video ? video._videoProxyState : Array.from(proxiedVideos.values())
                .find(item => item.isProxied && item.originalVideo.isConnected);
            if (!state?.isProxied || !state.originalVideo.isConnected) return;

            const page = document.createElement('section');
            page.className = 'playerSettingsPage';
            page.innerHTML = `
                <header>
                    <button type="button"><span class="material-icons arrow_back" aria-hidden="true"></span></button>
                    <h2></h2>
                    <button type="button"><span class="material-icons close" aria-hidden="true"></span></button>
                </header>
                <div class="playerSettingsBody scrollY"></div>`;
            const [previous, dismiss] = page.querySelectorAll('header button');
            previous.setAttribute('aria-label', chinese ? '返回' : 'Back');
            dismiss.setAttribute('aria-label', close.getAttribute('aria-label') || (chinese ? '关闭' : 'Close'));
            const back = () => dialog.backToRoot();
            previous.addEventListener('click', back);
            dismiss.addEventListener('click', () => close.click());
            page.querySelector('h2').textContent = control.name;
            page.querySelector('.playerSettingsBody').append(
                control.content(JSON.parse(bridge.getOverlaySettings()), state.videoId, back)
            );
            const title = dialog.getAttribute('aria-label');
            const scroll = root.querySelector('.actionSheetColumns, .actionSheetScroller');
            const offset = scroll?.scrollTop;
            if (!dialog.pushPage(() => {
                page.remove();
                delete dialog.dataset.settingsPage;
                if (title) dialog.setAttribute('aria-label', title);
                else dialog.removeAttribute('aria-label');
                root.hidden = false;
                root.classList.add('playerSettingsReturning');
                if (scroll) scroll.scrollTop = offset;
                row.focus({ preventScroll: true });
            })) return;

            event.stopPropagation();
            dialog.dataset.settingsPage = control.id;
            dialog.setAttribute('aria-label', control.name);
            root.classList.remove('playerSettingsReturning');
            root.hidden = true;
            dialog.append(page);
            page.addEventListener('keydown', e => {
                if (e.altKey || e.ctrlKey || e.metaKey) return;
                if (['Escape', 'Back', 'BrowserBack'].includes(e.key)) {
                    e.preventDefault();
                    e.stopPropagation();
                    if (!e.repeat) back();
                } else if (e.key === 'Tab') {
                    const buttons = page.querySelectorAll('button, input');
                    const last = buttons.length - 1;
                    if (e.target === buttons[e.shiftKey ? 0 : last]) {
                        e.preventDefault();
                        buttons[e.shiftKey ? last : 0].focus();
                    }
                } else if (e.key.startsWith('Arrow') && e.target.matches('button')) {
                    e.preventDefault();
                    e.stopPropagation();
                    const buttons = Array.from(page.querySelectorAll('button, input'));
                    const step = ['ArrowLeft', 'ArrowUp'].includes(e.key) ? -1 : 1;
                    buttons[buttons.indexOf(e.target) + step]?.focus();
                }
            });
            page.querySelector('input, [aria-pressed="true"]')?.focus();
        }

        document.addEventListener('click', openSettingsPage, true);

        const menuStyle = document.createElement('style');
        menuStyle.textContent = `
            .actionSheet :is(.videoProxyVolumeMenuItem, [data-id="extension:org.jellyfin.android.audio-boost"])
                + .actionSheetMenuItem[data-id="stats"] {
                --video-proxy-menu-divider: var(--player-settings-divider, var(--md-sys-color-outline-variant, rgba(127, 127, 127, 0.35)));
                border-block-start: 1px solid var(--video-proxy-menu-divider);
                border-image: linear-gradient(
                    to right,
                    transparent 12px,
                    var(--video-proxy-menu-divider) 12px calc(100% - 12px),
                    transparent calc(100% - 12px)
                ) 1 0;
            }
        `;
        document.documentElement.append(menuStyle);


        function hasActiveProxy() {
            return Array.from(proxiedVideos.values()).some(state => state.isProxied && state.originalVideo.isConnected);
        }

        function syncMenu() {
            const active = hasActiveProxy();
            const api = window.JellyfinPlayerIntegration;
            if (api?.version === 1 && typeof api.registerOsdSettingsMenuItem === 'function') {
                for (const control of controls) {
                    if (active && !control.unregister) {
                        control.unregister = api.registerOsdSettingsMenuItem({
                            id: control.id,
                            name: control.name,
                            icon: control.icon,
                            before: ['stats'],
                            onSelect: ({ videoElement }) => {
                                if (videoElement?.isConnected && videoElement._videoProxyState?.isProxied) {
                                    control.show();
                                }
                            }
                        });
                    } else if (!active && control.unregister) {
                        control.unregister();
                        control.unregister = undefined;
                    }
                }
                document.querySelectorAll('.videoProxyOverlayMenuItem').forEach(item => item.remove());
                return;
            }

            // Older web clients expose the video settings sheet through its playback data row.
            for (const stats of document.querySelectorAll('.actionSheet .actionSheetMenuItem[data-id="stats"]')) {
                const menu = stats.closest('.actionSheet');
                if (!active) {
                    menu.querySelectorAll('.videoProxyOverlayMenuItem').forEach(item => item.remove());
                    continue;
                }
                for (const control of controls) {
                    if (!menu.querySelector('.' + control.className)) addMenuItem(menu, stats, control);
                }
            }
        }

        function addMenuItem(menu, stats, control) {
            const item = stats.cloneNode(true);
            const label = item.querySelector('.actionSheetItemText');
            if (!label) return;
            label.textContent = control.name;
            item.classList.add('videoProxyOverlayMenuItem', control.className);
            // Let the sheet close normally without invoking a web settings action.
            item.removeAttribute('data-id');
            item.setAttribute('aria-haspopup', 'dialog');
            const icon = item.querySelector('.actionsheetMenuItemIcon');
            if (icon) {
                icon.classList.remove('info', 'check');
                icon.classList.add(control.icon);
                icon.style.removeProperty('visibility');
            }
            item.addEventListener('click', () => {
                menu.addEventListener('close', () => {
                    if (hasActiveProxy()) control.show();
                }, { once: true });
            }, { once: true });
            stats.before(item);
        }

        function scheduleSync() {
            if (pendingSync) return;
            pendingSync = true;
            requestAnimationFrame(() => {
                pendingSync = false;
                syncMenu();
            });
        }

        const observer = new MutationObserver(scheduleSync);
        observer.observe(document.documentElement, { childList: true, subtree: true });
        document.addEventListener('videoproxychange', syncMenu);
        window.addEventListener('jellyfin-player-integration-ready', syncMenu);
        window.addEventListener('pageshow', syncMenu);
        syncMenu();
    })();

    /** Add native statistics to Jellyfin's existing playback info panel. */
    (function integratePlaybackInfo() {
        const language = (document.documentElement.lang || navigator.language || '').toLowerCase();
        const chinese = language.startsWith('zh');
        const traditional = /^zh-(tw|hk|mo|hant)(-|$)/.test(language);
        const label = (en, zh, hant = zh) => chinese ? (traditional ? hant : zh) : en;
        const id = 'org.jellyfin.android.exoplayer';
        const performanceId = 'org.jellyfin.android.exoplayer.output';
        const sourceUrlLabel = label('Source URL', '实际 URL', '實際 URL');
        const webDirectPlayLabel = label('Web fallback direct play', '回退Web直接播放', '回退Web直接播放');
        let urlDialog = null;
        let performancePublished = null;
        let lastWarning = -Infinity;
        let syncFrame = null;
        const resetEvents = ['pause', 'playing', 'seeking', 'seeked', 'emptied', 'ended', 'error'];

        function warnPerformance() {
            const now = performance.now();
            if (now - lastWarning < 30000) return;
            lastWarning = now;
            console.warn('[VideoProxy] Performance sample unavailable or rejected');
        }

        function reportPerformance(scope, sample) {
            try {
                const accepted = integration?.reportPlaybackPerformance?.(scope, performanceId, sample);
                if (accepted === false) warnPerformance();
                return accepted === true;
            } catch (_) {
                warnPerformance();
                return false;
            }
        }

        function captureClock() {
            if (typeof integration?.reportPlaybackPerformance !== 'function'
                || typeof bridge.getPerformanceClockMs !== 'function') return null;
            try {
                const started = performance.now();
                const pageTime = Date.now();
                const nativeTime = bridge.getPerformanceClockMs();
                const duration = performance.now() - started;
                if (!Number.isFinite(nativeTime) || duration > 1000) return null;
                // Midpoint mapping: uncertainty is at most half the synchronous bridge round trip,
                // plus clock quantization. Callback delivery time never replaces sample time.
                return { nativeTime, pageTime: pageTime + duration / 2, pageMonotonic: started + duration / 2 };
            } catch (_) {
                warnPerformance();
                return null;
            }
        }
        let panel = null;
        let section = null;
        let generation = 0;
        let sampling = null;
        let published = null;
        let integration = null;
        let unsubscribe = null;
        let playbackInfoState = null;
        let observer = null;
        let suspended = false;
        let pendingSync = false;
        const playerNameOverrides = new Map();
        const hiddenBrowserStats = new Set();

        const style = document.createElement('style');
        style.textContent = `
            /* Themes may make each stats section scroll independently. Use one outer scroller. */
            .videoProxyPlayerStats .playerStats-content > .playerStats-stats {
                max-height: none;
                overflow: visible;
                flex-shrink: 0;
            }
            .videoProxyPlayerStats .playerStats-stat-value {
                min-width: 0;
                overflow-wrap: anywhere;
            }
            .videoProxyPlaybackInfo .playerStats-stat-label { flex-shrink: 0; }
            .videoProxyPlayerStats .videoProxyUrlValue {
                flex: 1;
                overflow: hidden;
            }
            .videoProxyUrlButton {
                display: block;
                width: 100%;
                padding: 0;
                border: 0;
                background: transparent;
                font: inherit;
                color: inherit;
                direction: ltr;
                text-align: left;
                white-space: nowrap;
                overflow: hidden;
                text-overflow: ellipsis;
                cursor: pointer;
            }
            .videoProxyUrlDialog {
                box-sizing: border-box;
                width: min(calc(100vw - 48px), 460px);
                max-width: calc(100vw - 32px);
                max-height: 85vh;
                padding: 0;
                border: 1px solid color-mix(in srgb, var(--md-sys-color-outline-variant, #3d4951) 45%, transparent);
                border-radius: 28px;
                background: var(--md-sys-color-surface-container-high, #252a31);
                color: var(--md-sys-color-on-surface, #e1e6ec);
                box-shadow: 0 12px 32px rgba(0, 0, 0, .45);
                overflow: hidden;
            }
            .videoProxyUrlDialog::backdrop { background: rgba(0, 0, 0, .55); }
            .videoProxyUrlDialogSurface {
                display: flex;
                flex-direction: column;
                max-height: 85vh;
                padding: 24px;
                box-sizing: border-box;
            }
            .videoProxyUrlDialogTitle {
                margin: 0 0 16px;
                font-size: 1.25rem;
                font-weight: 500;
                line-height: 1.3;
                color: var(--md-sys-color-on-surface, #e1e6ec);
            }
            .videoProxyUrlDialogBody {
                flex: 1 1 auto;
                min-height: 0;
                margin: 0;
                padding: 12px 14px;
                border-radius: 16px;
                border: 1px solid color-mix(in srgb, var(--md-sys-color-outline-variant, #3d4951) 50%, transparent);
                background: var(--md-sys-color-surface-container, #1d2228);
                color: var(--md-sys-color-on-surface-variant, #bec8d0);
                font-family: ui-monospace, 'Roboto Mono', monospace;
                font-size: 0.875rem;
                line-height: 1.5;
                max-height: 45vh;
                overflow-y: auto;
                overflow-wrap: anywhere;
                white-space: pre-wrap;
                user-select: text;
                -webkit-user-select: text;
            }
            .videoProxyUrlDialogActions {
                display: flex;
                justify-content: flex-end;
                align-items: center;
                gap: 8px;
                margin-top: 20px;
                flex-shrink: 0;
            }
            .videoProxyUrlDialog button {
                min-height: 40px;
                padding: 0 16px;
                border: 0;
                border-radius: 9999px;
                background: transparent;
                color: var(--md-sys-color-primary, #7dd5f3);
                font: inherit;
                font-size: 0.875rem;
                font-weight: 500;
                letter-spacing: 0.01em;
                cursor: pointer;
                -webkit-tap-highlight-color: transparent;
            }
            .videoProxyUrlDialog button:hover,
            .videoProxyUrlDialog button:active {
                background: color-mix(in srgb, var(--md-sys-color-primary, #7dd5f3) 12%, transparent);
            }
            .videoProxyUrlDialog button.videoProxyUrlDialogPrimary {
                background: var(--md-sys-color-primary-container, #004d63);
                color: var(--md-sys-color-on-primary-container, #b9eaff);
                padding: 0 20px;
            }
            .videoProxyUrlDialog button.videoProxyUrlDialogPrimary:hover,
            .videoProxyUrlDialog button.videoProxyUrlDialogPrimary:active {
                background: color-mix(in srgb, var(--md-sys-color-on-primary-container, #b9eaff) 12%, var(--md-sys-color-primary-container, #004d63));
            }
            .videoProxyUrlDialog button:focus-visible {
                outline: 2px solid var(--md-sys-color-primary, #7dd5f3);
                outline-offset: 2px;
            }
            .playerStats .videoProxyBrowserStat { display: none !important; }
            @media (orientation: landscape) {
                .videoProxyPlayerStats {
                    max-width: calc(100vw - var(--vp-safe-left, 0px) - var(--vp-safe-right, 0px) - 2em);
                }
                [dir="ltr"] .videoProxyPlayerStats {
                    left: max(1.5em, calc(var(--vp-safe-left, 0px) + .5em));
                    right: auto;
                }
                [dir="rtl"] .videoProxyPlayerStats {
                    right: max(1.5em, calc(var(--vp-safe-right, 0px) + .5em));
                    left: auto;
                }
            }
        `;
        document.documentElement.appendChild(style);

        function clearPanel() {
            urlDialog?.close();
            panel?.classList.remove('videoProxyPlayerStats');
            panel?.style.removeProperty('--vp-safe-left');
            panel?.style.removeProperty('--vp-safe-right');
            section?.remove();
            panel = null;
            section = null;
        }

        function visiblePanel() {
            return Array.from(document.querySelectorAll('.playerStats:not(.hide)'))
                .find(element => element.getClientRects().length && getComputedStyle(element).visibility !== 'hidden');
        }

        // The HTML plugin still owns playback controls. Change only its stats
        // presentation, leaving player.name intact because Jellyfin uses it for selection.
        function syncPlayerStats(active, webFallback = false) {
            const statsPanel = active || webFallback ? visiblePanel() : null;
            const { nativeHidden, directPlaying } = browserStatsLabels?.() || {};
            const summary = document.querySelector('#playbackStatsSummary');
            if (summary && directPlaying) {
                const from = webFallback ? directPlaying : webDirectPlayLabel;
                const to = webFallback ? webDirectPlayLabel : directPlaying;
                const text = summary.textContent;
                if (text === from || text.startsWith(from + ' · ')) {
                    summary.textContent = to + text.slice(from.length);
                    summary.title = summary.textContent;
                }
            }
            for (const [element, names] of playerNameOverrides) {
                if (!statsPanel?.contains(element) || names.webFallback !== webFallback) {
                    if (element.textContent === names.display) element.textContent = names.original;
                    playerNameOverrides.delete(element);
                }
            }
            // Newer clients support reordered sections; older clients have flat rows.
            const playbackSection = statsPanel?.querySelector('[data-id="builtin:playback"]') || statsPanel;
            // Match the web client's current translations, not row positions or values.
            // These HTML statistics do not describe the native decoder; its own section
            // supplies resolution, Surface size and actual rendered/dropped frame counts.
            const labels = new Set(active ? nativeHidden : []);
            const nextHidden = new Set();
            for (const row of playbackSection?.querySelectorAll('.playerStats-stat') || []) {
                if (row.closest('.videoProxyPlaybackInfo, .playerStats-extensions')) continue;
                const label = row.querySelector('.playerStats-stat-label')?.textContent.trim();
                if (labels.has(label)) nextHidden.add(row);
            }
            for (const row of hiddenBrowserStats) {
                if (!nextHidden.has(row)) {
                    row.classList.remove('videoProxyBrowserStat');
                    hiddenBrowserStats.delete(row);
                }
            }
            for (const row of nextHidden) {
                if (!hiddenBrowserStats.has(row)) row.classList.add('videoProxyBrowserStat');
                hiddenBrowserStats.add(row);
            }
            if (!statsPanel) return;
            const directSuffix = `(${directPlaying})`;
            for (const element of playbackSection.querySelectorAll('.playerStats-stat-value')) {
                const original = element.textContent;
                if (!/^Html Video Player(?=\s*\(|$)/.test(original)) continue;
                if (webFallback && (!directPlaying || !original.endsWith(directSuffix))) continue;
                const display = webFallback
                    ? original.slice(0, -directSuffix.length) + `(${webDirectPlayLabel})`
                    : original.replace(/^Html Video Player/, 'Media3 ExoPlayer');
                playerNameOverrides.set(element, { original, display, webFallback });
                element.textContent = display;
            }
        }

        function setSampling(scope, videoId) {
            const proxy = proxiedVideos.get(videoId);
            const enabled = !!scope && !proxy?._error && !proxy?._ended;
            if (!enabled && performancePublished) {
                reportPerformance(performancePublished.scope, null);
                performancePublished = null;
            }
            if (sampling && sampling.scope === scope && sampling.videoId === videoId && sampling.enabled === enabled) return;
            const nextGeneration = `${pageId}:${++generation}`;
            sampling = {
                scope, videoId, enabled, generation: nextGeneration,
                clock: enabled ? captureClock() : null, lastSample: -Infinity
            };
            bridge.setPlaybackInfoVisible(true, nextGeneration, videoId || '',
                scope ? JSON.stringify(scope) : '', !!sampling.clock);
        }

        function stopSampling() {
            if (!sampling) return;
            sampling = null;
            bridge.setPlaybackInfoVisible(false, '', '', '', false);
        }

        function clearPublished() {
            try {
                if (published) integration?.setPlaybackInfoSection?.(published.scope, id, null);
            } catch (_) {
                warnPerformance();
            }
            if (performancePublished) reportPerformance(performancePublished.scope, null);
            published = null;
            performancePublished = null;
        }

        function currentProxy(state) {
            const video = state?.videoElement;
            if (!video?.isConnected) return null;
            return Array.from(proxiedVideos.values()).find(proxy => {
                if (!proxy.isProxied || proxy.originalVideo !== video) return false;
                const context = proxy._playbackContext;
                return (!context?.itemId || normalizeId(context.itemId) === normalizeId(state.itemId))
                    && (!context?.mediaSourceId || !state.mediaSourceId
                        || normalizeId(context.mediaSourceId) === normalizeId(state.mediaSourceId));
            });
        }

        function syncPanel() {
            pendingSync = false;
            if (suspended) return;
            if (integration) {
                const { scope, visible } = playbackInfoState;
                const state = integration.getState();
                const proxy = scope && currentProxy(state);
                const video = state?.videoElement;
                const webFallback = video?.isConnected && !video._videoProxyState?.isProxied
                    && video._videoProxyState?._webFallbackSource;
                syncPlayerStats(visible && !!proxy, !!webFallback);
                const owner = published || performancePublished;
                if (owner && (owner.scope !== scope || owner.videoId !== proxy?.videoId)) clearPublished();
                if (visible && proxy && !document.hidden) {
                    setSampling(scope, proxy.videoId);
                } else {
                    stopSampling();
                    clearPanel();
                }
                return;
            }

            const active = Array.from(proxiedVideos.values())
                .some(state => state.isProxied && state.originalVideo.isConnected);
            syncPlayerStats(active);
            const nextPanel = active && !document.hidden ? visiblePanel() : null;
            const content = nextPanel?.querySelector('.playerStats-content');
            if (!content || nextPanel !== panel) clearPanel();
            if (!content) {
                stopSampling();
                return;
            }
            if (!section?.isConnected) {
                panel = nextPanel;
                panel.classList.add('videoProxyPlayerStats');
                section = document.createElement('div');
                section.className = 'playerStats-stats videoProxyPlaybackInfo';
                content.appendChild(section);
            }
            setSampling(null, null);
        }

        function scheduleSync() {
            if (pendingSync || suspended) return;
            pendingSync = true;
            syncFrame = requestAnimationFrame(syncPanel);
        }

        function formatTime(ms) {
            const seconds = Math.max(0, Math.floor(ms / 1000));
            const parts = [Math.floor(seconds / 60) % 60, seconds % 60];
            if (seconds >= 3600) parts.unshift(Math.floor(seconds / 3600));
            return parts.map(value => String(value).padStart(2, '0')).join(':');
        }

        function updateUrlElement(element, url) {
            if (!element || !url) return;
            element.classList.add('videoProxyUrlValue');
            let button = element.querySelector('.videoProxyUrlButton');
            if (!button) {
                button = document.createElement('button');
                button.type = 'button';
                button.className = 'videoProxyUrlButton';
                button.setAttribute('aria-haspopup', 'dialog');
                button.addEventListener('click', event => {
                    event.stopPropagation();
                    showUrlDialog(button.textContent);
                });
                element.replaceChildren(button);
            }
            if (button.textContent !== url) button.textContent = url;
        }

        function showUrlDialog(url) {
            if (urlDialog?.open) return;
            const dialog = document.createElement('dialog');
            dialog.className = 'videoProxyUrlDialog';
            const surface = document.createElement('div');
            surface.className = 'videoProxyUrlDialogSurface';
            const title = document.createElement('h2');
            title.id = 'videoProxyUrlDialogTitle';
            title.className = 'videoProxyUrlDialogTitle';
            title.textContent = sourceUrlLabel;
            dialog.setAttribute('aria-labelledby', title.id);
            const value = document.createElement('p');
            value.className = 'videoProxyUrlDialogBody';
            value.dir = 'ltr';
            value.textContent = url;
            const actions = document.createElement('div');
            actions.className = 'videoProxyUrlDialogActions';
            const close = document.createElement('button');
            close.type = 'button';
            close.textContent = label('Close', '关闭', '關閉');
            close.onclick = () => dialog.close();
            const copy = document.createElement('button');
            copy.type = 'button';
            copy.className = 'videoProxyUrlDialogPrimary';
            copy.textContent = label('Copy URL', '复制 URL', '複製 URL');
            copy.onclick = () => {
                copyValue(url);
                dialog.close();
            };
            actions.append(close, copy);
            surface.append(title, value, actions);
            dialog.append(surface);
            dialog.addEventListener('click', event => {
                event.stopPropagation();
                if (event.target === dialog) dialog.close();
            });
            dialog.addEventListener('close', () => {
                dialog.remove();
                if (urlDialog === dialog) urlDialog = null;
            });
            (document.fullscreenElement || document.body).append(dialog);
            urlDialog = dialog;
            dialog.showModal();
        }

        function enhanceUrlRow(root, url) {
            if (!root || !url) return;
            for (const rowEl of root.querySelectorAll('.playerStats-stat')) {
                const labelEl = rowEl.querySelector('.playerStats-stat-label');
                if (labelEl?.textContent?.trim() !== sourceUrlLabel) continue;
                const valueEl = rowEl.querySelector('.playerStats-stat-value');
                if (valueEl) updateUrlElement(valueEl, url);
            }
        }

        function copyValue(text) {
            if (!text) return;
            if (typeof bridge.copyText === 'function') {
                bridge.copyText(text);
                return;
            }
            navigator.clipboard?.writeText?.(text).catch(() => {});
        }

        function row(parent, name, value, header = false) {
            const item = document.createElement('div');
            item.className = 'playerStats-stat' + (header ? ' playerStats-stat-header' : '');
            // Some themes hide the first category heading in every stats container.
            if (header) item.style.display = 'flex';
            for (const [className, text] of [['label', name], ['value', value]]) {
                const element = document.createElement('div');
                element.className = 'playerStats-stat-' + className;
                element.textContent = String(text ?? '');
                item.appendChild(element);
            }
            parent.appendChild(item);
        }

        function npuRows(npu) {
            if (!npu) return [];
            const statuses = {
                awaitingConfirmation: label('Awaiting compilation approval · GPU', '等待确认是否编译 · GPU', '等待確認是否編譯 · GPU'),
                compiling: label('Compiling NPU models · GPU', '正在编译 NPU 模型 · GPU', '正在編譯 NPU 模型 · GPU'),
                checking: label('Checking frame budget · GPU', '正在检查帧预算 · GPU', '正在檢查幀預算 · GPU'),
                cancelled: label('Compilation cancelled · GPU', '已取消 NPU 编译 · GPU', '已取消 NPU 編譯 · GPU'),
                active: npu.ignoreBudget
                    ? label('qti-dsp · Frame budget ignored', 'qti-dsp · 已忽略帧预算', 'qti-dsp · 已略過幀預算')
                    : 'qti-dsp',
                overBudget: label('Over frame budget · GPU', '超出帧预算 · GPU', '超出幀預算 · GPU'),
                unavailable: label('Unavailable for this chain · GPU', '此增强链无法使用 NPU · GPU', '此增強鏈無法使用 NPU · GPU'),
                failed: label('Execution failed · GPU', 'NPU 运行失败 · GPU', 'NPU 執行失敗 · GPU')
            };
            const rows = [{ label: 'NPU', value: statuses[npu.status] ?? '—' }];
            for (const model of npu.models || []) {
                const groups = [];
                model.operations.forEach((name, index) => {
                    const last = groups[groups.length - 1];
                    if (last?.name === name) last.end = index + 1;
                    else groups.push({ name, start: index + 1, end: index + 1 });
                });
                rows.push({
                    label: `NPU · ${model.id}`,
                    value: groups.map(({ name, start, end }) => `${start === end ? start : `${start}–${end}`} ${name}`).join(' · ')
                });
            }
            return rows;
        }

        function playbackRows(info) {
            const makeRow = (label, value) => ({ label, value: String(value ?? '') });
            return [
                makeRow(label('State', '状态', '狀態'), info.playbackState),
                ...(info.sourceUrl ? [makeRow(sourceUrlLabel, info.sourceUrl)] : []),
                makeRow(label('Video decoder', '视频解码器', '視訊解碼器'), info.videoDecoderName),
                makeRow(label('Hardware decoding', '硬件解码', '硬體解碼'),
                    info.isHardwareDecoding == null ? label('Unknown', '未知')
                        : info.isHardwareDecoding ? label('Yes', '是') : label('No', '否')),
                makeRow(label('Video format', '视频格式', '視訊格式'), info.videoFormat),
                makeRow(label('Resolution', '分辨率', '解析度'), info.resolution),
                makeRow(label('Frame rate', '帧率', '幀率'), info.frameRate),
                makeRow(label('Video bitrate', '视频码率', '視訊位元率'), info.videoBitrate),
                makeRow(label('Surface size', '渲染尺寸'), info.surfaceSize),
                makeRow(label('Rendered / dropped frames', '已渲染 / 丢弃帧', '已渲染 / 丟棄幀'),
                    `${info.renderedFrames} / ${info.droppedFrames}`),
                ...npuRows(info.npu),
                makeRow(label('Audio decoder', '音频解码器', '音訊解碼器'), info.audioDecoderName),
                makeRow(label('Audio format', '音频格式', '音訊格式'), info.audioFormat),
                makeRow(label('Audio bitrate', '音频码率', '音訊位元率'), info.audioBitrate),
                makeRow(label('Volume', '音量'), `${Math.round(info.volume * 100)}%`),
                makeRow(label('Native subtitles', '原生字幕'),
                    info.textTrackEnabled ? label('Enabled', '已启用', '已啟用') : label('Disabled', '未启用', '未啟用')),
                ...info.subtitleTracks.map(track => makeRow(label('Subtitle track', '字幕轨道', '字幕軌道'),
                    `${track.isSelected ? '▸ ' : ''}[${track.language || '?'}] ${track.label || track.index} (${track.codec})`)),
                makeRow(label('Network speed', '网络速率', '網路速率'), info.downloadSpeed),
                makeRow(label('Position / duration', '进度 / 时长', '進度 / 時長'),
                    `${formatTime(info.currentPosition)} / ${formatTime(info.duration)}`),
                makeRow(label('Buffered to', '已缓冲至', '已緩衝至'), formatTime(info.bufferPosition)),
                makeRow(label('Playback speed', '播放速度'), `${info.playbackSpeed}×`),
            ];
        }

        function applySafeArea(data) {
            if (!panel) return;
            const scale = data.viewportWidth > 0 ? window.innerWidth / data.viewportWidth : 1;
            panel.style.setProperty('--vp-safe-left', `${(data.safeArea?.left || 0) * scale}px`);
            panel.style.setProperty('--vp-safe-right', `${(data.safeArea?.right || 0) * scale}px`);
        }

        function publishPerformance(batch, sample) {
            if (!sample || !batch.clock) return;
            const timestamp = sample.sampledAtMonotonicMs;
            if (!Number.isFinite(timestamp) || timestamp <= batch.lastSample) return;
            batch.lastSample = timestamp;
            const clock = batch.clock;
            const sampledAt = clock.pageTime + timestamp - clock.nativeTime;
            const now = Date.now();
            // A page clock adjustment needs a fresh handshake and a new native baseline.
            if (Math.abs(now - (clock.pageTime + performance.now() - clock.pageMonotonic)) > 1000) {
                stopSampling();
                syncPanel();
                return;
            }
            // Discard delayed delivery rather than stamping old counters with a fresh timestamp.
            if (now - sampledAt > 2500 || sampledAt - now > 1000) return;
            const { sampledAtMonotonicMs, frameProcessingTiming, ...metrics } = sample;
            if (reportPerformance(batch.scope, { ...metrics, sampledAt })) performancePublished = batch;
        }

        function onPlaybackInfo(data) {
            if (suspended || document.hidden) return;
            if (!integration) syncPanel();
            const batch = sampling;
            if (!batch || data.generation !== batch.generation) return;
            if (integration) {
                const state = integration.getState();
                if (data.scope?.uiId !== batch.scope.uiId || data.scope?.playbackId !== batch.scope.playbackId
                    || !playbackInfoState.visible || playbackInfoState.scope !== batch.scope
                    || state.ui?.id !== batch.scope.uiId || state.playbackId !== batch.scope.playbackId
                    || currentProxy(state)?.videoId !== batch.videoId) return;
                const nextPanel = visiblePanel();
                if (nextPanel !== panel) {
                    clearPanel();
                    panel = nextPanel;
                    panel?.classList.add('videoProxyPlayerStats');
                }
                applySafeArea(data);
                const info = data.players.find(info => info.videoId === batch.videoId && info.isProxying);
                if (!info) {
                    clearPublished();
                    return;
                }
                if (integration.setPlaybackInfoSection?.(batch.scope, id, {
                    name: 'ExoPlayer',
                    stats: playbackRows(info)
                })) {
                    published = batch;
                    if (info.sourceUrl) requestAnimationFrame(() => enhanceUrlRow(panel, info.sourceUrl));
                }
                publishPerformance(batch, info.performance);
                return;
            }

            applySafeArea(data);
            const infos = data.players.filter(info => info.isProxying && proxiedVideos.get(info.videoId)?.isProxied);
            if (!section) return;
            const entries = [];
            for (const info of infos) {
                entries.push({ label: 'ExoPlayer', value: infos.length > 1 ? info.videoId : '', header: true });
                for (const stat of playbackRows(info)) {
                    entries.push({ label: stat.label, value: stat.value, header: false });
                }
            }
            const existing = section.children;
            if (existing.length === entries.length) {
                entries.forEach((entry, index) => {
                    const rowEl = existing[index];
                    const labelEl = rowEl.querySelector('.playerStats-stat-label');
                    const valueEl = rowEl.querySelector('.playerStats-stat-value');
                    if (labelEl && labelEl.textContent !== entry.label) labelEl.textContent = entry.label;
                    if (!valueEl) return;
                    if (!entry.header && entry.label === sourceUrlLabel) {
                        updateUrlElement(valueEl, entry.value);
                    } else if (valueEl.textContent !== entry.value) {
                        valueEl.textContent = entry.value;
                    }
                });
            } else {
                const fragment = document.createDocumentFragment();
                for (const entry of entries) {
                    row(fragment, entry.label, entry.value, entry.header);
                }
                section.replaceChildren(fragment);
                entries.forEach((entry, index) => {
                    if (!entry.header && entry.label === sourceUrlLabel) {
                        const valueEl = section.children[index]?.querySelector('.playerStats-stat-value');
                        if (valueEl) updateUrlElement(valueEl, entry.value);
                    }
                });
            }
        }

        window.VideoProxyCallback.onPlaybackInfo = data => {
            try {
                onPlaybackInfo(data);
            } catch (_) {
                warnPerformance();
            }
        };

        function connect() {
            if (suspended || unsubscribe) return;
            const api = window.JellyfinPlayerIntegration;
            const canPublish = typeof api?.setPlaybackInfoSection === 'function';
            const canSubscribe = typeof api?.subscribePlaybackInfo === 'function';
            const canReport = typeof api?.reportPlaybackPerformance === 'function';
            if (api?.version === 1 && typeof api.getState === 'function' && canSubscribe && (canPublish || canReport)) {
                stopSampling();
                clearPanel();
                integration = api;
                unsubscribe = api.subscribePlaybackInfo(state => {
                    playbackInfoState = state;
                    syncPanel();
                });
            }
            // Keep watching the name row even when statistics use the integration API.
            if (!observer) {
                observer = new MutationObserver(mutations => {
                    if (mutations.some(mutation => !section?.contains(mutation.target))) scheduleSync();
                });
                observer.observe(document.documentElement, {
                    childList: true,
                    characterData: true,
                    subtree: true,
                    attributes: true,
                    attributeFilter: ['class', 'hidden']
                });
                syncPanel();
            }
        }

        function visibilityChanged() {
            // Stop immediately even when requestAnimationFrame is throttled in the background.
            if (document.hidden) stopSampling();
            syncPanel();
        }

        function playbackInterrupted(event) {
            if (!sampling || event.target !== proxiedVideos.get(sampling.videoId)?.originalVideo) return;
            stopSampling();
            syncPanel();
        }

        function attachListeners() {
            document.addEventListener('videoproxychange', scheduleSync);
            document.addEventListener('visibilitychange', visibilityChanged);
            resetEvents.forEach(event => document.addEventListener(event, playbackInterrupted, true));
            window.addEventListener('jellyfin-player-integration-ready', connect);
        }

        window.addEventListener('pageshow', () => {
            suspended = false;
            attachListeners();
            connect();
        });
        window.addEventListener('pagehide', () => {
            suspended = true;
            document.removeEventListener('videoproxychange', scheduleSync);
            document.removeEventListener('visibilitychange', visibilityChanged);
            resetEvents.forEach(event => document.removeEventListener(event, playbackInterrupted, true));
            window.removeEventListener('jellyfin-player-integration-ready', connect);
            if (syncFrame !== null) cancelAnimationFrame(syncFrame);
            syncFrame = null;
            pendingSync = false;
            unsubscribe?.();
            unsubscribe = null;
            observer?.disconnect();
            observer = null;
            clearPublished();
            syncPlayerStats(false);
            playbackInfoState = null;
            integration = null;
            stopSampling();
            clearPanel();
        });
        attachListeners();
        connect();
    })();

    console.log('[VideoProxy] Video element proxy initialized');
})();
