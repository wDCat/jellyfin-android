// Adapter for the Material 3 mobile layout. The web router and dialogs still own history and actions.
(() => {
    'use strict';
    const bridge = window.JellyfinMaterialUi;
    if (!bridge || window !== window.top || window.__jellyfinMaterialAdapter) return;
    window.__jellyfinMaterialAdapter = true;

    const root = document.documentElement;
    const reduced = matchMedia('(prefers-reduced-motion: reduce)');
    const original = document.startViewTransition;
    // innerWidth rounds CSS pixels, which can shift a bottom-aligned target by several device pixels.
    const viewportWidth = () => window.visualViewport?.width || innerWidth;
    const mobile = () => enabled && root.matches('[data-theme="material3"].layout-mobile:not(.layout-tv)');
    const available = () => mobile() && !document.hidden && !document.fullscreenElement &&
        !document.querySelector('.mainAnimatedPage:not(.hide,.view-preparing)[data-properties~="fullscreen"], .videoPlayerContainer:not(.hide) video:not([hidden])');
    let enabled = false, connected = false;
    let serial = 0;
    let motion, bar, sheet, frame, request, early, detail, playbackCover, returnTimer;
    const ignored = new WeakSet();

    function send(type, id = 0, args = {}) {
        try {
            bridge.postMessage(JSON.stringify({ type, id, ...args }));
            return true;
        } catch (_) {
            return false;
        }
    }

    function theme() {
        const css = getComputedStyle(root);
        const color = (key, fallback) => {
            const value = css.getPropertyValue('--md-sys-color-' + key).trim();
            return 0xff000000 | (/^#[0-9a-f]{6}$/i.test(value) ? parseInt(value.slice(1), 16) : fallback);
        };
        return {
            surface: color('surface', 0x141218),
            container: color('surface-container-high', 0x2b2930),
            text: color('on-surface', 0xe6e0e9),
            muted: color('on-surface-variant', 0xcac4d0),
            outlineVariant: color('outline-variant', 0x49454f),
            primary: color('primary', 0xd0bcff),
            accent: color('secondary-container', 0x4a4458),
            onAccent: color('on-secondary-container', 0xe8def8)
        };
    }

    // containerTransitions.ts publishes the two rectangles on either side of its synchronous DOM commit.
    function artwork(phase) {
        if (!root.dataset.containerTransition) return;
        const read = key => parseFloat(root.style.getPropertyValue('--container-' + phase + '-' + key));
        const rect = { x: read('x'), y: read('y'), width: read('width'), height: read('height') };
        if (Object.values(rect).every(Number.isFinite)) return { ...rect, radius: read('radius') || 0 };
    }

    function canAnimate() {
        return available() && !reduced.matches && !sheet && !motion && !request && window.visualViewport?.scale === 1;
    }

    // Compatibility with Web releases predating the explicit host protocol.
    function startTransition(update) {
        if (typeof update !== 'function' || !root.classList.contains('page-transition-active') ||
            !['forward', 'backward', 'fade'].includes(root.dataset.pageTransition) ||
            !canAnimate()) {
            return original.apply(this, arguments);
        }
        return transition(update, {
            from: artwork('from'), get to() { return artwork('to'); }, returning: root.dataset.containerTransition === 'return'
        });
    }

    // The router associates this ID with a particular card and history entry.
    // A click can be intercepted or redirected before a detail page exists.
    function clearArtwork() {
        clearTimeout(early.timer);
        early.observer?.disconnect();
        early = null;
    }

    function cancelArtwork(id) {
        if (!early || early.id !== id) return;
        clearArtwork();
        if (previewGrid?.id === id) releaseGrid();
        send('cancel', id);
    }

    let previewGrid;
    function releaseGrid() {
        if (!previewGrid) return;
        if (previewGrid.idle !== undefined) window.cancelIdleCallback(previewGrid.idle);
        previewGrid.tab.removeAttribute('data-android-grid-preview');
        previewGrid.tab.classList.remove('no-image-fade');
        previewGrid = null;
    }

    function commitLibraryPreview(pending) {
        if (early !== pending) return;
        clearArtwork();
        const view = document.querySelector('.mainAnimatedPage:not(.hide,.view-preparing)');
        const cached = !!view?.matches('[data-cached-library], [data-restored-view]') &&
            !!view.querySelector('.card, .listItem');
        if (!send('commit', pending.id, { width: viewportWidth(), cached })) releaseGrid();
    }

    // Android is already expanding the placeholder page. Retire it when the
    // first rows exist, without waiting for the individual images to load.
    function awaitLibraryRows(pending) {
        const page = document.querySelector('.mainAnimatedPage:not(.hide,.view-preparing)');
        const tab = page?.querySelector('.pageTabContent.is-active') || page?.querySelector('.pageTabContent:not(.hide)');
        // The native preview already crossfades the whole grid. Let the Web
        // image loader retire blurhashes without animating each cover too.
        releaseGrid();
        if (tab && !tab.classList.contains('no-image-fade')) {
            tab.classList.add('no-image-fade');
            if (!window.scrollY && !tab.scrollTop && !page.scrollTop) tab.setAttribute('data-android-grid-preview', '');
            previewGrid = { tab, id: pending.id };
        }
        const ready = () => tab.querySelector('.card, .listItem') ||
            tab.querySelector('.noItemsMessage')?.getClientRects().length;
        if (!tab?.querySelector('.itemsContainer') || ready()) return commitLibraryPreview(pending);
        const loader = document.querySelector('.docspinner.mdlSpinnerActive');
        pending.observer = new MutationObserver(() => {
            if (location.hash !== pending.libraryHash) return;
            if (ready() || (loader && !loader.classList.contains('mdlSpinnerActive'))) commitLibraryPreview(pending);
        });
        pending.observer.observe(tab, { childList: true, subtree: true });
        if (loader) pending.observer.observe(loader, { attributes: true, attributeFilter: ['class'] });
        clearTimeout(pending.timer);
        pending.timer = setTimeout(() => commitLibraryPreview(pending), 1800);
    }

    function syncLibraryPreview(pending) {
        const home = document.querySelector('.homePage:not(.hide,.view-preparing)');
        if (location.hash === pending.libraryHash) {
            pending.entered = true;
            if (!home && !pending.observer && root.dataset.pageTransition === 'fade') awaitLibraryRows(pending);
        } else if (location.hash !== pending.sourceHash || !canAnimate()) {
            cancelArtwork(pending.id);
        } else if (pending.entered && home) {
            // A quick Back may reach Home while the last submitted frame is
            // still an empty grid. Use the same WebView draw fence on return.
            commitLibraryPreview(pending);
        }
    }

    // Share the mobile poster slot between Home artwork and the placeholder
    // shown when the user follows a title without a matching poster.
    function seriesLayout() {
        const width = viewportWidth(), height = window.visualViewport.height;
        const style = getComputedStyle(root);
        const rtl = style.direction === 'rtl';
        const gutter = width <= 560 ? 16 : 24;
        const poster = width * (width < 700 ? 0.3 : width < 800 ? 0.25 : 0.2);
        const backdrop = height * (width <= 640 && height > width ? 0.18 : height <= 500 ? 0.312 : 0.24);
        // Home can have a collapsed header. Details always use the full
        // header plus the safe area that remains inside this WebView.
        const header = parseFloat(style.getPropertyValue('--material-header-height')) || 80;
        const inset = parseFloat(style.getPropertyValue('--android-safe-area-top')) || 0;
        const top = Math.max(inset + header + 16, backdrop - poster * 0.75);
        return { rtl, gutter, poster, top, inset };
    }

    // A window snapshot includes the fixed bars. Only a complete, unobscured
    // poster can be moved independently of that snapshot.
    function visibleCard(rect) {
        const header = document.querySelector('.skinHeader .headerTop')?.getBoundingClientRect().bottom || 0;
        const bottom = bar?.element.getBoundingClientRect().top ?? window.visualViewport.height;
        const x = Math.max(0, rect.x), y = Math.max(0, header, rect.y);
        const width = Math.min(viewportWidth(), rect.x + rect.width) - x;
        const height = Math.min(window.visualViewport.height, bottom, rect.y + rect.height) - y;
        // PixelCopy also includes floating Web controls. Never move a piece
        // of the debug panel inside the poster on entry or return.
        const panel = document.querySelector('.miniDebug')?.getBoundingClientRect();
        const covered = panel && panel.left < x + width && panel.right > x && panel.top < y + height && panel.bottom > y;
        return { x, y, width, height, clipped: !!covered || width < rect.width - 0.01 || height < rect.height - 0.01 };
    }

    function departingPoster(from) {
        return from && !visibleCard(from).clipped ? from : undefined;
    }

    let cardOrigin, recentSeries;

    // Reuse one return frame only on an immediate revisit to the same cached
    // season. The Web cache remains authoritative for scope and invalidation.
    function forgetSeriesFrame() {
        recentSeries = undefined;
        send('forgetSeriesFrame');
    }
    document.addEventListener('pageversionsinvalidated', forgetSeriesFrame);
    document.addEventListener('visibilitychange', () => {
        if (document.hidden) forgetSeriesFrame();
    });

    function seriesFrame(from, returning, originId, card, preparing) {
        const previous = recentSeries;
        if (!preparing) recentSeries = undefined;
        if (!previous || !from || !previous.server || !previous.user || previous.user !== window.ApiClient?.getCurrentUserId?.() ||
            previous.server !== window.ApiClient?.serverId?.() || document.querySelector('.dialogContainer')) return;
        if (returning) {
            const page = document.querySelector('#itemDetailPage:not(.hide)');
            if (previous.id === originId && page?.dataset.cachedSeason === previous.season &&
                page.dataset.renderingItemId === previous.season && !page.scrollTop && !window.scrollY) {
                recentSeries = previous;
                return { keepFrame: true };
            }
        } else if (card && previous.key === history.state?.key && previous.item === card.dataset.id &&
            previous.server === card.dataset.serverid) {
            return { frameId: previous.id };
        }
    }

    function beginArtwork(from, returning, hint, originId, card, press) {
        if (!returning && early?.titlePreview?.card) return early.id;
        let seriesPreview;
        if (!returning && !hint && from.height > from.width && window.visualViewport) {
            card ??= document.elementFromPoint(from.x + from.width / 2, from.y + from.height / 2)?.closest('.card');
            // The router claims the capture started by this card's click.
            if (early?.series && card === early.card) return early.id;
            if (card?.matches('.card[data-type="Series"],.card[data-type="Season"]')) {
                const layout = seriesLayout();
                const { rtl, gutter, poster, top } = layout;
                if (top + poster * 1.5 <= window.visualViewport.height) {
                    hint = { x: rtl ? viewportWidth() - gutter - poster : gutter, y: top, width: poster, height: poster * 1.5, radius: 12 };
                    const title = card.querySelector('.cardText-first,.cardText:not(.secondary)')?.textContent?.trim();
                    seriesPreview = { ...layout, title: title?.slice(0, 120) };
                }
            }
        }
        if (press && !seriesPreview) return;
        return startArtwork(returning ? departingPoster(from) : from, { returning, hint, originId, seriesPreview, card, press });
    }

    let preparedSeries;
    function startArtwork(from, { returning = false, hint, originId, libraryHash, preview, seriesPreview, titlePreview, card, press }) {
        if (!canAnimate()) return;
        if (!press) cancelArtwork(early?.id);
        const navTop = !returning && bar?.element.getBoundingClientRect().top;
        const palette = theme();
        const series = !!seriesPreview;
        const payload = {
            width: viewportWidth(), art: from, returning, hint, originId,
            ...seriesFrame(from, returning, originId, series && card, press),
            navTop: navTop || undefined, remember: !returning && !libraryHash && !titlePreview, color: palette.surface,
            titlePreview: titlePreview && { ...titlePreview, ink: palette.text, sheetKey: detail?.sheetKey },
            preview: preview && { ...preview, ink: palette.text }, series,
            seriesPreview: seriesPreview && { ...seriesPreview, ink: palette.text }
        };
        if (press) {
            const id = ++serial;
            if (send('prepareSeries', id, { ...payload, touchX: press.clientX, touchY: press.clientY })) {
                preparedSeries = { id, item: card.dataset.id, payload: JSON.stringify(payload) };
            }
            return;
        }
        // Only the matching click may adopt the provisional animation. Recheck
        // the geometry, theme and replay token in case the page changed.
        const prepared = preparedSeries;
        preparedSeries = undefined;
        const id = prepared && card && prepared.item === card.dataset.id && prepared.payload === JSON.stringify(payload)
            ? prepared.id : ++serial;
        if (!send('start', id, payload)) return;
        early = { id, libraryHash, series, titlePreview, card, sourceHash: location.hash, sourceKey: history.state?.key,
            timer: setTimeout(() => cancelArtwork(id), titlePreview || series ? 3500 : libraryHash ? 1800 : 650) };
        return id;
    }

    function transition(update, art) {
        // A scrolled season may have no visible artwork to pair with Home.
        // Preserve the departing page even in that case.
        const seasonReturn = root.dataset.pageTransition === 'backward' && !!document.querySelector(
            '.itemDetailPage:not(.hide,.view-preparing):is([data-detail-item-type="Series"],[data-detail-item-type="Season"])'
        );
        const openingLibrary = !art && early?.libraryHash === location.hash;
        // Back may arrive while the details request is still pending.
        const reverse = !art && !!early?.titlePreview && root.dataset.pageTransition === 'backward' &&
            early.sourceHash === location.hash && early.sourceKey === history.state?.key;
        const openingTitle = !art && !!early?.titlePreview && (reverse || root.dataset.pageTransition !== 'backward');
        const reuse = early && (openingLibrary || openingTitle || early.id === art?.startId);
        // The router omits the artwork pair for heavily clipped cards. Scope
        // the saved frame to the exact history entry that launched the preview.
        const edgeReturn = seasonReturn && !art && cardOrigin?.key && history.state?.key === cardOrigin.key;
        const originId = edgeReturn ? cardOrigin.id : art?.originId;
        const returning = art?.returning || seasonReturn;
        const nativeBar = (reuse && (early.series || early.titlePreview)) || (returning && originId !== undefined);
        const id = reuse ? early.id : ++serial;
        const captured = reuse && early.captured;
        const saved = cardOrigin?.id === originId ? cardOrigin : null;
        if (saved) cardOrigin = null;
        if (reuse) {
            if (early.card && !reverse) {
                cardOrigin = { key: early.sourceKey, id, item: early.card.dataset.id,
                    element: window.WeakRef && new WeakRef(early.card) };
            }
            clearArtwork();
        } else {
            cancelArtwork(early?.id);
        }
        if (!reuse && !send('start', id, {
            width: viewportWidth(), art: returning ? departingPoster(art?.from) : art?.from,
            color: theme().surface, returning, originId
        })) {
            const finished = Promise.resolve().then(update);
            return { ready: finished, finished, skipTransition() {} };
        }

        let resolveSwap, resolveEnd;
        const swap = new Promise(resolve => { resolveSwap = resolve; });
        const end = new Promise(resolve => { resolveEnd = resolve; });
        const updateCallbackDone = swap.then(() => update());
        // Android slides the saved bar. The live one must already be in its
        // final position when WebView resumes drawing under the crossfade.
        if (nativeBar) root.setAttribute('data-android-restoring-bar', '');
        const ready = updateCallbackDone.then(() => {
            if (motion?.id !== id) return;
            let missingTarget = returning && !!art?.from && !art.to;
            // When both ends are clipped the router has no measurements.
            // Recheck the original node after the grid restores its scroll.
            if (returning && !art?.from && !art?.to && saved?.element) {
                const card = saved.element.deref();
                const rect = card?.querySelector('.cardImageContainer')?.getBoundingClientRect();
                const visible = rect && visibleCard(rect);
                missingTarget = !visible || visible.width <= 0 || visible.height <= 0 || card.dataset.id !== saved.item;
            }
            const detailPage = document.querySelector('#itemDetailPage:not(.hide):is([data-cached-season],[data-restored-view])');
            const cached = !returning && !reverse && !!detailPage?.querySelector(
                '#childrenContent .listItem[data-type="Episode"]:not(.previewEpisode)'
            );
            if (cached && cardOrigin?.id === id && detailPage.dataset.cachedSeason) {
                recentSeries = {
                    id, item: cardOrigin.item, key: cardOrigin.key, season: detailPage.dataset.cachedSeason,
                    user: window.ApiClient?.getCurrentUserId?.(),
                    server: window.ApiClient?.serverId?.()
                };
            }
            if (!send('commit', id, { width: viewportWidth(), art: art?.to, missingTarget, reverse, cached })) skipTransition();
            schedule();
        });
        const finished = Promise.all([ready, end]).then(() => undefined);
        // Never leave the router waiting for a lost reply, a resize or a cancelled capture.
        const timer = setTimeout(skipTransition, 1450);
        const captureTimer = setTimeout(skipTransition, 300);
        function finish() {
            if (motion?.id !== id) return;
            clearTimeout(timer);
            clearTimeout(captureTimer);
            motion = null;
            if (nativeBar) root.removeAttribute('data-android-restoring-bar');
            resolveSwap();
            resolveEnd();
        }
        function skipTransition() {
            if (motion?.id === id) send('cancel', id);
            finish();
        }
        motion = { id, finish, skipTransition, covered() {
            clearTimeout(captureTimer);
            resolveSwap();
        } };
        // Keep the detail page live until PixelCopy has captured it. Otherwise
        // the grid can flash through before the first frame of the return.
        if (captured || reverse || (!returning && (openingLibrary || openingTitle || art?.from))) motion.covered();
        ready.catch(skipTransition);
        return { ready, finished, updateCallbackDone, skipTransition };
    }

    const homeArtwork = ':root[data-theme="material3"] .homeSectionsContainer .cardScalable:has(> .cardImageContainer.lazy[data-src])';
    const episodePreview = ':root[data-theme="material3"] :is(#itemDetailPage, .episodePreviewOverlay).episodePreview';
    const episodeBlocks = `${episodePreview} :is(.previewAction, .previewSeasons,
        .previewEpisode .listItemImage, .previewEpisodeTitle > span, .previewOverview > span)`;
    const css = document.createElement('style');
    css.textContent = `
        :root.layout-mobile[data-theme="material3"] {
            --android-safe-area-top: env(safe-area-inset-top, 0px);
        }
        /* A cached season skips .episodePreview. Give its real rows the same
           spacing until the controller replaces the empty metadata paragraphs. */
        :root.layout-mobile[data-theme="material3"] #itemDetailPage[data-card-detail-preview][data-cached-season] .detailSectionContent {
            display: none;
        }
        :root.layout-mobile[data-theme="material3"] #itemDetailPage[data-card-detail-preview][data-cached-season] .detailSection {
            padding-block-start: 1em;
        }
        /* Leave the first five rows of the three-column grid at their real
           size. Estimate only distant rows while the preview is on screen. */
        @media (max-width: 699px) {
            .libraryPage [data-android-grid-preview] .itemsContainer.vertical-wrap > .card.portraitCard:nth-child(n+16) {
                content-visibility: auto;
                contain-intrinsic-block-size: auto 57vw;
            }
        }
        :root.layout-mobile[data-theme="material3"] :is(
            .homePage [data-home-section="smalllibrarytiles"] .card, .homePage .homeLibraryButton,
            .card[data-type="Series"], .card[data-type="Season"]
        ) {
            touch-action: manipulation;
        }
        [data-android-material-ui]:not(.materialBottomNavigation) { opacity: 0 !important; pointer-events: none !important; }
        .materialBottomNavigation[data-android-material-ui] {
            pointer-events: none !important; view-transition-name: none !important;
        }
        :root:is([data-android-restoring-bar], [data-android-restoring-sheet]) .materialBottomNavigation {
            transition: none !important;
        }
        /* Home releases its header before the detail controller clears the old tabs. */
        :root[data-android-restoring-bar][data-container-transition="enter"] .skinHeader .headerTabs,
        :root[data-android-restoring-bar]:has(.itemDetailPage:not(.hide,.view-preparing)) .skinHeader .headerTabs {
            display: none !important;
        }
        /* Keep the same measured Web toolbar at both anchors. The Android
           outline reveals the reserved inset continuously as the sheet rises. */
        :root.layout-mobile body #itemDetailPage.itemDetailSheet:is(.nativeDetailContent, [data-android-leaving-sheet]) {
            --sheet-toolbar-height: calc(52px + env(safe-area-inset-top, 0px)) !important;
        }
        :root.layout-mobile body #itemDetailPage.itemDetailSheet[data-android-leaving-sheet] {
            height: 100dvh;
            top: 0;
            bottom: auto;
            border-radius: 0;
            pointer-events: none;
        }
        [data-android-leaving-sheet] .detailSheetHandle { visibility: hidden; }
        /* The native sheet draws this strip at its original viewport coordinates. */
        :root.layout-mobile body.detailSheetOpen:has(.nativeDetailContent) .appfooter.musicFooter {
            translate: none !important;
        }
        /* Let the compositor move the highlight while Home is busy loading.
           Clip it inside the padder so card badges can still overflow. */
        @keyframes androidPreviewShimmer {
            /* Shift one 150%-wide tile across the 250%-wide layer. */
            from { transform: translateX(-60%); }
            to { transform: translateX(0); }
        }
        ${homeArtwork} {
            background-image: none;
            animation: none;
        }
        @media (prefers-reduced-motion: no-preference) {
            ${homeArtwork} > .cardPadder {
                border-radius: inherit;
                --android-highlight: color-mix(in srgb, var(--md-sys-color-on-surface) 9%, transparent);
            }
            /* Repainting background-position stalls when the detail controller builds
               the real grid. Keep the Web timeline delay across grid replacements. */
            ${episodeBlocks} {
                animation: none;
                background-image: none;
                --android-highlight: var(--preview-shimmer);
                /* Align with the Web metadata sweep, starting half a cell to the left. */
                --android-tile-offset: -50%;
            }
            ${episodePreview} .previewEpisode .previewOverview > span {
                --android-highlight: var(--preview-muted-shimmer);
            }
            ${homeArtwork} > .cardPadder,
            ${episodeBlocks} {
                position: relative;
                overflow: hidden;
            }
            ${homeArtwork} > .cardPadder::before,
            ${episodeBlocks}::before {
                content: "";
                position: absolute;
                inset: 0 -150% 0 0;
                pointer-events: none;
                background: linear-gradient(105deg, transparent 24%, var(--android-highlight) 50%, transparent 76%)
                    var(--android-tile-offset, 0%) 0 / 60% 100% repeat-x;
                animation: androidPreviewShimmer 1.6s linear var(--episode-shimmer-delay, 0ms) infinite;
            }
        }
    `;
    document.head.appendChild(css);

    function hideBar() {
        if (!bar) return;
        bar.element.removeAttribute('data-android-material-ui');
        if (!bar.wasInert) bar.element.removeAttribute('inert');
        send('hide');
        bar = null;
    }

    function syncBar(nav) {
        const links = nav && Array.from(nav.querySelectorAll('.materialBottomNavigationLink'));
        const active = Number(nav?.dataset.activeIndex);
        if (!nav || links.length !== 3 || !links[1].classList.contains('materialBottomNavigationMediaButton') ||
            ![0, 1, 2].includes(active) || nav.getClientRects().length === 0) return hideBar();
        const style = getComputedStyle(nav);
        if (style.visibility !== 'visible' || nav.closest('[aria-hidden=true]') ||
            Math.abs(nav.getBoundingClientRect().bottom - window.visualViewport.height) > 1) return hideBar();
        const cell = links[0].getBoundingClientRect();
        const data = {
            labels: links.map(link => link.getAttribute('aria-label') || link.textContent.trim()),
            active, width: viewportWidth(), height: cell.height,
            top: cell.top, left: parseFloat(style.paddingLeft),
            right: parseFloat(style.paddingRight), rtl: style.direction === 'rtl'
        };
        const signature = JSON.stringify(data);
        if (bar?.element === nav && signature === bar.signature) {
            bar.links = links;
            return;
        }
        if (bar?.element !== nav) hideBar();
        const id = ++serial;
        bar = { id, element: nav, links, signature, wasInert: bar?.wasInert ?? nav.inert };
        if (!send('navigation', id, data)) hideBar();
    }

    function restoreSheet(current) {
        for (const node of current.hidden) node.removeAttribute('data-android-material-ui');
    }

    function dismissSheet() {
        if (!sheet) return;
        clearTimeout(sheet.timer);
        send('dismiss', sheet.id);
        restoreSheet(sheet);
        sheet = null;
    }

    function select(index) {
        const current = sheet;
        sheet = null;
        clearTimeout(current.timer);
        const { element, buttons, library } = current;
        ignored.add(element);
        const target = buttons[index];
        if (target && element.contains(target) && !target.disabled) {
            target.click();
        } else if (library) {
            element.querySelector('.MuiBackdrop-root')?.click();
        } else {
            // dialogHelper requires both events on the same backdrop to dismiss and unwind its history.
            const backdrop = element.closest('.dialogContainer');
            backdrop?.dispatchEvent(new MouseEvent('mousedown', { bubbles: true }));
            backdrop?.click();
        }
        // Keep the web exit animation behind the native dismissal. Release if the page vetoed closing.
        setTimeout(() => {
            if (sheet?.element !== element) restoreSheet(current);
        }, 550);
    }

    function openSheet(element, library) {
        if (sheet || ignored.has(element)) return;
        const container = library ? element : element.closest('.dialogContainer');
        if (!container || element.matches('.osdMenu,.actionsheet-fullscreen')) return;
        const scroller = element.querySelector(library ? '.materialMediaSheetGrid' : '.actionSheetScroller');
        if (!scroller || (!library && scroller.querySelector(
            ':scope > :not(.actionSheetMenuItem,.actionsheetDivider,.buttons), input, select, textarea, a, [role=slider], button:disabled'
        ))) return;
        const buttons = Array.from(scroller.querySelectorAll(library ? '.materialMediaSheetLibrary' : '.actionSheetMenuItem'));
        if (!buttons.length || buttons.length > 64) return;
        if (!library) buttons.sort((a, b) => Number(a.style.order) - Number(b.style.order));
        const items = buttons.map(button => {
            const label = button.querySelector(library ? '.materialMediaSheetLibraryName' : '.actionSheetItemText')?.textContent;
            const details = Array.from(button.querySelectorAll('.listItemBodyText.secondary,.actionSheetItemAsideText'));
            return {
                label: [label, ...details.map(node => node.textContent)].filter(Boolean).join('\n'),
                selected: button.matches('[aria-current=page],.actionSheetMenuItem-checked'),
                icon: button.querySelector('.material-icons')?.classList[1]
            };
        });
        if (items.some(item => !item.label || item.label.length > 400)) return;
        const title = library ? element.querySelector('[role=dialog]')?.getAttribute('aria-label') :
            Array.from(element.querySelectorAll('.actionSheetTitle,.actionSheetText')).map(node => node.textContent).join('\n');
        const id = ++serial;
        if (!send('sheet', id, { title, items, library, theme: theme(), rtl: getComputedStyle(root).direction === 'rtl' })) return;
        const hidden = [container];
        if (!library && element.backdrop) hidden.push(element.backdrop);
        for (const node of hidden) node.setAttribute('data-android-material-ui', '');
        const timer = setTimeout(() => {
            if (sheet?.id === id) {
                ignored.add(element);
                dismissSheet();
            }
        }, 450);
        sheet = { id, element, buttons, library, hidden, timer };
    }

    // Watch only page state, navigation and the modal hosts. Poster loads and list scrolling need no bridge traffic.
    const state = new MutationObserver(schedule);
    function sync() {
        frame = 0;
        state.disconnect();
        if (!enabled) return;
        const nav = document.querySelector('.materialBottomNavigation');
        const drawer = document.querySelector('.materialMediaSheet');
        const dialogs = document.querySelectorAll('.dialogContainer');
        const dialog = dialogs[dialogs.length - 1]?.querySelector('.actionSheet.opened');
        const palette = document.getElementById('material3-colors');
        const footer = document.querySelector('.appfooter');
        if (footer) state.observe(footer, { childList: true, attributes: true, attributeFilter: ['class'] });
        if (!connected && palette) state.observe(palette, { childList: true });
        if (nav) state.observe(nav, {
            attributes: true, attributeFilter: ['class', 'data-active-index', 'aria-hidden', 'aria-label'], childList: true, subtree: true
        });
        if (drawer) state.observe(drawer, {
            attributes: true, attributeFilter: ['data-open', 'aria-hidden'], childList: true, subtree: true
        });
        for (const node of document.querySelectorAll('.MuiModal-root:not(.materialMediaSheet), .tmla-mask, .musicPlayer')) {
            state.observe(node, { attributes: true, attributeFilter: ['aria-hidden', 'class'] });
        }
        if (dialog) state.observe(dialog, { attributes: true, attributeFilter: ['class'], childList: true, subtree: true });

        const live = available();
        if (!live) cancelArtwork(early?.id);
        // With the bottom bar present the router swaps peer pages directly and
        // calls refresh(). Wait for Home to leave, not just the URL to change.
        if (early?.libraryHash) syncLibraryPreview(early);
        const library = drawer?.dataset.open === 'true';
        if (drawer && !library) ignored.delete(drawer);
        const candidate = library ? drawer : dialog;
        if (sheet && (!live || sheet.element !== candidate || sheet.buttons.some(button => !button.isConnected))) dismissSheet();
        if (!connected && live && candidate) openSheet(candidate, library);
        if (request && (!live || request.url !== location.href)) request.end(-1);
        const modal = dialogs.length || document.querySelector(
            '.MuiModal-root:not([aria-hidden=true]),.tmla-mask.backdrop:not(.hide),.musicExpanded'
        );
        const details = document.querySelector('.itemDetailSheet:not(.hide,.view-preparing)');
        if (music && !live) music.release();
        else music?.update();
        const showMini = live && !modal && !library && !motion && !request && !sheet && !music &&
            (!details || details.classList.contains('nativeDetailContent')) &&
            window.visualViewport?.scale === 1 && !root.classList.contains('page-transition-active');
        syncMini(showMini && footer?.querySelector('.musicPlayer:not(.hide, .musicExpanded)'));
        if (live && !modal && !library && !sheet && !detail && !details && window.visualViewport?.scale === 1) syncBar(nav);
        else hideBar();
    }

    function schedule() {
        if (enabled && !frame) frame = requestAnimationFrame(sync);
    }

    let mini, music;
    function hideMini() {
        if (mini) send('mini.hide', mini.id);
        mini = null;
    }

    function syncMini(player) {
        if (!player || player.closest('[inert], [aria-hidden=true]') || !player.getClientRects().length) return hideMini();
        const box = player.getBoundingClientRect();
        const top = Math.max(box.top, player.querySelector('.musicTimeline')?.getBoundingClientRect().bottom || 0);
        if (top >= box.bottom || box.bottom > visualViewport.height + 1 ||
            !player.contains(document.elementFromPoint(box.x + box.width / 2, (top + box.bottom) / 2))) return hideMini();
        const buttons = [player];
        const items = [[box.left, top, box.right, box.bottom, 0]];
        for (const button of player.querySelectorAll('button')) {
            const rect = button.getBoundingClientRect();
            if (!rect.width || !rect.height) continue;
            // A disabled button must never expand the player underneath it.
            items.push([rect.left, Math.max(top, rect.top), rect.right, rect.bottom, buttons.length]);
            buttons.push(button);
        }
        if (items.length > 8) return hideMini();
        const data = { width: viewportWidth(), top: box.top, items, tint: theme().text };
        const signature = JSON.stringify(data);
        if (mini?.signature === signature && mini.buttons[0] === player) {
            mini.buttons = buttons;
            return;
        }
        const id = ++serial;
        if (send('mini', id, data)) mini = { id, signature, buttons };
    }

    function musicBounds(dialog) {
        const header = dialog.querySelector('.musicHeader').getBoundingClientRect();
        const cover = dialog.querySelector('.musicCover').getBoundingClientRect();
        const { top, left, right } = dialog.getBoundingClientRect();
        const handles = [];
        // Avoid all buttons, including the optional lyric source selector.
        const dialogs = document.querySelectorAll('.dialogContainer');
        if (dialog.parentElement === dialogs[dialogs.length - 1]) {
            handles.push([left, top, right, header.top + 22]);
            const title = dialog.querySelector('.musicHeader strong').getBoundingClientRect();
            handles.push([title.left, title.top, title.right, title.bottom]);
            if (!dialog.querySelector('.musicLyricsOpen, .musicAlbumOpen, .musicMenuOpen, .musicLyricTools:not([hidden])')) {
                handles.push([cover.left, cover.top, cover.right, cover.bottom]);
            }
        }
        const artwork = dialog.querySelector('.musicArtwork');
        let art;
        if (artwork && handles.length === 3 && !dialog.querySelector('.musicPlayer').scrollTop) {
            const rect = artwork.getBoundingClientRect();
            if (rect.width > 0 && Math.abs(rect.width - rect.height) < 1) {
                art = {
                    x: rect.x, y: rect.y, width: rect.width, height: rect.height,
                    radius: parseFloat(getComputedStyle(artwork).borderTopLeftRadius) || 0
                };
            }
        }
        const palette = theme();
        const footer = document.querySelector('.appfooter.musicFooter');
        // A new queue may open during the navigation bar's slide-in. Use
        // the final footer position for the return, outside translated details.
        const bottom = footer && !detail && !footer.childElementCount
            ? footer.getBoundingClientRect().bottom : undefined;
        return {
            top, width: viewportWidth(), handles, art, bottom, surface: palette.container, ink: palette.text, muted: palette.muted,
            title: dialog.querySelector('.musicTitle')?.textContent.slice(0, 160),
            artist: dialog.querySelector('.musicArtist')?.textContent.slice(0, 160)
        };
    }

    function openMusic(dialog, collapse, compact) {
        if (!canAnimate() || music || !dialog.querySelector('.musicExpanded .musicHeader strong') ||
            !dialog.querySelector('.musicCover') || document.querySelectorAll('.dialogContainer').length !== 1) return;
        const id = ++serial;
        hideMini();
        hideBar();
        const data = musicBounds(dialog);
        if (!send('music.open', id, { ...data, compact })) return;
        let finish, timer, signature = JSON.stringify(data);
        const resize = new ResizeObserver(update);
        function update() {
            if (music?.id !== id || finish || !dialog.isConnected) return;
            const next = musicBounds(dialog);
            const key = JSON.stringify(next);
            if (key === signature) return;
            signature = key;
            send('music.bounds', id, next);
        }
        function release() {
            if (music?.id !== id) return;
            resize.disconnect();
            dialog.removeEventListener('scroll', update, true);
            clearTimeout(timer);
            music = null;
            dialog.removeAttribute('data-android-music');
            finish?.();
            // The Web controller reparents the controls to the footer in this task.
            queueMicrotask(() => send('music.release', id));
            schedule();
        }
        function close() {
            if (music?.id !== id) return;
            update();
            return new Promise(resolve => {
                finish = resolve;
                timer = setTimeout(release, 700);
                if (!send('music.close', id)) release();
            });
        }
        music = { id, update, release, collapse, closed: () => finish?.() };
        dialog.setAttribute('data-android-music', '');
        resize.observe(dialog);
        resize.observe(dialog.querySelector('.musicCover'));
        dialog.addEventListener('scroll', update, true);
        // An album can open the player inside its own viewhide callback.
        // Leave the current route update before fencing the dialog's layout.
        function show() {
            if (music?.id !== id || finish) return;
            // While leaving an album, Android reports the intersection with
            // its translated WebView. Do not animate that temporary viewport.
            if (visualViewport.height + 1 < innerHeight) {
                requestAnimationFrame(show);
                return;
            }
            update();
            send('music.show', id);
        }
        requestAnimationFrame(show);
        return { close, release };
    }

    function showSheet(title, items, library) {
        if (request) return Promise.resolve(-1);
        if (!available() || sheet || !items.length || items.length > 64 ||
            items.some(item => !item.label || item.label.length > 400)) return Promise.resolve(null);
        const id = ++serial;
        const url = location.href;
        return new Promise(resolve => {
            const timer = setTimeout(() => end(null), 600);
            function end(index) {
                if (request?.id !== id) return;
                clearTimeout(timer);
                request = null;
                send('dismiss', id);
                resolve(url === location.href ? index : -1);
            }
            request = { id, url, timer, end };
            if (!send('sheet', id, { title, items, library, theme: theme(), rtl: getComputedStyle(root).direction === 'rtl' })) {
                end(null);
            }
        });
    }

    // A series redirect can rebuild the grid before its first frame is painted.
    // CSS delays sample the time of creation, which can precede paint by several
    // frames. Pin each replacement to the same document timeline instead.
    document.addEventListener('viewbeforereveal', event => {
        const page = event.target;
        if (reduced.matches || !mobile() || !page.matches('#itemDetailPage.episodePreview') || !page.getAnimations) return;
        let syncFrame;
        const sync = () => {
            syncFrame = 0;
            if (!page.isConnected || page.classList.contains('hide')) return observer.disconnect();
            // The final crossfade moves the rows to an overlay as the page loses
            // its preview class. Align that last set once before disconnecting.
            if (!page.classList.contains('episodePreview')) observer.disconnect();
            for (const animation of page.getAnimations({ subtree: true })) {
                if (animation.animationName === 'androidPreviewShimmer' || animation.animationName === 'episode-shimmer') {
                    animation.startTime = -animation.effect.getTiming().delay;
                }
            }
        };
        const observer = new MutationObserver(() => {
            if (!syncFrame) syncFrame = requestAnimationFrame(sync);
        });
        observer.observe(page, { attributes: true, attributeFilter: ['class', 'style'] });
        syncFrame = requestAnimationFrame(sync);
    }, true);

    // A Series redirect can bypass transition() via the router's peer fade.
    // An open sheet also suppresses router motion. Both still signal the DOM
    // swap here. Normal transitions have already consumed the capture.
    document.addEventListener('viewbeforereveal', event => {
        if (!early?.titlePreview) return;
        if (!canAnimate() || !event.target.matches('.itemDetailPage:is([data-detail-item-type="Series"],[data-detail-item-type="Season"])')) {
            return cancelArtwork(early.id);
        }
        transition(() => {});
    }, true);

    // Capture the outgoing page in parallel with the route lookup. Never send image
    // data to JS. A non-navigation, another click or a late route expires the token.
    const detailKinds = ['Movie', 'Episode', 'MusicAlbum'];
    let pendingDetail;
    // Measure on touch down, before the Web press feedback invalidates layout.
    // Android waits for a single short tap. Only click can navigate.
    window.addEventListener('pointerdown', event => {
        preparedSeries = undefined;
        if (!event.isTrusted || event.pointerType !== 'touch' || !event.isPrimary || event.button !== 0 ||
            event.ctrlKey || event.metaKey || event.shiftKey || event.altKey || !connected || !enabled || early || detail || !(event.target instanceof Element)) return;
        const card = event.target.closest('.card[data-type="Series"],.card[data-type="Season"]');
        if (card) captureCard(card, event.target.closest('[data-action]')?.dataset, event);
    }, { capture: true, passive: true });

    // Run before the router's document listener measures clipping and warms the cache.
    window.addEventListener('click', event => {
        pendingDetail = null;
        if (early?.titlePreview || early?.series) cancelArtwork(early.id);
        if (!connected || !enabled || event.button !== 0 || event.ctrlKey || event.metaKey ||
            event.shiftKey || event.altKey || !(event.target instanceof Element)) return;
        const actionLink = event.target.closest('[data-action]');
        const link = actionLink?.dataset;
        if (!early?.libraryHash && link?.action === 'link' && (link.type === 'Series' || link.type === 'Season') &&
            actionLink.closest('.homePage .card[data-type="Episode"],.itemDetailSheet[data-detail-item-type="Episode"] .nameContainer') &&
            canAnimate() && !document.querySelector('.dialogContainer')) {
            const rect = actionLink.getBoundingClientRect();
            const { x, y, width, height } = visibleCard(rect);
            const name = actionLink.closest('.nameContainer')?.querySelector('.parentName') || actionLink;
            if (width > 0 && height > 0) startArtwork(undefined, {
                titlePreview: { ...seriesLayout(), bounds: { x, y, width, height }, title: name.textContent.trim().slice(0, 120) }
            });
            return;
        }
        if (detail) return;
        const library = event.target.closest('.homePage [data-home-section="smalllibrarytiles"] .card, .homePage .homeLibraryButton');
        // A second tap may start on Home and deliver its click to the new grid.
        // Don't push a duplicate history entry or activate an obscured control.
        if (early?.libraryHash && (library || event.isTrusted) && !event.target.closest('.materialBottomNavigation')) {
            event.preventDefault();
            event.stopImmediatePropagation();
            return;
        }
        if (library) {
            const action = event.target.closest('[data-action]')?.dataset.action;
            const link = library.matches('a') ? library : library.querySelector('a.cardImageContainer');
            if ((action && action !== 'link') || !link?.hash || !canAnimate() || document.querySelector('.dialogContainer')) return;
            const rect = link.getBoundingClientRect();
            // A horizontally scrolling row can leave part of the tile off screen.
            const { x, y, width, height } = visibleCard(rect);
            if (width > 0 && height > 0) {
                const radius = parseFloat(getComputedStyle(link).borderTopLeftRadius) || 0;
                const title = link.getAttribute('aria-label') || library.querySelector('.homeLibraryText, .cardText')?.textContent;
                const header = document.querySelector('.headerTop')?.getBoundingClientRect().bottom;
                const search = library.closest('.homePage').querySelector('.materialHomeSearch')?.getBoundingClientRect();
                startArtwork({ x, y, width, height, radius }, {
                    libraryHash: link.hash,
                    preview: {
                        title: title?.trim().slice(0, 120), header,
                        square: link.hash.split('?')[0] === '#/music',
                        rtl: getComputedStyle(root).direction === 'rtl',
                        searchWidth: search && Math.abs(search.top - header - 12) < 2 ? search.width : 0
                    }
                });
            }
            return;
        }
        if (early?.libraryHash && event.target.closest('.materialBottomNavigation')) cancelArtwork(early.id);
        const card = event.target.closest('.card[data-type],.listItem[data-type]');
        captureCard(card, link);
    }, true);

    function captureCard(card, link, press) {
        const kind = card?.dataset.type;
        // An episode card's series title links to a different item. Only
        // preview the card when the activated link actually opens that item.
        const seriesCard = (kind === 'Series' || kind === 'Season');
        if ((!detailKinds.includes(kind) && !seriesCard) || link?.action !== 'link' ||
            (link.type && link.type !== kind) || (link.id && link.id !== card.dataset.id) ||
            !canAnimate() || document.querySelector('.dialogContainer')) return;
        const image = card.querySelector('.cardImageContainer,.listItemImage');
        const rect = image?.getBoundingClientRect();
        const visible = rect && visibleCard(rect);
        const series = kind === 'Episode' && card.closest('.itemDetailPage')?.querySelector('.nameContainer h1');
        const title = (series || card.querySelector('.cardText-first,.cardText:not(.secondary),.listItemBodyText:not(.secondary)'))
            ?.textContent?.trim();
        if (seriesCard) {
            if (visible?.clipped && visible.width > 0 && visible.height > 0) {
                startArtwork(undefined, {
                    card, press, titlePreview: { ...seriesLayout(), bounds: visible, card: true, title: title?.slice(0, 120) }
                });
            } else if (rect?.height > rect?.width && !visible.clipped && card.matches('.card')) {
                const { x, y, width, height } = rect;
                const radius = parseFloat(getComputedStyle(image).borderTopLeftRadius) || 0;
                beginArtwork({ x, y, width, height, radius }, false, undefined, undefined, card, press);
            }
            return;
        }
        const id = ++serial;
        const art = rect && { x: rect.x, y: rect.y, width: rect.width, height: rect.height, clipped: visible.clipped };
        if (send('detailCapture', id, {
            kind, width: viewportWidth(), art, title: title?.slice(0, 120), theme: theme(),
            rtl: getComputedStyle(card).direction === 'rtl'
        })) pendingDetail = { kind, id, time: performance.now() };
    }

    // On forward navigation viewhide can precede the destination's first
    // render by a full metadata request. Keep the outgoing sheet at its native
    // size until the router hides it, including across a Series to Season redirect.
    function handOffDetail(view, id) {
        const handoff = () => send('detailCommand', id, { action: 'handoff' });
        if (!view.isConnected || view.classList.contains('hide')) return queueMicrotask(handoff);
        view.setAttribute('data-android-leaving-sheet', '');
        const finish = () => {
            observer.disconnect();
            clearTimeout(timeout);
            view.removeAttribute('data-android-leaving-sheet');
            handoff();
        };
        const observer = new MutationObserver(() => {
            if (view.matches('.hide,.nativeDetailPending')) finish();
        });
        const timeout = setTimeout(finish, 2500);
        observer.observe(view, { attributes: true, attributeFilter: ['class'] });
    }

    function openDetail(kind, change, resumeId, expanded) {
        if (!available() || request || sheet || reduced.matches || window.visualViewport?.scale !== 1 ||
            !detailKinds.includes(kind)) return;
        if (resumeId && detail) return;
        detail?.release();
        const id = !resumeId && pendingDetail?.kind === kind && performance.now() - pendingDetail.time < 1400
            ? pendingDetail.id : ++serial;
        pendingDetail = null;
        const { muted, surface } = theme();
        // The same episode can be opened from Home and from its season.
        // Only a return to this history entry should reuse its background.
        const sheetKey = kind === 'Episode' ? history.state?.key : undefined;
        if (!send('detail', id, { kind, muted, surface, resumeId, expanded, sheetKey })) return;
        hideBar();
        const command = (action, value) => {
            if (detail?.id === id) send('detailCommand', id, { action, value });
        };
        let timer = setTimeout(() => notify('fallback'), 1600);
        let previewObserver, previewTimer, view;
        let enteringPlayback = false;
        function stopPreview() {
            previewObserver?.disconnect();
            clearTimeout(previewTimer);
        }
        function showContent() {
            stopPreview();
            command('show');
        }
        function awaitContent() {
            view = document.querySelector('.nativeDetailContent:not(.hide)');
            if (!view?.hasAttribute('data-card-detail-preview')) return showContent();
            previewObserver = new MutationObserver(showContent);
            previewObserver.observe(view, { attributes: true, attributeFilter: ['data-card-detail-preview'] });
            previewTimer = setTimeout(showContent, 650);
        }
        function release(restore = false) {
            if (detail?.id !== id) return;
            stopPreview();
            clearTimeout(timer);
            if (enteringPlayback) {
                // The controller removes the native sheet styles and builds the
                // fullscreen entry in this task. Fence the resulting layout.
                queueMicrotask(() => send('detailCommand', id, { action: 'playback' }));
            } else if (restore) {
                // viewhide precedes the returning page's viewshow/viewreveal.
                // Let those handlers finish before requesting a visual-state fence.
                root.setAttribute('data-android-restoring-sheet', '');
                requestAnimationFrame(() => {
                    send('detailCommand', id, { action: 'restore' });
                    requestAnimationFrame(() => root.removeAttribute('data-android-restoring-sheet'));
                });
            } else if (view && (view.classList.contains('hide') || document.querySelector('.itemDetailPage.view-preparing'))) {
                handOffDetail(view, id);
            } else {
                command('release');
            }
            detail = null;
            schedule();
        }
        function notify(state) {
            if (detail?.id !== id) return;
            clearTimeout(timer);
            schedule();
            if (state === 'fallback') release();
            if (state === 'playback') enteringPlayback = true;
            change(state);
            if (state === 'ready') awaitContent();
        }
        detail = { id, notify, release, sheetKey };
        return {
            release,
            resume: full => openDetail(kind, change, id, full),
            close() {
                clearTimeout(timer);
                stopPreview();
                timer = setTimeout(() => notify('fallback'), 850);
                command('close');
            },
            scroll: atTop => command('scroll', atTop),
            lock: locked => command('lock', locked)
        };
    }

    function endReturn(id) {
        if (id && root.dataset.androidPlaybackReturn !== String(id)) return;
        clearTimeout(returnTimer);
        delete root.dataset.androidPlaybackReturn;
    }

    window.JellyfinNativeMaterial = Object.freeze({
        preparePlayback() {
            detail?.notify('playback');
        },
        cachePlaybackOrigin(rect, sheet) {
            if (!mobile() || document.hidden || reduced.matches || window.visualViewport?.scale !== 1) return;
            const id = ++serial;
            const { x, y, width, height } = rect;
            if (send('playbackOrigin', id, { sheet, width: viewportWidth(), art: { x, y, width, height } })) return id;
        },
        waitForPlaybackCover(rotationFinished, origin, finished) {
            if (!mobile() || document.hidden) return;
            playbackCover?.finish();
            const id = ++serial;
            // Keep the DOM marker for the router and sheet, but don't paint a
            // second poster behind the native animation. A cache miss restores
            // the Web cover before requesting its normal frame acknowledgement.
            const cover = origin && document.querySelector('.videoPlaybackReturn');
            if (cover) {
                cover.style.visibility = 'hidden';
                endReturn();
                root.dataset.androidPlaybackReturn = String(id);
                returnTimer = setTimeout(() => endReturn(id), 3000);
            }
            return new Promise(resolve => {
                const finish = cached => {
                    clearTimeout(timer);
                    document.removeEventListener('visibilitychange', finish);
                    playbackCover = undefined;
                    if (cover && cached !== true) {
                        endReturn(id);
                        cover.style.removeProperty('visibility');
                    }
                    resolve(cached === true);
                };
                const retry = () => {
                    if (cover) cover.style.removeProperty('visibility');
                    if (!send('playbackCover', id, { rotating: !!rotationFinished })) finish();
                };
                // Restoring Home can take over 500 ms to commit. Let the native
                // frame callback release the video, with a fallback if it is lost.
                const timer = setTimeout(finish, 1500);
                document.addEventListener('visibilitychange', finish);
                playbackCover = { id, finish, retry };
                if (!send('playbackCover', id, { rotating: !!rotationFinished, origin })) {
                    finish();
                } else if (finished || rotationFinished) {
                    // The router resolves this on completion or cancellation.
                    (finished || rotationFinished).then(() => send('playbackRelease', id));
                }
            });
        },
        connect(version) {
            if (version !== 1) return false;
            connected = true;
            if (document.startViewTransition === startTransition) document.startViewTransition = original;
            schedule();
            return true;
        },
        available, canAnimate, beginArtwork, cancelArtwork, transition, showSheet, openDetail, openMusic, refresh: schedule
    });

    const lifecycle = new MutationObserver(schedule);
    function configure(value) {
        enabled = value;
        lifecycle.disconnect();
        if (enabled) {
            if (!connected && original && document.startViewTransition === original) document.startViewTransition = startTransition;
            lifecycle.observe(root, { attributes: true, attributeFilter: ['class', 'data-theme', 'data-page-transition', 'dir'] });
            lifecycle.observe(document.body, { attributes: true, attributeFilter: ['class'], childList: true });
            lifecycle.observe(document.head, { childList: true });
            schedule();
        } else {
            cardOrigin = null;
            releaseGrid();
            if (document.startViewTransition === startTransition) document.startViewTransition = original;
            state.disconnect();
            music?.release();
            hideMini();
            playbackCover?.finish();
            endReturn();
            detail?.notify('fallback');
            cancelArtwork(early?.id);
            request?.end(-1);
            motion?.skipTransition();
            hideBar();
            dismissSheet();
            send('clear');
        }
    }

    bridge.onmessage = event => {
        const { event: type, id, index } = JSON.parse(event.data);
        if (type === 'enabled') configure(index === 1);
        if (type === 'mini.click' && mini?.id === id && available()) {
            const target = mini.buttons[index];
            if (target?.isConnected && !document.querySelector('.dialogContainer, .musicExpanded')) target.click();
        }
        if (music?.id === id) {
            if (type === 'music.collapse') music.collapse();
            if (type === 'music.closed') music.closed();
            if (type === 'music.fallback') music.release();
        }
        if (type === 'playbackMiss' && playbackCover?.id === id) playbackCover.retry();
        if (type === 'playbackFinished') endReturn(id);
        if (type === 'playbackCovered' && playbackCover?.id === id) playbackCover.finish(index === 1);
        if (type.startsWith('detail.') && detail?.id === id) detail.notify(type.slice(7));
        if (type === 'fallback') {
            request?.end(null);
            configure(false);
        }
        if (early?.id === id && type === 'covered') early.captured = true;
        if (previewGrid?.id === id && (type === 'finished' || type === 'skip')) {
            // Removing containment lays out the remaining rows. Keep that
            // work off the last fade frame and let queued image loads settle.
            if (type === 'finished' && window.requestIdleCallback) {
                previewGrid.idle = window.requestIdleCallback(releaseGrid, { timeout: 200 });
            } else releaseGrid();
        }
        if (early?.id === id && (type === 'finished' || type === 'skip')) {
            clearArtwork();
        }
        if (motion?.id === id) {
            if (type === 'covered') motion.covered();
            if (type === 'finished' || type === 'skip') motion.finish();
        }
        if (sheet?.id === id) {
            if (type === 'shown') clearTimeout(sheet.timer);
            if (type === 'selected') select(index);
        }
        if (request?.id === id) {
            if (type === 'shown') clearTimeout(request.timer);
            if (type === 'selected') request.end(index);
        }
        if (bar?.id === id && bar.element.isConnected) {
            if (type === 'bar') {
                bar.element.setAttribute('data-android-material-ui', '');
                bar.element.setAttribute('inert', '');
            }
            if (type === 'navigate' && available()) bar.links[index]?.click();
        }
    };
    for (const event of ['transitionend', 'transitioncancel', 'animationend', 'animationcancel']) {
        document.addEventListener(event, e => {
            if (e.target.matches?.('.materialBottomNavigation, .musicFooter')) schedule();
        }, true);
    }
    for (const event of ['resize', 'hashchange', 'popstate']) window.addEventListener(event, schedule);
    for (const event of ['fullscreenchange', 'visibilitychange', 'viewreveal', 'viewshow', 'open', 'close']) {
        document.addEventListener(event, schedule, true);
    }
    document.addEventListener('closing', e => {
        if (e.target.matches?.('.actionSheet')) ignored.add(e.target);
    }, true);
    window.visualViewport?.addEventListener('resize', schedule);
    // Jellyfin also bubbles synthetic pagehide/pageshow events from each legacy route.
    window.addEventListener('pagehide', e => {
        if (e.target === window && e.isTrusted) configure(false);
    });
    window.addEventListener('pageshow', e => {
        if (e.target === window && e.persisted) send('hello');
    });
    send('hello');
})();
