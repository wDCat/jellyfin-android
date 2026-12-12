const TICKS_PER_MILLISECOND = 10000;
const PROGRESS_UPDATE_INTERVAL_MS = 5000;
const POSITION_DRIFT_MS = 1000;
const PLAYER_EVENTS = ['playbackstart', 'statechange', 'pause', 'unpause', 'timeupdate'];

function milliseconds(ticks, fallback) {
    return Number.isFinite(ticks) && ticks >= 0 ? Math.round(ticks / TICKS_PER_MILLISECOND) : fallback;
}

export class WebMediaSession {
    constructor(events, playbackManager, serverConnections) {
        this.events = events;
        this.playbackManager = playbackManager;
        this.serverConnections = serverConnections;
        this.report = (event, state) => this.update(event.type, state);
        this.stop = () => this.clear();

        events.on(playbackManager, 'playerchange', () => this.bindPlayer());
        this.bindPlayer();
        window.addEventListener('pagehide', this.stop);
    }

    bindPlayer() {
        const player = this.playbackManager.getCurrentPlayer();
        if (player === this.player) return;

        if (this.player) {
            for (const event of PLAYER_EVENTS) this.events.off(this.player, event, this.report);
            this.events.off(this.player, 'playbackstop', this.stop);
        }
        this.clear();
        this.player = player;
        if (this.player) {
            for (const event of PLAYER_EVENTS) this.events.on(this.player, event, this.report);
            this.events.on(this.player, 'playbackstop', this.stop);
        }
        this.refresh();
    }

    refresh() {
        this.update('statechange');
    }

    clear() {
        if (this.lastReport) {
            this.lastReport = null;
            window.NativeInterface.hideMediaSession();
        }
    }

    update(action, state) {
        if (!window.NativeInterface.isMediaSessionEnabled()) {
            this.lastReport = null;
            return;
        }

        const player = this.player;
        if (!player) return;
        // These local plugins hand off control to an Android player with its own media session.
        if (player.isLocalPlayer && (player.name === 'ExoPlayer' || player.name === 'External Player')) return;

        state = state || this.playbackManager.getPlayerState(player);
        const item = state?.NowPlayingItem;
        const playState = state?.PlayState;
        if (!item?.Id || !playState
            || (item.MediaType === 'Video' && window.NativeInterface.shouldHideVideoMediaControls())) {
            this.clear();
            return;
        }

        const position = milliseconds(playState.PositionTicks, -1);
        const duration = milliseconds(item.RunTimeTicks, 0);
        const canSeek = !!playState.CanSeek && duration > 0;
        const isPaused = !!playState.IsPaused;
        const playbackRate = playState.PlaybackRate || 1;
        const now = performance.now();
        const previous = this.lastReport;
        const itemChanged = previous?.itemId !== item.Id;
        if (action === 'timeupdate' && !itemChanged
            && previous.isPaused === isPaused && previous.playbackRate === playbackRate
            && previous.duration === duration && previous.canSeek === canSeek) {
            const elapsed = now - previous.time;
            const expected = previous.position + (isPaused ? 0 : elapsed * playbackRate);
            if (isPaused && position === previous.position) return;
            if (elapsed < PROGRESS_UPDATE_INTERVAL_MS
                && (position < 0 || Math.abs(position - expected) < POSITION_DRIFT_MS)) return;
        }

        const report = {
            action: itemChanged ? 'playbackstart' : action,
            itemId: item.Id,
            title: item.Name,
            artist: item.SeriesName || item.Artists?.join(', '),
            album: item.Album,
            imageUrl: itemChanged ? this.getArtworkUrl(item) : previous.imageUrl,
            isLocalPlayer: !!player.isLocalPlayer,
            position,
            duration,
            canSeek,
            isPaused,
            playbackRate,
        };
        if (window.NativeInterface.updateMediaSession(JSON.stringify(report))) {
            this.lastReport = { ...report, time: now };
        }
    }

    getArtworkUrl(item) {
        const apiClient = item.ServerId && this.serverConnections?.getApiClient(item.ServerId);
        if (!apiClient) return undefined;

        const itemId = item.PrimaryImageItemId || item.Id;
        const tag = item.ImageTags?.Primary;
        const options = { type: 'Primary', maxHeight: 512 };
        if (tag) return apiClient.getScaledImageUrl(itemId, { ...options, tag });
        if (item.SeriesId && item.SeriesPrimaryImageTag) {
            return apiClient.getScaledImageUrl(item.SeriesId, { ...options, tag: item.SeriesPrimaryImageTag });
        }
        if (item.AlbumId && item.AlbumPrimaryImageTag) {
            return apiClient.getScaledImageUrl(item.AlbumId, { ...options, tag: item.AlbumPrimaryImageTag });
        }
        return undefined;
    }
}
