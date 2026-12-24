package com.wayne.musicdeck

import android.app.PendingIntent
import android.content.Intent
import android.os.Bundle
import com.google.common.util.concurrent.ListenableFuture
import androidx.media3.session.SessionResult
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.ForwardingPlayer
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ShuffleOrder
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.LibraryResult
import com.google.common.util.concurrent.SettableFuture
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import androidx.media3.session.SessionCommand
import androidx.media3.session.CommandButton
import org.koin.android.ext.android.inject
import com.wayne.musicdeck.utils.SettingsManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class MusicService : MediaLibraryService() {

    private val playlistRepository: com.wayne.musicdeck.data.PlaylistRepository by inject()
    private val serviceScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main + kotlinx.coroutines.Job())
    private var favoritesPlaylistId: Long = -1L
    private var mediaSession: MediaLibrarySession? = null
    private var sleepTimerJob: kotlinx.coroutines.Job? = null
    private var gainLoadJob: kotlinx.coroutines.Job? = null
    private var scrobbleJob: kotlinx.coroutines.Job? = null
    private var stopFadeStarted = false
    private var isCurrentSongFavorite = false
    private lateinit var volumeManager: com.wayne.musicdeck.utils.VolumeManager
    private val customMetadataDao: com.wayne.musicdeck.data.CustomMetadataDao by inject()
    private val playCountDao: com.wayne.musicdeck.data.PlayCountDao by inject()
    private val playHistoryDao: com.wayne.musicdeck.data.PlayHistoryDao by inject()
    private val settingsManager: SettingsManager by inject()
    private var shakeDetector: com.wayne.musicdeck.utils.ShakeDetector? = null
    private var playCountJob: kotlinx.coroutines.Job? = null
    private var lastScrobbledMediaId: String? = null
    private var playbackPositionJob: kotlinx.coroutines.Job? = null
    private var stopAtEndOfCurrentSong: Boolean = false
    private var cachedArtBitmap: android.graphics.Bitmap? = null
    private var cachedArtSongPath: String? = null
    private var favoritesObserverJob: kotlinx.coroutines.Job? = null
    private lateinit var primaryExoPlayer: ExoPlayer
    private lateinit var secondaryExoPlayer: ExoPlayer
    private lateinit var playerA: AutoPlayForwardingPlayer
    private lateinit var playerB: AutoPlayForwardingPlayer
    private lateinit var activeDeck: ExoPlayer
    private lateinit var standbyDeck: ExoPlayer
    private lateinit var activeForwardingPlayer: AutoPlayForwardingPlayer
    private lateinit var standbyForwardingPlayer: AutoPlayForwardingPlayer
    private val player: AutoPlayForwardingPlayer
        get() = activeForwardingPlayer
    private var crossfadeJob: kotlinx.coroutines.Job? = null
    private var isCrossfading = false
    private var decksReleased = false
    
    companion object {
        private const val USER_AGENT = "MusicDeck/3.4.0"
        const val ACTION_SET_SLEEP_TIMER = "com.wayne.musicdeck.ACTION_SET_SLEEP_TIMER"
        const val ACTION_SET_SLEEP_TIMER_END_OF_SONG = "com.wayne.musicdeck.ACTION_SET_SLEEP_TIMER_END_OF_SONG"
        const val ACTION_CANCEL_SLEEP_TIMER = "com.wayne.musicdeck.ACTION_CANCEL_SLEEP_TIMER"
        const val EXTRA_TIMER_MINUTES = "extra_timer_minutes"

        const val ACTION_SET_TEMPO_PITCH = "com.wayne.musicdeck.ACTION_SET_TEMPO_PITCH"
        const val EXTRA_TEMPO = "extra_tempo"
        const val EXTRA_PITCH_SEMITONES = "extra_pitch_semitones"

        const val ACTION_SET_AB_LOOP_START = "com.wayne.musicdeck.ACTION_SET_AB_LOOP_START"
        const val ACTION_SET_AB_LOOP_END = "com.wayne.musicdeck.ACTION_SET_AB_LOOP_END"
        const val ACTION_CLEAR_AB_LOOP = "com.wayne.musicdeck.ACTION_CLEAR_AB_LOOP"
        const val EXTRA_AB_LOOP_POS = "extra_ab_loop_pos"

        @Volatile
        var instance: MusicService? = null
            private set
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        
        // Initialize favorites ID and observe changes reactively
        serviceScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val favPlaylist = playlistRepository.getOrCreateFavoritesPlaylist()
            favoritesPlaylistId = favPlaylist.id
            observeFavoritesFlow()
        }

        val nativeAudioProcessor = com.wayne.musicdeck.audio.NativeAudioProcessor(engineId = 0)
        val renderersFactory = object : androidx.media3.exoplayer.DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: android.content.Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean
            ): androidx.media3.exoplayer.audio.AudioSink {
                return androidx.media3.exoplayer.audio.DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioTrackPlaybackParams(false) // Force Sonic WSOLA time-stretch & pitch-shift
                    .setAudioProcessors(arrayOf(nativeAudioProcessor))
                    .build()
            }
        }.apply {
            setExtensionRendererMode(androidx.media3.exoplayer.DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)
            setEnableAudioFloatOutput(true)
        }

        primaryExoPlayer = ExoPlayer.Builder(this, renderersFactory)
            .setAudioAttributes(AudioAttributes.DEFAULT, true)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .setSeekBackIncrementMs(5000)
            .setSeekForwardIncrementMs(10000)
            .build().apply {
                setSeekParameters(androidx.media3.exoplayer.SeekParameters.CLOSEST_SYNC)
                shuffleModeEnabled = settingsManager.isShuffleEnabled
                repeatMode = settingsManager.repeatMode
            }

        // Secondary player for true overlapping DJ crossfades (Deck B)
        val secondaryAudioProcessor = com.wayne.musicdeck.audio.NativeAudioProcessor(engineId = 1)
        val secondaryRenderersFactory = object : androidx.media3.exoplayer.DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: android.content.Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean
            ): androidx.media3.exoplayer.audio.AudioSink {
                return androidx.media3.exoplayer.audio.DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioTrackPlaybackParams(false) // Force Sonic WSOLA time-stretch & pitch-shift
                    .setAudioProcessors(arrayOf(secondaryAudioProcessor))
                    .build()
            }
        }.apply {
            setExtensionRendererMode(androidx.media3.exoplayer.DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)
            setEnableAudioFloatOutput(true)
        }

        secondaryExoPlayer = ExoPlayer.Builder(this, secondaryRenderersFactory)
            // Audio focus is handed to whichever deck is active (see triggerPingPongCrossfade).
            // Two decks with focus handling at the same time would pause each other.
            .setAudioAttributes(AudioAttributes.DEFAULT, false)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build().apply {
                setSeekParameters(androidx.media3.exoplayer.SeekParameters.CLOSEST_SYNC)
                shuffleModeEnabled = settingsManager.isShuffleEnabled
                repeatMode = settingsManager.repeatMode
            }

        activeDeck = primaryExoPlayer
        standbyDeck = secondaryExoPlayer

        // Initialize Audio Effects Manager eagerly. If it fails due to Session 0 hardware restrictions,
        // it will retry dynamically during onIsPlayingChanged.
        AudioEffectManager.initialize(primaryExoPlayer.audioSessionId, this)

        // Restore and apply saved tempo and pitch
        applyTempoAndPitch(settingsManager.playbackTempo, settingsManager.playbackPitchSemitones)

        // Initialize Audiophile USB-DAC Passthrough Subsystem
        com.wayne.musicdeck.audio.UsbDacManager.init(this)
        observeUsbDacState()

        volumeManager = com.wayne.musicdeck.utils.VolumeManager(primaryExoPlayer, serviceScope)

        playerA = AutoPlayForwardingPlayer(primaryExoPlayer)
        playerB = AutoPlayForwardingPlayer(secondaryExoPlayer)
        activeForwardingPlayer = playerA
        standbyForwardingPlayer = playerB

        shakeDetector = com.wayne.musicdeck.utils.ShakeDetector(this) {
            if (settingsManager.isShakeToShuffleEnabled) {
                triggerShakeShuffle(activeForwardingPlayer)
            }
        }

        val intent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )


        val libraryCallback = object : MediaLibrarySession.Callback {
            // Must authorize custom commands for controllers to use them
            override fun onConnect(
                session: MediaSession,
                controller: MediaSession.ControllerInfo
            ): MediaSession.ConnectionResult {
                // Define custom commands that controllers can use
                val shuffleCommand = SessionCommand("SHUFFLE", android.os.Bundle.EMPTY)
                val repeatCommand = SessionCommand("REPEAT", android.os.Bundle.EMPTY)
                
                val defaultResult = super.onConnect(session, controller)
                val sessionCommands = defaultResult.availableSessionCommands.buildUpon()
                    .add(shuffleCommand)
                    .add(repeatCommand)
                    .add(SessionCommand("TOGGLE_FAVORITE", android.os.Bundle.EMPTY))
                    .build()
                
                return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                    .setAvailableSessionCommands(sessionCommands)
                    .build()
            }

            override fun onGetLibraryRoot(
                session: MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                params: LibraryParams?
            ): ListenableFuture<LibraryResult<androidx.media3.common.MediaItem>> {
                val rootItem = buildCategoryItem("root", "MusicDeck", androidx.media3.common.MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                return com.google.common.util.concurrent.Futures.immediateFuture(
                    LibraryResult.ofItem(rootItem, params)
                )
            }

            override fun onGetChildren(
                session: MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                parentId: String,
                page: Int,
                pageSize: Int,
                params: LibraryParams?
            ): ListenableFuture<LibraryResult<com.google.common.collect.ImmutableList<androidx.media3.common.MediaItem>>> {
                when (parentId) {
                    "root" -> {
                        val items = com.google.common.collect.ImmutableList.of(
                            buildCategoryItem("category_tracks", "All Tracks", androidx.media3.common.MediaMetadata.MEDIA_TYPE_FOLDER_MIXED),
                            buildCategoryItem("category_playlists", "Playlists", androidx.media3.common.MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS),
                            buildCategoryItem("category_favorites", "Favorites", androidx.media3.common.MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS),
                            buildCategoryItem("category_recent", "Recently Added", androidx.media3.common.MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                        )
                        return com.google.common.util.concurrent.Futures.immediateFuture(
                            LibraryResult.ofItemList(items, params)
                        )
                    }
                    "category_tracks" -> {
                        val future = SettableFuture.create<LibraryResult<com.google.common.collect.ImmutableList<androidx.media3.common.MediaItem>>>()
                        serviceScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                            try {
                                val tracks = getAllSongsMediaItems()
                                future.set(LibraryResult.ofItemList(tracks, params))
                            } catch (e: Exception) {
                                android.util.Log.e("MusicService", "Error loading tracks for Auto", e)
                                future.set(LibraryResult.ofError(LibraryResult.RESULT_ERROR_UNKNOWN))
                            }
                        }
                        return future
                    }
                    "category_playlists" -> {
                        val future = SettableFuture.create<LibraryResult<com.google.common.collect.ImmutableList<androidx.media3.common.MediaItem>>>()
                        serviceScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                            try {
                                val playlists = playlistRepository.getAllPlaylists()
                                val items = playlists.map { pl ->
                                    androidx.media3.common.MediaItem.Builder()
                                        .setMediaId("playlist_${pl.id}")
                                        .setMediaMetadata(
                                            androidx.media3.common.MediaMetadata.Builder()
                                                .setTitle(pl.name)
                                                .setIsBrowsable(true)
                                                .setIsPlayable(false)
                                                .setMediaType(androidx.media3.common.MediaMetadata.MEDIA_TYPE_PLAYLIST)
                                                .build()
                                        )
                                        .build()
                                }
                                future.set(LibraryResult.ofItemList(items, params))
                            } catch (e: Exception) {
                                android.util.Log.e("MusicService", "Error loading playlists for Auto", e)
                                future.set(LibraryResult.ofError(LibraryResult.RESULT_ERROR_UNKNOWN))
                            }
                        }
                        return future
                    }
                    "category_favorites" -> {
                        val future = SettableFuture.create<LibraryResult<com.google.common.collect.ImmutableList<androidx.media3.common.MediaItem>>>()
                        serviceScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                            try {
                                val favTracks = getSongsForPlaylistMediaItems(favoritesPlaylistId)
                                future.set(LibraryResult.ofItemList(favTracks, params))
                            } catch (e: Exception) {
                                android.util.Log.e("MusicService", "Error loading favorites for Auto", e)
                                future.set(LibraryResult.ofError(LibraryResult.RESULT_ERROR_UNKNOWN))
                            }
                        }
                        return future
                    }
                    "category_recent" -> {
                        val future = SettableFuture.create<LibraryResult<com.google.common.collect.ImmutableList<androidx.media3.common.MediaItem>>>()
                        serviceScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                            try {
                                val recentTracks = getRecentSongsMediaItems(50)
                                future.set(LibraryResult.ofItemList(recentTracks, params))
                            } catch (e: Exception) {
                                android.util.Log.e("MusicService", "Error loading recent songs for Auto", e)
                                future.set(LibraryResult.ofError(LibraryResult.RESULT_ERROR_UNKNOWN))
                            }
                        }
                        return future
                    }
                    else -> {
                        if (parentId.startsWith("playlist_")) {
                            val playlistId = parentId.removePrefix("playlist_").toLongOrNull() ?: -1L
                            val future = SettableFuture.create<LibraryResult<com.google.common.collect.ImmutableList<androidx.media3.common.MediaItem>>>()
                            serviceScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                                try {
                                    val plTracks = getSongsForPlaylistMediaItems(playlistId)
                                    future.set(LibraryResult.ofItemList(plTracks, params))
                                } catch (e: Exception) {
                                    android.util.Log.e("MusicService", "Error loading playlist items for Auto", e)
                                    future.set(LibraryResult.ofError(LibraryResult.RESULT_ERROR_UNKNOWN))
                                }
                            }
                            return future
                        }
                        return com.google.common.util.concurrent.Futures.immediateFuture(
                            LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE)
                        )
                    }
                }
            }

            override fun onGetItem(
                session: MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                mediaId: String
            ): ListenableFuture<LibraryResult<androidx.media3.common.MediaItem>> {
                when (mediaId) {
                    "root" -> {
                        val item = buildCategoryItem("root", "MusicDeck", androidx.media3.common.MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                        return com.google.common.util.concurrent.Futures.immediateFuture(LibraryResult.ofItem(item, null))
                    }
                    "category_tracks" -> {
                        val item = buildCategoryItem("category_tracks", "All Tracks", androidx.media3.common.MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                        return com.google.common.util.concurrent.Futures.immediateFuture(LibraryResult.ofItem(item, null))
                    }
                    "category_playlists" -> {
                        val item = buildCategoryItem("category_playlists", "Playlists", androidx.media3.common.MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS)
                        return com.google.common.util.concurrent.Futures.immediateFuture(LibraryResult.ofItem(item, null))
                    }
                    "category_favorites" -> {
                        val item = buildCategoryItem("category_favorites", "Favorites", androidx.media3.common.MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS)
                        return com.google.common.util.concurrent.Futures.immediateFuture(LibraryResult.ofItem(item, null))
                    }
                    "category_recent" -> {
                        val item = buildCategoryItem("category_recent", "Recently Added", androidx.media3.common.MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                        return com.google.common.util.concurrent.Futures.immediateFuture(LibraryResult.ofItem(item, null))
                    }
                    else -> {
                        if (mediaId.startsWith("playlist_")) {
                            val playlistId = mediaId.removePrefix("playlist_").toLongOrNull() ?: -1L
                            val future = SettableFuture.create<LibraryResult<androidx.media3.common.MediaItem>>()
                            serviceScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                                val pl = playlistRepository.getAllPlaylists().find { it.id == playlistId }
                                if (pl != null) {
                                    val item = androidx.media3.common.MediaItem.Builder()
                                        .setMediaId(mediaId)
                                        .setMediaMetadata(
                                            androidx.media3.common.MediaMetadata.Builder()
                                                .setTitle(pl.name)
                                                .setIsBrowsable(true)
                                                .setIsPlayable(false)
                                                .setMediaType(androidx.media3.common.MediaMetadata.MEDIA_TYPE_PLAYLIST)
                                                .build()
                                        )
                                        .build()
                                    future.set(LibraryResult.ofItem(item, null))
                                } else {
                                    future.set(LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE))
                                }
                            }
                            return future
                        } else {
                            val songItem = getSongByMediaId(mediaId)
                            return if (songItem != null) {
                                com.google.common.util.concurrent.Futures.immediateFuture(LibraryResult.ofItem(songItem, null))
                            } else {
                                com.google.common.util.concurrent.Futures.immediateFuture(LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE))
                            }
                        }
                    }
                }
            }

            override fun onSearch(
                session: MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                query: String,
                params: LibraryParams?
            ): ListenableFuture<LibraryResult<Void>> {
                val matched = searchSongsFromMediaStore(query)
                session.notifySearchResultChanged(browser, query, matched.size, params)
                return com.google.common.util.concurrent.Futures.immediateFuture(LibraryResult.ofVoid(params))
            }

            override fun onGetSearchResult(
                session: MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                query: String,
                page: Int,
                pageSize: Int,
                params: LibraryParams?
            ): ListenableFuture<LibraryResult<com.google.common.collect.ImmutableList<androidx.media3.common.MediaItem>>> {
                val matched = searchSongsFromMediaStore(query)
                return com.google.common.util.concurrent.Futures.immediateFuture(LibraryResult.ofItemList(matched, params))
            }
            
            override fun onCustomCommand(
                session: MediaSession,
                controller: MediaSession.ControllerInfo,
                customCommand: SessionCommand,
                args: android.os.Bundle
            ): com.google.common.util.concurrent.ListenableFuture<SessionResult> {
                android.util.Log.d("MusicService", "onCustomCommand received: ${customCommand.customAction}")
                when (customCommand.customAction) {
                    "TOGGLE_FAVORITE" -> {
                        val currentPath = player.currentMediaItem?.mediaId
                        val currentId = player.currentMediaItem?.requestMetadata?.extras?.getLong("songId") ?: -1L
                        if (currentPath != null && favoritesPlaylistId != -1L) {
                            serviceScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                                val isFav = playlistRepository.isSongInPlaylist(favoritesPlaylistId, currentPath)
                                if (isFav) {
                                    playlistRepository.removeSongFromPlaylist(favoritesPlaylistId, currentPath)
                                } else {
                                    playlistRepository.addSongToPlaylist(favoritesPlaylistId, currentId, currentPath)
                                }
                                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                                    updateFavoriteState(!isFav)
                                }
                            }
                        }
                        return com.google.common.util.concurrent.Futures.immediateFuture(
                            SessionResult(SessionResult.RESULT_SUCCESS)
                        )
                    }
                    "SHUFFLE" -> {
                        android.util.Log.d("MusicService", "Toggling shuffle")
                        player.shuffleModeEnabled = !player.shuffleModeEnabled
                        return com.google.common.util.concurrent.Futures.immediateFuture(
                            SessionResult(SessionResult.RESULT_SUCCESS)
                        )
                    }
                    "REPEAT" -> {
                        android.util.Log.d("MusicService", "Cycling playback mode via notification")
                        when {
                            // Off -> Single Loop
                            player.repeatMode == Player.REPEAT_MODE_OFF && !player.shuffleModeEnabled -> {
                                player.repeatMode = Player.REPEAT_MODE_ONE
                                player.shuffleModeEnabled = false
                            }
                            // Single Loop -> Shuffle
                            player.repeatMode == Player.REPEAT_MODE_ONE -> {
                                player.repeatMode = Player.REPEAT_MODE_ALL
                                player.shuffleModeEnabled = true
                            }
                            // Shuffle -> Playlist Loop
                            player.shuffleModeEnabled -> {
                                player.repeatMode = Player.REPEAT_MODE_ALL
                                player.shuffleModeEnabled = false
                            }
                            // Playlist Loop -> Off
                            else -> {
                                player.repeatMode = Player.REPEAT_MODE_OFF
                                player.shuffleModeEnabled = false
                            }
                        }
                        updateMediaSessionLayout(activeForwardingPlayer)
                        return com.google.common.util.concurrent.Futures.immediateFuture(
                            SessionResult(SessionResult.RESULT_SUCCESS)
                        )
                    }
                }
                return super.onCustomCommand(session, controller, customCommand, args)
            }

            private var mediaButtonPressCount = 0
            private val mediaButtonPressTimeout = 500L
            private var mediaButtonPressJob: kotlinx.coroutines.Job? = null
            private var lastSkipKeyCode = 0
            private var lastSkipTimestamp = 0L

            override fun onMediaButtonEvent(
                session: MediaSession,
                controllerInfo: MediaSession.ControllerInfo,
                intent: Intent
            ): Boolean {
                val ke = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, android.view.KeyEvent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra<android.view.KeyEvent>(Intent.EXTRA_KEY_EVENT)
                }
                if (ke != null && ke.action == android.view.KeyEvent.ACTION_DOWN) {
                    when (ke.keyCode) {
                        android.view.KeyEvent.KEYCODE_HEADSETHOOK,
                        android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                            mediaButtonPressCount++
                            mediaButtonPressJob?.cancel()
                            mediaButtonPressJob = serviceScope.launch {
                                kotlinx.coroutines.delay(mediaButtonPressTimeout)
                                when {
                                    mediaButtonPressCount == 1 -> {
                                        if (player.isPlaying) player.pause() else player.play()
                                    }
                                    mediaButtonPressCount == 2 -> {
                                        player.seekToNextMediaItem()
                                    }
                                    mediaButtonPressCount == 3 -> {
                                        player.seekToPreviousMediaItem()
                                    }
                                    mediaButtonPressCount >= 4 -> {
                                        if (settingsManager.isEarbudComboShuffleEnabled) {
                                            triggerShakeShuffle(player)
                                        }
                                    }
                                }
                                mediaButtonPressCount = 0
                            }
                            return true
                        }
                        android.view.KeyEvent.KEYCODE_MEDIA_NEXT -> {
                            if (settingsManager.isEarbudComboShuffleEnabled) {
                                val now = System.currentTimeMillis()
                                val timeDiff = now - lastSkipTimestamp
                                if ((lastSkipKeyCode == android.view.KeyEvent.KEYCODE_MEDIA_NEXT && timeDiff <= 1000L) ||
                                    (lastSkipKeyCode == android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS && timeDiff <= 1200L)) {
                                    lastSkipKeyCode = 0
                                    triggerShakeShuffle(player)
                                    return true
                                }
                                lastSkipKeyCode = android.view.KeyEvent.KEYCODE_MEDIA_NEXT
                                lastSkipTimestamp = now
                            }
                        }
                        android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                            if (settingsManager.isEarbudComboShuffleEnabled) {
                                val now = System.currentTimeMillis()
                                val timeDiff = now - lastSkipTimestamp
                                if (lastSkipKeyCode == android.view.KeyEvent.KEYCODE_MEDIA_NEXT && timeDiff <= 1200L) {
                                    lastSkipKeyCode = 0
                                    triggerShakeShuffle(player)
                                    return true
                                }
                                lastSkipKeyCode = android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS
                                lastSkipTimestamp = now
                            }
                        }
                    }
                }
                return super.onMediaButtonEvent(session, controllerInfo, intent)
            }
            
            override fun onPostConnect(
                session: MediaSession,
                controller: MediaSession.ControllerInfo
            ) {
                // Send custom layout with shuffle/repeat buttons to all controllers
                val shuffleButton = CommandButton.Builder()
                    .setDisplayName("Shuffle")
                    .setIconResId(R.drawable.ic_notif_shuffle_off)
                    .setSessionCommand(SessionCommand("SHUFFLE", android.os.Bundle.EMPTY))
                    .setEnabled(true)
                    .build()
                
                val repeatButton = CommandButton.Builder()
                    .setDisplayName("Repeat")
                    .setIconResId(R.drawable.ic_notif_repeat_off)
                    .setSessionCommand(SessionCommand("REPEAT", android.os.Bundle.EMPTY))
                    .setEnabled(true)
                    .build()
                
                session.setCustomLayout(listOf(shuffleButton, repeatButton))
            }
            
            // === GOOGLE ASSISTANT & ANDROID AUTO VOICE SEARCH HANDLER ===
            // "Hey Google, play I Feel It Coming by The Weeknd"
            override fun onAddMediaItems(
                mediaSession: MediaSession,
                controller: MediaSession.ControllerInfo,
                mediaItems: MutableList<androidx.media3.common.MediaItem>
            ): ListenableFuture<MutableList<androidx.media3.common.MediaItem>> {
                val resolvedItems = mutableListOf<androidx.media3.common.MediaItem>()
                
                for (requestItem in mediaItems) {
                    val searchQuery = requestItem.requestMetadata.searchQuery
                    val mediaUri = requestItem.requestMetadata.mediaUri
                    val mediaId = requestItem.mediaId
                    
                    if (!searchQuery.isNullOrBlank()) {
                        // Voice search: "Play I Feel It Coming by The Weeknd"
                        android.util.Log.d("MusicService", "Google Assistant search: '$searchQuery'")
                        val matchedSongs = searchSongsFromMediaStore(searchQuery)
                        
                        if (matchedSongs.isNotEmpty()) {
                            resolvedItems.addAll(matchedSongs)
                        } else {
                            // No exact match, play all music shuffled as fallback
                            android.util.Log.d("MusicService", "No match for '$searchQuery', playing all songs")
                            resolvedItems.addAll(getAllSongsFromMediaStore())
                        }
                    } else if (mediaUri != null || requestItem.localConfiguration?.uri != null) {
                        resolvedItems.add(requestItem)
                    } else if (mediaId.isNotEmpty()) {
                        val resolved = getSongByMediaId(mediaId)
                        if (resolved != null) {
                            resolvedItems.add(resolved)
                        } else {
                            resolvedItems.add(requestItem)
                        }
                    } else {
                        // Generic "play music" command: play all songs shuffled
                        android.util.Log.d("MusicService", "Generic play command, playing all songs")
                        resolvedItems.addAll(getAllSongsFromMediaStore())
                    }
                }
                
                return com.google.common.util.concurrent.Futures.immediateFuture(resolvedItems)
            }
        }

        mediaSession = MediaLibrarySession.Builder(this, activeForwardingPlayer, libraryCallback)
            .setSessionActivity(pendingIntent)
            .setExtras(android.os.Bundle().apply {
                putInt("AUDIO_SESSION_ID", primaryExoPlayer.audioSessionId)
            })
            .build()
            
        val playerListener = object : Player.Listener {
            private var suppressFadeIn = false

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int
            ) {
                if (!isCrossfading && (reason == Player.DISCONTINUITY_REASON_SEEK || reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT)) {
                    cancelCrossfade()
                    suppressFadeIn = true
                    volumeManager.resetVolume()
                    MasterDeckWidgetProvider.updateProgressOnly(
                        this@MusicService,
                        newPosition.positionMs.coerceAtLeast(0L),
                        activeDeck.duration.coerceAtLeast(0L)
                    )
                }
            }

            override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
                settingsManager.isShuffleEnabled = shuffleModeEnabled
                updateMediaSessionLayout(activeForwardingPlayer)
            }
            override fun onRepeatModeChanged(repeatMode: Int) {
                settingsManager.repeatMode = repeatMode
                updateMediaSessionLayout(activeForwardingPlayer)
            }
            override fun onAudioSessionIdChanged(audioSessionId: Int) {
                super.onAudioSessionIdChanged(audioSessionId)
                // This is the absolute golden moment to initialize the Equalizer.
                // Before this triggers, the sessionId is 0 and fails on many devices.
                if (audioSessionId != 0) {
                    android.util.Log.d("MusicService", "Audio Session ID generated: $audioSessionId. Initializing EQ...")
                    AudioEffectManager.initialize(audioSessionId, this@MusicService)
                }
            }
            override fun onMediaItemTransition(mediaItem: androidx.media3.common.MediaItem?, reason: Int) {
                if (stopAtEndOfCurrentSong && reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
                    stopAtEndOfCurrentSong = false
                    stopFadeStarted = false
                    activeDeck.pause()
                    volumeManager.resetVolume()
                    cancelSleepTimer()
                }

                // The ping-pong crossfade drives both decks itself. Also ignore
                // transitions from the standby deck, which is not the playing one.
                if (isCrossfading) return
                if (mediaItem == null || activeDeck.currentMediaItem?.mediaId != mediaItem.mediaId) return

                suppressFadeIn = true
                volumeManager.resetVolume()
                clearAbLoop()
                updateWidget(activeDeck)
                applyTrackLoudness(mediaItem)
                startPlayCountHeartbeat(mediaItem)
                startScrobbleHeartbeat(mediaItem)
                emitScrobbleBroadcast(mediaItem, state = 0) // START

                // Track recently played for Smart Anti-Repeat Shuffle & persist active queue
                mediaItem?.mediaId?.let { path ->
                    settingsManager.recordSongPlayed(path)
                    saveCurrentQueueState()
                }

            }
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                updateWidget(activeDeck)
                if (isPlaying) {
                    if (settingsManager.isShakeToShuffleEnabled) {
                        shakeDetector?.start()
                    }
                    if (!isCrossfading) {
                        volumeManager.resetVolume()
                    }
                    if (stopAtEndOfCurrentSong) stopFadeStarted = false
                    suppressFadeIn = false

                    startPlayCountHeartbeat(activeDeck.currentMediaItem)
                    startPlaybackPositionHeartbeat()
                    emitScrobbleBroadcast(activeDeck.currentMediaItem, state = 1) // RESUME

                    // Aggressive EQ Init Retry: If it failed early (session 0), try again now
                    // that the audio engine is actively pumping output.
                    if (!AudioEffectManager.isInitialized()) {
                        val currentSession = activeDeck.audioSessionId
                        if (currentSession != 0) {
                            android.util.Log.d("MusicService", "Aggressive EQ Retry on playing start")
                            AudioEffectManager.initialize(currentSession, this@MusicService)
                        }
                    }
                } else {
                    if (!isCrossfading) {
                        shakeDetector?.stop()
                        playCountJob?.cancel()
                        playbackPositionJob?.cancel()
                        saveFinalPosition(activeDeck)
                        emitScrobbleBroadcast(activeDeck.currentMediaItem, state = 2) // PAUSE
                    }
                }
            }

            override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
                for (group in tracks.groups) {
                    if (group.type == C.TRACK_TYPE_AUDIO && group.isSelected) {
                        val format = group.getTrackFormat(0)
                        val sampleRate = format.sampleRate
                        val pcmEncoding = format.pcmEncoding
                        val bitDepth = when (pcmEncoding) {
                            C.ENCODING_PCM_16BIT -> 16
                            C.ENCODING_PCM_24BIT -> 24
                            C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT -> 32
                            else -> 16
                        }
                        val mime = format.sampleMimeType ?: "audio/raw"
                        val formatName = when {
                            mime.contains("flac", ignoreCase = true) -> "FLAC"
                            mime.contains("wav", ignoreCase = true) -> "WAV"
                            mime.contains("alac", ignoreCase = true) -> "ALAC"
                            mime.contains("mp4a", ignoreCase = true) || mime.contains("aac", ignoreCase = true) -> "AAC"
                            mime.contains("mpeg", ignoreCase = true) -> "MP3"
                            mime.contains("ogg", ignoreCase = true) || mime.contains("vorbis", ignoreCase = true) -> "OGG"
                            else -> "PCM"
                        }
                        com.wayne.musicdeck.audio.UsbDacManager.updateTrackTelemetry(sampleRate, bitDepth, formatName)
                        break
                    }
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) {
                    if (isCrossfading && standbyDeck.playbackState == Player.STATE_ENDED) {
                        standbyDeck.volume = 0f
                        standbyDeck.pause()
                    }
                    if (settingsManager.isSunsetTransitionEnabled && !isCrossfading) {
                        volumeManager.resetVolume()
                    }
                }
            }
        }

        playerA.addListener(playerListener)
        playerB.addListener(playerListener)

        updateMediaSessionLayout(activeForwardingPlayer)
        primaryExoPlayer.setHandleAudioBecomingNoisy(true)
        secondaryExoPlayer.setHandleAudioBecomingNoisy(true)
        
        val notificationProvider = CustomNotificationProvider(this)
        setMediaNotificationProvider(notificationProvider)
    }

    /**
     * Center-crops non-square artwork (e.g. 16:9 YouTube video thumbnails) to a pure 1:1 square.
     * Prevents black pillarbox bars in Android System Media Controls and notification player cards.
     */
    private fun cropToSquare(bitmap: android.graphics.Bitmap): android.graphics.Bitmap {
        return try {
            val width = bitmap.width
            val height = bitmap.height
            if (width == height) return bitmap
            val size = Math.min(width, height)
            val x = (width - size) / 2
            val y = (height - size) / 2
            android.graphics.Bitmap.createBitmap(bitmap, x, y, size, size)
        } catch (e: Exception) {
            bitmap
        }
    }

    private inner class CustomNotificationProvider(context: android.content.Context) : 
        androidx.media3.session.DefaultMediaNotificationProvider(context) {
            
        override fun getMediaButtons(
            session: MediaSession,
            playerCommands: androidx.media3.common.Player.Commands,
            customLayout: com.google.common.collect.ImmutableList<CommandButton>,
            showPauseButton: Boolean
        ): com.google.common.collect.ImmutableList<CommandButton> {
            val builder = com.google.common.collect.ImmutableList.builder<CommandButton>()
            val player = session.player
            
            // 1. Favorite Button (Replaces Shuffle)
            val favIcon = if (isCurrentSongFavorite) R.drawable.ic_favorite_red else R.drawable.ic_favorite_border
            val favBtn = CommandButton.Builder()
                .setDisplayName(if (isCurrentSongFavorite) "Unfavorite" else "Favorite")
                .setIconResId(favIcon)
                .setSessionCommand(SessionCommand("TOGGLE_FAVORITE", android.os.Bundle.EMPTY))
                .setEnabled(true)
                .build()
            builder.add(favBtn)

            // 2. Previous
            val prevBtn = CommandButton.Builder()
                .setDisplayName("Previous")
                .setIconResId(R.drawable.ic_widget_prev)
                .setPlayerCommand(Player.COMMAND_SEEK_TO_PREVIOUS)
                .setEnabled(playerCommands.contains(Player.COMMAND_SEEK_TO_PREVIOUS))
                .build()
            builder.add(prevBtn)

            // 3. Play/Pause
            val playIcon = if (showPauseButton) R.drawable.ic_widget_pause else R.drawable.ic_widget_play
            val playBtn = CommandButton.Builder()
                .setDisplayName(if (showPauseButton) "Pause" else "Play")
                .setIconResId(playIcon)
                .setPlayerCommand(Player.COMMAND_PLAY_PAUSE)
                .setEnabled(playerCommands.contains(Player.COMMAND_PLAY_PAUSE))
                .build()
            builder.add(playBtn)

            // 4. Next
            val nextBtn = CommandButton.Builder()
                .setDisplayName("Next")
                .setIconResId(R.drawable.ic_widget_next)
                .setPlayerCommand(Player.COMMAND_SEEK_TO_NEXT)
                .setEnabled(playerCommands.contains(Player.COMMAND_SEEK_TO_NEXT))
                .build()
            builder.add(nextBtn)

            // 5. Playback Mode (Single Loop, Shuffle, Playlist Loop, Repeat Off)
            val isShuffle = player.shuffleModeEnabled
            val repeatMode = player.repeatMode
            val modeIcon = when {
                repeatMode == Player.REPEAT_MODE_ONE -> R.drawable.ic_notif_repeat_one
                isShuffle -> R.drawable.ic_notif_shuffle_on
                repeatMode == Player.REPEAT_MODE_ALL -> R.drawable.ic_notif_repeat_all
                else -> R.drawable.ic_notif_repeat_off
            }
            val modeDisplayName = when {
                repeatMode == Player.REPEAT_MODE_ONE -> "Single Loop"
                isShuffle -> "Shuffle"
                repeatMode == Player.REPEAT_MODE_ALL -> "Playlist Loop"
                else -> "Repeat: Off"
            }
            val repeatBtn = CommandButton.Builder()
                .setDisplayName(modeDisplayName)
                .setIconResId(modeIcon)
                .setSessionCommand(SessionCommand("REPEAT", android.os.Bundle.EMPTY))
                .setEnabled(true)
                .build()
            builder.add(repeatBtn)
            
            return builder.build()
        }
    }
    
    /** Loads ReplayGain / R128 tags or a cached track loudness scan for Sound Check. */
    private fun applyTrackLoudness(mediaItem: androidx.media3.common.MediaItem?) {
        gainLoadJob?.cancel()
        // Do not decode or scan tracks when Sound Check is off.
        if (!settingsManager.isSoundCheckEnabled) {
            com.wayne.musicdeck.audio.NativeAudioEngine.setReplayGain(1.0f, false)
            return
        }
        val path = mediaItem?.mediaId ?: return
        gainLoadJob = serviceScope.launch {
            val gainDb = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                try {
                    com.wayne.musicdeck.audio.LoudnessNormalizer.resolveGainDb(path)
                } catch (_: Exception) {
                    null
                }
            }
            if (!isActive) return@launch
            if (gainDb != null) {
                val linear = Math.pow(10.0, gainDb.toDouble() / 20.0).toFloat()
                com.wayne.musicdeck.audio.NativeAudioEngine.setReplayGain(linear, true)
            } else {
                com.wayne.musicdeck.audio.NativeAudioEngine.setReplayGain(1.0f, false)
            }
        }
    }

    /** Sends playing-now, then scrobbles at half the track (or 4 minutes), max once per track. */
    private fun startScrobbleHeartbeat(mediaItem: androidx.media3.common.MediaItem?) {
        scrobbleJob?.cancel()
        val item = mediaItem ?: return
        val title = item.mediaMetadata.title?.toString()?.takeIf { it.isNotBlank() } ?: return
        val artist = item.mediaMetadata.artist?.toString().orEmpty()
        val album = item.mediaMetadata.albumTitle?.toString().orEmpty()
        val settings = SettingsManager(applicationContext)
        if (!com.wayne.musicdeck.utils.ScrobbleManager.isListenBrainzReady(settings) &&
            !com.wayne.musicdeck.utils.ScrobbleManager.isLastFmReady(settings)) return

        val startedAtSec = System.currentTimeMillis() / 1000L
        val base = com.wayne.musicdeck.utils.ScrobbleManager.Track(title, artist, album, 0, startedAtSec)
        serviceScope.launch {
            com.wayne.musicdeck.utils.ScrobbleManager.playingNow(applicationContext, base)
        }
        scrobbleJob = serviceScope.launch {
            while (isActive) {
                kotlinx.coroutines.delay(5000)
                val deck = activeDeck
                if (!deck.isPlaying) continue
                val durMs = deck.duration
                if (durMs <= 0L) continue
                if (durMs < 30000L) return@launch
                // Position only moves while audio plays, so pauses do not count as listening.
                val posMs = deck.currentPosition
                if (posMs >= 240000L || posMs >= durMs / 2) {
                    val track = base.copy(durationSec = (durMs / 1000L).toInt())
                    com.wayne.musicdeck.utils.ScrobbleManager.scrobble(applicationContext, track)
                    return@launch
                }
            }
        }
    }

    private fun emitScrobbleBroadcast(mediaItem: androidx.media3.common.MediaItem?, state: Int) {
        val item = mediaItem ?: return
        val meta = item.mediaMetadata
        val title = meta.title?.toString()?.takeIf { it.isNotBlank() } ?: return
        val artist = meta.artist?.toString().orEmpty()
        val album = meta.albumTitle?.toString().orEmpty()
        val durationSec = (activeDeck.duration / 1000L).toInt().coerceAtLeast(0)

        // Avoid sending duplicate START broadcasts for the same track
        val effectiveState = if (state == 0 && item.mediaId == lastScrobbledMediaId) 1 else state
        if (effectiveState == 0) {
            lastScrobbledMediaId = item.mediaId
        }

        try {
            val intent = Intent("com.adam.aslfms.notify.playstatechanged").apply {
                putExtra("state", effectiveState) // 0=START, 1=RESUME, 2=PAUSE, 3=COMPLETE
                putExtra("app-name", "MusicDeck")
                putExtra("app-package", packageName)
                putExtra("artist", artist)
                putExtra("album", album)
                putExtra("track", title)
                putExtra("duration", durationSec)
                putExtra("source", "P")
            }
            sendBroadcast(intent)
        } catch (_: Exception) {
            // Non-fatal: no scrobbler installed or broadcast blocked
        }
    }

    private fun startPlayCountHeartbeat(mediaItem: androidx.media3.common.MediaItem?) {
        playCountJob?.cancel()
        val filePath = mediaItem?.mediaId ?: return
        val songId = mediaItem.requestMetadata.extras?.getLong("songId") ?: -1L
        
        playCountJob = serviceScope.launch {
            // Wait for 30 seconds of continuous play
            kotlinx.coroutines.delay(30000)
            
            // If still active after 30s, count it!
            playCountDao.ensureExists(filePath, songId)
            playCountDao.incrementPlayCount(filePath)
            
            if (settingsManager.isInsightsEnabled) {
                playHistoryDao.insertPlay(com.wayne.musicdeck.data.PlayHistoryEntry(songId = songId, songPath = filePath))
            }
            android.util.Log.d("MusicService", "Play counted for path: $filePath (30s heartbeat reached)")
        }
    }

    private fun startPlaybackPositionHeartbeat() {
        playbackPositionJob?.cancel()
        playbackPositionJob = serviceScope.launch {
            var saveCounter = 0
            while (isActive) {
                kotlinx.coroutines.delay(100)
                val currentDeck = activeDeck
                
                // A-B Repeat Loop Boundary Check
                val currentLoop = _abLoopState.value
                if (currentLoop.isLooping && currentLoop.startMs >= 0L && currentLoop.endMs > currentLoop.startMs) {
                    val pos = currentDeck.currentPosition
                    if (pos >= currentLoop.endMs) {
                        currentDeck.seekTo(currentLoop.startMs)
                    }
                }

                saveCounter++
                if (saveCounter >= 10) {
                    saveCounter = 0
                    saveFinalPosition(currentDeck)
                    if (currentDeck.isPlaying) {
                        MasterDeckWidgetProvider.updateProgressOnly(
                            this@MusicService,
                            currentDeck.currentPosition.coerceAtLeast(0L),
                            currentDeck.duration.coerceAtLeast(0L)
                        )
                    }
                }
                
                // Sleep timer "Stop After Current Song": gentle 3 second fade at the track end
                if (stopAtEndOfCurrentSong && currentDeck.isPlaying && !stopFadeStarted) {
                    val dur = currentDeck.duration
                    val pos = currentDeck.currentPosition
                    if (dur > 0L) {
                        val remaining = dur - pos
                        if (remaining in 1L..3000L) {
                            stopFadeStarted = true
                            volumeManager.fadeOut(remaining) {
                                if (stopAtEndOfCurrentSong) {
                                    stopAtEndOfCurrentSong = false
                                    stopFadeStarted = false
                                    activeDeck.pause()
                                    volumeManager.resetVolume()
                                    mediaSession?.setSessionExtras(android.os.Bundle())
                                }
                            }
                        }
                    }
                }

                if (settingsManager.isCrossfadeEnabled && !stopAtEndOfCurrentSong && currentDeck.isPlaying && !isCrossfading) {
                    val dur = currentDeck.duration
                    val pos = currentDeck.currentPosition
                    val xfadeDurationMs = settingsManager.crossfadeDurationSeconds * 1000L

                    if (dur > 0 && xfadeDurationMs > 0 && dur > xfadeDurationMs + 2000L) {
                        val timeRemaining = dur - pos
                        if (timeRemaining <= xfadeDurationMs && timeRemaining > 0) {
                            val nextIndex = currentDeck.nextMediaItemIndex
                            if (nextIndex != C.INDEX_UNSET && nextIndex < currentDeck.mediaItemCount) {
                                triggerPingPongCrossfade(xfadeDurationMs, nextIndex)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun triggerPingPongCrossfade(xfadeDurationMs: Long, nextIndex: Int) {
        if (isCrossfading) return
        isCrossfading = true
        
        val incomingDeck = standbyDeck
        val outgoingDeck = activeDeck
        val outgoingPath = outgoingDeck.currentMediaItem?.mediaId
        
        // Prevent outgoing deck from auto-advancing to the incoming track when it finishes
        outgoingDeck.pauseAtEndOfMediaItems = true
        
        crossfadeJob?.cancel()
        crossfadeJob = serviceScope.launch {
            try {
                // 1. Prepare standbyDeck on incoming track at 0:00, silent
                incomingDeck.volume = 0f
                incomingDeck.playbackParameters = activeDeck.playbackParameters
                incomingDeck.seekTo(nextIndex, 0L)
                incomingDeck.prepare()
                incomingDeck.play()

                // Wait until incoming deck is ready
                var waitCount = 0
                while (isActive && incomingDeck.playbackState == Player.STATE_BUFFERING && waitCount < 50) {
                    kotlinx.coroutines.delay(20)
                    waitCount++
                }

                // 2. Perform Ping-Pong swap so mediaSession, notification, and UI point to incoming song
                val oldActive = activeDeck
                val oldStandby = standbyDeck
                val oldActiveForwarding = activeForwardingPlayer
                val oldStandbyForwarding = standbyForwardingPlayer

                activeDeck = oldStandby
                standbyDeck = oldActive
                activeForwardingPlayer = oldStandbyForwarding
                standbyForwardingPlayer = oldActiveForwarding

                mediaSession?.setPlayer(activeForwardingPlayer)
                volumeManager.player = activeDeck
                // Hand audio focus to the incoming deck. Only one deck may handle focus,
                // or the second deck pauses the first one.
                standbyDeck.setAudioAttributes(AudioAttributes.DEFAULT, false)
                activeDeck.setAudioAttributes(AudioAttributes.DEFAULT, true)
                if (!activeDeck.playWhenReady) activeDeck.play()
                updateWidget(activeDeck)
                updateMediaSessionLayout(activeForwardingPlayer)

                // The incoming deck is now active: load its loudness gain and scrobble info
                applyTrackLoudness(activeDeck.currentMediaItem)
                startScrobbleHeartbeat(activeDeck.currentMediaItem)

                // 3. Smooth equal-power crossfade loop:
                // activeDeck (incoming song) fades in 0 -> 1
                // standbyDeck (outgoing song) fades out 1 -> 0
                val steps = (xfadeDurationMs / 25L).toInt().coerceIn(20, 2000)
                val interval = xfadeDurationMs / steps

                for (step in 0..steps) {
                    if (!isActive) break
                    val progress = step.toFloat() / steps.toFloat()

                    val gainIn = com.wayne.musicdeck.utils.VolumeManager.computeEqualPowerGainIn(progress)
                    val gainOut = com.wayne.musicdeck.utils.VolumeManager.computeEqualPowerGainOut(progress)

                    activeDeck.volume = gainIn

                    // Silence the outgoing deck as soon as it ends or leaves its track
                    val outgoingDone = standbyDeck.playbackState == Player.STATE_ENDED ||
                        !standbyDeck.isPlaying ||
                        (outgoingPath != null && standbyDeck.currentMediaItem?.mediaId != outgoingPath)
                    if (outgoingDone) {
                        standbyDeck.volume = 0f
                        standbyDeck.pause()
                    } else {
                        standbyDeck.volume = gainOut
                    }

                    kotlinx.coroutines.delay(interval)
                }

                // 4. Fade complete: pause and silence standbyDeck (outgoing song)
                standbyDeck.volume = 0f
                standbyDeck.pause()
                standbyDeck.pauseAtEndOfMediaItems = false
                activeDeck.volume = 1f

            } catch (e: Exception) {
                android.util.Log.e("MusicService", "Error during Ping-Pong crossfade", e)
            } finally {
                isCrossfading = false
                standbyDeck.volume = 0f
                standbyDeck.pause()
                standbyDeck.pauseAtEndOfMediaItems = false
                activeDeck.volume = 1f
            }
        }
    }

    private fun cancelCrossfade(resetVolume: Boolean = true) {
        if (isCrossfading) {
            crossfadeJob?.cancel()
            crossfadeJob = null
            isCrossfading = false
            standbyDeck.volume = 0f
            standbyDeck.pause()
            standbyDeck.pauseAtEndOfMediaItems = false
            if (resetVolume) {
                activeDeck.volume = 1f
            }
        }
    }

    private fun saveFinalPosition(player: Player) {
        val mediaItem = player.currentMediaItem ?: return
        val filePath = mediaItem.mediaId
        val songId = mediaItem.requestMetadata.extras?.getLong("songId") ?: -1L
        val position = player.currentPosition
        val title = mediaItem.mediaMetadata.title?.toString() ?: "Unknown Title"
        val artist = mediaItem.mediaMetadata.artist?.toString() ?: "Unknown Artist"
        
        settingsManager.lastPlayedSongPath = filePath
        settingsManager.lastPlayedSongId = songId
        settingsManager.lastPlayedPosition = position
        settingsManager.lastPlayedTitle = title
        settingsManager.lastPlayedArtist = artist
        saveCurrentQueueState()
    }

    private fun observeFavoritesFlow() {
        if (favoritesPlaylistId == -1L) return
        favoritesObserverJob?.cancel()
        favoritesObserverJob = serviceScope.launch {
            playlistRepository.getSongsForPlaylistFlow(favoritesPlaylistId).collect { favSongs ->
                val player = mediaSession?.player ?: return@collect
                val currentPath = player.currentMediaItem?.mediaId ?: return@collect
                val isFav = favSongs.any { it.songPath == currentPath }
                if (isFav != isCurrentSongFavorite) {
                    isCurrentSongFavorite = isFav
                    updateFavoriteState(isFav)
                }
            }
        }
    }

    private fun updateFavoriteState(isFav: Boolean) {
        val player = mediaSession?.player ?: return
        isCurrentSongFavorite = isFav
        settingsManager.lastPlayedIsFavorite = isFav
        val mediaItem = player.currentMediaItem
        val title = mediaItem?.mediaMetadata?.title?.toString() ?: "Unknown"
        val artist = mediaItem?.mediaMetadata?.artist?.toString() ?: "Unknown Artist"
        val isPlaying = player.isPlaying
        val duration = player.duration.coerceAtLeast(0L)
        val position = player.currentPosition.coerceAtLeast(0L)
        val isShuffle = player.shuffleModeEnabled
        val repeatMode = player.repeatMode
        MusicWidgetProvider.pushUpdate(this@MusicService, title, artist, isPlaying, isFav, cachedArtBitmap, duration, position, isShuffle, repeatMode)
        updateMediaSessionLayout(player)
    }

    private fun updateWidget(player: Player) {
        try {
            val mediaItem = player.currentMediaItem
            val title = mediaItem?.mediaMetadata?.title?.toString() ?: "Unknown"
            val artist = mediaItem?.mediaMetadata?.artist?.toString() ?: "Unknown Artist"
            val isPlaying = player.isPlaying
            
            val currentPath = mediaItem?.mediaId ?: return
            
            serviceScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                val isFav = if (favoritesPlaylistId != -1L) {
                    playlistRepository.isSongInPlaylist(favoritesPlaylistId, currentPath)
                } else {
                    false
                }
                isCurrentSongFavorite = isFav

                // Load Bitmap for Widget (Fixes missing art on some launchers)
                var artBitmap: android.graphics.Bitmap? = if (currentPath == cachedArtSongPath) cachedArtBitmap else null
                if (artBitmap == null) {
                    val artUri = mediaItem.mediaMetadata.artworkUri
                    if (artUri != null) {
                        try {
                            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                                val source = if (artUri.scheme == "file") {
                                     android.graphics.ImageDecoder.createSource(java.io.File(artUri.path!!))
                                } else {
                                     android.graphics.ImageDecoder.createSource(contentResolver, artUri)
                                }
                                artBitmap = android.graphics.ImageDecoder.decodeBitmap(source) { decoder, _, _ ->
                                    decoder.setAllocator(android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE)
                                    decoder.setTargetSampleSize(2) // Downsample for widget
                                }
                            } else {
                                @Suppress("DEPRECATION")
                                artBitmap = android.provider.MediaStore.Images.Media.getBitmap(contentResolver, artUri)
                            }
                        } catch (e: Exception) {
                            android.util.Log.e("MusicService", "Failed to load widget art from URI: ${e.message}")
                        }
                    }
                    
                    // Fallback: Try embedded art from MP3 file (like PlayerBottomSheetFragment does)
                    if (artBitmap == null) {
                        try {
                            val uri = android.net.Uri.fromFile(java.io.File(currentPath))
                            val retriever = android.media.MediaMetadataRetriever()
                            retriever.setDataSource(this@MusicService, uri)
                            val embeddedArt = retriever.embeddedPicture
                            retriever.release()
                            if (embeddedArt != null) {
                                artBitmap = android.graphics.BitmapFactory.decodeByteArray(embeddedArt, 0, embeddedArt.size)
                            }
                        } catch (e: Exception) {
                            android.util.Log.e("MusicService", "Failed to load embedded art: ${e.message}")
                        }
                    }
                    // Ensure artwork is preprocessed to clean 1:1 square
                    if (artBitmap != null && artBitmap.width != artBitmap.height) {
                        artBitmap = cropToSquare(artBitmap)
                    }
                    cachedArtBitmap = artBitmap
                    cachedArtSongPath = currentPath
                }

                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    val duration = player.duration.coerceAtLeast(0L)
                    val position = player.currentPosition.coerceAtLeast(0L)
                    val isShuffle = player.shuffleModeEnabled
                    val repeatMode = player.repeatMode
                    MusicWidgetProvider.pushUpdate(this@MusicService, title, artist, isPlaying, isFav, artBitmap, duration, position, isShuffle, repeatMode)
                    settingsManager.lastPlayedIsFavorite = isFav
                    updateMediaSessionLayout(player)
                    
                    // Update artwork data for Notification to ensure clean square presentation
                    val mItem = mediaItem
                    if (artBitmap != null) {
                        val stream = java.io.ByteArrayOutputStream()
                        artBitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, stream)
                        val byteArray = stream.toByteArray()
                        val newMeta = mItem.mediaMetadata.buildUpon()
                            .setArtworkData(byteArray, androidx.media3.common.MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                            .build()
                        val newItem = mItem.buildUpon().setMediaMetadata(newMeta).build()
                        
                        val idx = player.currentMediaItemIndex
                        if (idx != -1 && player.currentMediaItem?.mediaId == newItem.mediaId) {
                             player.replaceMediaItem(idx, newItem)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            android.util.Log.e("MusicService", "Widget update failed: ${e.message}")
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val player = mediaSession?.player
        if (player != null && intent != null && intent.action != null) {
            android.util.Log.d("MusicService", "Widget Action: ${intent.action}")
            when (intent.action) {
                MusicWidgetProvider.ACTION_PLAY_PAUSE -> {
                    if (player.isPlaying) {
                        player.pause()
                    } else {
                        if (player.mediaItemCount == 0) {
                            restoreLastSession(player, startPlaying = true)
                        } else {
                            player.play()
                        }
                    }
                }
                MusicWidgetProvider.ACTION_NEXT -> {
                    if (player.mediaItemCount == 0) {
                        restoreLastSession(player, startPlaying = true) {
                            player.seekToNextMediaItem()
                            player.play()
                        }
                    } else {
                        player.seekToNextMediaItem()
                        player.play()
                    }
                }
                MusicWidgetProvider.ACTION_PREVIOUS -> {
                    if (player.mediaItemCount == 0) {
                        restoreLastSession(player, startPlaying = true) {
                            player.seekToPreviousMediaItem()
                            player.play()
                        }
                    } else {
                        player.seekToPreviousMediaItem()
                        player.play()
                    }
                }
                MusicWidgetProvider.ACTION_FAVORITE -> {
                    val currentPath = player.currentMediaItem?.mediaId
                    if (currentPath != null && favoritesPlaylistId != -1L) {
                        serviceScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                            val isFav = playlistRepository.isSongInPlaylist(favoritesPlaylistId, currentPath)
                            if (isFav) {
                                playlistRepository.removeSongFromPlaylist(favoritesPlaylistId, currentPath)
                            } else {
                                // Need songId for legacy Room compatibility, but path is primary now
                                // For now, passing -1L for ID as the path-based DAO handles the lookup.
                                playlistRepository.addSongToPlaylist(favoritesPlaylistId, -1L, currentPath)
                            }
                             kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                                 updateFavoriteState(!isFav)
                             }
                        }
                    } else if (player.mediaItemCount == 0) {
                        // Restore session and THEN like the song
                        restoreLastSession(player, startPlaying = false) {
                            val restoredPath = player.currentMediaItem?.mediaId
                            if (restoredPath != null && favoritesPlaylistId != -1L) {
                                serviceScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                                    val isFav = playlistRepository.isSongInPlaylist(favoritesPlaylistId, restoredPath)
                                    if (!isFav) {
                                        playlistRepository.addSongToPlaylist(favoritesPlaylistId, -1L, restoredPath)
                                    } else {
                                        playlistRepository.removeSongFromPlaylist(favoritesPlaylistId, restoredPath)
                                    }
                                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                                        updateFavoriteState(!isFav)
                                    }
                                }
                            }
                        }
                    }
                }
                MusicWidgetProvider.ACTION_SHUFFLE -> {
                    player.shuffleModeEnabled = !player.shuffleModeEnabled
                    updateWidget(player)
                }
                MusicWidgetProvider.ACTION_REPEAT -> {
                    player.repeatMode = when (player.repeatMode) {
                        Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
                        Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
                        else -> Player.REPEAT_MODE_OFF
                    }
                    updateWidget(player)
                }
                ACTION_SET_SLEEP_TIMER -> {
                    val minutes = intent.getIntExtra(EXTRA_TIMER_MINUTES, 0)
                    if (minutes > 0) {
                        startSleepTimer(minutes)
                    }
                }
                ACTION_SET_SLEEP_TIMER_END_OF_SONG -> {
                    cancelSleepTimer() // Clear any existing timer
                    stopAtEndOfCurrentSong = true
                    stopFadeStarted = false
                    // Notify UI that we are in "End of Song" mode
                    val extras = android.os.Bundle().apply {
                        putLong("SLEEP_TIMER_REMAINING_MS", -1L) // -1 signifies End of Song mode
                    }
                    mediaSession?.setSessionExtras(extras)
                    android.widget.Toast.makeText(this@MusicService, "Will stop after current song", android.widget.Toast.LENGTH_SHORT).show()
                }
                ACTION_CANCEL_SLEEP_TIMER -> {
                    cancelSleepTimer()
                }
                ACTION_SET_TEMPO_PITCH -> {
                    val tempo = intent.getFloatExtra(EXTRA_TEMPO, 1.0f)
                    val pitch = intent.getFloatExtra(EXTRA_PITCH_SEMITONES, 0.0f)
                    applyTempoAndPitch(tempo, pitch)
                }
                ACTION_SET_AB_LOOP_START -> {
                    val pos = intent.getLongExtra(EXTRA_AB_LOOP_POS, activeDeck.currentPosition)
                    setAbLoopStart(pos)
                }
                ACTION_SET_AB_LOOP_END -> {
                    val pos = intent.getLongExtra(EXTRA_AB_LOOP_POS, activeDeck.currentPosition)
                    setAbLoopEnd(pos)
                }
                ACTION_CLEAR_AB_LOOP -> {
                    clearAbLoop()
                }
                MusicWidgetProvider.ACTION_SHUFFLE -> {
                    player.shuffleModeEnabled = !player.shuffleModeEnabled
                }
                MusicWidgetProvider.ACTION_REPEAT -> {
                    player.repeatMode = when (player.repeatMode) {
                        Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
                        Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
                        else -> Player.REPEAT_MODE_OFF
                    }
                }
            }
        }
        return super.onStartCommand(intent, flags, startId)
    }

    private fun updateMediaSessionLayout(player: Player) {
        val shuffleOn = player.shuffleModeEnabled
        val repeatMode = player.repeatMode
        
        // Use our custom notification-optimized icons (scaled down)
        val shuffleIcon = if (shuffleOn) {
            R.drawable.ic_notif_shuffle_on
        } else {
            R.drawable.ic_notif_shuffle_off
        }
        
        val repeatIcon = when (repeatMode) {
            Player.REPEAT_MODE_ONE -> R.drawable.ic_notif_repeat_one
            Player.REPEAT_MODE_ALL -> R.drawable.ic_notif_repeat_all
            else -> R.drawable.ic_notif_repeat_off
        }
        
        // Display names show current state
        val shuffleDisplayName = if (shuffleOn) "Shuffle: On" else "Shuffle: Off"
        val repeatDisplayName = when (repeatMode) {
            Player.REPEAT_MODE_ONE -> "Repeat: One"
            Player.REPEAT_MODE_ALL -> "Repeat: All"
            else -> "Repeat: Off"
        }

        val shuffleButton = androidx.media3.session.CommandButton.Builder()
            .setDisplayName(shuffleDisplayName)
            .setIconResId(shuffleIcon)
            .setSessionCommand(androidx.media3.session.SessionCommand("SHUFFLE", android.os.Bundle()))
            .build()

        val repeatButton = androidx.media3.session.CommandButton.Builder()
            .setDisplayName(repeatDisplayName)
            .setIconResId(repeatIcon)
            .setSessionCommand(androidx.media3.session.SessionCommand("REPEAT", android.os.Bundle()))
            .build()
            
        // Favorite Button for Session Layout (Ensures state consistency)
        val favIcon = if (isCurrentSongFavorite) R.drawable.ic_favorite_red else R.drawable.ic_favorite_border
        val favButton = androidx.media3.session.CommandButton.Builder()
             .setDisplayName(if (isCurrentSongFavorite) "Unfavorite" else "Favorite")
             .setIconResId(favIcon)
             .setSessionCommand(androidx.media3.session.SessionCommand("TOGGLE_FAVORITE", android.os.Bundle()))
             .build()
            
        // We'll add these to the custom layout
        // The standard prev/play/next are handled by the system style usually, 
        // but setCustomLayout adds EXTRA buttons.
        // Adding Favorite here triggers the notification provider update and exposes it to other controllers
        mediaSession?.setCustomLayout(listOf(favButton, shuffleButton, repeatButton))
    }
    
    // We need to handle these commands in the callback
    // See initialization update below 


    private fun saveCurrentQueueState() {
        try {
            val count = activeDeck.mediaItemCount
            val currentIndex = activeDeck.currentMediaItemIndex
            if (count > 0 && currentIndex in 0 until count) {
                val paths = ArrayList<String>(count)
                for (i in 0 until count) {
                    paths.add(activeDeck.getMediaItemAt(i).mediaId)
                }
                settingsManager.saveActiveQueue(paths, currentIndex)
            }
        } catch (e: Exception) {
            android.util.Log.e("MusicService", "Failed to save queue state: ${e.message}")
        }
    }

    private fun syncDualDeckShuffle(seed: Long = System.currentTimeMillis()) {
        try {
            val count = primaryExoPlayer.mediaItemCount
            if (count > 0) {
                val shuffleOrder = ShuffleOrder.DefaultShuffleOrder(count, seed)
                primaryExoPlayer.setShuffleOrder(shuffleOrder)
                secondaryExoPlayer.setShuffleOrder(shuffleOrder)
            }
        } catch (e: Exception) {
            android.util.Log.e("MusicService", "Failed to sync dual-deck shuffle: ${e.message}")
        }
    }

    private fun restoreLastSession(player: Player, startPlaying: Boolean = false, onReady: (() -> Unit)? = null) {
        serviceScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            try {
                val lastPath = settingsManager.lastPlayedSongPath
                val lastPos = settingsManager.lastPlayedPosition
                
                android.util.Log.d("MusicService", "Restoring session. Last path: $lastPath, Pos: $lastPos")
                
                // Always load all songs so that Next/Previous works from the widget
                val allSongs = getAllSongsFromMediaStore()
                
                if (allSongs.isEmpty()) {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                        onReady?.invoke()
                    }
                    return@launch
                }
                
                // Reconstruct persisted active queue if present
                val songMap = allSongs.associateBy { it.mediaId }
                val savedPaths = settingsManager.getActiveQueue()
                val restoredItems = if (savedPaths.isNotEmpty()) {
                    savedPaths.mapNotNull { songMap[it] }
                } else {
                    emptyList()
                }

                val finalItems = if (restoredItems.isNotEmpty()) {
                    restoredItems
                } else if (settingsManager.isShuffleEnabled) {
                    val playCounts = playCountDao.getAllPlayCounts().associate { it.filePath to it.lastPlayed }
                    com.wayne.musicdeck.utils.SmartShuffleManager.smartShuffle(
                        items = allSongs,
                        getPath = { it.mediaId },
                        settingsManager = settingsManager,
                        playCountMap = playCounts,
                        currentlyPlayingPath = lastPath
                    )
                } else {
                    allSongs
                }

                val targetIndex = if (lastPath != null) {
                    val found = finalItems.indexOfFirst { it.mediaId == lastPath }
                    if (found != -1) found else settingsManager.activeQueueIndex.coerceIn(0, finalItems.size - 1)
                } else {
                    settingsManager.activeQueueIndex.coerceIn(0, finalItems.size - 1)
                }
                
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    primaryExoPlayer.setMediaItems(finalItems, targetIndex, lastPos)
                    secondaryExoPlayer.setMediaItems(finalItems, targetIndex, lastPos)
                    
                    primaryExoPlayer.shuffleModeEnabled = settingsManager.isShuffleEnabled
                    secondaryExoPlayer.shuffleModeEnabled = settingsManager.isShuffleEnabled
                    if (settingsManager.isShuffleEnabled) {
                        syncDualDeckShuffle()
                    }
                    primaryExoPlayer.repeatMode = settingsManager.repeatMode
                    secondaryExoPlayer.repeatMode = settingsManager.repeatMode
                    primaryExoPlayer.prepare()
                    secondaryExoPlayer.prepare()
                    if (startPlaying) {
                        activeDeck.play()
                    }
                    saveCurrentQueueState()
                    
                    // Small delay to ensure player state is updated before calling onReady
                    kotlinx.coroutines.delay(100)
                    onReady?.invoke()
                    
                    // Update widget to show current song info
                    updateWidget(activeDeck)
                }
            } catch (e: Exception) {
                android.util.Log.e("MusicService", "Session restoration failed: ${e.message}")
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    onReady?.invoke()
                }
            }
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? {
        return mediaSession
    }

    private fun triggerShakeShuffle(player: Player) {
        serviceScope.launch(kotlinx.coroutines.Dispatchers.Main) {
            if (!player.shuffleModeEnabled) {
                player.shuffleModeEnabled = true
            }
            settingsManager.isShuffleEnabled = true
            syncDualDeckShuffle()
            player.seekToNextMediaItem()
            com.wayne.musicdeck.utils.HapticManager.performShuffleHaptic(this@MusicService)
            android.widget.Toast.makeText(this@MusicService, "Smart Shuffle", android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    override fun onDestroy() {
        if (instance == this) {
            instance = null
        }
        cancelCrossfade()
        shakeDetector?.stop()
        shakeDetector = null
        mediaSession?.run {
            saveFinalPosition(activeForwardingPlayer)
            release()
        }
        mediaSession = null
        // Release each underlying deck exactly once. After a crossfade swap,
        // the active deck may be the secondary player, so do not release
        // through the active forwarding wrapper.
        if (!decksReleased) {
            decksReleased = true
            if (::primaryExoPlayer.isInitialized) {
                primaryExoPlayer.release()
            }
            if (::secondaryExoPlayer.isInitialized) {
                secondaryExoPlayer.release()
            }
        }
        serviceScope.cancel()
        AudioEffectManager.release()
        super.onDestroy()
    }
    
    private fun startSleepTimer(minutes: Int) {
        cancelSleepTimer()
        serviceScope.launch {
            android.widget.Toast.makeText(this@MusicService, "Sleep timer set for $minutes min", android.widget.Toast.LENGTH_SHORT).show()
            val totalMillis = minutes * 60 * 1000L
            var remainingMillis = totalMillis
            stopAtEndOfCurrentSong = false
            stopFadeStarted = false
            
            val fadeDuration = 50_000L // up to 50 seconds fade out
            
            // Ticker for Live Countdown
            while (remainingMillis > 0) {
                // Update session extras with remaining time for UI observability
                mediaSession?.setSessionExtras(android.os.Bundle().apply {
                    putLong("SLEEP_TIMER_REMAINING_MS", remainingMillis)
                })
                
                if (remainingMillis <= fadeDuration) {
                    // Fade over the time actually left, so the audio never keeps playing past the timer
                    volumeManager.fadeOut(remainingMillis) {
                        mediaSession?.player?.pause()
                        volumeManager.resetVolume()
                    }
                    break
                }
                
                kotlinx.coroutines.delay(1000)
                remainingMillis -= 1000
            }
            
            if (remainingMillis <= 0) {
                mediaSession?.player?.pause()
            }
            
            // Clear extras when done
            mediaSession?.setSessionExtras(android.os.Bundle.EMPTY)
            sleepTimerJob = null
        }.also { sleepTimerJob = it }
    }

    private fun cancelSleepTimer() {
        if (sleepTimerJob != null || stopAtEndOfCurrentSong) {
            android.widget.Toast.makeText(this, "Sleep timer cancelled", android.widget.Toast.LENGTH_SHORT).show()
        }
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        stopAtEndOfCurrentSong = false
        stopFadeStarted = false
        // Cancel any fade already in progress and bring the volume back to full
        if (::volumeManager.isInitialized) {
            volumeManager.resetVolume()
        }
        
        val extras = android.os.Bundle()
        // Removing the key means no timer
        mediaSession?.setSessionExtras(extras)
    }
    
    // softFadeOut removed in favor of VolumeManager.fadeOut for ultra-smooth rendering
    private inner class AutoPlayForwardingPlayer(player: Player) : ForwardingPlayer(player) {
        override fun pause() {
            cancelCrossfade()
            if (settingsManager.isSunsetTransitionEnabled) {
                volumeManager.fadeOut(500) {
                    super.pause()
                    // Reset volume after pause so next play starts at full (or fades in)
                    volumeManager.resetVolume()
                }
            } else {
                super.pause()
            }
        }

        override fun seekTo(positionMs: Long) {
            cancelCrossfade()
            super.seekTo(positionMs)
        }

        override fun seekTo(mediaItemIndex: Int, positionMs: Long) {
            cancelCrossfade()
            super.seekTo(mediaItemIndex, positionMs)
        }
        
        override fun seekToNext() {
            cancelCrossfade()
            super.seekToNextMediaItem()
            play()
        }

        override fun seekToPrevious() {
            cancelCrossfade()
            super.seekToPreviousMediaItem()
            play()
        }

        override fun seekToNextMediaItem() {
            cancelCrossfade()
            super.seekToNextMediaItem()
            play()
        }

        override fun seekToPreviousMediaItem() {
            cancelCrossfade()
            super.seekToPreviousMediaItem()
            play()
        }

        override fun setRepeatMode(repeatMode: Int) {
            primaryExoPlayer.repeatMode = repeatMode
            secondaryExoPlayer.repeatMode = repeatMode
        }

        override fun setShuffleModeEnabled(shuffleModeEnabled: Boolean) {
            primaryExoPlayer.shuffleModeEnabled = shuffleModeEnabled
            secondaryExoPlayer.shuffleModeEnabled = shuffleModeEnabled
            settingsManager.isShuffleEnabled = shuffleModeEnabled
            if (shuffleModeEnabled) {
                syncDualDeckShuffle()
            }
        }

        override fun setMediaItems(mediaItems: List<androidx.media3.common.MediaItem>, resetPosition: Boolean) {
            primaryExoPlayer.setMediaItems(mediaItems, resetPosition)
            secondaryExoPlayer.setMediaItems(mediaItems, resetPosition)
            if (settingsManager.isShuffleEnabled) {
                syncDualDeckShuffle()
            }
            saveCurrentQueueState()
        }

        override fun setMediaItems(mediaItems: List<androidx.media3.common.MediaItem>, startIndex: Int, startPositionMs: Long) {
            primaryExoPlayer.setMediaItems(mediaItems, startIndex, startPositionMs)
            secondaryExoPlayer.setMediaItems(mediaItems, startIndex, startPositionMs)
            if (settingsManager.isShuffleEnabled) {
                syncDualDeckShuffle()
            }
            saveCurrentQueueState()
        }

        override fun setMediaItems(mediaItems: List<androidx.media3.common.MediaItem>) {
            primaryExoPlayer.setMediaItems(mediaItems)
            secondaryExoPlayer.setMediaItems(mediaItems)
            if (settingsManager.isShuffleEnabled) {
                syncDualDeckShuffle()
            }
            saveCurrentQueueState()
        }

        override fun addMediaItems(mediaItems: List<androidx.media3.common.MediaItem>) {
            primaryExoPlayer.addMediaItems(mediaItems)
            secondaryExoPlayer.addMediaItems(mediaItems)
        }

        override fun addMediaItems(index: Int, mediaItems: List<androidx.media3.common.MediaItem>) {
            primaryExoPlayer.addMediaItems(index, mediaItems)
            secondaryExoPlayer.addMediaItems(index, mediaItems)
        }

        override fun removeMediaItem(index: Int) {
            primaryExoPlayer.removeMediaItem(index)
            secondaryExoPlayer.removeMediaItem(index)
        }

        override fun removeMediaItems(fromIndex: Int, toIndex: Int) {
            primaryExoPlayer.removeMediaItems(fromIndex, toIndex)
            secondaryExoPlayer.removeMediaItems(fromIndex, toIndex)
        }

        override fun moveMediaItem(currentIndex: Int, newIndex: Int) {
            primaryExoPlayer.moveMediaItem(currentIndex, newIndex)
            secondaryExoPlayer.moveMediaItem(currentIndex, newIndex)
        }

        override fun clearMediaItems() {
            primaryExoPlayer.clearMediaItems()
            secondaryExoPlayer.clearMediaItems()
        }

        override fun setPlaybackParameters(playbackParameters: androidx.media3.common.PlaybackParameters) {
            primaryExoPlayer.playbackParameters = playbackParameters
            secondaryExoPlayer.playbackParameters = playbackParameters
            super.setPlaybackParameters(playbackParameters)
        }
    }

    /**
     * Applies independent tempo (speed) and pitch (semitones) across both dual-deck players.
     */
    fun applyTempoAndPitch(speed: Float, pitchSemitones: Float) {
        val pitchFactor = Math.pow(2.0, pitchSemitones.toDouble() / 12.0).toFloat().coerceIn(0.5f, 2.0f)
        val clampedSpeed = speed.coerceIn(0.5f, 2.0f)
        val params = androidx.media3.common.PlaybackParameters(clampedSpeed, pitchFactor)
        primaryExoPlayer.playbackParameters = params
        secondaryExoPlayer.playbackParameters = params
    }

    // ============================
    // A-B REPEAT PRACTICE LOOPER
    // ============================

    data class AbLoopState(
        val isLooping: Boolean = false,
        val startMs: Long = -1L,
        val endMs: Long = -1L
    )

    private val _abLoopState = MutableStateFlow(AbLoopState())
    val abLoopState: StateFlow<AbLoopState> = _abLoopState.asStateFlow()

    fun setAbLoopStart(posMs: Long = activeDeck.currentPosition) {
        val start = posMs.coerceAtLeast(0L)
        _abLoopState.value = AbLoopState(
            isLooping = false,
            startMs = start,
            endMs = -1L
        )
        syncAbLoopExtras()
    }

    fun setAbLoopEnd(posMs: Long = activeDeck.currentPosition) {
        val currentStart = _abLoopState.value.startMs
        if (currentStart >= 0L && posMs > currentStart + 250L) {
            _abLoopState.value = AbLoopState(
                isLooping = true,
                startMs = currentStart,
                endMs = posMs
            )
            // If current position is already past end, jump to start immediately
            if (activeDeck.currentPosition >= posMs || activeDeck.currentPosition < currentStart) {
                activeDeck.seekTo(currentStart)
            }
            syncAbLoopExtras()
        }
    }

    fun clearAbLoop() {
        if (_abLoopState.value.startMs != -1L || _abLoopState.value.isLooping) {
            _abLoopState.value = AbLoopState(
                isLooping = false,
                startMs = -1L,
                endMs = -1L
            )
            syncAbLoopExtras()
        }
    }

    private fun syncAbLoopExtras() {
        val state = _abLoopState.value
        val extras = android.os.Bundle().apply {
            putBoolean("AB_LOOP_ACTIVE", state.isLooping)
            putLong("AB_LOOP_START", state.startMs)
            putLong("AB_LOOP_END", state.endMs)
        }
        mediaSession?.setSessionExtras(extras)
    }

    private fun observeUsbDacState() {
        serviceScope.launch {
            com.wayne.musicdeck.audio.UsbDacManager.dacState.collect { dacState ->
                val device = if (dacState.isConnected && dacState.isPassthroughEnabled) {
                    com.wayne.musicdeck.audio.UsbDacManager.getConnectedDevice()
                } else {
                    null
                }
                primaryExoPlayer.setPreferredAudioDevice(device)
                secondaryExoPlayer.setPreferredAudioDevice(device)
            }
        }
    }

    // ============================
    // GOOGLE ASSISTANT MEDIA SEARCH
    // ============================

    private fun buildCategoryItem(id: String, title: String, mediaType: Int): androidx.media3.common.MediaItem {
        return androidx.media3.common.MediaItem.Builder()
            .setMediaId(id)
            .setMediaMetadata(
                androidx.media3.common.MediaMetadata.Builder()
                    .setTitle(title)
                    .setIsBrowsable(true)
                    .setIsPlayable(false)
                    .setMediaType(mediaType)
                    .build()
            )
            .build()
    }

    private fun getAudioVolumeNames(): Set<String> {
        return if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            try {
                android.provider.MediaStore.getExternalVolumeNames(this)
            } catch (e: Exception) {
                setOf(android.provider.MediaStore.VOLUME_EXTERNAL)
            }
        } else {
            setOf("external")
        }
    }

    private fun getAudioCollection(volumeName: String): android.net.Uri {
        return if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            android.provider.MediaStore.Audio.Media.getContentUri(volumeName)
        } else {
            android.provider.MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        }
    }

    private fun getAllSongsMediaItems(): List<androidx.media3.common.MediaItem> {
        val results = mutableListOf<androidx.media3.common.MediaItem>()
        val seenSongs = mutableSetOf<Pair<String, Long>>()
        val projection = arrayOf(
            android.provider.MediaStore.Audio.Media._ID,
            android.provider.MediaStore.Audio.Media.TITLE,
            android.provider.MediaStore.Audio.Media.ARTIST,
            android.provider.MediaStore.Audio.Media.ALBUM,
            android.provider.MediaStore.Audio.Media.ALBUM_ID,
            android.provider.MediaStore.Audio.Media.DATA
        )
        val selection = "(${android.provider.MediaStore.Audio.Media.DURATION} > 1000 OR ${android.provider.MediaStore.Audio.Media.DURATION} = 0 OR ${android.provider.MediaStore.Audio.Media.DURATION} IS NULL)"
        for (volumeName in getAudioVolumeNames()) {
            val collection = getAudioCollection(volumeName)
            contentResolver.query(
                collection,
                projection,
                selection,
                null,
                "${android.provider.MediaStore.Audio.Media.TITLE} ASC"
            )?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(android.provider.MediaStore.Audio.Media._ID)
            val titleCol = cursor.getColumnIndexOrThrow(android.provider.MediaStore.Audio.Media.TITLE)
            val artistCol = cursor.getColumnIndexOrThrow(android.provider.MediaStore.Audio.Media.ARTIST)
            val albumCol = cursor.getColumnIndexOrThrow(android.provider.MediaStore.Audio.Media.ALBUM)
            val albumIdCol = cursor.getColumnIndexOrThrow(android.provider.MediaStore.Audio.Media.ALBUM_ID)
            val dataCol = cursor.getColumnIndexOrThrow(android.provider.MediaStore.Audio.Media.DATA)

            while (cursor.moveToNext()) {
                val id = cursor.getLong(idCol)
                val title = cursor.getString(titleCol) ?: ""
                val artist = cursor.getString(artistCol) ?: ""
                val album = cursor.getString(albumCol) ?: ""
                val albumId = cursor.getLong(albumIdCol)
                val data = cursor.getString(dataCol) ?: ""

                val contentUri = android.content.ContentUris.withAppendedId(
                    collection,
                    id
                )
                val artUri = buildAlbumArtUri(volumeName, albumId) ?: contentUri
                if (!seenSongs.add(volumeName to id)) continue

                val mediaItem = androidx.media3.common.MediaItem.Builder()
                    .setMediaId(data)
                    .setUri(contentUri)
                    .setMediaMetadata(
                        androidx.media3.common.MediaMetadata.Builder()
                            .setTitle(title)
                            .setArtist(artist)
                            .setAlbumTitle(album)
                            .setArtworkUri(artUri)
                            .setIsBrowsable(false)
                            .setIsPlayable(true)
                            .setMediaType(androidx.media3.common.MediaMetadata.MEDIA_TYPE_MUSIC)
                            .build()
                    )
                    .setRequestMetadata(
                        androidx.media3.common.MediaItem.RequestMetadata.Builder()
                            .setExtras(android.os.Bundle().apply { putLong("songId", id) })
                            .build()
                    )
                    .build()

                results.add(mediaItem)
            }
            }
        }
        return results
    }

    private fun getRecentSongsMediaItems(limit: Int = 50): List<androidx.media3.common.MediaItem> {
        // Keep DATE_ADDED with each item so we can sort across all volumes before applying the limit
        val results = mutableListOf<Pair<Long, androidx.media3.common.MediaItem>>()
        val seenSongs = mutableSetOf<Pair<String, Long>>()
        val projection = arrayOf(
            android.provider.MediaStore.Audio.Media._ID,
            android.provider.MediaStore.Audio.Media.TITLE,
            android.provider.MediaStore.Audio.Media.ARTIST,
            android.provider.MediaStore.Audio.Media.ALBUM,
            android.provider.MediaStore.Audio.Media.ALBUM_ID,
            android.provider.MediaStore.Audio.Media.DATA,
            android.provider.MediaStore.Audio.Media.DATE_ADDED
        )
        val selection = "(${android.provider.MediaStore.Audio.Media.DURATION} > 1000 OR ${android.provider.MediaStore.Audio.Media.DURATION} = 0 OR ${android.provider.MediaStore.Audio.Media.DURATION} IS NULL)"
        for (volumeName in getAudioVolumeNames()) {
            val collection = getAudioCollection(volumeName)
            contentResolver.query(
                collection,
                projection,
                selection,
                null,
                "${android.provider.MediaStore.Audio.Media.DATE_ADDED} DESC"
            )?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(android.provider.MediaStore.Audio.Media._ID)
            val titleCol = cursor.getColumnIndexOrThrow(android.provider.MediaStore.Audio.Media.TITLE)
            val artistCol = cursor.getColumnIndexOrThrow(android.provider.MediaStore.Audio.Media.ARTIST)
            val albumCol = cursor.getColumnIndexOrThrow(android.provider.MediaStore.Audio.Media.ALBUM)
            val albumIdCol = cursor.getColumnIndexOrThrow(android.provider.MediaStore.Audio.Media.ALBUM_ID)
            val dataCol = cursor.getColumnIndexOrThrow(android.provider.MediaStore.Audio.Media.DATA)
            val dateAddedCol = cursor.getColumnIndexOrThrow(android.provider.MediaStore.Audio.Media.DATE_ADDED)

            while (cursor.moveToNext()) {
                val id = cursor.getLong(idCol)
                val title = cursor.getString(titleCol) ?: ""
                val artist = cursor.getString(artistCol) ?: ""
                val album = cursor.getString(albumCol) ?: ""
                val albumId = cursor.getLong(albumIdCol)
                val data = cursor.getString(dataCol) ?: ""
                val dateAdded = cursor.getLong(dateAddedCol)

                val contentUri = android.content.ContentUris.withAppendedId(
                    collection,
                    id
                )
                val artUri = buildAlbumArtUri(volumeName, albumId) ?: contentUri
                if (!seenSongs.add(volumeName to id)) continue

                val mediaItem = androidx.media3.common.MediaItem.Builder()
                    .setMediaId(data)
                    .setUri(contentUri)
                    .setMediaMetadata(
                        androidx.media3.common.MediaMetadata.Builder()
                            .setTitle(title)
                            .setArtist(artist)
                            .setAlbumTitle(album)
                            .setArtworkUri(artUri)
                            .setIsBrowsable(false)
                            .setIsPlayable(true)
                            .setMediaType(androidx.media3.common.MediaMetadata.MEDIA_TYPE_MUSIC)
                            .build()
                    )
                    .setRequestMetadata(
                        androidx.media3.common.MediaItem.RequestMetadata.Builder()
                            .setExtras(android.os.Bundle().apply { putLong("songId", id) })
                            .build()
                    )
                    .build()

                results.add(dateAdded to mediaItem)
            }
            }
        }
        // Apply the limit only once, after merging and sorting results across all volumes
        return results.sortedByDescending { it.first }.take(limit).map { it.second }
    }

    private suspend fun getSongsForPlaylistMediaItems(playlistId: Long): List<androidx.media3.common.MediaItem> {
        if (playlistId <= 0) return emptyList()
        val playlistSongs = playlistRepository.getSongsForPlaylist(playlistId)
        if (playlistSongs.isEmpty()) return emptyList()

        val allSongs = getAllSongsMediaItems()
        return playlistSongs.mapNotNull { ps ->
            allSongs.find { it.mediaId == ps.songPath }
        }
    }

    private fun getSongByMediaId(mediaId: String): androidx.media3.common.MediaItem? {
        val projection = arrayOf(
            android.provider.MediaStore.Audio.Media._ID,
            android.provider.MediaStore.Audio.Media.TITLE,
            android.provider.MediaStore.Audio.Media.ARTIST,
            android.provider.MediaStore.Audio.Media.ALBUM,
            android.provider.MediaStore.Audio.Media.ALBUM_ID,
            android.provider.MediaStore.Audio.Media.DATA
        )
        val selection = "${android.provider.MediaStore.Audio.Media.DATA} = ?"
        for (volumeName in getAudioVolumeNames()) {
            val collection = getAudioCollection(volumeName)
            contentResolver.query(
                collection,
                projection,
                selection,
                arrayOf(mediaId),
                null
            )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idCol = cursor.getColumnIndexOrThrow(android.provider.MediaStore.Audio.Media._ID)
                val titleCol = cursor.getColumnIndexOrThrow(android.provider.MediaStore.Audio.Media.TITLE)
                val artistCol = cursor.getColumnIndexOrThrow(android.provider.MediaStore.Audio.Media.ARTIST)
                val albumCol = cursor.getColumnIndexOrThrow(android.provider.MediaStore.Audio.Media.ALBUM)
                val albumIdCol = cursor.getColumnIndexOrThrow(android.provider.MediaStore.Audio.Media.ALBUM_ID)
                val dataCol = cursor.getColumnIndexOrThrow(android.provider.MediaStore.Audio.Media.DATA)

                val id = cursor.getLong(idCol)
                val title = cursor.getString(titleCol) ?: ""
                val artist = cursor.getString(artistCol) ?: ""
                val album = cursor.getString(albumCol) ?: ""
                val albumId = cursor.getLong(albumIdCol)
                val data = cursor.getString(dataCol) ?: ""

                val contentUri = android.content.ContentUris.withAppendedId(
                    collection,
                    id
                )
                val artUri = buildAlbumArtUri(volumeName, albumId) ?: contentUri

                return androidx.media3.common.MediaItem.Builder()
                    .setMediaId(data)
                    .setUri(contentUri)
                    .setMediaMetadata(
                        androidx.media3.common.MediaMetadata.Builder()
                            .setTitle(title)
                            .setArtist(artist)
                            .setAlbumTitle(album)
                            .setArtworkUri(artUri)
                            .setIsBrowsable(false)
                            .setIsPlayable(true)
                            .setMediaType(androidx.media3.common.MediaMetadata.MEDIA_TYPE_MUSIC)
                            .build()
                    )
                    .setRequestMetadata(
                        androidx.media3.common.MediaItem.RequestMetadata.Builder()
                            .setExtras(android.os.Bundle().apply { putLong("songId", id) })
                            .build()
                    )
                    .build()
            }
            }
        }
        return null
    }

    /**
     * Searches MediaStore for songs matching a search query.
     * Fuzzy matches against title and artist.
     * Returns matched song first, followed by remaining songs for queue continuity.
     */
    private fun searchSongsFromMediaStore(query: String): MutableList<androidx.media3.common.MediaItem> {
        val results = mutableListOf<androidx.media3.common.MediaItem>()
        val allSongs = mutableListOf<SongResult>()
        val queryLower = query.lowercase()
        
        val projection = arrayOf(
            android.provider.MediaStore.Audio.Media._ID,
            android.provider.MediaStore.Audio.Media.TITLE,
            android.provider.MediaStore.Audio.Media.ARTIST,
            android.provider.MediaStore.Audio.Media.ALBUM,
            android.provider.MediaStore.Audio.Media.ALBUM_ID,
            android.provider.MediaStore.Audio.Media.DATA
        )
        
        val selection = "(${android.provider.MediaStore.Audio.Media.DURATION} > 1000 OR ${android.provider.MediaStore.Audio.Media.DURATION} = 0 OR ${android.provider.MediaStore.Audio.Media.DURATION} IS NULL)"
        val seenSongs = mutableSetOf<Pair<String, Long>>()
        
        for (volumeName in getAudioVolumeNames()) {
            val collection = getAudioCollection(volumeName)
            contentResolver.query(
                collection,
                projection,
                selection,
                null,
                "${android.provider.MediaStore.Audio.Media.TITLE} ASC"
            )?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(android.provider.MediaStore.Audio.Media._ID)
            val titleCol = cursor.getColumnIndexOrThrow(android.provider.MediaStore.Audio.Media.TITLE)
            val artistCol = cursor.getColumnIndexOrThrow(android.provider.MediaStore.Audio.Media.ARTIST)
            val albumCol = cursor.getColumnIndexOrThrow(android.provider.MediaStore.Audio.Media.ALBUM)
            val albumIdCol = cursor.getColumnIndexOrThrow(android.provider.MediaStore.Audio.Media.ALBUM_ID)
            val dataCol = cursor.getColumnIndexOrThrow(android.provider.MediaStore.Audio.Media.DATA)
            
            while (cursor.moveToNext()) {
                val id = cursor.getLong(idCol)
                val title = cursor.getString(titleCol) ?: ""
                val artist = cursor.getString(artistCol) ?: ""
                val album = cursor.getString(albumCol) ?: ""
                val albumId = cursor.getLong(albumIdCol)
                val data = cursor.getString(dataCol) ?: ""
                
                // Score this song against the query
                val titleLower = title.lowercase()
                val artistLower = artist.lowercase()
                val combined = "$titleLower $artistLower"
                
                val score = when {
                    queryLower.isBlank() -> 100
                    titleLower == queryLower -> 100          // Exact title match
                    combined.contains(queryLower) -> 80      // Title + artist contains full query
                    titleLower.contains(queryLower) -> 70    // Title contains query
                    queryLower.contains(titleLower) -> 60    // Query contains full title
                    artistLower.contains(queryLower) -> 40   // Artist matches query
                    else -> {
                        // Word-level fuzzy matching
                        val queryWords = queryLower.split(" ").filter { it.length > 2 }
                        val matchCount = queryWords.count { word ->
                            titleLower.contains(word) || artistLower.contains(word)
                        }
                        if (matchCount > 0) matchCount * 15 else 0
                    }
                }
                
                if (seenSongs.add(volumeName to id)) {
                    allSongs.add(SongResult(id, title, artist, album, albumId, data, score, volumeName))
                }
            }
            }
        }
        
        // Sort by relevance score (highest first)
        allSongs.sortByDescending { it.score }
        
        // Build MediaItems: matched songs first, then the rest for queue
        for (song in allSongs) {
            if (song.score > 0 || results.isEmpty()) {
                val contentUri = android.content.ContentUris.withAppendedId(
                    getAudioCollection(song.volumeName),
                    song.id
                )
                val artUri = buildAlbumArtUri(song.volumeName, song.albumId) ?: contentUri
                
                val mediaItem = androidx.media3.common.MediaItem.Builder()
                    .setMediaId(song.data)
                    .setUri(contentUri)
                    .setMediaMetadata(
                        androidx.media3.common.MediaMetadata.Builder()
                            .setTitle(song.title)
                            .setArtist(song.artist)
                            .setAlbumTitle(song.album)
                            .setArtworkUri(artUri)
                            .setIsBrowsable(false)
                            .setIsPlayable(true)
                            .setMediaType(androidx.media3.common.MediaMetadata.MEDIA_TYPE_MUSIC)
                            .build()
                    )
                    .setRequestMetadata(
                        androidx.media3.common.MediaItem.RequestMetadata.Builder()
                            .setExtras(android.os.Bundle().apply { putLong("songId", song.id) })
                            .build()
                    )
                    .build()
                
                results.add(mediaItem)
            }
        }
        
        // Only return matches (score > 0)
        android.util.Log.d("MusicService", "Search found ${allSongs.count { it.score > 0 }} matches out of ${allSongs.size} songs")
        return results
    }
    
    /**
     * Returns all songs from MediaStore as MediaItems (for generic "play music" commands).
     */
    private fun getAllSongsFromMediaStore(): MutableList<androidx.media3.common.MediaItem> {
        return searchSongsFromMediaStore("") // Returns all songs with score 100
    }
    
    private data class SongResult(
        val id: Long,
        val title: String,
        val artist: String,
        val album: String,
        val albumId: Long,
        val data: String,
        val score: Int,
        val volumeName: String
    )
}
