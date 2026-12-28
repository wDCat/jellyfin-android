(() => {
    const mainScript = document.currentScript;
    const scripts = [
        '/native/nativeshell.js',
        '/native/EventEmitter.js',
        '/native/PlaybackBattery.js',
        '/native/Socks5LogoBadge.js',
        '/native/NativeMaterialUi.js',
        mainScript.src.concat('?deferred=true')
    ];

    // Give the video element a safe content box so native proxy bounds also stay below the status bar.
    const playbackInsets = document.createElement('style');
    playbackInsets.textContent = `
        @media (orientation: portrait) {
            /* Episode mode uses this height to align the video, controls and episode panel. */
            html body.episodeModeActive {
                --episode-video-height: calc(min(var(--episode-content-height, 56.25vw), 55vh) + env(safe-area-inset-top, 0px));
            }

            /* Keep the picture full-width even when the height limit reserves space for episodes. */
            body.episodeModeActive .videoPlayerContainer:not(.videoPlayerContainer-onTop) > video {
                object-fit: cover;
            }

            .videoPlayerContainer {
                box-sizing: border-box;
                padding-top: env(safe-area-inset-top, 0px);
            }
        }
    `;
    document.head.appendChild(playbackInsets);

    // The proxy exposes pixel-aspect-corrected dimensions and emits resize like HTML video.
    function updateEpisodeHeight({ target: video }) {
        if (!video.matches?.('.videoPlayerContainer > video')) return;
        const { videoWidth, videoHeight } = video;
        if (videoWidth > 0 && videoHeight > 0) {
            document.body.style.setProperty('--episode-content-height', `${100 * videoHeight / videoWidth}vw`);
        } else {
            document.body.style.removeProperty('--episode-content-height');
        }
    }
    for (const event of ['loadedmetadata', 'resize', 'emptied']) {
        document.addEventListener(event, updateEpisodeHeight, true);
    }

    function loadWebClient() {
        for (const script of scripts) {
            const scriptElement = document.createElement('script');
            scriptElement.src = script;
            scriptElement.charset = 'utf-8';
            // Dynamically inserted scripts need async=false to preserve order.
            scriptElement.async = false;
            document.body.appendChild(scriptElement);
        }
    }

    // Load VideoElementProxy first (needs to intercept video element creation early)
    if (window.VideoProxyBridge && window.VideoProxyBridge.isEnabled()) {
        const proxyScript = document.createElement('script');
        proxyScript.src = '/native/VideoElementProxy.js';
        proxyScript.charset = 'utf-8';
        proxyScript.onload = loadWebClient;
        proxyScript.onerror = loadWebClient;
        document.head.appendChild(proxyScript);
    } else {
        loadWebClient();
    }
    mainScript.remove();
})();
