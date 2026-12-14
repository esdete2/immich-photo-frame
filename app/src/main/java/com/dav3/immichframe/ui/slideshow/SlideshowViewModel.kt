package com.dav3.immichframe.ui.slideshow

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.dav3.immichframe.data.sync.SyncScheduler
import com.dav3.immichframe.domain.model.Asset
import com.dav3.immichframe.domain.model.AssetType
import com.dav3.immichframe.domain.model.ClockPosition
import com.dav3.immichframe.domain.model.WeatherData
import com.dav3.immichframe.domain.repository.ImmichRepository
import com.dav3.immichframe.domain.repository.MediaCacheRepository
import com.dav3.immichframe.domain.repository.SettingsRepository
import com.dav3.immichframe.domain.repository.WeatherRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import retrofit2.HttpException
import timber.log.Timber
import java.io.File
import java.io.InterruptedIOException
import java.net.SocketException
import java.net.UnknownHostException
import javax.inject.Inject

enum class SlideshowError {
    CONNECTION,
    ACCESS_DENIED,
    LOAD_FAILED,
    NO_ALBUMS,
    NO_PHOTOS,
    NO_CACHED_PHOTOS,
}

data class SlideshowUiState(
    val assets: List<Asset> = emptyList(),
    val currentIndex: Int = 0,
    val isLoading: Boolean = false,
    val error: SlideshowError? = null,
    /**
     * Set when the selected album(s) no longer exist on the server. The UI
     * should navigate back to album selection so the user can pick again.
     */
    val albumGone: Boolean = false,
)

