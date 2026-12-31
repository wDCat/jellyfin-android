(() => {
    const mainScript = document.currentScript;
    const baseScripts = [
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
        /* Use Android system fonts (Roboto + Noto Sans CJK) instead of loading WebFont slices. */
        :root,
        html,
        html[lang] {
            --jf-font-family: system-ui, -apple-system, sans-serif !important;
            font-family: var(--jf-font-family);
        }

        /* Mobile artwork controls share a tinted surface without per-image backdrop blurs. */
        :root.layout-mobile[data-theme="material3"] :is(.cardOverlayButton, .listItemImageButton, .md3-cover-play):active {
            --android-artwork-button-alpha: 0.60;
        }

        /* Corner controls paint on a pseudo-element to keep the larger touch target transparent. */
        :root.layout-mobile[data-theme="material3"] .md3-cover-play-corner::before,
        :root.layout-mobile[data-theme="material3"] .md3-cover-play:not(.md3-cover-play-corner),
        :root.layout-mobile[data-theme="material3"] #itemDetailPage #childrenContent .specialsContent .listItemImageButton,
        :root.layout-mobile[data-theme="material3"] .cardOverlayButton:not(.md3-cover-play) > :is(.cardOverlayButtonIcon, .MuiSvgIcon-root) {
            -webkit-backdrop-filter: none !important;
            backdrop-filter: none !important;
            background-color: rgba(var(--md-sys-color-primary-container-rgb), var(--android-artwork-button-alpha, 0.46)) !important;
            color: var(--md-sys-color-on-primary-container) !important;
        }

        :root.layout-mobile[data-theme="material3"] .cardOverlayButton:not(.md3-cover-play) > :is(.cardOverlayButtonIcon, .MuiSvgIcon-root) {
            border-radius: 33%;
            box-shadow: 0 4px 12px rgba(0, 0, 0, 0.3);
        }

        /* Always hide Web's built-in splash logo; the native startup overlay handles boot branding. */
        .splashLogo,
        #splashLogo {
            display: none !important;
            opacity: 0 !important;
            visibility: hidden !important;
        }

        html.android-boot-reveal .homePage.view-preparing:not(.hide) {
            opacity: 1 !important;
            pointer-events: auto !important;
        }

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

    // Load VideoElementProxy first (needs to intercept video element creation early),
    // but insert all scripts together so async=false fetches in parallel and executes in order.
    const scripts = (window.VideoProxyBridge && window.VideoProxyBridge.isEnabled())
        ? ['/native/VideoElementProxy.js', ...baseScripts]
        : baseScripts;

    for (const script of scripts) {
        const scriptElement = document.createElement('script');
        scriptElement.src = script;
        scriptElement.charset = 'utf-8';
        // Dynamically inserted scripts need async=false to preserve order.
        scriptElement.async = false;
        document.body.appendChild(scriptElement);
    }

    // Wait until the first real page (home content or non-home screen like login) is rendered
    // before dismissing the native startup overlay.
    (() => {
        const HOME_CONTENT_SELECTOR = [
            '.homeSectionsContainer .card',
            '.homeSectionsContainer .listItem',
            '.homeSectionsContainer .sectionTitle',
            '.homeSectionsContainer .noItemsMessage',
            '.sections .card',
            '.sections .sectionTitle'
        ].join(', ');
        const NON_HOME_CONTENT_SELECTOR = 'form, input, button, .card, .listItem, .emby-button, .paperList';

        let finished = false;
        let rafPending = false;
        let observer = null;

        function finishBoot(reason) {
            if (finished) return;
            finished = true;
            if (observer) {
                observer.disconnect();
                observer = null;
            }
            window.removeEventListener('hashchange', scheduleCheck);
            document.removeEventListener('DOMContentLoaded', scheduleCheck);
            console.info(`[AndroidBoot] First screen ready (${reason})`);
            requestAnimationFrame(() => {
                requestAnimationFrame(() => {
                    window.NativeInterface?.notifyFirstScreenReady?.();
                });
            });
        }

        function revealPreparingHome(preparingHome) {
            document.documentElement.classList.add('android-boot-reveal');
            let cleaned = false;
            let timer = null;
            function cleanup() {
                if (cleaned) return;
                cleaned = true;
                if (timer !== null) {
                    clearTimeout(timer);
                    timer = null;
                }
                preparingHome.removeEventListener('viewreveal', cleanup);
                document.documentElement.classList.remove('android-boot-reveal');
            }
            preparingHome.addEventListener('viewreveal', cleanup, { once: true });
            timer = setTimeout(cleanup, 5000);
        }

        function readyReason() {
            if (document.querySelector('.docspinner.mdlSpinnerActive')) return null;
            if (document.querySelector('.splashLogo:not(.hide), #splashLogo:not(.hide)')) return null;

            const page = document.querySelector('.mainAnimatedPage:not(.hide):not(.view-preparing)');
            if (page) {
                const isHomePage = page.classList.contains('homePage')
                    || page.id === 'indexPage'
                    || /^#\/home(\.html)?(\?|$)/.test(location.hash);

                if (isHomePage) {
                    const content = page.querySelector(HOME_CONTENT_SELECTOR);
                    return (content && content.getBoundingClientRect().height > 0) ? 'dom-ready' : null;
                }

                return (page.getBoundingClientRect().height > 0
                    && Boolean(page.querySelector(NON_HOME_CONTENT_SELECTOR)))
                    ? 'dom-ready'
                    : null;
            }

            const preparingHome = document.querySelector(
                '.mainAnimatedPage.homePage.view-preparing:not(.hide), #indexPage.mainAnimatedPage.view-preparing:not(.hide)'
            );
            if (!preparingHome) return null;
            const content = preparingHome.querySelector(HOME_CONTENT_SELECTOR);
            if (content && content.getBoundingClientRect().height > 0) {
                revealPreparingHome(preparingHome);
                return 'dom-ready-preparing';
            }
            return null;
        }

        function checkReady() {
            rafPending = false;
            if (finished) return;
            const reason = readyReason();
            if (reason) {
                finishBoot(reason);
            }
        }

        function scheduleCheck() {
            if (finished || rafPending) return;
            rafPending = true;
            requestAnimationFrame(checkReady);
        }

        observer = new MutationObserver(scheduleCheck);
        observer.observe(document.documentElement, {
            childList: true,
            subtree: true,
            attributes: true,
            attributeFilter: ['class', 'style']
        });
        window.addEventListener('hashchange', scheduleCheck);
        document.addEventListener('DOMContentLoaded', scheduleCheck);
        scheduleCheck();
    })();

    mainScript.remove();
})();
