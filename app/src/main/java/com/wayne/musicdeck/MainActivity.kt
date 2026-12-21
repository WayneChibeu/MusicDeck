package com.wayne.musicdeck

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.ImageButton
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.media3.common.Player
import androidx.media3.common.MediaItem
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import coil.load
import coil.transform.RoundedCornersTransformation
import com.wayne.musicdeck.utils.setupBouncyPress
import com.wayne.musicdeck.databinding.ActivityMainBinding
import androidx.activity.addCallback
import org.koin.androidx.viewmodel.ext.android.viewModel
import org.koin.android.ext.android.inject

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    val viewModel: MainViewModel by viewModel()
    private val settingsManager: com.wayne.musicdeck.utils.SettingsManager by inject()
    private val updateManager: com.wayne.musicdeck.update.UpdateManager by inject()
    private val adapter = SongAdapter { song ->
        playInContext(song)
    }

    private fun playInContext(song: Song) {
        when {
            currentFolder != null -> {
                val folderSongs = viewModel.getSongsInFolder(currentFolder!!).map { it.song }
                val index = folderSongs.indexOfFirst { it.data == song.data }.coerceAtLeast(0)
                viewModel.playPlaylist(folderSongs, index)
            }
            isViewingArtistDetails -> {
                val artistSongs = viewModel.songs.value?.filter { it.artist == song.artist } ?: emptyList()
                val index = artistSongs.indexOfFirst { it.data == song.data }.coerceAtLeast(0)
                viewModel.playPlaylist(artistSongs, index)
            }
            isViewingAlbumDetails -> {
                val albumSongs = viewModel.songs.value?.filter { it.albumId == song.albumId } ?: emptyList()
                val index = albumSongs.indexOfFirst { it.data == song.data }.coerceAtLeast(0)
                viewModel.playPlaylist(albumSongs, index)
            }
            isViewingPlaylistDetails && currentViewingPlaylistId != -1L -> {
                 // One-shot observer: remove itself after the first result.
                 val playlistSongsLive = viewModel.getPlaylistSongs(currentViewingPlaylistId)
                 val observer = object : androidx.lifecycle.Observer<List<Song>> {
                     override fun onChanged(songs: List<Song>) {
                         playlistSongsLive.removeObserver(this)
                         val index = songs.indexOfFirst { it.data == song.data }.coerceAtLeast(0)
                         viewModel.playPlaylist(songs, index)
                     }
                 }
                 playlistSongsLive.observe(this, observer)
            }
            else -> viewModel.playSong(song)
        }
    }
    
    // Modern ActivityResultLauncher for MediaStore delete requests (Android 11+)
    private var pendingDeleteSongIds: List<Long>? = null

    private val deleteRequestLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            viewModel.loadSongs()
            val batchIds = pendingDeleteSongIds
            if (!batchIds.isNullOrEmpty()) {
                batchIds.forEach { viewModel.onSongDeleted(it) }
                pendingDeleteSongIds = null
                android.widget.Toast.makeText(this, "Deleted ${batchIds.size} tracks", android.widget.Toast.LENGTH_SHORT).show()
            } else {
                viewModel.pendingDeleteSongId?.let { 
                    viewModel.onSongDeleted(it)
                    android.widget.Toast.makeText(this, "Queue updated!", android.widget.Toast.LENGTH_SHORT).show()
                }
                viewModel.pendingDeleteSongId = null
                android.widget.Toast.makeText(this, "Deleted!", android.widget.Toast.LENGTH_SHORT).show()
            }
        } else {
             viewModel.pendingDeleteSongId = null
             pendingDeleteSongIds = null
        }
    }
    
    // ...

    fun deleteSong(song: Song) {
        try {
            viewModel.pendingDeleteSongId = song.id
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                 val uriList = listOf(song.uri)
                 val pendingIntent = android.provider.MediaStore.createDeleteRequest(contentResolver, uriList)
                 val request = androidx.activity.result.IntentSenderRequest.Builder(pendingIntent.intentSender).build()
                 deleteRequestLauncher.launch(request)
            } else if (android.os.Build.VERSION.SDK_INT == android.os.Build.VERSION_CODES.Q) {
                 try {
                     contentResolver.delete(song.uri, null, null)
                     android.widget.Toast.makeText(this, "Deleted ${song.title}", android.widget.Toast.LENGTH_SHORT).show()
                     viewModel.loadSongs()
                     viewModel.onSongDeleted(song.id)
                     viewModel.pendingDeleteSongId = null
                 } catch (e: android.app.RecoverableSecurityException) {
                     val request = androidx.activity.result.IntentSenderRequest.Builder(e.userAction.actionIntent.intentSender).build()
                     deleteRequestLauncher.launch(request)
                 }
            } else {
                contentResolver.delete(song.uri, null, null)
                android.widget.Toast.makeText(this, "Deleted ${song.title}", android.widget.Toast.LENGTH_SHORT).show()
                viewModel.loadSongs()
                viewModel.onSongDeleted(song.id)
                viewModel.pendingDeleteSongId = null
            }
        } catch (e: Exception) {
            viewModel.pendingDeleteSongId = null
            android.widget.Toast.makeText(this, "Failed to delete: ${e.message}", android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    fun deleteMultipleSongs(songs: List<Song>) {
        if (songs.isEmpty()) return
        val songIds = songs.map { it.id }
        pendingDeleteSongIds = songIds
        try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                val uriList = songs.map { it.uri }
                val pendingIntent = android.provider.MediaStore.createDeleteRequest(contentResolver, uriList)
                val request = androidx.activity.result.IntentSenderRequest.Builder(pendingIntent.intentSender).build()
                deleteRequestLauncher.launch(request)
            } else {
                var deletedCount = 0
                for (song in songs) {
                    try {
                        contentResolver.delete(song.uri, null, null)
                        viewModel.onSongDeleted(song.id)
                        deletedCount++
                    } catch (e: Exception) {
                        // ignore individual failure
                    }
                }
                viewModel.loadSongs()
                pendingDeleteSongIds = null
                android.widget.Toast.makeText(this, "Deleted $deletedCount of ${songs.size} songs", android.widget.Toast.LENGTH_SHORT).show()
            }
        } catch (e: Exception) {
            pendingDeleteSongIds = null
            android.widget.Toast.makeText(this, "Failed to delete: ${e.message}", android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    fun showBatchDeleteConfirmationDialog(songs: List<Song>, onConfirmed: () -> Unit) {
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle("Delete ${songs.size} tracks?")
            .setMessage("Are you sure you want to permanently delete these ${songs.size} track(s) from your device?")
            .setPositiveButton("Delete") { _, _ ->
                onConfirmed()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    fun shareSongs(songs: List<Song>) {
        if (songs.isEmpty()) return
        try {
            if (songs.size == 1) {
                val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                    type = "audio/*"
                    putExtra(android.content.Intent.EXTRA_STREAM, songs[0].uri)
                    addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(android.content.Intent.createChooser(intent, "Share track"))
            } else {
                val uris = java.util.ArrayList(songs.map { it.uri })
                val intent = android.content.Intent(android.content.Intent.ACTION_SEND_MULTIPLE).apply {
                    type = "audio/*"
                    putParcelableArrayListExtra(android.content.Intent.EXTRA_STREAM, uris)
                    addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(android.content.Intent.createChooser(intent, "Share ${songs.size} tracks"))
            }
        } catch (e: Exception) {
            android.widget.Toast.makeText(this, "Failed to share: ${e.message}", android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    private var pendingTagEdit: PendingTagEdit? = null
    private data class PendingTagEdit(val song: Song, val title: String, val artist: String, val album: String)
    
    private val writeRequestLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            // Permission granted - retry the update
            pendingTagEdit?.let { edit ->
                viewModel.updateSongTagsForce(edit.song, edit.title, edit.artist, edit.album)
            }
            pendingTagEdit = null
        } else {
            android.widget.Toast.makeText(this, "Permission denied by user", android.widget.Toast.LENGTH_SHORT).show()
            pendingTagEdit = null
        }
    }
    
    // Image picker for custom album covers
    private var targetSongForCover: Song? = null
    
    // State for Folder Browsing
    private var currentFolder: String? = null
    
    // Scroll position persistence for Tracks tab
    private var tracksScrollPosition: android.os.Parcelable? = null
    
    private val imagePickerLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.GetContent()
    ) { uri ->
        uri?.let {
            targetSongForCover?.let { song ->
                viewModel.setCustomCover(song, it)
                // Refresh display
                viewModel.loadSongs()
            }
        }
    }

    // Notification permission launcher (Android 13+)
    private val notificationPermissionLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { _ -> }

    // Shake to Shuffle motion sensor detector
    private var shakeDetector: com.wayne.musicdeck.utils.ShakeDetector? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        // Apply Premium Theme Preference
        com.wayne.musicdeck.utils.ThemeHelper.applyTheme(this)
        
        super.onCreate(savedInstanceState)
        
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        handleDeckFileIntent(intent)

        // Initialize Shake to Shuffle
        shakeDetector = com.wayne.musicdeck.utils.ShakeDetector(this) {
            if (settingsManager.isShakeToShuffleEnabled) {
                val player = viewModel.mediaController.value
                if (player != null && player.mediaItemCount > 0) {
                    if (!player.shuffleModeEnabled) {
                        player.shuffleModeEnabled = true
                    }
                    settingsManager.isShuffleEnabled = true
                    player.seekToNextMediaItem()
                    com.wayne.musicdeck.utils.HapticManager.performShuffleHaptic(this)
                    android.widget.Toast.makeText(this, "Queue Shuffled", android.widget.Toast.LENGTH_SHORT).show()
                } else {
                    val currentSongs = viewModel.songs.value
                    if (!currentSongs.isNullOrEmpty()) {
                        viewModel.playSmartShuffled(currentSongs)
                        com.wayne.musicdeck.utils.HapticManager.performShuffleHaptic(this)
                        android.widget.Toast.makeText(this, "Smart Shuffle", android.widget.Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        onBackPressedDispatcher.addCallback(this) {
             if (isSelectionModeActive) {
                 exitSelectionMode()
                 return@addCallback
             }
             val tabLayout = binding.topBar.findViewById<com.google.android.material.tabs.TabLayout>(R.id.tabLayout)
             if (tabLayout.selectedTabPosition == 6 && currentFolder != null) { // Index 6 is Folders
                 currentFolder = null
                 showFoldersList()
             } else {
                 isEnabled = false
                 onBackPressedDispatcher.onBackPressed()
                 isEnabled = true
             }
        }

        setupRecyclerView()
        setupSelectionMode()
        // setupOneTimeEvents() removed

        // Automatic update check (throttled once per 24 hours, silent unless update available)
        if (updateManager.shouldAutoCheck()) {
            lifecycleScope.launch {
                updateManager.checkForUpdate().onSuccess { info ->
                    if (info.isUpdateAvailable && !isFinishing && !isDestroyed) {
                        updateManager.showUpdateDialog(this@MainActivity, info)
                    }
                }
            }
        }
        
        binding.fastScroller.attachBubble(binding.tvFastScrollBubble)
        val primaryFastScrollColor = com.google.android.material.color.MaterialColors.getColor(
            this,
            com.google.android.material.R.attr.colorPrimary,
            android.graphics.Color.WHITE
        )
        binding.fastScroller.setActiveColor(primaryFastScrollColor)

        binding.fastScroller.setListener(object : com.wayne.musicdeck.views.FastScrollerView.OnFastScrollListener {
            override fun onLetterSelected(letter: String) {
                val layoutManager = binding.recyclerView.layoutManager as? androidx.recyclerview.widget.LinearLayoutManager ?: return
                if (isViewingPlaylistDetails && ::playlistDetailAdapter.isInitialized) {
                    if (letter == "★") {
                        layoutManager.scrollToPositionWithOffset(0, 0)
                        return
                    }
                    val songs = playlistDetailAdapter.currentList
                    var targetSongIndex = songs.indexOfFirst { song ->
                        if (letter == "#") {
                            val fc = song.title.firstOrNull()?.uppercaseChar()
                            fc == null || !fc.isLetter()
                        } else {
                            song.title.startsWith(letter, ignoreCase = true)
                        }
                    }
                    if (targetSongIndex == -1 && letter != "#") {
                        val charTarget = letter.firstOrNull()?.uppercaseChar() ?: 'A'
                        targetSongIndex = songs.indexOfFirst { song ->
                            val fc = song.title.firstOrNull()?.uppercaseChar() ?: ' '
                            fc.isLetter() && fc > charTarget
                        }
                        if (targetSongIndex == -1 && songs.isNotEmpty()) {
                            val letterIdx = ('A'..'Z').indexOf(charTarget).coerceAtLeast(0)
                            targetSongIndex = ((letterIdx.toFloat() / 26f) * (songs.size - 1)).toInt().coerceIn(0, songs.size - 1)
                        }
                    }
                    if (targetSongIndex != -1) {
                        layoutManager.scrollToPositionWithOffset(targetSongIndex + 1, 0)
                    } else if (songs.isNotEmpty()) {
                        layoutManager.scrollToPositionWithOffset(songs.size, 0)
                    }
                } else {
                    if (letter == "★") {
                        layoutManager.scrollToPositionWithOffset(0, 0)
                        return
                    }
                    val currentList = adapter.currentList
                    var index = currentList.indexOfFirst { item ->
                        when(item) {
                            is com.wayne.musicdeck.SongListItem.Header -> item.letter == letter
                            is com.wayne.musicdeck.SongListItem.SongItem -> item.song.title.startsWith(letter, ignoreCase = true)
                            else -> false
                        }
                    }
                    if (index == -1 && letter != "#") {
                        val charTarget = letter.firstOrNull()?.uppercaseChar() ?: 'A'
                        index = currentList.indexOfFirst { item ->
                            when(item) {
                                is com.wayne.musicdeck.SongListItem.Header -> {
                                    val c = item.letter.firstOrNull() ?: ' '
                                    c.isLetter() && c > charTarget
                                }
                                is com.wayne.musicdeck.SongListItem.SongItem -> {
                                    val c = item.song.title.firstOrNull()?.uppercaseChar() ?: ' '
                                    c.isLetter() && c > charTarget
                                }
                                else -> false
                            }
                        }
                    }
                    if (index != -1) {
                        layoutManager.scrollToPositionWithOffset(index, 0)
                    }
                }
            }
        })
        
        // Sync List Scroll -> FastScroller Sidebar
        binding.recyclerView.addOnScrollListener(object : androidx.recyclerview.widget.RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: androidx.recyclerview.widget.RecyclerView, dx: Int, dy: Int) {
                super.onScrolled(recyclerView, dx, dy)
                val layoutManager = recyclerView.layoutManager as? androidx.recyclerview.widget.LinearLayoutManager ?: return
                val firstPos = layoutManager.findFirstVisibleItemPosition()
                
                if (firstPos != androidx.recyclerview.widget.RecyclerView.NO_POSITION) {
                    if (isViewingPlaylistDetails && ::playlistDetailAdapter.isInitialized) {
                        if (firstPos == 0) {
                            val headerView = layoutManager.findViewByPosition(0)
                            if (headerView != null && headerView.bottom <= (headerView.height / 2)) {
                                val song = playlistDetailAdapter.currentList.firstOrNull()
                                if (song != null) {
                                    val firstChar = song.title.firstOrNull()?.uppercaseChar()
                                    val letter = if (firstChar != null && firstChar.isLetter()) firstChar.toString() else "#"
                                    binding.fastScroller.setActiveLetter(letter)
                                } else {
                                    binding.fastScroller.setActiveLetter("★")
                                }
                            } else {
                                binding.fastScroller.setActiveLetter("★")
                            }
                        } else {
                            val song = playlistDetailAdapter.currentList.getOrNull(firstPos - 1)
                            if (song != null) {
                                val firstChar = song.title.firstOrNull()?.uppercaseChar()
                                val letter = if (firstChar != null && firstChar.isLetter()) firstChar.toString() else "#"
                                binding.fastScroller.setActiveLetter(letter)
                            }
                        }
                    } else {
                        val item = adapter.currentList.getOrNull(firstPos) ?: return
                        val letter = when (item) {
                            is com.wayne.musicdeck.SongListItem.Header -> item.letter
                            is com.wayne.musicdeck.SongListItem.SongItem -> {
                                val firstChar = item.song.title.firstOrNull()?.uppercaseChar()
                                if (firstChar != null && firstChar.isLetter()) firstChar.toString() else "#"
                            }
                            is com.wayne.musicdeck.SongListItem.FolderItem -> {
                                 val firstChar = item.name.firstOrNull()?.uppercaseChar()
                                 if (firstChar != null && firstChar.isLetter()) firstChar.toString() else "#"
                            }
                        }
                        binding.fastScroller.setActiveLetter(letter)
                    }
                }
            }
        })
        
        var isFirstLoad = true
        viewModel.songs.observe(this) { songs ->
            adapter.submitList(processHeaders(songs), Runnable {
                if (isFirstLoad) {
                    val prefs = getSharedPreferences("ui_state", MODE_PRIVATE)
                    val savedPosition = prefs.getInt("tracks_scroll_position", 0)
                    if (savedPosition > 0) {
                        (binding.recyclerView.layoutManager as? LinearLayoutManager)
                            ?.scrollToPositionWithOffset(savedPosition, 0)
                    }
                    isFirstLoad = false
                }
            })
            restoreLastSong(songs)
            // Update song count in header
            binding.tvSongCount.text = "${songs.size} songs"
        }
        
        // Observe tag edit permission requests (Android 10+)
        viewModel.tagEditPermissionRequest.observe(this) { request ->
            if (request != null && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                try {
                    val uri = android.content.ContentUris.withAppendedId(
                        android.provider.MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                        request.song.id
                    )
                    val writeRequest = android.provider.MediaStore.createWriteRequest(contentResolver, listOf(uri))
                    pendingTagEdit = PendingTagEdit(request.song, request.title, request.artist, request.album)
                    writeRequestLauncher.launch(
                        androidx.activity.result.IntentSenderRequest.Builder(writeRequest.intentSender).build()
                    )
                } catch (e: Exception) {
                    android.widget.Toast.makeText(this, "Cannot request permission: ${e.message}", android.widget.Toast.LENGTH_LONG).show()
                }
                viewModel.clearTagEditPermissionRequest()
            } else if (request != null) {
                // Pre-Android 11, just show error (shouldn't hit this path normally)
                android.widget.Toast.makeText(this, "Tag editing not supported on this Android version", android.widget.Toast.LENGTH_LONG).show()
                viewModel.clearTagEditPermissionRequest()
            }
        }
        
        adapter.onSongMenuClick = { song, action ->
            when (action) {
                "show_menu" -> showPlaylistSongOptions(song)
                "details" -> showSongDetailsDialog(song)
                "edit" -> TagEditorFragment.newInstance(song.id).show(supportFragmentManager, "TagEditor")
                "add_to_playlist" -> showAddToPlaylistDialog(song)
                "remove_from_playlist" -> { /* Handled in PlaylistDetailFragment usually, but if here... */ }
                "delete" -> showDeleteConfirmationDialog(song)
                "share" -> shareSong(song)
                else -> {
                    // Handle other actions
                }
            }
        }

        viewModel.mediaController.observe(this) { controller ->
            controller?.let { player ->
                // Setup Mini Player Controls
                binding.miniPlayer.btnMiniPlayPause.setOnClickListener {
                    if (player.mediaItemCount == 0) {
                        playLastSong()
                    } else if (player.isPlaying) {
                        player.pause()
                    } else {
                        player.play()
                    }
                }

                binding.miniPlayer.root.setOnClickListener {
                    if (player.mediaItemCount == 0) {
                        playLastSong(autoPlay = false)
                    }
                    PlayerBottomSheetFragment().show(supportFragmentManager, "PlayerBottomSheet")
                }
                
                binding.miniPlayer.btnMiniNext.setOnClickListener {
                    if (player.mediaItemCount == 0) {
                        playLastSong()
                    } else {
                        player.seekToNext()
                    }
                }

                // Progress Update Runnable
                val progressRunnable = object : Runnable {
                    override fun run() {
                        if (player.isPlaying) {
                            val progress = if (player.duration > 0) {
                                (player.currentPosition * 100 / player.duration).toInt()
                            } else 0
                            binding.miniPlayer.miniPlayerProgress.progress = progress
                            binding.miniPlayer.miniPlayerProgress.postDelayed(this, 1000)
                        }
                    }
                }

                // Add Listener for updates
                player.addListener(object : Player.Listener {
                    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                        updateMiniPlayer(mediaItem)
                        // Save new song path when auto-advancing
                        mediaItem?.mediaId?.let { path ->
                            viewModel.lastPlayedSongPath = path
                            viewModel.lastPlayedPosition = 0
                            adapter.currentlyPlayingPath = path
                        }
                    }

                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        updatePlayPauseIcon(isPlaying)
                        adapter.isPlaying = isPlaying
                        
                        if (isPlaying) {
                            binding.miniPlayer.miniPlayerProgress.post(progressRunnable)
                        } else {
                            binding.miniPlayer.miniPlayerProgress.removeCallbacks(progressRunnable)
                            viewModel.savePosition()
                        }
                    }
                    
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (playbackState == Player.STATE_READY && player.isPlaying) {
                           updatePlayPauseIcon(true)
                           updateMiniPlayer(player.currentMediaItem)
                           binding.miniPlayer.miniPlayerProgress.post(progressRunnable)
                        }
                    }
                })
                
                // Initial update
                updateMiniPlayer(player.currentMediaItem)
                updatePlayPauseIcon(player.isPlaying)
                if (player.isPlaying) binding.miniPlayer.miniPlayerProgress.post(progressRunnable)
                
                // Sync currently playing song path to adapter for highlight
                val currentPath = player.currentMediaItem?.mediaId
                if (currentPath != null) {
                    adapter.currentlyPlayingPath = currentPath
                } else {
                    val lastPath = viewModel.lastPlayedSongPath
                    if (lastPath != null) {
                        adapter.currentlyPlayingPath = lastPath
                    }
                }
            }
        }
        
        viewModel.initializeController()
        setupDevInfo()
        setupSearch() // Includes Sort
        setupPlaybackControls()
        setupActionGrid()
        setupPermissions()
        setupTabs()
        setupPersonalizedHeader()
        
        viewModel.favorites.observe(this) {
            updateMiniPlayerFavoriteIcon()
        }

        lifecycleScope.launch {
            com.wayne.musicdeck.audio.UsbDacManager.dacState.collect { dacState ->
                updateMiniPlayerAudioBadge(dacState)
            }
        }
    }
    
    private lateinit var artistAdapter: ArtistAdapter
    private lateinit var albumAdapter: AlbumAdapter
    
    private var isPlaylistTab = false
    private lateinit var playlistAdapter: PlaylistAdapter
    private lateinit var playlistDetailAdapter: PlaylistDetailAdapter
    private var playlistTouchHelper: androidx.recyclerview.widget.ItemTouchHelper? = null
    
    private var isViewingPlaylistDetails = false
    private var currentViewingPlaylistId = -1L
    private var isViewingArtistDetails = false
    private var isViewingAlbumDetails = false
    private var isViewingHiddenTab = false

    private fun setupTabs() {
        val tabLayout = binding.topBar.findViewById<com.google.android.material.tabs.TabLayout>(R.id.tabLayout)
        tabLayout.removeAllTabs() // Clear existing if any cache
        tabLayout.addTab(tabLayout.newTab().setText("Tracks"))
        tabLayout.addTab(tabLayout.newTab().setText("Artists"))
        tabLayout.addTab(tabLayout.newTab().setText("Albums"))
        tabLayout.addTab(tabLayout.newTab().setText("Playlists"))
        tabLayout.addTab(tabLayout.newTab().setText("Favorites"))
        tabLayout.addTab(tabLayout.newTab().setText("Most Played"))
        tabLayout.addTab(tabLayout.newTab().setText("Folders"))
        tabLayout.addTab(tabLayout.newTab().setText("Hidden"))
        
        // Initialize Adapters
        artistAdapter = ArtistAdapter { artist ->
            // Show songs for this artist
            isViewingArtistDetails = true
            isViewingAlbumDetails = false
            isViewingPlaylistDetails = false
            playlistTouchHelper?.attachToRecyclerView(null)
            
            val artistSongs = viewModel.songs.value?.filter { it.artist == artist.name } ?: emptyList()
            adapter.submitList(processHeaders(artistSongs))
            binding.recyclerView.adapter = adapter
            
            binding.fastScroller.visibility = View.VISIBLE
            binding.fabAddPlaylist.visibility = View.GONE
            
            android.widget.Toast.makeText(this, "Artist: ${artist.name}", android.widget.Toast.LENGTH_SHORT).show()
        }
        
        albumAdapter = AlbumAdapter { album ->
            // Show songs for this album
            isViewingAlbumDetails = true
            isViewingArtistDetails = false
            isViewingPlaylistDetails = false
            playlistTouchHelper?.attachToRecyclerView(null)
            
            val albumSongs = viewModel.songs.value?.filter { it.albumId == album.id } ?: emptyList()
            // Sort by track number if available, but we don't parse it yet. Default to title.
            adapter.submitList(processHeaders(albumSongs))
            binding.recyclerView.adapter = adapter
            
            binding.fastScroller.visibility = View.VISIBLE
            binding.fabAddPlaylist.visibility = View.GONE
            
            android.widget.Toast.makeText(this, "Album: ${album.name}", android.widget.Toast.LENGTH_SHORT).show()
        }
        
        playlistAdapter = PlaylistAdapter(
            coroutineScope = lifecycleScope,
            getPreviewPaths = { id -> viewModel.getPlaylistPreview(id) },
            onPlaylistClick = { playlist ->
                isViewingPlaylistDetails = true
                currentViewingPlaylistId = playlist.id
                binding.fabAddPlaylist.visibility = View.GONE
                
                // Toggle Toolbar
                binding.mainHeader.visibility = View.GONE
                binding.playlistToolbar.root.visibility = View.VISIBLE
                binding.playlistToolbar.tvPlaylistTitle.text = playlist.name
                
                binding.playlistToolbar.btnBack.setOnClickListener {
                     onBackPressedDispatcher.onBackPressed()
                }
                
                binding.playlistToolbar.btnMenu.setOnClickListener {
                     // Playlist Options Bottom Sheet
                     val sheet = PlaylistOptionsBottomSheet.newInstance(playlist.name)
                     sheet.onAction = { action ->
                        when (action) {
                            "rename" -> showRenamePlaylistDialog(playlist)
                            "queue" -> {
                                val songs = viewModel.getPlaylistSongs(playlist.id).value
                                if (!songs.isNullOrEmpty()) {
                                    viewModel.addToQueue(songs)
                                    android.widget.Toast.makeText(this@MainActivity, "Added to queue", android.widget.Toast.LENGTH_SHORT).show()
                                } else {
                                     android.widget.Toast.makeText(this@MainActivity, "Playlist is empty", android.widget.Toast.LENGTH_SHORT).show()
                                }
                            }
                            "delete" -> {
                                viewModel.deletePlaylist(playlist)
                                onBackPressedDispatcher.onBackPressed()
                            }
                        }
                     }
                     sheet.show(supportFragmentManager, "PlaylistOptions")
                }

                // Initialize Detail Adapter
                playlistDetailAdapter = PlaylistDetailAdapter(
                    playlist = playlist,
                    onPlayAllClick = {
                        val songs = playlistDetailAdapter.currentList
                        if (songs.isNotEmpty()) {
                             viewModel.playPlaylist(songs, 0)
                             // Auto-restart as requested
                             viewModel.mediaController.value?.repeatMode = Player.REPEAT_MODE_ALL
                        }
                    },
                    onHeaderMenuClick = {
                         // Header 3-dots: Same as toolbar or just select?
                         // User said "clicking three vertical lines leads to options". Toolbar has lines. Header has dots.
                         // Maybe Header dots is "Select" or "Sort"? defaulting to toolbar options for now
                         binding.playlistToolbar.btnMenu.performClick()
                    },
                    onItemClick = { song ->
                         val currentList = playlistDetailAdapter.currentList
                         val index = currentList.indexOf(song)
                         if (index != -1) {
                             viewModel.playPlaylist(currentList, index)
                         }
                    },
                    onMoreClick = { song -> showPlaylistSongOptions(song) }
                )
                
                // Drag reordering for playlist details is handled via playlist management
                
                binding.recyclerView.adapter = playlistDetailAdapter
                
                viewModel.getPlaylistSongs(playlist.id).observe(this) { songs ->
                    if (isViewingPlaylistDetails && currentViewingPlaylistId == playlist.id) {
                         playlistDetailAdapter.submitList(songs)
                         binding.fastScroller.visibility = View.VISIBLE
                         binding.fastScroller.setActiveLetter("★")
                    }
                }
            },
            onPlaylistMenuClick = { playlist ->
                 val sheet = PlaylistOptionsBottomSheet.newInstance(playlist.name)
                 sheet.onAction = { action ->
                    when (action) {
                        "rename" -> showRenamePlaylistDialog(playlist)
                        "queue" -> {
                            val songs = viewModel.getPlaylistSongs(playlist.id).value
                            if (!songs.isNullOrEmpty()) {
                                viewModel.addToQueue(songs)
                                android.widget.Toast.makeText(this@MainActivity, "Added to queue", android.widget.Toast.LENGTH_SHORT).show()
                            } else {
                                 android.widget.Toast.makeText(this@MainActivity, "Playlist is empty", android.widget.Toast.LENGTH_SHORT).show()
                            }
                        }
                        "delete" -> {
                            viewModel.deletePlaylist(playlist)
                            // No need to onBackPressed here as we are in the list view
                        }
                    }
                 }
                 sheet.show(supportFragmentManager, "PlaylistListOptions")
            }
        )
        
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (isViewingPlaylistDetails) {
                    isViewingPlaylistDetails = false
                    isPlaylistTab = true
                    playlistTouchHelper?.attachToRecyclerView(null)
                    binding.recyclerView.adapter = playlistAdapter
                    // binding.fastScroller.visibility = View.GONE (or manage per context)
                    // This was likely in handleSongMenuAction or similar
                    // Checking line 637 context: Unresolved reference alphabetIndex.
                    // I'll just replace it.
                    binding.fastScroller.visibility = View.VISIBLE
                    binding.mainHeader.visibility = View.VISIBLE
                    binding.playlistToolbar.root.visibility = View.GONE
                    binding.fastScroller.visibility = View.GONE
                    binding.fabAddPlaylist.visibility = View.VISIBLE
                    viewModel.loadPlaylists() 
                } else if (isViewingArtistDetails) {
                    isViewingArtistDetails = false
                binding.recyclerView.adapter = artistAdapter
                    binding.fastScroller.visibility = View.GONE
                    artistAdapter.submitList(viewModel.artists.value)
                } else if (isViewingAlbumDetails) {
                    isViewingAlbumDetails = false
                    binding.recyclerView.adapter = albumAdapter
                    binding.fastScroller.visibility = View.GONE
                    albumAdapter.submitList(viewModel.albums.value)
                } else if (tabLayout.selectedTabPosition != 0) {
                    tabLayout.getTabAt(0)?.select()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                    isEnabled = true
                }
            }
        })

        tabLayout.addOnTabSelectedListener(object : com.google.android.material.tabs.TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: com.google.android.material.tabs.TabLayout.Tab?) {
                val position = tab?.position ?: 0
                // Save tab selection persistently
                getSharedPreferences("ui_state", MODE_PRIVATE).edit().putInt("last_selected_tab", position).apply()
                
                // Reset states
                isViewingPlaylistDetails = false
                isViewingArtistDetails = false
                isViewingAlbumDetails = false
                isViewingHiddenTab = false
                currentFolder = null // Reset folder context when switching tabs
                adapter.showRemoveFromPlaylistOption = false
                playlistTouchHelper?.attachToRecyclerView(null)
                
                when (position) {
                    0 -> { // Tracks
                        isPlaylistTab = false
                        currentViewingPlaylistId = -1L
                        binding.recyclerView.adapter = adapter
                        adapter.submitList(processHeaders(viewModel.songs.value ?: emptyList()))
                        binding.fastScroller.visibility = View.VISIBLE
                        binding.fabAddPlaylist.visibility = View.GONE
                        
                        // Restore scroll position from transition cache if available
                        tracksScrollPosition?.let { savedPosition ->
                            binding.recyclerView.post {
                                binding.recyclerView.layoutManager?.onRestoreInstanceState(savedPosition)
                            }
                        }
                    }
                    1 -> { // Artists
                        isPlaylistTab = false
                        binding.recyclerView.adapter = artistAdapter
                        binding.fastScroller.visibility = View.GONE 
                        binding.fabAddPlaylist.visibility = View.GONE
                        
                        viewModel.artists.observe(this@MainActivity) { artists ->
                            if (tabLayout.selectedTabPosition == 1 && !isViewingArtistDetails) {
                                artistAdapter.submitList(artists)
                            }
                        }
                    }
                    2 -> { // Albums
                        isPlaylistTab = false
                        binding.recyclerView.adapter = albumAdapter
                        binding.fastScroller.visibility = View.GONE
                        binding.fabAddPlaylist.visibility = View.GONE
                        
                        viewModel.albums.observe(this@MainActivity) { albums ->
                            if (tabLayout.selectedTabPosition == 2 && !isViewingAlbumDetails) {
                                albumAdapter.submitList(albums)
                            }
                        }
                    }
                    3 -> { // Playlists
                        isPlaylistTab = true
                        binding.recyclerView.adapter = playlistAdapter
                        binding.fastScroller.visibility = View.GONE
                        binding.fabAddPlaylist.visibility = View.VISIBLE
                        viewModel.loadPlaylists()
                        
                        viewModel.playlists.observe(this@MainActivity) { playlists ->
                            if (tabLayout.selectedTabPosition == 3 && !isViewingPlaylistDetails) {
                                playlistAdapter.submitList(playlists)
                            }
                        }
                    }
                    4 -> { // Favorites
                        isPlaylistTab = false 
                        binding.fastScroller.visibility = View.GONE
                        binding.fabAddPlaylist.visibility = View.GONE
                        
                        viewModel.favorites.observe(this@MainActivity) { favs ->
                            if (tabLayout.selectedTabPosition == 4) {
                                adapter.submitList(processHeaders(favs))
                                binding.recyclerView.adapter = adapter
                                if (favs.isEmpty()) {
                                    android.widget.Toast.makeText(this@MainActivity, "No favorites yet!", android.widget.Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                    }
                    5 -> { // Most Played
                        isPlaylistTab = false 
                        binding.fastScroller.visibility = View.GONE
                        binding.fabAddPlaylist.visibility = View.GONE
                        
                        viewModel.loadMostPlayed()
                        
                        viewModel.mostPlayed.observe(this@MainActivity) { songs ->
                            if (tabLayout.selectedTabPosition == 5) {
                                // Direct mapping to preserve play count order (no headers)
                                val items = songs.map { com.wayne.musicdeck.SongListItem.SongItem(it) }
                                adapter.submitList(items)
                                binding.recyclerView.adapter = adapter
                            }
                        }
                    }
                    6 -> { // Folders
                        isPlaylistTab = false
                        binding.fastScroller.visibility = View.GONE
                        binding.fabAddPlaylist.visibility = View.GONE
                        currentFolder = null
                        showFoldersList()
                    }
                    7 -> { // Hidden Songs
                        isPlaylistTab = false
                        isViewingHiddenTab = true
                        binding.fastScroller.visibility = View.GONE
                        binding.fabAddPlaylist.visibility = View.GONE
                        
                        viewModel.hiddenSongs.observe(this@MainActivity) { hiddenSongs ->
                            val tabLayout2 = binding.topBar.findViewById<com.google.android.material.tabs.TabLayout>(R.id.tabLayout)
                            if (tabLayout2.selectedTabPosition == 7) {
                                if (hiddenSongs.isEmpty()) {
                                    adapter.submitList(emptyList())
                                    binding.recyclerView.adapter = adapter
                                    android.widget.Toast.makeText(this@MainActivity, "No hidden songs", android.widget.Toast.LENGTH_SHORT).show()
                                } else {
                                    val items = hiddenSongs.map { com.wayne.musicdeck.SongListItem.SongItem(it) }
                                    adapter.submitList(items)
                                    binding.recyclerView.adapter = adapter
                                }
                            }
                        }
                    }
                }
            }
            override fun onTabUnselected(tab: com.google.android.material.tabs.TabLayout.Tab?) {
                // Save scroll position when leaving Tracks tab
                if (tab?.position == 0) {
                    tracksScrollPosition = binding.recyclerView.layoutManager?.onSaveInstanceState()
                }
            }
            override fun onTabReselected(tab: com.google.android.material.tabs.TabLayout.Tab?) {}
        })
        
        binding.fabAddPlaylist.setOnClickListener {
            showCreatePlaylistDialog()
        }
        
        // Restore last selected tab
        val lastTab = getSharedPreferences("ui_state", MODE_PRIVATE).getInt("last_selected_tab", 0)
        tabLayout.post {
            tabLayout.getTabAt(lastTab)?.select()
        }
    }

    private fun showCreatePlaylistDialog() {
        val sheet = InputBottomSheetFragment.newInstance(
            title = "New Playlist",
            hint = "Playlist Name",
            positiveButtonText = "Create"
        )
        sheet.onSaveListener = { name ->
            viewModel.createPlaylist(name)
            android.widget.Toast.makeText(this, "Created $name", android.widget.Toast.LENGTH_SHORT).show()
        }
        sheet.show(supportFragmentManager, "CreatePlaylistSheet")
    }
    
    private fun showRenamePlaylistDialog(playlist: com.wayne.musicdeck.data.Playlist) {
        val sheet = InputBottomSheetFragment.newInstance(
            title = "Rename Playlist",
            hint = "Playlist Name",
            initialValue = playlist.name,
            positiveButtonText = "Save"
        )
        sheet.onSaveListener = { name ->
             val updated = playlist.copy(name = name)
             viewModel.updatePlaylist(updated)
             android.widget.Toast.makeText(this, "Renamed to $name", android.widget.Toast.LENGTH_SHORT).show()
        }
        sheet.show(supportFragmentManager, "RenamePlaylistSheet")
    }

    private var targetPlaylistForImage: com.wayne.musicdeck.data.Playlist? = null
    
    private val pickImageLauncher = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.GetContent()) { uri ->
        uri?.let {
            val playlist = targetPlaylistForImage ?: return@let
            // Save image locally or use URI directly (requires persistence permission issues). 
            // Better to copy to app internal storage
             try {
                val inputStream = contentResolver.openInputStream(it)
                val file = java.io.File(filesDir, "playlist_${playlist.id}_cover.jpg")
                val outputStream = java.io.FileOutputStream(file)
                inputStream?.copyTo(outputStream)
                inputStream?.close()
                outputStream.close()
                
                val updated = playlist.copy(imagePath = file.absolutePath)
                viewModel.updatePlaylist(updated)
                viewModel.loadPlaylists() // Refresh list to show the updated cover
                android.widget.Toast.makeText(this, "Cover Updated!", android.widget.Toast.LENGTH_SHORT).show()
             } catch (e: Exception) {
                 android.widget.Toast.makeText(this, "Failed to set cover", android.widget.Toast.LENGTH_SHORT).show()
             }
        }
    }
    
    private fun pickPlaylistImage(playlist: com.wayne.musicdeck.data.Playlist) {
        targetPlaylistForImage = playlist
        pickImageLauncher.launch("image/*")
    }
    

    
    private fun setupPersonalizedHeader() {
        val userName = settingsManager.userName
        
        if (userName.isNullOrEmpty()) {
            // First run - ask for name
            showNameDialog()
        } else {
            // Set personalized greeting
            updateHeaderWithName(userName)
        }
        
        // Long-press header to change name
        binding.tvMyMusic.setOnLongClickListener {
            showNameDialog()
            true
        }
    }
    
    private fun showNameDialog() {
        val sheet = InputBottomSheetFragment.newInstance(
            title = "What's your name?",
            hint = "Your name",
            initialValue = settingsManager.userName ?: ""
        )
        sheet.onSaveListener = { name ->
            settingsManager.userName = name
            updateHeaderWithName(name)
            android.widget.Toast.makeText(this, "Welcome, $name!", android.widget.Toast.LENGTH_SHORT).show()
        }
        sheet.show(supportFragmentManager, "NameDialog")
    }
    
    private fun updateHeaderWithName(name: String) {
        binding.tvMyMusic.text = if (name.isNullOrEmpty() || name == "My Music") "My Music" else "$name's Music"
    }

    // setupMoreMenu removed
    // setupRescan removed
    
    // Cleaned up legacy index code

    private fun setupSearch() {
        // Search opens full-screen modern search bottom sheet
        binding.btnSearch.setOnClickListener {
            val searchSheet = SearchBottomSheet.newInstance()
            searchSheet.onSongClick = { song ->
                // Play the selected song
                val controller = viewModel.mediaController.value
                if (controller != null) {
                    val allSongs = viewModel.songs.value ?: listOf(song)
                    val startIndex = allSongs.indexOfFirst { it.data == song.data }.coerceAtLeast(0)
                    viewModel.playPlaylist(allSongs, startIndex)
                }
            }
            searchSheet.show(supportFragmentManager, "SearchBottomSheet")
        }
    }
    
    private fun setupPlaybackControls() {
        // Play All icon - plays in current sort order
        binding.ivPlayAll.setOnClickListener {
            val songs = viewModel.songs.value
            if (songs.isNullOrEmpty()) {
                android.widget.Toast.makeText(this, "No songs available", android.widget.Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            viewModel.playPlaylist(songs, 0)
            android.widget.Toast.makeText(this, "Playing ${songs.size} songs", android.widget.Toast.LENGTH_SHORT).show()
        }
        
        // Shuffle text - Smart Anti-Repeat Shuffle
        binding.tvShuffle.setOnClickListener {
            val songs = viewModel.songs.value
            if (songs.isNullOrEmpty()) {
                android.widget.Toast.makeText(this, "No songs available", android.widget.Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            viewModel.playSmartShuffled(songs)
            android.widget.Toast.makeText(this, "Smart Shuffle • ${songs.size} songs", android.widget.Toast.LENGTH_SHORT).show()
        }
        
        // List Menu: Multi-select + Sort Order
        binding.btnListMenu.setOnClickListener { view ->
            showListMenu(view)
        }
    }

    private fun showListMenu(anchor: android.view.View) {
        val popupView = layoutInflater.inflate(R.layout.popup_list_menu, null)
        val popupWindow = android.widget.PopupWindow(
            popupView,
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
            true
        ).apply {
            elevation = 0f
            isOutsideTouchable = true
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
            animationStyle = android.R.style.Animation_Dialog
        }

        popupView.findViewById<android.view.View>(R.id.menuMultiSelect).setOnClickListener {
            popupWindow.dismiss()
            enterSelectionMode()
        }

        popupView.findViewById<android.view.View>(R.id.menuSortOrder).setOnClickListener {
            popupWindow.dismiss()
            showSortOrderDialog()
        }

        popupView.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(0, android.view.View.MeasureSpec.UNSPECIFIED),
            android.view.View.MeasureSpec.makeMeasureSpec(0, android.view.View.MeasureSpec.UNSPECIFIED)
        )
        val padPx = (6 * resources.displayMetrics.density).toInt()
        val xOffset = -(popupView.measuredWidth - anchor.width) + padPx
        popupWindow.showAsDropDown(anchor, xOffset, 0)
    }

    private fun showSortOrderDialog() {
        val sortOptions = arrayOf("Song title", "Date added", "Artist", "Duration")
        val checkedIndex = when (currentSortOption) {
            MainViewModel.SortOption.TITLE -> 0
            MainViewModel.SortOption.DATE_ADDED -> 1
            MainViewModel.SortOption.ARTIST -> 2
            MainViewModel.SortOption.DURATION -> 3
        }
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle("Sort Order")
            .setSingleChoiceItems(sortOptions, checkedIndex) { dialog, which ->
                when (which) {
                    0 -> {
                        currentSortOption = MainViewModel.SortOption.TITLE
                        viewModel.sortSongs(MainViewModel.SortOption.TITLE)
                        refreshSongList()
                        android.widget.Toast.makeText(this, "Sorted by title", android.widget.Toast.LENGTH_SHORT).show()
                    }
                    1 -> {
                        currentSortOption = MainViewModel.SortOption.DATE_ADDED
                        viewModel.sortSongs(MainViewModel.SortOption.DATE_ADDED)
                        refreshSongList()
                        android.widget.Toast.makeText(this, "Sorted by date added", android.widget.Toast.LENGTH_SHORT).show()
                    }
                    2 -> {
                        currentSortOption = MainViewModel.SortOption.ARTIST
                        viewModel.sortSongs(MainViewModel.SortOption.ARTIST)
                        refreshSongList()
                        android.widget.Toast.makeText(this, "Sorted by artist", android.widget.Toast.LENGTH_SHORT).show()
                    }
                    3 -> {
                        currentSortOption = MainViewModel.SortOption.DURATION
                        viewModel.sortSongs(MainViewModel.SortOption.DURATION)
                        refreshSongList()
                        android.widget.Toast.makeText(this, "Sorted by duration", android.widget.Toast.LENGTH_SHORT).show()
                    }
                }
                dialog.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // --- Multi-Select Mode ---
    private var isSelectionModeActive = false
    private var wasMiniPlayerVisibleBeforeSelection = false

    private fun setupSelectionMode() {
        // Handle gesture navigation / 3-button navigation bar insets
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(binding.selectionBottomBar.root) { view, windowInsets ->
            val navInsets = windowInsets.getInsets(androidx.core.view.WindowInsetsCompat.Type.navigationBars())
            view.setPadding(
                view.paddingLeft,
                view.paddingTop,
                view.paddingRight,
                navInsets.bottom
            )
            windowInsets
        }

        adapter.onSelectionChanged = { selectedCount, totalCount ->
            updateSelectionUi(selectedCount, totalCount)
        }

        binding.selectionHeader.btnCancelSelection.setOnClickListener {
            exitSelectionMode()
        }

        binding.selectionHeader.btnSelectAll.setOnClickListener {
            val totalSongs = adapter.currentList.count { it is SongListItem.SongItem }
            if (adapter.selectedSongIds.size == totalSongs && totalSongs > 0) {
                adapter.deselectAll()
            } else {
                adapter.selectAll()
            }
        }

        binding.selectionBottomBar.btnActionDelete.setOnClickListener {
            val selected = adapter.getSelectedSongs()
            if (selected.isEmpty()) {
                android.widget.Toast.makeText(this, "No tracks selected", android.widget.Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            showBatchDeleteConfirmationDialog(selected) {
                deleteMultipleSongs(selected)
                exitSelectionMode()
            }
        }

        binding.selectionBottomBar.btnActionAddToPlaylist.setOnClickListener {
            val selected = adapter.getSelectedSongs()
            if (selected.isEmpty()) {
                android.widget.Toast.makeText(this, "No tracks selected", android.widget.Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            AddToPlaylistBottomSheet.newInstance(selected).show(supportFragmentManager, "AddToPlaylist")
            exitSelectionMode()
        }

        binding.selectionBottomBar.btnActionAddToQueue.setOnClickListener {
            val selected = adapter.getSelectedSongs()
            if (selected.isEmpty()) {
                android.widget.Toast.makeText(this, "No tracks selected", android.widget.Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            viewModel.addToQueue(selected)
            android.widget.Toast.makeText(this, "Added ${selected.size} track(s) to play queue", android.widget.Toast.LENGTH_SHORT).show()
            exitSelectionMode()
        }

        binding.selectionBottomBar.btnActionShare.setOnClickListener {
            val selected = adapter.getSelectedSongs()
            if (selected.isEmpty()) {
                android.widget.Toast.makeText(this, "No tracks selected", android.widget.Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            shareSongs(selected)
            exitSelectionMode()
        }
    }

    private fun enterSelectionMode() {
        isSelectionModeActive = true
        binding.mainHeader.visibility = android.view.View.GONE
        binding.selectionHeader.root.visibility = android.view.View.VISIBLE
        wasMiniPlayerVisibleBeforeSelection = binding.miniPlayer.root.visibility == android.view.View.VISIBLE
        binding.miniPlayer.root.visibility = android.view.View.GONE
        binding.selectionBottomBar.root.visibility = android.view.View.VISIBLE

        adapter.isSelectionMode = true
        val totalSongs = adapter.currentList.count { it is SongListItem.SongItem }
        updateSelectionUi(0, totalSongs)
    }

    private fun exitSelectionMode() {
        isSelectionModeActive = false
        adapter.isSelectionMode = false
        binding.selectionHeader.root.visibility = android.view.View.GONE
        binding.selectionBottomBar.root.visibility = android.view.View.GONE
        binding.mainHeader.visibility = android.view.View.VISIBLE

        val hasCurrentSong = viewModel.mediaController.value?.currentMediaItem != null
        val hasRestoredSong = !viewModel.lastPlayedSongPath.isNullOrEmpty()
        if (wasMiniPlayerVisibleBeforeSelection || hasCurrentSong || hasRestoredSong) {
            binding.miniPlayer.root.visibility = android.view.View.VISIBLE
        }
    }

    private fun updateSelectionUi(selectedCount: Int, totalCount: Int) {
        val allSelected = selectedCount == totalCount && totalCount > 0
        binding.selectionHeader.btnSelectAll.text = if (allSelected) "Deselect All" else "Select All"

        val hasSelection = selectedCount > 0
        val alpha = if (hasSelection) 1.0f else 0.38f

        binding.selectionBottomBar.btnActionDelete.apply {
            isEnabled = hasSelection
            this.alpha = alpha
        }
        binding.selectionBottomBar.btnActionAddToPlaylist.apply {
            isEnabled = hasSelection
            this.alpha = alpha
        }
        binding.selectionBottomBar.btnActionAddToQueue.apply {
            isEnabled = hasSelection
            this.alpha = alpha
        }
        binding.selectionBottomBar.btnActionShare.apply {
            isEnabled = hasSelection
            this.alpha = alpha
        }
    }
    
    // Track current sort option for header logic
    private var currentSortOption: MainViewModel.SortOption = MainViewModel.SortOption.TITLE
    
    // Refresh song list respecting current sort (with or without headers)
    private fun refreshSongList() {
        val songs = viewModel.songs.value ?: return
        if (currentSortOption == MainViewModel.SortOption.TITLE) {
            adapter.submitList(processHeaders(songs))
        } else {
            // No headers for non-title sorts - show flat list
            adapter.submitList(songs.map { SongListItem.SongItem(it) })
        }
    }
    
    private fun setupActionGrid() {
        // Dynamic Card Coloring: Prevent visual clashes when theme matches card color
        val currentTheme = com.wayne.musicdeck.utils.ThemeHelper.getTheme(this)
        val violetColor = androidx.core.content.ContextCompat.getColor(this, R.color.colorViolet)
        
        // 1. Sleep Timer (Default: Neon/Green)
        if (currentTheme == com.wayne.musicdeck.utils.ThemeHelper.THEME_NEON) {
            // If theme is Neon, Sleep Timer card would blend in. Change it to Violet.
            binding.cardSleepTimer.setCardBackgroundColor(violetColor)
        } else {
            // Otherwise keep its distinct Neon color
            binding.cardSleepTimer.setCardBackgroundColor(androidx.core.content.ContextCompat.getColor(this, R.color.colorNeon))
        }
        
        // 2. Favorites (Default: Rose/Pink)
        if (currentTheme == com.wayne.musicdeck.utils.ThemeHelper.THEME_ROSE) {
            binding.cardFavorites.setCardBackgroundColor(violetColor)
        } else {
            binding.cardFavorites.setCardBackgroundColor(androidx.core.content.ContextCompat.getColor(this, R.color.colorRose))
        }
        
        // 3. Tools (Default: Ocean/Blue)
        if (currentTheme == com.wayne.musicdeck.utils.ThemeHelper.THEME_OCEAN) {
            binding.cardTools.setCardBackgroundColor(violetColor)
        } else {
            binding.cardTools.setCardBackgroundColor(androidx.core.content.ContextCompat.getColor(this, R.color.colorOcean))
        }

        // Equalizer Card (Violet) - always visible as requested
        binding.cardEqualizer.visibility = android.view.View.VISIBLE
        binding.cardEqualizer.setOnClickListener {
             val controller = viewModel.mediaController.value
             val sessionId = controller?.connectedToken?.extras?.getInt("AUDIO_SESSION_ID", 0) ?: 0
             
             if (sessionId != 0) {
                 EqualizerBottomSheet.newInstance(sessionId).show(supportFragmentManager, "EqBottomSheet")
             } else {
                 android.widget.Toast.makeText(this, "Start playback to use Equalizer", android.widget.Toast.LENGTH_SHORT).show()
             }
        }
        
        // Sleep Timer Card (Mint)
        binding.cardSleepTimer.setOnClickListener {
             SleepTimerBottomSheetFragment().show(supportFragmentManager, "SleepTimerSheet")
        }
        
        // Favorites Card (Rose)
        binding.cardFavorites.setOnClickListener {
             // Switch to Favorites Tab (Index 4)
             binding.tabLayout.getTabAt(4)?.select()
             android.widget.Toast.makeText(this, "Showing Favorites", android.widget.Toast.LENGTH_SHORT).show()
        }
        
        // Tools/Drive Card (Cyan)
        binding.cardTools.setOnClickListener {
             ToolsBottomSheetFragment().show(supportFragmentManager, "ToolsSheet")
        }

        // Live Sleep Timer Observer (Countdown & Active State)
        viewModel.sleepTimerRemainingMillis.observe(this) { remainingMs ->
            if (remainingMs != null && remainingMs > 0) {
                // ACTIVE STATE: Show Countdown & Subtle Border
                binding.ivSleepTimer.visibility = android.view.View.GONE
                binding.tvSleepTimerCountdown.visibility = android.view.View.VISIBLE
                binding.tvSleepTimerCountdown.text = formatTimer(remainingMs)
                
                // Add a subtle border to indicate it's active
                binding.cardSleepTimer.strokeWidth = 4
                binding.cardSleepTimer.setStrokeColor(android.content.res.ColorStateList.valueOf(violetColor))
            } else if (remainingMs == -1L) {
                // ACTIVE STATE: End of Song
                binding.ivSleepTimer.visibility = android.view.View.GONE
                binding.tvSleepTimerCountdown.visibility = android.view.View.VISIBLE
                binding.tvSleepTimerCountdown.text = "1 min"
                
                // Add a subtle border to indicate it's active
                binding.cardSleepTimer.strokeWidth = 4
                binding.cardSleepTimer.setStrokeColor(android.content.res.ColorStateList.valueOf(violetColor))
            } else {
                // INACTIVE STATE: Reset to Icon
                binding.ivSleepTimer.visibility = android.view.View.VISIBLE
                binding.tvSleepTimerCountdown.visibility = android.view.View.GONE
                binding.cardSleepTimer.strokeWidth = 0
            }
        }
    }

    private fun formatTimer(millis: Long): String {
        val totalSeconds = millis / 1000
        val minutes = totalSeconds / 60
        val seconds = totalSeconds % 60
        return String.format(java.util.Locale.getDefault(), "%02d:%02d", minutes, seconds)
    }
    
    private var hasRestored = false
    
    private fun restoreLastSong(songs: List<Song>) {
        if (hasRestored) return
        val lastPath = viewModel.lastPlayedSongPath ?: return
        
        val lastSong = songs.find { it.data == lastPath }
        lastSong?.let { song ->
            hasRestored = true
            binding.miniPlayer.tvMiniTitle.text = song.title
            binding.miniPlayer.tvMiniArtist.text = song.artist
            
            // Restore art immediately
            binding.miniPlayer.ivMiniArt.loadSongCover(song)
        }
    }
    
    private fun playLastSong(autoPlay: Boolean = true) {
        val lastPath = viewModel.lastPlayedSongPath ?: return
        val allSongs = viewModel.songs.value ?: emptyList()
        val savedQueue = settingsManager.getActiveQueue()

        if (savedQueue.isNotEmpty() && allSongs.isNotEmpty()) {
            val songMap = allSongs.associateBy { it.data }
            val queueSongs = savedQueue.mapNotNull { songMap[it] }
            if (queueSongs.isNotEmpty()) {
                val index = queueSongs.indexOfFirst { it.data == lastPath }
                val targetIndex = if (index != -1) index else settingsManager.activeQueueIndex.coerceIn(0, queueSongs.size - 1)
                val lastPosition = viewModel.lastPlayedPosition
                viewModel.playPlaylistFromPosition(queueSongs, targetIndex, lastPosition, autoPlay)
                return
            }
        }

        val items = adapter.currentList
        // Find by path
        val songItem = items.filterIsInstance<SongListItem.SongItem>().find { it.song.data == lastPath }
        val lastSong = songItem?.song ?: return
        val lastPosition = viewModel.lastPlayedPosition
        viewModel.playSongFromPosition(lastSong, lastPosition, autoPlay)
    }

    private fun setupDevInfo() {
        // Moved to Rescan Long Click for now, or just unused
    }
    
    private fun setupRecyclerView() {
        binding.recyclerView.layoutManager = LinearLayoutManager(this)
        binding.recyclerView.adapter = adapter
        
        // Restore scroll position from SharedPreferences
        restoreScrollPosition()
    }
    
    private var hasRestoredScrollOnce = false
    
    private fun restoreScrollPosition() {
        // Handled in viewModel.songs.observe callback for better timing
    }
    
    override fun onPause() {
        super.onPause()
        shakeDetector?.stop()
        // Save scroll position for Tracks tab
        val layoutManager = binding.recyclerView.layoutManager as? LinearLayoutManager
        val position = layoutManager?.findFirstVisibleItemPosition() ?: 0
        
        getSharedPreferences("ui_state", MODE_PRIVATE)
            .edit()
            .putInt("tracks_scroll_position", position)
            .apply()
    }
    
    // scrollToLetter removed - unused
    // Garbage removed
    
    private fun showFoldersList() {
        val folders = viewModel.getFolders()
        adapter.submitList(folders)
        adapter.onFolderClick = { folder ->
            currentFolder = folder.path
            val songs = viewModel.getSongsInFolder(folder.path)
            adapter.submitList(songs)
            binding.fastScroller.visibility = View.VISIBLE
        }
    }

    private fun processHeaders(songs: List<Song>): List<SongListItem> {
        if (songs.isEmpty()) return emptyList()
        
        // Sort so letters come first, then non-letters (# at end)
        val sorted = songs.sortedWith { s1, s2 ->
            val c1 = s1.title.firstOrNull()?.uppercaseChar() ?: ' '
            val c2 = s2.title.firstOrNull()?.uppercaseChar() ?: ' '
            val isL1 = c1.isLetter()
            val isL2 = c2.isLetter()
            if (isL1 && !isL2) -1
            else if (!isL1 && isL2) 1
            else s1.title.compareTo(s2.title, ignoreCase = true)
        }
        
        val list = mutableListOf<SongListItem>()
        var lastHeader = ""
        
        sorted.forEach { song ->
            val firstChar = song.title.firstOrNull()?.uppercaseChar() ?: '#'
            val header = if (firstChar.isLetter()) firstChar.toString() else "#"
            
            if (header != lastHeader) {
                list.add(SongListItem.Header(header))
                lastHeader = header
            }
            list.add(SongListItem.SongItem(song))
        }
        return list
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun setupPermissions() {
        val permission = if (Build.VERSION.SDK_INT >= 33) {
            Manifest.permission.READ_MEDIA_AUDIO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }

        if (ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED) {
            // Permission Granted
            binding.permissionContainer.visibility = View.GONE
            binding.recyclerView.visibility = View.VISIBLE
            viewModel.loadSongs()
            requestNotificationPermissionIfNeeded()
        } else {
            // Permission Needed
            binding.permissionContainer.visibility = View.VISIBLE
            binding.recyclerView.visibility = View.GONE
            
            binding.btnGrant.setOnClickListener {
                requestPermissions(arrayOf(permission), 101)
            }
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        
        if (requestCode == 101 && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            // Permission was just granted - load songs immediately and register the observer
            binding.permissionContainer.visibility = View.GONE
            binding.recyclerView.visibility = View.VISIBLE
            viewModel.onStoragePermissionGranted()
            requestNotificationPermissionIfNeeded()
            android.widget.Toast.makeText(this, "Loading your music...", android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    private fun updateMiniPlayer(mediaItem: MediaItem?) {
        if (mediaItem == null) {
            val lastPath = viewModel.lastPlayedSongPath
            if (hasRestored && !lastPath.isNullOrEmpty()) {
                 updateMiniPlayerFavoriteIcon()
                 return
            }
            binding.miniPlayer.tvMiniTitle.text = "Not Playing"
            binding.miniPlayer.tvMiniArtist.text = "Select a song"
            binding.miniPlayer.ivMiniArt.setImageResource(R.drawable.default_album_art)
            return
        }
        
        binding.miniPlayer.tvMiniTitle.text = mediaItem.mediaMetadata.title ?: "Unknown Title"
        binding.miniPlayer.tvMiniArtist.text = mediaItem.mediaMetadata.artist ?: "Unknown Artist"
        
        // Find song object to use centralized art loader
        val currentPath = mediaItem.mediaId
        val song = viewModel.songs.value?.find { it.data == currentPath }
        
        if (song != null) {
            binding.miniPlayer.ivMiniArt.loadSongCover(song)
        } else {
            // Fallback for when list isn't loaded or song not found
            binding.miniPlayer.ivMiniArt.load(mediaItem.mediaMetadata.artworkUri) {
                crossfade(true)
                placeholder(R.drawable.default_album_art)
                error(R.drawable.default_album_art)
                transformations(RoundedCornersTransformation(12f))
            }
        }
        updateMiniPlayerFavoriteIcon()
        updateMiniPlayerAudioBadge(com.wayne.musicdeck.audio.UsbDacManager.dacState.value)
    }

    private fun updateMiniPlayerAudioBadge(dacState: com.wayne.musicdeck.audio.UsbDacState) {
        val player = viewModel.mediaController.value
        val hasTrack = player?.currentMediaItem != null || !viewModel.lastPlayedSongPath.isNullOrEmpty()
        val badge = binding.miniPlayer.tvMiniAudioBadge
        if (!hasTrack || !settingsManager.isAudioBadgeEnabled) {
            badge.visibility = View.GONE
            return
        }

        badge.text = dacState.miniBadgeText
        badge.visibility = View.VISIBLE
        val colorRes = when (dacState.qualityTier) {
            com.wayne.musicdeck.audio.AudioQualityTier.BIT_PERFECT -> R.color.colorNeon
            com.wayne.musicdeck.audio.AudioQualityTier.HI_RES_DIRECT -> R.color.colorOcean
            com.wayne.musicdeck.audio.AudioQualityTier.HI_RES_LOSSLESS -> R.color.colorAmber
            com.wayne.musicdeck.audio.AudioQualityTier.LOSSLESS -> R.color.colorSky
            com.wayne.musicdeck.audio.AudioQualityTier.STANDARD -> R.color.colorViolet
        }
        badge.setTextColor(androidx.core.content.ContextCompat.getColor(this, colorRes))
    }
    
    private fun updateMiniPlayerFavoriteIcon() {
        val currentPath = viewModel.mediaController.value?.currentMediaItem?.mediaId 
                       ?: viewModel.lastPlayedSongPath
        
        val btnFav = binding.miniPlayer.btnMiniFavorite
        
        if (currentPath == null) {
            btnFav.setColorFilter(getColor(android.R.color.darker_gray))
            btnFav.setImageResource(R.drawable.ic_favorite_border)
            return
        }

        val isFav = viewModel.favorites.value?.any { it.data == currentPath } == true
        val icon = if (isFav) R.drawable.ic_favorite else R.drawable.ic_favorite_border
        
        btnFav.setImageResource(icon)
        val tint = if (isFav) getColor(R.color.colorRose) else getColor(android.R.color.darker_gray)
        btnFav.setColorFilter(tint)
    }

    private fun updatePlayPauseIcon(isPlaying: Boolean) {
        val icon = if (isPlaying) androidx.media3.ui.R.drawable.exo_icon_pause else androidx.media3.ui.R.drawable.exo_icon_play
        binding.miniPlayer.btnMiniPlayPause.setImageResource(icon)
    }
    
    private fun handleSongMenuAction(song: Song, action: String) {
        when (action) {
            "edit" -> showEditSongOptions(song)
            "share" -> shareSong(song)
            "ringtone" -> setAsRingtone(song)
            "details" -> showSongDetailsDialog(song)
            "delete" -> showDeleteConfirmationDialog(song)
            "add_to_playlist" -> showAddToPlaylistDialog(song)
            "remove_from_playlist" -> {
                // Determine current playlist ID. This requires state tracking.
                // We know 'isViewingPlaylistDetails' is true if this option is visible.
                // But we need the ID. We can store `currentViewingPlaylistId`.
                if (currentViewingPlaylistId != -1L) {
                    viewModel.removeSongFromPlaylist(currentViewingPlaylistId, song)
                    // Refresh handled by observing? See below.
                    // Ideally we remove from list immediately for UX.
                    // Adapter update will happen if we reload from DB.
                    viewModel.getPlaylistSongs(currentViewingPlaylistId).observe(this) { songs ->
                        if (isViewingPlaylistDetails && currentViewingPlaylistId != -1L) {
                             adapter.submitList(processHeaders(songs))
                        }
                    }
                }
            }
        }
    }
    
    private fun showEditDialog(song: Song) {
        val dialogView = layoutInflater.inflate(R.layout.dialog_edit_song, null)
        val etTitle = dialogView.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.etTitle)
        val etArtist = dialogView.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.etArtist)
        @Suppress("UNUSED_VARIABLE")
        val etAlbum = dialogView.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.etAlbum)
        
        etTitle.setText(song.title)
        etArtist.setText(song.artist)
        
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Edit Song Info")
            .setView(dialogView)
            .setPositiveButton("Save") { _, _ ->
                val newTitle = etTitle.text.toString()
                val newArtist = etArtist.text.toString()
                
                try {
                    val uri = android.content.ContentUris.withAppendedId(
                        android.provider.MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, song.id)
                    val values = android.content.ContentValues().apply {
                        put(android.provider.MediaStore.Audio.Media.TITLE, newTitle)
                        put(android.provider.MediaStore.Audio.Media.ARTIST, newArtist)
                    }
                    contentResolver.update(uri, values, null, null)
                    viewModel.loadSongs()
                    android.widget.Toast.makeText(this, "Updated!", android.widget.Toast.LENGTH_SHORT).show()
                } catch (e: Exception) {
                    android.widget.Toast.makeText(this, "Update failed: ${e.message}", android.widget.Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
    


    private fun showPlaylistSongOptions(song: Song) {
        val dialog = com.google.android.material.bottomsheet.BottomSheetDialog(this)
        val view = layoutInflater.inflate(R.layout.layout_quick_actions_sheet, null)
        dialog.setContentView(view)

        // Cancel Action
        view.findViewById<android.widget.TextView>(R.id.action_cancel).setOnClickListener {
            dialog.dismiss()
        }

        // Play Next
        view.findViewById<android.widget.TextView>(R.id.action_play_next).setOnClickListener {
            viewModel.playNext(song)
            android.widget.Toast.makeText(this, "Added to Play Next", android.widget.Toast.LENGTH_SHORT).show()
            dialog.dismiss()
        }

        // Add to Queue
        view.findViewById<android.widget.TextView>(R.id.action_add_queue).setOnClickListener {
            viewModel.addToQueue(listOf(song))
            android.widget.Toast.makeText(this, "Added to Queue", android.widget.Toast.LENGTH_SHORT).show()
            dialog.dismiss()
        }

        // Add to Playlist
        view.findViewById<android.widget.TextView>(R.id.action_add_playlist).setOnClickListener {
            showAddToPlaylistDialog(song)
            dialog.dismiss()
        }

        // Song Info
        view.findViewById<android.widget.TextView>(R.id.action_song_info).setOnClickListener {
            SongInfoBottomSheet.newInstance(song).show(supportFragmentManager, "SongInfo")
            dialog.dismiss()
        }

        // Album Info
        val albumText = view.findViewById<android.widget.TextView>(R.id.action_album_info)
        albumText.text = "Album: ${song.album}"
        albumText.setOnClickListener {
             android.widget.Toast.makeText(this, "Album: ${song.album}", android.widget.Toast.LENGTH_SHORT).show()
            dialog.dismiss()
        }
        
        // Set Ringtone
        view.findViewById<android.widget.TextView>(R.id.action_ringtone).setOnClickListener {
            setAsRingtone(song)
            dialog.dismiss()
        }
        
        // Share
        view.findViewById<android.widget.TextView>(R.id.action_share).setOnClickListener {
            shareSong(song)
            dialog.dismiss()
        }
        
        // Edit Info - NEW
        view.findViewById<android.widget.TextView>(R.id.action_edit_info).setOnClickListener {
            TagEditorFragment.newInstance(song.id).show(supportFragmentManager, "TagEditor")
            dialog.dismiss()
        }

        // Hide / Unhide Song
        val hideSongView = view.findViewById<android.widget.TextView>(R.id.action_hide_song)
        val unhideSongView = view.findViewById<android.widget.TextView>(R.id.action_unhide_song)
        
        if (isViewingHiddenTab) {
            // Viewing hidden songs: show "Unhide" instead of "Hide"
            hideSongView.visibility = android.view.View.GONE
            unhideSongView.visibility = android.view.View.VISIBLE
            unhideSongView.setOnClickListener {
                viewModel.unhideSong(song.id)
                android.widget.Toast.makeText(this, "\"${song.title}\" is back!", android.widget.Toast.LENGTH_SHORT).show()
                dialog.dismiss()
            }
        } else {
            // Normal context: show "Hide"
            hideSongView.visibility = android.view.View.VISIBLE
            unhideSongView.visibility = android.view.View.GONE
            hideSongView.setOnClickListener {
                viewModel.hideSong(song.id)
                android.widget.Toast.makeText(this, "\"${song.title}\" hidden", android.widget.Toast.LENGTH_SHORT).show()
                dialog.dismiss()
            }
        }

        // Delete (from device)
        view.findViewById<android.widget.TextView>(R.id.action_delete).setOnClickListener {
            dialog.dismiss()
            showDeleteConfirmationDialog(song)
        }
                
        // Remove from Playlist (only show when viewing a playlist)
        val removeView = view.findViewById<android.widget.TextView>(R.id.action_remove)
        if (currentViewingPlaylistId != -1L) {
            removeView.visibility = android.view.View.VISIBLE
            removeView.setOnClickListener {
                viewModel.removeSongFromPlaylist(currentViewingPlaylistId, song)
                android.widget.Toast.makeText(this, "Removed from playlist", android.widget.Toast.LENGTH_SHORT).show()
                dialog.dismiss()
            }
        } else {
            removeView.visibility = android.view.View.GONE
        }

        dialog.show()
    }

    // Fix: Add missing dialog methods
    fun showSongDetailsDialog(song: Song) {
        val fileSize = viewModel.getSongFileSize(song)
        val details = """
            Title: ${song.title}
            Artist: ${song.artist}
            Album: ${song.album}
            Duration: ${formatTime(song.duration)}
            Size: $fileSize
            Path: ${song.data}
        """.trimIndent()

        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle("Song Details")
            .setMessage(details)
            .setPositiveButton("OK", null)
            .show()
    }
    
    private fun showEditSongOptions(song: Song) {
        // Direct launch to Tag Editor - no intermediate dialog
        TagEditorFragment.newInstance(song.id).show(supportFragmentManager, "TagEditor")
    }

    private var playlistDialogObserver: androidx.lifecycle.Observer<List<com.wayne.musicdeck.data.Playlist>>? = null
    
    fun showAddToPlaylistDialog(song: Song) {
        // Remove any existing observer first to prevent accumulation
        playlistDialogObserver?.let { viewModel.playlists.removeObserver(it) }
        
        viewModel.loadPlaylists()
        
        playlistDialogObserver = androidx.lifecycle.Observer { playlists ->
            // Remove observer immediately after first callback to prevent repeated calls
            playlistDialogObserver?.let { viewModel.playlists.removeObserver(it) }
            playlistDialogObserver = null
            
            val list = playlists
            if (list.isEmpty()) {
                android.widget.Toast.makeText(this@MainActivity, "No playlists found", android.widget.Toast.LENGTH_SHORT).show()
                return@Observer
            }
            
            val names = list.map { it.name }.toTypedArray()
            com.google.android.material.dialog.MaterialAlertDialogBuilder(this@MainActivity)
                .setTitle("Add to Playlist")
                .setItems(names) { dialog, which ->
                    viewModel.addSongToPlaylist(list[which].id, song)
                    android.widget.Toast.makeText(this, "Added to ${list[which].name}", android.widget.Toast.LENGTH_SHORT).show()
                    dialog.dismiss()
                }
                .show()
        }
        
        viewModel.playlists.observe(this, playlistDialogObserver!!)
    }

    fun showDeleteConfirmationDialog(song: Song) {
        val dialogView = layoutInflater.inflate(R.layout.dialog_delete_confirmation, null)
        val alert = androidx.appcompat.app.AlertDialog.Builder(this)
            .setView(dialogView)
            .create()
        
        // Transparent background for rounded corners
        alert.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
        
        // Populate song preview card
        val tvTitle = dialogView.findViewById<android.widget.TextView>(R.id.tvDeleteSongTitle)
        val tvArtist = dialogView.findViewById<android.widget.TextView>(R.id.tvDeleteSongArtist)
        val tvMeta = dialogView.findViewById<android.widget.TextView>(R.id.tvDeleteSongMeta)
        val ivArt = dialogView.findViewById<android.widget.ImageView>(R.id.ivDeleteSongArt)
        
        tvTitle.text = song.title
        tvArtist.text = song.artist
        
        val extension = song.data.substringAfterLast('.', "").uppercase()
        tvMeta.text = if (extension.isNotEmpty() && extension.length <= 4) extension else "AUDIO"
        
        val albumArtUri = android.content.ContentUris.withAppendedId(
            android.net.Uri.parse("content://media/external/audio/album_art"),
            song.albumId
        )
        ivArt.load(albumArtUri) {
            crossfade(true)
            placeholder(R.drawable.default_album_art)
            error(R.drawable.default_album_art)
            transformations(RoundedCornersTransformation(10f))
        }
        
        val btnCancel = dialogView.findViewById<android.view.View>(R.id.btnCancel)
        val btnDelete = dialogView.findViewById<android.view.View>(R.id.btnDelete)
        
        btnCancel.setupBouncyPress()
        btnDelete.setupBouncyPress()
        
        btnCancel.setOnClickListener {
            try {
                com.wayne.musicdeck.utils.HapticManager.performSpringClick(this)
            } catch (_: Exception) {}
            alert.dismiss()
        }
        
        btnDelete.setOnClickListener {
            try {
                com.wayne.musicdeck.utils.HapticManager.performSpringClick(this)
            } catch (_: Exception) {}
            alert.dismiss()
            deleteSong(song)
        }
        
        alert.show()
    }

    // deleteSong moved to top of class near ActivityResultLauncher
    
    private fun setAsRingtone(song: Song) {
        if (!android.provider.Settings.System.canWrite(this)) {
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("Permission Required")
                .setMessage("To set this song as your ringtone, MusicDeck needs permission to modify system settings.")
                .setPositiveButton("Grant") { _, _ ->
                    val intent = android.content.Intent(android.provider.Settings.ACTION_MANAGE_WRITE_SETTINGS).apply {
                        data = android.net.Uri.parse("package:$packageName")
                    }
                    startActivity(intent)
                }
                .setNegativeButton("Cancel", null)
                .show()
            return
        }

        try {
            val uri = android.content.ContentUris.withAppendedId(
                android.provider.MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, song.id)
            android.media.RingtoneManager.setActualDefaultRingtoneUri(
                this, android.media.RingtoneManager.TYPE_RINGTONE, uri)
            android.widget.Toast.makeText(this, "\"${song.title}\" set as ringtone", android.widget.Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            android.widget.Toast.makeText(this, "Failed to set ringtone: ${e.message}", android.widget.Toast.LENGTH_SHORT).show()
        }
    }
    
    // Helper function for formatting time
    private fun formatTime(ms: Long): String {
        return String.format("%02d:%02d", java.util.concurrent.TimeUnit.MILLISECONDS.toMinutes(ms),
            java.util.concurrent.TimeUnit.MILLISECONDS.toSeconds(ms) - 
            java.util.concurrent.TimeUnit.MINUTES.toSeconds(java.util.concurrent.TimeUnit.MILLISECONDS.toMinutes(ms)))
    }

    fun shareSong(song: Song) {
        val shareIntent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
            type = "audio/*"
            putExtra(android.content.Intent.EXTRA_STREAM, song.uri)
            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(android.content.Intent.createChooser(shareIntent, "Share Song"))
    }

    override fun onResume() {
        super.onResume()
        shakeDetector?.start()
        viewModel.ensureContentObserverRegistered()
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleDeckFileIntent(intent)
    }

    private fun handleDeckFileIntent(intent: android.content.Intent?) {
        val uri = intent?.data ?: return
        val scheme = uri.scheme
        if (scheme == "content" || scheme == "file") {
            val path = uri.path?.lowercase() ?: ""
            if (path.endsWith(".deck") || uri.toString().lowercase().contains(".deck")) {
                val preset = com.wayne.musicdeck.utils.EQPresetManager.importPresetFromUri(this, uri)
                if (preset != null) {
                    android.widget.Toast.makeText(this, "Imported '${preset.name}' (.deck) preset!", android.widget.Toast.LENGTH_LONG).show()
                    val eqSheet = EqualizerBottomSheet()
                    eqSheet.show(supportFragmentManager, "EqualizerBottomSheet")
                }
            }
        }
    }
}
