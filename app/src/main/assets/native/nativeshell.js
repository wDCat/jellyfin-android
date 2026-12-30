const features = [
    "castmenuhashchange",
    "clientsettings",
    "displaylanguage",
    "downloadmanagement",
    "exit",
    "externallinks",
    "filedownload",
    "fileinput",
    "htmlaudioautoplay",
    "htmlvideoautoplay",
    "multiserver",
    "physicalvolumecontrol",
    "remotecontrol",
    "remotevideo",
    "subtitleappearancesettings",
    "subtitleburnsettings"
];

const plugins = [
    'NavigationPlugin',
    'VideoProxyPlaybackPlugin',
    'ExoPlayerPlugin',
    'ExternalPlayerPlugin',
    'MediaSegmentsPlugin'
];

// Add plugin loaders
for (const plugin of plugins) {
    window[plugin] = async () => {
        const pluginDefinition = await import(`/native/${plugin}.js`);
        return pluginDefinition[plugin];
    };
}

const { deviceId, deviceName, appName, appVersion, webViewVersion } = JSON.parse(window.NativeInterface.getDeviceInformation());
const codecCaps = JSON.parse(window.NativeInterface.getCodecCapabilities());

function getClientSettingsColors() {
    const root = document.documentElement;
    if (root.getAttribute('data-theme') !== 'material3') return null;

    const style = getComputedStyle(root);
    const roles = [
        'primary', 'on-primary', 'primary-container', 'on-primary-container',
        'secondary', 'on-secondary', 'secondary-container', 'on-secondary-container',
        'surface', 'surface-container-low', 'surface-container', 'surface-container-high', 'surface-container-highest',
        'on-surface', 'on-surface-variant', 'outline', 'outline-variant'
    ];
    const colors = {};
    for (const role of roles) {
        const color = style.getPropertyValue('--md-sys-color-' + role).trim();
        if (/^#[0-9a-f]{6}$/i.test(color)) colors[role] = color;
    }
    return colors.primary && colors.surface ? JSON.stringify(colors) : null;
}

// Web uses "strm" for remote sources and stores the preference per user.
function syncRemoteSourcePreference() {
    const backupKey = 'jellyfin.android.socks5.preferredVideoVersion';
    try {
        const enabled = window.NativeShell.shouldAutoPreferStrmVideoVersion();
        const userId = enabled && window.ApiClient?.getCurrentUserId?.();
        if (enabled && !userId) return; // ApiClient is initialized after NativeShell.
        const key = userId ? userId + '-preferredVideoVersion' : null;
        const backup = JSON.parse(localStorage.getItem(backupKey) || 'null');

        // Keep the original value across reloads and restore it on account or route changes.
        if (backup && backup.key !== key) {
            if (localStorage.getItem(backup.key) === 'strm') {
                if (backup.value === null) localStorage.removeItem(backup.key);
                else localStorage.setItem(backup.key, backup.value);
            }
            localStorage.removeItem(backupKey);
        }

        if (!key) return;
        const value = localStorage.getItem(key);
        if (value === 'strm') return;
        localStorage.setItem(backupKey, JSON.stringify({ key, value }));
        localStorage.setItem(key, 'strm');
    } catch (error) {
        console.warn('Could not sync the SOCKS5 playback source preference', error);
    }
}

window.NativeShell = {
    enableFullscreen() {
        window.NativeInterface.enableFullscreen();
    },

    disableFullscreen() {
        window.NativeInterface.disableFullscreen();
    },

    openUrl(url, target) {
        window.NativeInterface.openUrl(url);
    },

    updateMediaSession(mediaInfo) {
        if (!window.NavigationHelper?.mediaSession) {
            window.NativeInterface.updateMediaSession(JSON.stringify(mediaInfo));
        }
    },

    hideMediaSession() {
        if (!window.NavigationHelper?.mediaSession) {
            window.NativeInterface.hideMediaSession();
        }
    },

    updateVolumeLevel(value) {
        window.NativeInterface.updateVolumeLevel(value);
    },

    downloadFile(downloadInfo) {
        window.NativeInterface.downloadFiles(JSON.stringify([downloadInfo]));
    },

    downloadFiles(downloadInfo) {
        window.NativeInterface.downloadFiles(JSON.stringify(downloadInfo));
    },

    openDownloadManager() {
        window.NativeInterface.openDownloadManager();
    },

    openClientSettings() {
        const colors = getClientSettingsColors();
        if (colors && typeof window.NativeInterface.openClientSettingsWithColors === 'function') {
            window.NativeInterface.openClientSettingsWithColors(colors);
        } else {
            window.NativeInterface.openClientSettings();
        }
    },

    selectServer() {
        window.NativeInterface.openServerSelection();
    },

    shouldAutoEnableImageDataSaver() {
        return Boolean(window.NativeInterface?.shouldAutoEnableImageDataSaver?.());
    },

    shouldAutoPreferStrmVideoVersion() {
        return Boolean(window.NativeInterface?.shouldAutoPreferStrmVideoVersion?.()) && this.isConnectedViaSocks5();
    },

    isConnectedViaSocks5() {
        return Boolean(window.NativeInterface?.isConnectedViaSocks5?.(window.location.hostname));
    },

    getPlugins() {
        return plugins;
    },

    async execCast(action, args, callback) {
        this.castCallbacks = this.castCallbacks || {};
        this.castCallbacks[action] = callback;
        window.NativeInterface.execCast(action, JSON.stringify(args));
    },

    async castCallback(action, keep, err, result) {
        const callbacks = this.castCallbacks || {};
        const callback = callbacks[action];
        callback && callback(err || null, result);
        if (!keep) {
            delete callbacks[action];
        }
    }
};

function getDeviceProfile(profileBuilder, item) {
    return profileBuilder();
}

window.NativeShell.AppHost = {
    init() {},
    getDefaultLayout() {
        return "mobile";
    },
    supports(command) {
        command = command.toLowerCase();
        if (command === "chromecast") {
            return window.NativeInterface.hasChromecast();
        }
        return features.includes(command);
    },
    getDeviceProfile,
    deviceName() {
        return deviceName;
    },
    deviceId() {
        return deviceId;
    },
    appName() {
        return appName;
    },
    appVersion() {
        return appVersion;
    },
    exit() {
        window.NativeInterface.exitApp();
    }
};

// The home footer is created again when navigating back to the home page.
(() => {
    const clientInfoText = `${appName} ${appVersion} | WebView ${webViewVersion}`;

    function fillClientInfo(root) {
        if (root.nodeType !== Node.ELEMENT_NODE) return;

        if (root.id === 'clientInfo' && root.textContent !== clientInfoText) {
            root.textContent = clientInfoText;
        }
        for (const element of root.querySelectorAll('#clientInfo')) {
            if (element.textContent !== clientInfoText) {
                element.textContent = clientInfoText;
            }
        }
    }

    fillClientInfo(document.body);
    const observer = new MutationObserver((mutations) => {
        for (const mutation of mutations) {
            for (const node of mutation.addedNodes) {
                fillClientInfo(node);
            }
        }
    });
    observer.observe(document.body, { childList: true, subtree: true });
})();

syncRemoteSourcePreference();
window.addEventListener('pageshow', syncRemoteSourcePreference);
window.addEventListener('hashchange', syncRemoteSourcePreference);
document.addEventListener('viewbeforeshow', syncRemoteSourcePreference, true);
document.addEventListener('viewshow', syncRemoteSourcePreference, true);
document.addEventListener('visibilitychange', syncRemoteSourcePreference);