@HiltViewModel
class SlideshowViewModel
@Inject
constructor(
    private val immichRepo: ImmichRepository,
    private val cacheRepo: MediaCacheRepository,
    private val settingsRepo: SettingsRepository,
    private val syncScheduler: SyncScheduler,
    private val weatherRepo: WeatherRepository,
) : ViewModel() {
    private val _uiState = MutableStateFlow(SlideshowUiState())
    val uiState: StateFlow<SlideshowUiState> = _uiState

    private val _weather = MutableStateFlow<WeatherData?>(null)
    val weather: StateFlow<WeatherData?> = _weather

    /**
     * Asset ID → local cached file path. Populated in [load] so that
     * [imageUrl] / [videoUrl] can return a `file://` URI for offline display
     * instead of a network URL. Falls back to network for cache misses.
     */
    private val localFilePaths = mutableMapOf<String, String>()

    /**
     * Asset ID → local cached thumbnail path. Populated in [load] so that
     * [thumbnailUrl] can return a `file://` URI for the small JPEG thumbnail
     * (used by adaptive background color extraction) without a DB lookup.
     */
    private val localThumbnailPaths = mutableMapOf<String, String>()

    val settings =
        settingsRepo.slideshowSettings
            .stateIn(
                viewModelScope,
                SharingStarted.WhileSubscribed(5000),
                com.dav3.immichframe.domain.model
                    .SlideshowSettings(),
            )

    val onboardingSteps: StateFlow<Set<String>> =
        settingsRepo.onboardingCompletedSteps
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptySet())

    fun markStepCompleted(stepId: String) {
        viewModelScope.launch { settingsRepo.markOnboardingStepCompleted(stepId) }
    }

    fun skipOnboarding(stepIds: List<String>) {
        viewModelScope.launch {
            stepIds.forEach { settingsRepo.markOnboardingStepCompleted(it) }
        }
    }

    fun load() {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isLoading = true, error = null, albumGone = false)
            val s = settingsRepo.slideshowSettings.first()
            val albumIds = settingsRepo.selectedAlbumIds.first()
            if (albumIds.isEmpty()) {
                _uiState.value = _uiState.value.copy(isLoading = false, error = SlideshowError.NO_ALBUMS)
                return@launch
            }

            val toggledIds = settingsRepo.mediaSelectionToggledIds.first()
            val newItemsShown = settingsRepo.mediaSelectionNewItemsShown.first()

            // First, try to load from cache (offline-capable fast path)
            val cachedAssets = mutableListOf<Asset>()
            for (id in albumIds) {
                cacheRepo.getCachedAssets(id).fold(
                    onSuccess = { assets -> cachedAssets.addAll(assets.map { it.toAsset() }) },
                    onFailure = { /* cache miss is non-fatal */ },
                )
            }

            if (cachedAssets.isNotEmpty()) {
                // Resolve local file paths up front so imageUrl/videoUrl can
                // serve offline `file://` URIs without per-frame DB lookups.
                localFilePaths.clear()
                localFilePaths.putAll(
                    cacheRepo.getAssetFilePaths(cachedAssets.map { it.id }),
                )
                localThumbnailPaths.clear()
                localThumbnailPaths.putAll(
                    cacheRepo.getAssetThumbnailPaths(cachedAssets.map { it.id }),
                )

                // Show cached assets immediately
                val videoCount = cachedAssets.count { it.type == AssetType.VIDEO }
                val imageCount = cachedAssets.count { it.type == AssetType.IMAGE }
                Timber.d("Cache: $imageCount images, $videoCount videos, skipVideos=${s.skipVideos}")
                val filteredAssets = applyMediaSelection(cachedAssets, toggledIds, newItemsShown)
                    .let { if (s.skipVideos) it.filter { it.type == AssetType.IMAGE } else it }
                val ordered = if (s.shuffle) filteredAssets.shuffled() else filteredAssets
                _uiState.value = if (ordered.isNotEmpty()) {
                    SlideshowUiState(assets = ordered, currentIndex = 0, isLoading = false)
                } else {
                    SlideshowUiState(isLoading = false, error = SlideshowError.NO_CACHED_PHOTOS)
                }

                // Kick off background sync via WorkManager (worker handles download + reconcile)
                if (s.autoSync) {
                    syncScheduler.syncNow(albumIds)
                }
            } else {
                // Cold start: no cache yet — fetch metadata from network for immediate display
                val allAssets = mutableListOf<Asset>()
                val errors = mutableSetOf<SlideshowError>()
                var albumGone = false
                for (id in albumIds) {
                    immichRepo.getAlbumAssets(id).fold(
                        onSuccess = { allAssets.addAll(it) },
                        onFailure = {
                            // Immich returns 404 for a deleted album. Treat that
                            // as permanent — we'll bounce back to album selection.
                            if (it is HttpException && it.code() == 404) albumGone = true
                            Timber.w(it, "Could not load slideshow album")
                            errors.add(classifyAlbumLoadError(it))
                        },
                    )
                }

                if (albumGone) {
                    // Album deleted on server — clear selection and signal UI
                    settingsRepo.setSelectedAlbumIds(emptyList())
                    _uiState.value = SlideshowUiState(isLoading = false, albumGone = true)
                    return@launch
                }

                val filteredAssets = applyMediaSelection(allAssets, toggledIds, newItemsShown)
                    .let { if (s.skipVideos) it.filter { it.type == AssetType.IMAGE } else it }
                Timber.d("Network: ${allAssets.count { it.type == AssetType.IMAGE }} images, ${allAssets.count { it.type == AssetType.VIDEO }} videos, skipVideos=${s.skipVideos}")
                val ordered = if (s.shuffle) filteredAssets.shuffled() else filteredAssets

                _uiState.value = when {
                    ordered.isNotEmpty() -> {
                        SlideshowUiState(assets = ordered, currentIndex = 0, isLoading = false)
                    }
                    errors.isNotEmpty() -> {
                        SlideshowUiState(error = errors.singleOrNull() ?: SlideshowError.LOAD_FAILED)
                    }
                    else -> {
                        SlideshowUiState(isLoading = false, error = SlideshowError.NO_PHOTOS)
                    }
                }

                // Populate cache in background (worker downloads files + writes DB)
                if (ordered.isNotEmpty()) {
                    syncScheduler.syncNow(albumIds)
                }
            }
        }
    }

    fun next() {
        val s = _uiState.value
        if (s.assets.isNotEmpty()) {
            _uiState.value = s.copy(currentIndex = (s.currentIndex + 1) % s.assets.size)
        }
    }

    fun previous() {
        val s = _uiState.value
        if (s.assets.isNotEmpty()) {
            _uiState.value = s.copy(currentIndex = (s.currentIndex - 1 + s.assets.size) % s.assets.size)
        }
    }

    fun setClockPosition(pos: ClockPosition) {
        viewModelScope.launch {
            // Read fresh from the repo — the StateFlow may still hold the
            // seeded default if DataStore hasn't emitted yet, and writing
            // `settings.value.copy(...)` from that default would clobber the
            // user's real settings (interval, night mode, ...).
            val current = settingsRepo.slideshowSettings.first()
            settingsRepo.setSlideshowSettings(current.copy(clockPosition = pos))
        }
    }

    /**
     * Fetches current weather from Open-Meteo. Called on slideshow entry and
     * then on a 10-minute interval by [SlideshowScreen]. No-op if weather is
     * disabled or coordinates are unset (0,0).
     */
    fun refreshWeather() {
        viewModelScope.launch {
            val s = settings.value
            if (!s.showWeather) {
                _weather.value = null
                return@launch
            }
            // (0,0) means unset — skip the network call
            if (s.weatherLatitude == 0.0 && s.weatherLongitude == 0.0) return@launch
            val data = weatherRepo.getCurrentWeather(s.weatherLatitude, s.weatherLongitude, s.weatherUnit)
            if (data != null) _weather.value = data
        }
    }

    fun setMuted(value: Boolean) {
        viewModelScope.launch {
            val current = settingsRepo.slideshowSettings.first()
            settingsRepo.setSlideshowSettings(current.copy(muted = value))
        }
    }

    /**
     * Returns a display URL for an image asset. If the asset is cached
     * locally on disk, returns a `file://` URI (works offline). Otherwise
     * returns the network URL (requires server connectivity).
     *
     * GIFs are routed to the `/original` endpoint (via [ImmichRepository.imageUrl])
     * so Coil's GifDecoder receives the raw animated bytes. Other images use
     * the transcoded preview thumbnail.
     */
    fun imageUrl(asset: Asset): String {
        localFilePaths[asset.id]?.let { path ->
            if (File(path).exists()) return "file://$path"
        }
        return immichRepo.imageUrl(asset.id, asset.originalMimeType)
    }

    fun videoUrl(assetId: String): String {
        localFilePaths[assetId]?.let { path ->
            if (File(path).exists()) return "file://$path"
        }
        return immichRepo.videoUrl(assetId)
    }

    /**
     * Small JPEG thumbnail URL — used for adaptive background color
     * extraction. Always prefers the locally cached thumbnail (works for
     * GIFs, videos, and regular images alike — Coil only needs a few pixels
     * to extract a dominant color, so the tiny transcode is perfect).
     */
    fun thumbnailUrl(assetId: String): String {
        localThumbnailPaths[assetId]?.let { path ->
            if (File(path).exists()) return "file://$path"
        }
        return immichRepo.thumbnailUrl(assetId)
    }
}

