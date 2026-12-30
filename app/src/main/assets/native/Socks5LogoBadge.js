(() => {
    const bridge = window.NativeInterface;
    if (typeof bridge?.isConnectedViaSocks5 !== 'function') return;

    const HOST_CLASS = 'android-socks5-logo-host';
    const BADGE_CLASS = 'android-socks5-logo-badge';
    const MIN_DIM = 8;
    const WIDE_BANNER_ASPECT = 1.6;
    const BANNER_ASPECT_RATIO = 3.444;

    const style = document.createElement('style');
    style.textContent = `
        .${HOST_CLASS} {
            position: relative !important;
        }

        .${BADGE_CLASS} {
            position: absolute;
            z-index: 2;
            pointer-events: none;
            user-select: none;
            -webkit-user-select: none;
            display: inline-flex;
            flex-direction: column;
            align-items: flex-start;
            gap: 1px;
            width: max-content;
            direction: ltr;
            transform: translateY(-0.55em);
        }

        .${BADGE_CLASS} > span + span {
            margin-left: 0.65em;
        }

        .${BADGE_CLASS} > span {
            transform: rotate(-10deg);
            padding: 1px 3px;
            border-radius: 999px;
            font-family: system-ui, -apple-system, Roboto, sans-serif;
            font-weight: 800;
            line-height: 1.05;
            letter-spacing: 0.02em;
            text-transform: none;
            white-space: nowrap;
            background: var(--md-sys-color-primary-container, rgba(15, 23, 42, 0.9));
            color: var(--md-sys-color-on-primary-container, #ffffff);
            border: 1px solid var(--md-sys-color-surface, rgba(255, 255, 255, 0.25));
            box-shadow: 0 1px 2px rgba(0, 0, 0, 0.35);
        }
    `;
    document.head.appendChild(style);

    const badge = document.createElement('span');
    badge.className = BADGE_CLASS;
    badge.setAttribute('aria-hidden', 'true');
    const socksFlag = document.createElement('span');
    socksFlag.textContent = 'socks';
    const strmFlag = document.createElement('span');
    strmFlag.textContent = 'remote';
    badge.append(socksFlag, strmFlag);

    const SKIN_LOGO_SELECTORS = [
        '.pageTitle.pageTitleWithDefaultLogo',
        '.pageTitle.pageTitleWithLogo',
        '.headerLeft .materialLibraryLogo',
        '.headerLeft .pageTitleWithDefaultLogo, .headerLeft .pageTitleWithLogo',
        `.headerLeft [class*="logo" i]:not(.${BADGE_CLASS})`,
        '.headerLeft img[src*="banner" i], .headerLeft img[src*="logo" i], .headerLeft img[src*="icon" i]',
    ];
    const MUI_LOGO_SELECTORS = [
        `.pageTitleWithDefaultLogo, .pageTitleWithLogo, img[src*="banner" i], img[src*="logo" i], img[src*="icon" i], [class*="logo" i]:not(.${BADGE_CLASS})`,
    ];

    let activeHeader = null;
    let activeLogo = null;
    let activeHost = null;
    let addedHostClass = false;
    let cachedHostname = null;
    let cachedSocks5Active = null;
    let syncFrame = null;

    const headerObserver = new MutationObserver(handleMutations);
    const resizeObserver = typeof ResizeObserver === 'function'
        ? new ResizeObserver(scheduleSync)
        : null;

    function isConnectedViaSocks5(forceRefresh = false) {
        const hostname = window.location.hostname;
        if (forceRefresh || cachedSocks5Active === null || cachedHostname !== hostname) {
            cachedHostname = hostname;
            cachedSocks5Active = Boolean(bridge.isConnectedViaSocks5(hostname));
            strmFlag.hidden = !cachedSocks5Active || !bridge.shouldAutoPreferStrmVideoVersion?.();
        }
        return cachedSocks5Active;
    }

    function parsePositionFraction(token, defaultValue) {
        if (!token) return defaultValue;
        const lower = token.toLowerCase();
        if (lower === 'left' || lower === 'top') return 0;
        if (lower === 'center') return 0.5;
        if (lower === 'right' || lower === 'bottom') return 1;
        if (lower.endsWith('%')) {
            const pct = parseFloat(lower);
            return Number.isFinite(pct) ? pct / 100 : defaultValue;
        }
        if (lower.endsWith('px')) {
            const px = parseFloat(lower);
            if (px === 0) return 0;
        }
        return defaultValue;
    }

    function getImagePosition(mediaStyle) {
        const isMasked = (
            mediaStyle.maskImage !== 'none' ||
            mediaStyle.webkitMaskImage !== 'none'
        );
        const rawPos = isMasked
            ? (mediaStyle.maskPosition || mediaStyle.webkitMaskPosition || '')
            : (mediaStyle.backgroundPosition || '');
        const tokens = rawPos.split(',')[0].trim().split(/\s+/).filter(Boolean);
        return {
            posX: parsePositionFraction(tokens[0], isMasked ? 0.5 : 0),
            posY: parsePositionFraction(tokens[1], 0.5),
        };
    }

    function computeLogoBounds(box, mediaStyle) {
        const ratio = box.width / box.height > WIDE_BANNER_ASPECT ? BANNER_ASPECT_RATIO : 1;
        const height = Math.min(box.height, box.width / ratio);
        if (height < MIN_DIM) return null;
        const width = height * ratio;
        const { posX, posY } = getImagePosition(mediaStyle);
        const left = box.left + (box.width - width) * posX;
        return {
            left,
            right: left + width,
            top: box.top + (box.height - height) * posY,
            height,
        };
    }

    function parsePx(value) {
        const num = parseFloat(value);
        return Number.isFinite(num) ? num : NaN;
    }

    function getLogoBounds(logoEl) {
        if (!logoEl || !logoEl.isConnected || logoEl.closest('.hide') || logoEl.parentElement?.closest('[aria-hidden="true"]')) {
            return null;
        }
        const rect = logoEl.getBoundingClientRect();
        const computedStyle = getComputedStyle(logoEl);
        if (
            rect.width < MIN_DIM ||
            rect.height < MIN_DIM ||
            computedStyle.display === 'none' ||
            computedStyle.visibility === 'hidden' ||
            parseFloat(computedStyle.opacity) <= 0.01
        ) {
            return null;
        }

        const innerMedia = logoEl.querySelector('svg, img');
        if (innerMedia) {
            const innerRect = innerMedia.getBoundingClientRect();
            const innerStyle = getComputedStyle(innerMedia);
            if (
                innerRect.width >= MIN_DIM &&
                innerRect.height >= MIN_DIM &&
                innerStyle.display !== 'none' &&
                innerStyle.visibility !== 'hidden' &&
                parseFloat(innerStyle.opacity) > 0.01
            ) {
                return computeLogoBounds(innerRect, innerStyle);
            }
        }

        const hasSelfImage = (
            computedStyle.backgroundImage !== 'none' ||
            computedStyle.maskImage !== 'none' ||
            computedStyle.webkitMaskImage !== 'none'
        );
        if (!hasSelfImage) {
            const beforeStyle = getComputedStyle(logoEl, '::before');
            if (beforeStyle.content && beforeStyle.content !== 'none') {
                const beforeWidth = parsePx(beforeStyle.width);
                const beforeHeight = parsePx(beforeStyle.height);
                if (beforeWidth >= MIN_DIM && beforeHeight >= MIN_DIM) {
                    const isRtl = computedStyle.direction === 'rtl';
                    const beforeLeft = parsePx(beforeStyle.left);
                    const beforeTop = parsePx(beforeStyle.top);
                    const hasAbsPos = beforeStyle.position === 'absolute';
                    const left = hasAbsPos && Number.isFinite(beforeLeft)
                        ? rect.left + beforeLeft
                        : (isRtl ? rect.right - beforeWidth : rect.left);
                    const top = hasAbsPos && Number.isFinite(beforeTop)
                        ? rect.top + beforeTop
                        : rect.top + (rect.height - beforeHeight) / 2;
                    return computeLogoBounds(
                        { left, top, right: left + beforeWidth, bottom: top + beforeHeight, width: beforeWidth, height: beforeHeight },
                        beforeStyle,
                    );
                }
            }
        }

        return computeLogoBounds(rect, computedStyle);
    }

    function findFirstInHeader(header, selectors) {
        for (const selector of selectors) {
            const candidates = header.querySelectorAll(selector);
            for (const candidate of candidates) {
                const bounds = getLogoBounds(candidate);
                if (bounds) return { header, logo: candidate, bounds };
            }
        }
        return null;
    }

    function findVisibleLogo() {
        const skinHeaders = document.querySelectorAll('.skinHeader:not(.osdHeader):not(.hide)');
        for (const header of skinHeaders) {
            const found = findFirstInHeader(header, SKIN_LOGO_SELECTORS);
            if (found) return found;
        }
        const muiHeaders = document.querySelectorAll('header.MuiAppBar-root, .MuiAppBar-root');
        for (const header of muiHeaders) {
            const found = findFirstInHeader(header, MUI_LOGO_SELECTORS);
            if (found) return found;
        }
        return null;
    }

    function clearHostClass() {
        if (activeHost && addedHostClass) {
            activeHost.classList.remove(HOST_CLASS);
        }
        addedHostClass = false;
    }

    function detachBadge() {
        badge.remove();
        clearHostClass();
        if (resizeObserver) {
            if (activeLogo) resizeObserver.unobserve(activeLogo);
            if (activeHost) resizeObserver.unobserve(activeHost);
        }
        activeLogo = null;
        activeHost = null;
    }

    function setActiveHeader(nextHeader) {
        if (activeHeader === nextHeader) return;
        headerObserver.disconnect();
        activeHeader = nextHeader;
        if (activeHeader) {
            headerObserver.observe(activeHeader, {
                attributes: true,
                attributeFilter: ['class', 'style'],
                childList: true,
                subtree: true,
            });
        }
    }

    function sync() {
        syncFrame = null;
        if (!isConnectedViaSocks5()) {
            setActiveHeader(null);
            detachBadge();
            return;
        }

        const found = findVisibleLogo();
        if (!found) {
            setActiveHeader(null);
            detachBadge();
            return;
        }

        const { header, logo, bounds } = found;
        setActiveHeader(header);

        const nextHost = logo.closest('.headerTop') || header;
        if (activeHost !== nextHost) {
            clearHostClass();
            if (resizeObserver && activeHost) resizeObserver.unobserve(activeHost);
            activeHost = nextHost;
            if (getComputedStyle(activeHost).position === 'static') {
                activeHost.classList.add(HOST_CLASS);
                addedHostClass = true;
            }
            if (resizeObserver) resizeObserver.observe(activeHost);
        }
        if (activeLogo !== logo) {
            if (resizeObserver && activeLogo) resizeObserver.unobserve(activeLogo);
            activeLogo = logo;
            if (resizeObserver) resizeObserver.observe(activeLogo);
        }

        const hostRect = activeHost.getBoundingClientRect();
        const offsetX = Math.round(bounds.height * 0.1);
        const fontSize = Math.max(6.5, Math.min(9.5, +(bounds.height * 0.34).toFixed(1)));
        badge.style.top = `${(bounds.top - hostRect.top - activeHost.clientTop).toFixed(1)}px`;
        badge.style.fontSize = `${fontSize}px`;

        if (badge.parentNode !== activeHost) {
            activeHost.appendChild(badge);
        }

        // Leave room for the tilted corners even when the header is narrower than the viewport.
        const rightEdge = Math.min(hostRect.right, document.documentElement.clientWidth);
        const maxLeft = rightEdge - badge.offsetWidth - 3;
        const preferredLeft = bounds.right + offsetX;
        const left = preferredLeft <= maxLeft
            ? preferredLeft
            : Math.min(bounds.left - offsetX - badge.offsetWidth, maxLeft);
        badge.style.left = `${(Math.max(3, left) - hostRect.left - activeHost.clientLeft).toFixed(1)}px`;
    }

    function scheduleSync() {
        if (syncFrame !== null) return;
        syncFrame = requestAnimationFrame(sync);
    }

    function isOnlyBadgeMutation(mutations) {
        for (const mutation of mutations) {
            if (mutation.target === badge) continue;
            if (mutation.type === 'childList') {
                let onlyBadge = true;
                for (const node of mutation.addedNodes) {
                    if (node !== badge) {
                        onlyBadge = false;
                        break;
                    }
                }
                if (onlyBadge) {
                    for (const node of mutation.removedNodes) {
                        if (node !== badge) {
                            onlyBadge = false;
                            break;
                        }
                    }
                }
                if (onlyBadge) continue;
            }
            return false;
        }
        return true;
    }

    function handleMutations(mutations) {
        if (isOnlyBadgeMutation(mutations)) return;
        scheduleSync();
    }

    function refreshAndSync() {
        isConnectedViaSocks5(true);
        scheduleSync();
    }

    function start() {
        if (!document.body) return;
        const pageObserver = new MutationObserver(handleMutations);
        pageObserver.observe(document.body, { childList: true, subtree: true });

        const rootObserver = new MutationObserver(scheduleSync);
        rootObserver.observe(document.documentElement, {
            attributes: true,
            attributeFilter: ['class', 'data-theme', 'dir'],
        });

        window.addEventListener('resize', scheduleSync);
        window.addEventListener('hashchange', refreshAndSync);
        window.addEventListener('pageshow', refreshAndSync);
        document.addEventListener('visibilitychange', refreshAndSync);

        refreshAndSync();
    }

    if (document.body) {
        start();
    } else {
        document.addEventListener('DOMContentLoaded', start, { once: true });
    }
})();