private fun classifyAlbumLoadError(error: Throwable): SlideshowError = when (error) {
    is UnknownHostException, is SocketException, is InterruptedIOException -> SlideshowError.CONNECTION
    is HttpException -> when (error.code()) {
        401, 403 -> SlideshowError.ACCESS_DENIED
        502, 503, 504 -> SlideshowError.CONNECTION
        else -> SlideshowError.LOAD_FAILED
    }
    else -> SlideshowError.LOAD_FAILED
}

fun com.dav3.immichframe.domain.model.CachedAsset.toAsset(): Asset = Asset(
    id = id,
    type = type,
    lastModified = lastModified,
    originalMimeType = originalMimeType,
    exif = com.dav3.immichframe.domain.model.AssetExif(
        dateTimeOriginal = exifDateTimeOriginal,
        description = exifDescription,
        city = exifCity,
        state = exifState,
        country = exifCountry,
    ),
    tags = tags,
)

/**
 * Computes which assets are visible based on the media-selection state.
 *
 * - [newItemsShown] = true (default): all assets start **shown**. IDs in
 *   [toggledIds] are the ones the user tapped to **hide**.
 * - [newItemsShown] = false: all assets start **hidden**. IDs in
 *   [toggledIds] are the ones the user tapped to **show**.
 *
 * This is used by both the slideshow playback and the media-selection grid
 * so the two views stay consistent.
 */
fun applyMediaSelection(
    assets: List<Asset>,
    toggledIds: Set<String>,
    newItemsShown: Boolean,
): List<Asset> = if (newItemsShown) {
    assets.filter { it.id !in toggledIds }
} else {
    assets.filter { it.id in toggledIds }
}
