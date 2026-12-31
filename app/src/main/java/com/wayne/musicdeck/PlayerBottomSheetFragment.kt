package com.wayne.musicdeck

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.Toast
import com.wayne.musicdeck.utils.DeckToast
import android.widget.ImageView
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.LinearSmoothScroller
import androidx.recyclerview.widget.RecyclerView
import coil.load
import coil.transform.RoundedCornersTransformation
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.slider.Slider
import com.wayne.musicdeck.databinding.FragmentPlayerBottomSheetBinding
import java.util.Locale
import org.koin.androidx.viewmodel.ext.android.activityViewModel
import com.wayne.musicdeck.utils.setupBouncyPress
import android.view.HapticFeedbackConstants
import android.animation.ValueAnimator
import android.view.animation.LinearInterpolator
import org.koin.android.ext.android.inject
import android.graphics.Color
import android.widget.LinearLayout
import com.wayne.musicdeck.utils.SettingsManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.launch

class PlayerBottomSheetFragment : BottomSheetDialogFragment() {

    private var _binding: FragmentPlayerBottomSheetBinding? = null
    private val binding get() = _binding!!
    private val viewModel: MainViewModel by activityViewModel()
    private val settingsManager: SettingsManager by inject()
    private val cueMarkerDao: com.wayne.musicdeck.data.CueMarkerDao by inject()
    private var isTracking = false
    private var isWaveformSeeking = false
    private var boundPlayer: Player? = null
    private var currentWaveformTrackPath: String? = null
    private var cueMarkersJob: kotlinx.coroutines.Job? = null
    private var cueMarkersPath: String? = null
    private var cueMarkersListener: Player.Listener? = null
    private var cueMarkersPlayer: Player? = null

    private fun loadWaveformForTrack(trackPath: String?) {
        if (trackPath.isNullOrEmpty()) {
            _binding?.waveformSeekBar?.setAmplitudes(IntArray(80) { (20..80).random() })
            return
        }
        if (currentWaveformTrackPath == trackPath) return
        currentWaveformTrackPath = trackPath

        viewLifecycleOwner.lifecycleScope.launch {
            val amplitudes = com.wayne.musicdeck.audio.WaveformExtractor.getWaveform(requireContext(), trackPath)
            if (_binding != null && currentWaveformTrackPath == trackPath) {
                binding.waveformSeekBar.setAmplitudes(amplitudes)
            }
        }
    }

    // Playback mode: 0=Off, 1=Single Loop, 2=Shuffle, 3=Playlist Loop
    private var playbackMode = 0
    
    // Track which view is showing
    private var isLyricsViewActive = false
    
    // Lyrics Adapter
    private val lyricsAdapter = LyricsAdapter()
    
    // Stored as class field so we can clean it up in onDestroyView
    private var hideScrubberRunnable: Runnable? = null
    
    // High-volume warning state
    private var volumeReceiver: BroadcastReceiver? = null
    private var wasAboveThreshold = false
    private var hideVolumeWarningRunnable: Runnable? = null
    
    // Lyric file picker
    private val lyricFilePicker = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.GetContent()
    ) { uri ->
        uri?.let {
            val currentPath = viewModel.mediaController.value?.currentMediaItem?.mediaId
            val currentSong = currentPath?.let { path ->
                viewModel.songs.value?.find { song -> song.data == path }
            }
            currentSong?.let { song ->
                viewModel.setLyricFile(song, it)
            }
        }
    }

    private val updateProgressAction = object : Runnable {
        override fun run() {
            if (_binding == null) return
            val player = viewModel.mediaController.value ?: return
            if (player.isPlaying && !isTracking) {
                // Breathing animation sync
                startBreathingAnimation()
                if (player.duration > 0) {
                    val progress = (player.currentPosition.toFloat() / player.duration * 1000f)
                    binding.seekBar.progress = progress.toInt().coerceIn(0, 1000)
                    if (!isWaveformSeeking) {
                        binding.waveformSeekBar.progress = (player.currentPosition.toFloat() / player.duration).coerceIn(0f, 1f)
                    }
                }
                binding.tvCurrentTime.text = formatTime(player.currentPosition)
                
                // Update synced lyrics
                if (isLyricsViewActive) {
                    val offsetMs = settingsManager.getLyricOffsetMs(player.currentMediaItem?.mediaId)
                    // 30ms look-ahead is the "Golden Ratio" for sync
                    val newIndex = lyricsAdapter.updateTime(player.currentPosition + 30 + offsetMs)
                    if (newIndex != -1) {
                        smoothScrollToCenter(newIndex)
                    }
                }
            }
            if (_binding != null) {
                binding.seekBar.postDelayed(this, 100) // 100ms for butter-smooth sync
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentPlayerBottomSheetBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        
        // Setup RecyclerView
        setupLyricsRecyclerView()
        
        // Initial text size from settings
        lyricsAdapter.setFontSizeIndex(settingsManager.lyricFontSizeIndex)
        
        // Setup view switching
        setupViewSwitching()

        // Observe Audio Telemetry & DAC State for Persistent Stream Badge
        viewLifecycleOwner.lifecycleScope.launch {
            com.wayne.musicdeck.audio.UsbDacManager.dacState.collect { dacState ->
                if (_binding != null) {
                    val tier = dacState.qualityTier
                    binding.tvAudioQualityTier.text = dacState.tierBadgeText
                    binding.tvAudioTechnicalDetails.text = dacState.technicalStreamDetails

                    val tierColor = when (tier) {
                        com.wayne.musicdeck.audio.AudioQualityTier.BIT_PERFECT -> ContextCompat.getColor(requireContext(), R.color.colorNeon)
                        com.wayne.musicdeck.audio.AudioQualityTier.HI_RES_DIRECT -> ContextCompat.getColor(requireContext(), R.color.colorOcean)
                        com.wayne.musicdeck.audio.AudioQualityTier.HI_RES_LOSSLESS -> ContextCompat.getColor(requireContext(), R.color.colorAmber)
                        com.wayne.musicdeck.audio.AudioQualityTier.LOSSLESS -> ContextCompat.getColor(requireContext(), R.color.colorSky)
                        com.wayne.musicdeck.audio.AudioQualityTier.STANDARD -> ContextCompat.getColor(requireContext(), R.color.colorViolet)
                    }
                    binding.tvAudioQualityTier.setTextColor(tierColor)
                }
            }
        }

        binding.layoutAudioBadge.setOnClickListener {
            playHaptic(it)
            UsbDacBottomSheet().show(parentFragmentManager, "UsbDac")
        }

        // Setup A-B Repeat Practice Looper
        setupAbLoopControls()
        setupCueMarkers()

        // Apply dynamic visibility for A-B looper, audio stream pill, and waveform scrub bar
        applyPlayerControlVisibility()
        
        // Swipe Gestures
        val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean {
                return true
            }

            override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
                if (e1 == null) return false
                val diffX = e2.x - e1.x
                val diffY = e2.y - e1.y
                if (Math.abs(diffX) > Math.abs(diffY)) { // Horizontal swipe
                    if (Math.abs(diffX) > 150 && Math.abs(velocityX) > 150) {
                        if (diffX > 0) {
                            // Right Swipe -> Show Cover (sync toggle)
                            selectButton(true)
                        } else {
                            // Left Swipe -> Show Lyric (sync toggle)
                            selectButton(false)
                        }
                        return true
                    }
                }
                return false
            }
        })
        
        var startX = 0f
        var startY = 0f
        var isHorizontalLock = false
        var isVerticalLock = false
        val touchSlop = ViewConfiguration.get(requireContext()).scaledTouchSlop
        
        val touchListener = View.OnTouchListener { v, event -> 
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = event.rawX
                    startY = event.rawY
                    isHorizontalLock = false
                    isVerticalLock = false
                    gestureDetector.onTouchEvent(event)
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = Math.abs(event.rawX - startX)
                    val dy = Math.abs(event.rawY - startY)
                    
                    if (!isHorizontalLock && !isVerticalLock) {
                        if (dx > touchSlop && dx > dy) {
                            isHorizontalLock = true
                            v.parent.requestDisallowInterceptTouchEvent(true)
                        } else if (dy > touchSlop && dy > dx) {
                            isVerticalLock = true
                            // Let parent (BottomSheetBehavior) intercept for dismissal
                        }
                    } else if (isHorizontalLock) {
                        v.parent.requestDisallowInterceptTouchEvent(true)
                    }
                    
                    gestureDetector.onTouchEvent(event)
                }
                else -> {
                    gestureDetector.onTouchEvent(event)
                }
            }
            true // Consuming touch so we handle the entire gesture
        }
        
        // Robust RecyclerView Gesture Handling
        binding.rvLyrics.addOnItemTouchListener(object : RecyclerView.SimpleOnItemTouchListener() {
            private var downX = 0f
            private var downY = 0f
            
            override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
                gestureDetector.onTouchEvent(e)
                val slop = android.view.ViewConfiguration.get(rv.context).scaledTouchSlop
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = e.x
                        downY = e.y
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = Math.abs(e.x - downX)
                        val dy = Math.abs(e.y - downY)
                        if (dx > slop && dx > dy) {
                            // Horizontal dragging detected. 
                            // Return true to intercept the touch and cancel the ghost click on the lyrics!
                            return true
                        }
                    }
                }
                return false // Pass through to RecyclerView for vertical scrolling or children for clicking
            }
            
            override fun onTouchEvent(rv: RecyclerView, e: MotionEvent) {
                // Ensure the gesture detector gets the rest of the flick!
                gestureDetector.onTouchEvent(e)
            }
        })

        binding.coverView.setOnTouchListener(touchListener)
        binding.lyricView.setOnTouchListener(touchListener)
        binding.root.setOnTouchListener(touchListener)
        
        // Accurate Album Cover Swipe Gestures (Track Skip)
        setupAlbumArtGestures()

        viewModel.mediaController.observe(viewLifecycleOwner) { player ->
            player?.let { 
                setupPlayer(it)
            }
        }
        
        // Tap-to-Seek logic for Lyrics (only for synced lyrics)
        lyricsAdapter.onItemClickListener = { line ->
            val player = viewModel.mediaController.value
            val isSynced = (viewModel.lyricsStatus.value as? MainViewModel.LyricsStatus.Success)?.isSynced == true
            if (player != null && isSynced) {
                player.seekTo(line.timeMs)
                binding.rvLyrics.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            }
        }
        
        // Apply Bouncy Touches to all primary controls
        binding.btnPlayPause.setupBouncyPress()
        binding.btnPrev.setupBouncyPress()
        binding.btnNext.setupBouncyPress()
        binding.btnFavorite.setupBouncyPress()
        binding.btnRepeat.setupBouncyPress()
        binding.btnQueue.setupBouncyPress()
        binding.btnMenu.setupBouncyPress()
        binding.btnCollapse.setupBouncyPress()

        // Collapse buttons
        binding.btnCollapse.setOnClickListener { dismiss() }

        // Menu buttons
        binding.btnMenu.setOnClickListener {
            PlayerMenuBottomSheet.newInstance().show(parentFragmentManager, "PlayerMenu")
        }
        
        // Queue button
        binding.btnQueue.setOnClickListener {
            QueueBottomSheet().show(parentFragmentManager, "Queue")
        }
        
        // Favorites
        viewModel.favorites.observe(viewLifecycleOwner) { favorites ->
            val currentPath = viewModel.mediaController.value?.currentMediaItem?.mediaId ?: return@observe
            val isFav = favorites.any { it.data == currentPath }
            updateFavoriteIcon(isFav)
        }
        
        binding.btnFavorite.setOnClickListener {
            playHaptic(it)
            val currentPath = viewModel.mediaController.value?.currentMediaItem?.mediaId ?: return@setOnClickListener
            val song = viewModel.songs.value?.find { it.data == currentPath }
            if (song != null) {
                val wasFavorite = viewModel.favorites.value?.any { it.data == currentPath } == true
                viewModel.toggleFavorite(song)
                updateFavoriteIcon(!wasFavorite, animate = true)
            } else {
                android.widget.Toast.makeText(context, "Error: Song not found", android.widget.Toast.LENGTH_SHORT).show()
            }
        }

        // Library Update Listener: Refresh metadata if song list loads after transition
        viewModel.songs.observe(viewLifecycleOwner) { 
            viewModel.mediaController.value?.let { player ->
                updateMetadata(player.currentMediaItem)
            }
        }
        
        // Mini player (removed in new layout but kept for safety if layout changes)
        // binding.btnMiniPlayPause.setOnClickListener... 
        
        // Manual lyric file picker
        binding.btnManuallySpecifyLyric.setOnClickListener {
            lyricFilePicker.launch("*/*")
        }
        
        // Desktop Lyrics Toggle
        binding.btnDesktopLyrics.setOnClickListener {
            showDesktopLyricsPopup()
        }
        
        // Lyrics Observers
        viewModel.lyrics.observe(viewLifecycleOwner) { lines ->
            if (_binding == null) return@observe
            lyricsAdapter.submitList(lines)
            
            // Auto-scroll to current position if we just loaded lyrics
            val player = viewModel.mediaController.value
            if (player != null && lines.isNotEmpty()) {
                val offsetMs = settingsManager.getLyricOffsetMs(player.currentMediaItem?.mediaId)
                val index = lyricsAdapter.updateTime(player.currentPosition + offsetMs)
                if (index != -1) {
                    smoothScrollToCenter(index)
                }
            }
        }
        
        viewModel.lyricsStatus.observe(viewLifecycleOwner) { status ->
            if (_binding == null) return@observe
            // Reset visibilities first to avoid flickering/overlapping
            
            when (status) {
                is MainViewModel.LyricsStatus.Loading -> {
                    binding.lyricsLoadingContainer.visibility = View.VISIBLE
                    binding.rvLyrics.visibility = View.GONE
                    binding.noLyricPlaceholder.visibility = View.GONE
                }
                
                is MainViewModel.LyricsStatus.Success -> {
                    binding.lyricsLoadingContainer.visibility = View.GONE
                    binding.rvLyrics.visibility = View.VISIBLE
                    binding.noLyricPlaceholder.visibility = View.GONE
                }
                
                is MainViewModel.LyricsStatus.NotFound -> {
                    binding.lyricsLoadingContainer.visibility = View.GONE
                    binding.rvLyrics.visibility = View.GONE
                    binding.noLyricPlaceholder.visibility = View.VISIBLE
                    // Reset error text if needed?
                }
                
                is MainViewModel.LyricsStatus.Error -> {
                    binding.lyricsLoadingContainer.visibility = View.GONE
                    binding.rvLyrics.visibility = View.GONE
                    binding.noLyricPlaceholder.visibility = View.VISIBLE
                    android.widget.Toast.makeText(context, "Lyrics error: ${status.message}", android.widget.Toast.LENGTH_SHORT).show()
                }
                
                is MainViewModel.LyricsStatus.None -> {
                     binding.lyricsLoadingContainer.visibility = View.GONE
                     binding.rvLyrics.visibility = View.GONE
                     binding.noLyricPlaceholder.visibility = View.VISIBLE
                }
            }
        }
    }
    
    private fun setupLyricsRecyclerView() {
        binding.rvLyrics.apply {
            layoutManager = LinearLayoutManager(context)
            adapter = lyricsAdapter
            
            hideScrubberRunnable = Runnable {
                val b = _binding ?: return@Runnable
                b.scrollTimestampContainer.animate()
                    .alpha(0f)
                    .setDuration(300)
                    .withEndAction { 
                        _binding?.scrollTimestampContainer?.visibility = View.GONE 
                    }
                    .start()
            }
            
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                    super.onScrollStateChanged(recyclerView, newState)
                    val b = _binding ?: return
                    val runnable = hideScrubberRunnable ?: return
                    if (newState == RecyclerView.SCROLL_STATE_DRAGGING) {
                        b.scrollTimestampContainer.removeCallbacks(runnable)
                        if (b.scrollTimestampContainer.visibility != View.VISIBLE) {
                            b.scrollTimestampContainer.visibility = View.VISIBLE
                            b.scrollTimestampContainer.animate().alpha(1f).setDuration(200).start()
                        }
                    } else if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                        // Fade out after 3 seconds
                        b.scrollTimestampContainer.postDelayed(runnable, 3000)
                    }
                }

                override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                    super.onScrolled(recyclerView, dx, dy)
                    val b = _binding ?: return
                    if (recyclerView.scrollState == RecyclerView.SCROLL_STATE_DRAGGING || recyclerView.scrollState == RecyclerView.SCROLL_STATE_SETTLING) {
                        val lm = recyclerView.layoutManager as? LinearLayoutManager ?: return
                        val firstVisible = lm.findFirstVisibleItemPosition()
                        val lastVisible = lm.findLastVisibleItemPosition()
                        
                        if (firstVisible != RecyclerView.NO_POSITION && lastVisible != RecyclerView.NO_POSITION) {
                            val centerPosition = (firstVisible + lastVisible) / 2
                            val lyric = lyricsAdapter.getLyricAt(centerPosition)
                            if (lyric != null) {
                                b.tvScrollTimestamp.text = formatTime(lyric.timeMs)
                            }
                        }
                    }
                }
            })
        }
    }
    
    /**
     * Manually syncs lyrics UI visibility based on current ViewModel status.
     * Needed because LiveData observer only fires on VALUE CHANGE, not on re-read.
     * Call this when switching to lyrics tab to ensure UI is correct.
     */
    private fun syncLyricsUI() {
        val status = viewModel.lyricsStatus.value ?: MainViewModel.LyricsStatus.None
        
        when (status) {
            is MainViewModel.LyricsStatus.Loading -> {
                binding.lyricsLoadingContainer.visibility = View.VISIBLE
                binding.rvLyrics.visibility = View.GONE
                binding.noLyricPlaceholder.visibility = View.GONE
            }
            
            is MainViewModel.LyricsStatus.Success -> {
                binding.lyricsLoadingContainer.visibility = View.GONE
                binding.rvLyrics.visibility = View.VISIBLE
                binding.noLyricPlaceholder.visibility = View.GONE
                
                // Re-submit lyrics to adapter in case it's stale
                viewModel.lyrics.value?.let { lines ->
                    lyricsAdapter.submitList(lines)
                }
            }
            
            is MainViewModel.LyricsStatus.NotFound,
            is MainViewModel.LyricsStatus.Error,
            is MainViewModel.LyricsStatus.None -> {
                binding.lyricsLoadingContainer.visibility = View.GONE
                binding.rvLyrics.visibility = View.GONE
                binding.noLyricPlaceholder.visibility = View.VISIBLE
            }
        }
    }
    
    private fun smoothScrollToCenter(position: Int) {
        val ctx = context ?: return  // Fragment detached, bail out
        val smoothScroller = object : LinearSmoothScroller(ctx) {
            override fun calculateDtToFit(viewStart: Int, viewEnd: Int, boxStart: Int, boxEnd: Int, snapPreference: Int): Int {
                return (boxStart + (boxEnd - boxStart) / 2) - (viewStart + (viewEnd - viewStart) / 2)
            }
        }
        smoothScroller.targetPosition = position
        _binding?.rvLyrics?.layoutManager?.startSmoothScroll(smoothScroller)
    }
    
    
    private fun setupViewSwitching() {
        // Initial state - Cover is checked by default
        selectButton(true)
        
        // Click listeners - always call selectButton to enforce mutual exclusion
        // MaterialButton with checkable=true auto-toggles before onClick, so we must
        // unconditionally set the correct state in selectButton()
        binding.btnCover.setOnClickListener {
            selectButton(true)
        }
        
        binding.btnLyric.setOnClickListener {
            selectButton(false)
        }
    }
    
    private fun selectButton(isCover: Boolean) {
        // Enforce mutual exclusion for radio behavior
        binding.btnCover.isChecked = isCover
        binding.btnLyric.isChecked = !isCover
        
        if (isCover) {
            showCoverView()
        } else {
            showLyricsView()
        }
    }
    
    private fun showLyricsView() {
        if (isLyricsViewActive) return
        isLyricsViewActive = true
        
        // Prepare incoming view ONLY if not already visible to avoid snapping mid-animation
        if (binding.lyricView.visibility != View.VISIBLE) {
            binding.lyricView.translationX = 100f // Slide in from right
            binding.lyricView.alpha = 0f
            binding.lyricView.visibility = View.VISIBLE
        }
        
        // Animate cover out (slide left + fade)
        binding.coverView.animate()
            .alpha(0f)
            .translationX(-100f)
            .setDuration(300)
            .setInterpolator(android.view.animation.DecelerateInterpolator(2f)) // Smooth deceleration
            .withEndAction {
                _binding?.coverView?.visibility = View.GONE
                _binding?.coverView?.translationX = 0f // Reset
            }
            .start()
        
        // Animate lyrics in (slide to center + fade in)
        binding.lyricView.animate()
            .alpha(1f)
            .translationX(0f)
            .setDuration(300)
            .setInterpolator(android.view.animation.DecelerateInterpolator(2f))
            .withEndAction(null) // Ensure no GONE action persists
            .start()
        
        // Hide toggle when in lyrics view to avoid visual clutter
        binding.toggleWrapper.animate()
            .alpha(0f)
            .setDuration(200)
            .withEndAction {
                _binding?.toggleWrapper?.visibility = View.INVISIBLE
            }
            .start()
        
        // Dim background slightly for lyrics
        binding.lyricsDimmer.animate()
            .alpha(0.35f)
            .setDuration(400)
            .start()
            
        // Sync lyrics UI based on current status (observer only fires on CHANGE)
        syncLyricsUI()
        updateScreenOnState()
    }
    
    private fun showCoverView() {
        if (!isLyricsViewActive && binding.coverView.visibility == View.VISIBLE) return
        isLyricsViewActive = false
        
        // Prepare incoming view ONLY if not already visible
        if (binding.coverView.visibility != View.VISIBLE) {
            binding.coverView.translationX = -100f // Slide in from left
            binding.coverView.alpha = 0f
            binding.coverView.visibility = View.VISIBLE
        }
        
        // Animate lyrics out (slide right + fade)
        binding.lyricView.animate()
            .alpha(0f)
            .translationX(100f)
            .setDuration(300)
            .setInterpolator(android.view.animation.DecelerateInterpolator(2f))
            .withEndAction {
                _binding?.lyricView?.visibility = View.GONE
                _binding?.lyricView?.translationX = 0f // Reset
            }
            .start()
        
        binding.coverView.animate()
            .alpha(1f)
            .translationX(0f)
            .setDuration(300)
            .setInterpolator(android.view.animation.DecelerateInterpolator(2f))
            .withEndAction(null)
            .start()
            
        // Remove background dimming
        binding.lyricsDimmer.animate()
            .alpha(0f)
            .setDuration(300)
            .start()
        
        // Show toggle when returning to cover view
        binding.toggleWrapper.visibility = View.VISIBLE
        binding.toggleWrapper.animate()
            .alpha(1f)
            .setDuration(200)
            .start()
            
        updateScreenOnState()
    }

    private fun setupAlbumArtGestures() {
        val artView = binding.ivFullArt
        val touchSlop = ViewConfiguration.get(requireContext()).scaledTouchSlop
        val density = resources.displayMetrics.density
        val swipeThreshold = 65 * density
        var velocityTracker: android.view.VelocityTracker? = null

        var startX = 0f
        var startY = 0f
        var isHorizontalDrag = false
        var isVerticalSwipeDown = false

        var lastTapTime = 0L
        var lastTapX = 0f
        var lastTapY = 0f
        var consecutiveTapCount = 0

        artView.setOnTouchListener { v, event ->
            if (velocityTracker == null) {
                velocityTracker = android.view.VelocityTracker.obtain()
            }
            velocityTracker?.addMovement(event)

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (isTrackChangeAnimating) {
                        completeTrackChangeImmediately()
                    }
                    startX = event.rawX
                    startY = event.rawY
                    isHorizontalDrag = false
                    isVerticalSwipeDown = false
                    breathingAnimator?.cancel()

                    val now = System.currentTimeMillis()
                    if (now - lastTapTime < 450 && Math.abs(event.x - lastTapX) < 120 * density && Math.abs(event.y - lastTapY) < 120 * density) {
                        consecutiveTapCount++
                        if (consecutiveTapCount >= 2) {
                            val viewWidth = v.width.toFloat()
                            if (event.x < viewWidth * 0.35f) {
                                handleCumulativeSeek(isForward = false)
                            } else if (event.x > viewWidth * 0.65f) {
                                handleCumulativeSeek(isForward = true)
                            } else {
                                triggerDoubleTapFavorite()
                                consecutiveTapCount = 0 // Only reset count for favorite
                            }
                        }
                    } else {
                        consecutiveTapCount = 1
                    }
                    lastTapTime = now
                    lastTapX = event.x
                    lastTapY = event.y

                    v.parent.requestDisallowInterceptTouchEvent(true)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - startX
                    val dy = event.rawY - startY
                    val absDx = Math.abs(dx)
                    val absDy = Math.abs(dy)

                    if (absDx > touchSlop || absDy > touchSlop) {
                        consecutiveTapCount = 0
                    }

                    if (!isHorizontalDrag && !isVerticalSwipeDown) {
                        if (absDx > touchSlop && absDx > absDy * 1.1f) {
                            isHorizontalDrag = true
                            v.parent.requestDisallowInterceptTouchEvent(true)
                        } else if (dy > touchSlop && absDy > absDx * 1.1f) {
                            isVerticalSwipeDown = true
                            // User is dragging down on album cover: allow BottomSheetBehavior to collapse naturally
                            v.parent.requestDisallowInterceptTouchEvent(false)
                        }
                    }

                    if (isHorizontalDrag) {
                        v.parent.requestDisallowInterceptTouchEvent(true)
                        val viewWidth = if (artView.width > 0) artView.width.toFloat() else 600f
                        artView.translationX = dx * 0.9f
                        artView.rotation = (dx / viewWidth * 12f).coerceIn(-6f, 6f)
                        val scale = (1f - (absDx / viewWidth * 0.12f)).coerceIn(0.92f, 1f)
                        artView.scaleX = scale
                        artView.scaleY = scale
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (isHorizontalDrag) {
                        velocityTracker?.computeCurrentVelocity(1000)
                        val velX = velocityTracker?.xVelocity ?: 0f
                        val totalDx = event.rawX - startX

                        val isNextSwipe = totalDx < -swipeThreshold || (velX < -600 && totalDx < -touchSlop)
                        val isPrevSwipe = totalDx > swipeThreshold || (velX > 600 && totalDx > touchSlop)

                        if (isNextSwipe) {
                            com.wayne.musicdeck.utils.HapticManager.performSpringClick(requireContext())
                            animateTrackChange(isNext = true)
                        } else if (isPrevSwipe) {
                            com.wayne.musicdeck.utils.HapticManager.performSpringClick(requireContext())
                            animateTrackChange(isNext = false)
                        } else {
                            artView.animate()
                                .translationX(0f)
                                .rotation(0f)
                                .scaleX(1f)
                                .scaleY(1f)
                                .setDuration(260)
                                .setInterpolator(android.view.animation.OvershootInterpolator(1.2f))
                                .withEndAction {
                                    if (viewModel.mediaController.value?.isPlaying == true) {
                                        startBreathingAnimation()
                                    }
                                }
                                .start()
                        }
                    } else if (isVerticalSwipeDown) {
                        val dy = event.rawY - startY
                        velocityTracker?.computeCurrentVelocity(1000)
                        val velY = velocityTracker?.yVelocity ?: 0f
                        val absDx = Math.abs(event.rawX - startX)

                        if (dy > swipeThreshold || (velY > 600 && dy > touchSlop && dy > absDx)) {
                            com.wayne.musicdeck.utils.HapticManager.performSpringClick(requireContext())
                            dismiss()
                            v.parent.requestDisallowInterceptTouchEvent(false)
                            velocityTracker?.recycle()
                            velocityTracker = null
                            return@setOnTouchListener true
                        }
                    } else {
                        if (viewModel.mediaController.value?.isPlaying == true) {
                            startBreathingAnimation()
                        }
                    }
                    // Release parent intercept lock
                    v.parent.requestDisallowInterceptTouchEvent(false)
                    velocityTracker?.recycle()
                    velocityTracker = null
                    isHorizontalDrag = false
                    isVerticalSwipeDown = false
                    true
                }
                else -> false
            }
        }

        // Start monitoring system volume for high-volume warning
        setupVolumeWarningObserver()
    }

    /**
     * Automated high-volume warning system.
     * Monitors hardware media volume via VOLUME_CHANGED_ACTION broadcast receiver
     * and displays an ambient non-blocking warning pill when volume exceeds 80% of max.
     */
    private fun setupVolumeWarningObserver() {
        val ctx = context ?: return
        val audioManager = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val maxVolume = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val threshold = (maxVolume * 0.8f).toInt()

        fun checkAndNotify(currentVol: Int) {
            val isAbove = currentVol >= threshold
            if (isAbove) {
                showVolumeWarning()
            } else if (wasAboveThreshold) {
                hideVolumeWarning()
            }
            wasAboveThreshold = isAbove
        }

        // Check initial state
        val initialVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        wasAboveThreshold = initialVol >= threshold
        if (wasAboveThreshold) {
            showVolumeWarning()
        }

        volumeReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == "android.media.VOLUME_CHANGED_ACTION") {
                    val streamType = intent.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", -1)
                    if (streamType == AudioManager.STREAM_MUSIC || streamType == -1) {
                        val currentVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                        checkAndNotify(currentVol)
                    }
                }
            }
        }

        val filter = IntentFilter("android.media.VOLUME_CHANGED_ACTION")
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ctx.registerReceiver(volumeReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                ctx.registerReceiver(volumeReceiver, filter)
            }
        } catch (e: Exception) {
            android.util.Log.w("PlayerBottomSheet", "Failed to register volume receiver", e)
        }
    }

    private fun showVolumeWarning() {
        val binding = _binding ?: return
        hideVolumeWarningRunnable?.let { binding.tvVolumeWarning.removeCallbacks(it) }

        binding.tvVolumeWarning.visibility = View.VISIBLE
        binding.tvVolumeWarning.alpha = 0f
        binding.tvVolumeWarning.animate()
            .alpha(1f)
            .setDuration(200)
            .withEndAction {
                // Auto-hide after 3 seconds
                hideVolumeWarningRunnable = Runnable {
                    _binding?.tvVolumeWarning?.animate()
                        ?.alpha(0f)
                        ?.setDuration(300)
                        ?.withEndAction {
                            _binding?.tvVolumeWarning?.visibility = View.GONE
                        }
                        ?.start()
                }
                _binding?.tvVolumeWarning?.postDelayed(hideVolumeWarningRunnable, 3000)
            }
            .start()
    }

    private fun hideVolumeWarning() {
        val binding = _binding ?: return
        hideVolumeWarningRunnable?.let { binding.tvVolumeWarning.removeCallbacks(it) }
        binding.tvVolumeWarning.animate()
            .alpha(0f)
            .setDuration(300)
            .withEndAction {
                _binding?.tvVolumeWarning?.visibility = View.GONE
            }
            .start()
    }

    private fun unregisterVolumeObserver() {
        volumeReceiver?.let {
            try {
                context?.unregisterReceiver(it)
            } catch (e: Exception) {
                // Ignore if already unregistered
            }
        }
        volumeReceiver = null
    }

    private var accumulatedSeekSeconds = 0
    private var seekFeedbackResetRunnable: Runnable? = null
    private var lastSeekIsForward: Boolean? = null

    private fun handleCumulativeSeek(isForward: Boolean) {
        val binding = _binding ?: return
        val player = viewModel.mediaController.value ?: return

        // If switching direction (e.g. forward vs rewind), reset counter
        if (lastSeekIsForward != isForward) {
            accumulatedSeekSeconds = 0
            lastSeekIsForward = isForward
        }

        accumulatedSeekSeconds += 10

        val current = player.currentPosition
        val duration = player.duration
        val target = if (isForward) {
            if (duration > 0) (current + 10000).coerceAtMost(duration) else current + 10000
        } else {
            (current - 10000).coerceAtLeast(0L)
        }
        player.seekTo(target)
        com.wayne.musicdeck.utils.HapticManager.performSpringClick(requireContext())

        showSeekFeedback(isForward, accumulatedSeekSeconds)
    }

    private fun showSeekFeedback(isForward: Boolean, totalSeconds: Int) {
        val binding = _binding ?: return
        val overlay = if (isForward) binding.layoutSeekForward else binding.layoutSeekRewind
        val icon = if (isForward) binding.ivSeekForwardIcon else binding.ivSeekRewindIcon
        val tvNumber = if (isForward) binding.tvSeekForwardNumber else binding.tvSeekRewindNumber

        // Hide opposite overlay if visible
        val otherOverlay = if (isForward) binding.layoutSeekRewind else binding.layoutSeekForward
        otherOverlay.animate().cancel()
        otherOverlay.visibility = View.GONE

        // Update the accumulated seconds text (e.g. "5", "10", "15", "20")
        tvNumber.text = "$totalSeconds"

        // Cancel previous pending dismissal runnable
        seekFeedbackResetRunnable?.let { overlay.removeCallbacks(it) }

        // Animate overlay entrance / punch bounce
        overlay.animate().cancel()
        overlay.visibility = View.VISIBLE
        overlay.alpha = 1f
        overlay.scaleX = 1.25f
        overlay.scaleY = 1.25f

        overlay.animate()
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(160)
            .setInterpolator(android.view.animation.OvershootInterpolator(1.8f))
            .start()

        // Icon subtle spin pulse
        icon.animate().cancel()
        icon.rotation = if (isForward) 20f else -20f
        icon.animate()
            .rotation(0f)
            .setDuration(220)
            .setInterpolator(android.view.animation.DecelerateInterpolator(2f))
            .start()

        // Set auto-hide timer after 650ms of inactivity
        seekFeedbackResetRunnable = Runnable {
            overlay.animate()
                .alpha(0f)
                .scaleX(0.85f)
                .scaleY(0.85f)
                .setDuration(200)
                .withEndAction {
                    overlay.visibility = View.GONE
                    overlay.scaleX = 1f
                    overlay.scaleY = 1f
                    accumulatedSeekSeconds = 0
                    lastSeekIsForward = null
                }
                .start()
        }
        overlay.postDelayed(seekFeedbackResetRunnable, 650)
    }

    private fun triggerDoubleTapFavorite() {
        val player = viewModel.mediaController.value ?: return
        val currentPath = player.currentMediaItem?.mediaId ?: return
        val song = viewModel.songs.value?.find { it.data == currentPath } ?: return
        val wasFavorite = viewModel.favorites.value?.any { it.data == currentPath } == true

        com.wayne.musicdeck.utils.HapticManager.performSpringClick(requireContext())

        if (!wasFavorite) {
            viewModel.toggleFavorite(song)
            updateFavoriteIcon(true, animate = true)
        }

        playCoverHeartBurstAnimation()
    }

    private fun playCoverHeartBurstAnimation() {
        val binding = _binding ?: return
        val heart = binding.ivHeartBurst

        heart.animate().cancel()
        heart.visibility = View.VISIBLE
        heart.scaleX = 0.2f
        heart.scaleY = 0.2f
        heart.alpha = 0f
        heart.translationY = 0f

        heart.animate()
            .scaleX(1.3f)
            .scaleY(1.3f)
            .alpha(1f)
            .setDuration(220)
            .setInterpolator(android.view.animation.OvershootInterpolator(2.2f))
            .withEndAction {
                heart.animate()
                    .scaleX(1.0f)
                    .scaleY(1.0f)
                    .setDuration(100)
                    .withEndAction {
                        heart.animate()
                            .translationY(-40.dpToPx().toFloat())
                            .alpha(0f)
                            .setDuration(320)
                            .setStartDelay(180)
                            .setInterpolator(android.view.animation.AccelerateInterpolator())
                            .withEndAction {
                                heart.visibility = View.GONE
                                heart.translationY = 0f
                            }
                            .start()
                    }
                    .start()
            }
            .start()
    }

    private var seekTrackAnimator: ValueAnimator? = null

    private fun animateSeekBarExpansion(expand: Boolean) {
        val binding = _binding ?: return
        seekTrackAnimator?.cancel()

        val startHeight = binding.seekBar.maxHeight
        val targetHeight = if (expand) 8.dpToPx() else 4.dpToPx()

        binding.tvCurrentTime.animate()
            .scaleX(if (expand) 1.12f else 1.0f)
            .scaleY(if (expand) 1.12f else 1.0f)
            .alpha(if (expand) 1.0f else 0.8f)
            .setDuration(180)
            .start()

        seekTrackAnimator = ValueAnimator.ofInt(startHeight, targetHeight).apply {
            duration = 180
            interpolator = androidx.interpolator.view.animation.FastOutSlowInInterpolator()
            addUpdateListener { va ->
                if (_binding == null) return@addUpdateListener
                val h = va.animatedValue as Int
                binding.seekBar.minHeight = h
                binding.seekBar.maxHeight = h

                val fraction = (h - 4.dpToPx()).toFloat() / (4.dpToPx().coerceAtLeast(1))
                val targetThumb = (16.dpToPx() + (22.dpToPx() - 16.dpToPx()) * fraction).toInt()
                (binding.seekBar.thumb as? android.graphics.drawable.GradientDrawable)?.setSize(targetThumb, targetThumb)
                binding.seekBar.requestLayout()
            }
            start()
        }
    }

    private var targetPlaybackScale: Float = 1.0f

    private fun updateAlbumArtPlaybackScale(isPlaying: Boolean, animate: Boolean = true) {
        val binding = _binding ?: return

        // Maintain 1.0f scale as requested (removed shrink-on-pause behavior)
        if (animate && binding.artContainer.isAttachedToWindow) {
            binding.artContainer.animate().cancel()
            binding.artContainer.animate()
                .scaleX(1.0f)
                .scaleY(1.0f)
                .setDuration(300L)
                .setInterpolator(android.view.animation.DecelerateInterpolator(1.2f))
                .withLayer()
                .withEndAction {
                    if (isPlaying && viewModel.mediaController.value?.isPlaying == true) {
                        startBreathingAnimation()
                    } else {
                        stopBreathingAnimation()
                    }
                }
                .start()
        } else {
            binding.artContainer.animate().cancel()
            binding.artContainer.scaleX = 1.0f
            binding.artContainer.scaleY = 1.0f
            if (isPlaying && viewModel.mediaController.value?.isPlaying == true) {
                startBreathingAnimation()
            } else {
                stopBreathingAnimation()
            }
        }
    }

    private var isTrackChangeAnimating = false

    private fun loadIncomingArt(mediaItem: MediaItem?) {
        val incomingView = _binding?.ivFullArtIncoming ?: return
        val ctx = context ?: return
        if (mediaItem == null) {
            incomingView.setImageResource(R.drawable.default_album_art)
            return
        }
        val currentPath = mediaItem.mediaId
        val song = if (currentPath != null) viewModel.songs.value?.find { it.data == currentPath } else null
        val customCoverPath = song?.data?.let { path ->
            val prefs = ctx.getSharedPreferences("custom_covers", android.content.Context.MODE_PRIVATE)
            prefs.getString(path, null)
        }
        val imageData: Any = if (customCoverPath != null) {
            java.io.File(customCoverPath)
        } else if (song != null) {
            java.io.File(song.data)
        } else {
            mediaItem.mediaMetadata.artworkUri ?: R.drawable.default_album_art
        }

        val request = coil.request.ImageRequest.Builder(ctx)
            .data(imageData)
            .placeholder(R.drawable.default_album_art)
            .error(R.drawable.default_album_art)
            .target(
                onSuccess = { result ->
                    _binding?.ivFullArtIncoming?.setImageDrawable(result)
                },
                onError = {
                    _binding?.ivFullArtIncoming?.setImageResource(R.drawable.default_album_art)
                }
            )
            .transformations(RoundedCornersTransformation(32f))
            .build()
        coil.Coil.imageLoader(ctx).enqueue(request)
    }

    private fun completeTrackChangeImmediately() {
        if (!isTrackChangeAnimating) return
        val binding = _binding ?: return
        val artView = binding.ivFullArt
        val incomingView = binding.ivFullArtIncoming

        artView.animate().cancel()
        incomingView.animate().cancel()

        if (incomingView.drawable != null) {
            artView.setImageDrawable(incomingView.drawable)
        }
        artView.translationX = 0f
        artView.rotation = 0f
        artView.scaleX = 1f
        artView.scaleY = 1f
        artView.alpha = 1f

        incomingView.visibility = View.INVISIBLE
        incomingView.translationX = 0f
        incomingView.alpha = 1f

        isTrackChangeAnimating = false
    }

    private fun animateTrackChange(isNext: Boolean) {
        if (isTrackChangeAnimating) {
            completeTrackChangeImmediately()
        }
        val binding = _binding ?: return
        val artView = binding.ivFullArt
        val incomingView = binding.ivFullArtIncoming
        val player = viewModel.mediaController.value ?: return

        val targetIndex = if (isNext) player.nextMediaItemIndex else player.previousMediaItemIndex
        if (targetIndex == androidx.media3.common.C.INDEX_UNSET || targetIndex < 0 || targetIndex >= player.mediaItemCount) {
            // No song in target direction: spring back gracefully
            artView.animate()
                .translationX(0f)
                .rotation(0f)
                .scaleX(1f)
                .scaleY(1f)
                .alpha(1f)
                .setDuration(220)
                .setInterpolator(android.view.animation.OvershootInterpolator(1.2f))
                .withEndAction {
                    if (player.isPlaying) startBreathingAnimation()
                }
                .start()
            return
        }

        isTrackChangeAnimating = true
        breathingAnimator?.cancel()

        val targetMediaItem = player.getMediaItemAt(targetIndex)
        loadIncomingArt(targetMediaItem)

        val viewWidth = if (artView.width > 0) artView.width.toFloat() else 600f

        // Delay the heavy media player buffering by a few frames to prevent UI freeze/jank 
        // at the start of the swipe animation.
        artView.postDelayed({
            if (isNext) {
                player.seekToNext()
            } else {
                player.seekToPrevious()
            }
            player.play()
        }, 150)
        val exitX = if (isNext) -viewWidth * 1.05f else viewWidth * 1.05f
        val enterStartX = if (isNext) viewWidth * 1.05f else -viewWidth * 1.05f

        // Position incoming view just offstage in the incoming direction
        incomingView.translationX = enterStartX
        incomingView.rotation = if (isNext) 4f else -4f
        incomingView.scaleX = 0.94f
        incomingView.scaleY = 0.94f
        incomingView.alpha = 0.7f
        incomingView.visibility = View.VISIBLE

        // Smooth out the animation transition as requested
        artView.animate()
            .translationX(exitX)
            .rotation(if (isNext) -6f else 6f)
            .scaleX(0.95f)
            .scaleY(0.95f)
            .alpha(0.0f)
            .setDuration(350)
            .setInterpolator(androidx.interpolator.view.animation.FastOutSlowInInterpolator())
            .start()

        // And animate incoming art onto center stage with snappy 210ms timing
        incomingView.animate()
            .translationX(0f)
            .rotation(0f)
            .scaleX(1f)
            .scaleY(1f)
            .alpha(1f)
            .setDuration(350)
            .setInterpolator(androidx.interpolator.view.animation.FastOutSlowInInterpolator())
            .withEndAction {
                // Transfer loaded drawable to primary view seamlessly
                if (incomingView.drawable != null) {
                    artView.setImageDrawable(incomingView.drawable)
                }
                artView.translationX = 0f
                artView.rotation = 0f
                artView.scaleX = 1f
                artView.scaleY = 1f
                artView.alpha = 1f

                incomingView.visibility = View.INVISIBLE
                incomingView.translationX = 0f
                isTrackChangeAnimating = false

                if (player.isPlaying) {
                    startBreathingAnimation()
                }
            }
            .start()
    }

    private fun updateScreenOnState() {
        if (_binding == null) return
        val isPlaying = viewModel.mediaController.value?.isPlaying == true
        binding.root.keepScreenOn = isLyricsViewActive && isPlaying
    }

    override fun onStart() {
        super.onStart()
        val dialog = dialog as? BottomSheetDialog ?: return
        val bottomSheet = dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet) ?: return
        
        // Force full screen height
        val displayMetrics = resources.displayMetrics
        val height = displayMetrics.heightPixels
        
        bottomSheet.layoutParams?.height = ViewGroup.LayoutParams.MATCH_PARENT
        bottomSheet.requestLayout()
        
        val behavior = BottomSheetBehavior.from(bottomSheet)
        behavior.peekHeight = height
        behavior.state = BottomSheetBehavior.STATE_EXPANDED
        behavior.skipCollapsed = true
        behavior.isDraggable = true // Allow swipe-down dismissal
        
        setupEdgeToEdge(dialog)

        // Proactive Refresh: Ensure metadata is current when returning from background
        viewModel.mediaController.value?.let { player ->
            updateMetadata(player.currentMediaItem)
            _binding?.visualizerView?.setVisualizerEnabled(settingsManager.isVisualizerEnabled)
            _binding?.visualizerView?.setPlaying(player.isPlaying)
        }
        applyPlayerControlVisibility()
    }
    
    private fun setupEdgeToEdge(dialog: BottomSheetDialog) {
        val window = dialog.window ?: return
        
        // Make navigation, status bars transparent
        window.statusBarColor = android.graphics.Color.TRANSPARENT
        window.navigationBarColor = android.graphics.Color.TRANSPARENT
        
        // Disable contrast enforcement to prevent system scrims (Android 10+)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }

        // AGGRESSIVE IMMERSIVE MODE: Force layout behind system bars
        window.setFlags(
            android.view.WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            android.view.WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        )
        
        // Request edge-to-edge layout (still good practice)
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, false)
        
        // Handle insets (padding for status bar/nav bar)
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, windowInsets ->
            val insets = windowInsets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            
            // Add top padding for status bar (so header isn't hidden)
            // Add bottom padding for nav bar (so controls aren't hidden)
            view.setPadding(0, 0, 0, 0)
            binding.headerView.setPadding(
                binding.headerView.paddingLeft,
                insets.top, // Only pad the header top
                binding.headerView.paddingRight,
                binding.headerView.paddingBottom
            )
            
            // Set coverView and lyricView top padding to match headerView (insets.top + 56dp)
            val headerHeight = insets.top + 56.dpToPx()
            binding.coverView.setPadding(
                binding.coverView.paddingLeft,
                headerHeight,
                binding.coverView.paddingRight,
                insets.bottom + 16.dpToPx() // Original 16dp + nav bar height
            )
            
            binding.lyricView.setPadding(
                binding.lyricView.paddingLeft,
                headerHeight + 12.dpToPx(),
                binding.lyricView.paddingRight,
                insets.bottom + 16.dpToPx()
            )
            
            androidx.core.view.WindowInsetsCompat.CONSUMED
        }
    }
    
    private fun Int.dpToPx(): Int = (this * resources.displayMetrics.density).toInt()

    private fun setupPlayer(player: Player) {
        if (_binding == null) return
        // Skip duplicate setup when mediaController re-emits the same player.
        if (boundPlayer === player) return
        boundPlayer?.removeListener(playerListener)
        boundPlayer = player
        
        updateMetadata(player.currentMediaItem)
        binding.visualizerView.setVisualizerEnabled(settingsManager.isVisualizerEnabled)
        binding.visualizerView.setPlaying(player.isPlaying)
        updateAlbumArtPlaybackScale(player.isPlaying, animate = false)
        
        binding.tvTotalTime.text = formatTime(player.duration)
        if (player.duration > 0) {
            val progress = (player.currentPosition.toFloat() / player.duration * 1000f)
            binding.seekBar.progress = progress.toInt().coerceIn(0, 1000)
            binding.waveformSeekBar.progress = (player.currentPosition.toFloat() / player.duration).coerceIn(0f, 1f)
        }
        loadWaveformForTrack(player.currentMediaItem?.mediaId)
        binding.seekBar.post(updateProgressAction)

        binding.btnPlayPause.setOnClickListener {
            playHaptic(it)
            val willPlay = !player.isPlaying
            updatePlayPauseIcon(willPlay)
            if (willPlay) {
                player.play()
            } else {
                stopBreathingAnimation()
                player.pause()
            }
        }
        binding.btnPrev.setOnClickListener {
            playHaptic(it)
            animateTrackChange(isNext = false)
        }
        binding.btnNext.setOnClickListener {
            playHaptic(it)
            animateTrackChange(isNext = true)
        }
        
        // Repeat button
        binding.btnRepeat.setOnClickListener {
            playHaptic(it)
            playbackMode = (playbackMode + 1) % 4
            
            when (playbackMode) {
                0 -> {
                    player.repeatMode = Player.REPEAT_MODE_OFF
                    player.shuffleModeEnabled = false
                    showModeFeedbackPill("Repeat Off")
                }
                1 -> {
                    player.repeatMode = Player.REPEAT_MODE_ALL
                    player.shuffleModeEnabled = false
                    showModeFeedbackPill("Repeat All")
                }
                2 -> {
                    player.repeatMode = Player.REPEAT_MODE_ONE
                    player.shuffleModeEnabled = false
                    showModeFeedbackPill("Repeat One")
                }
                3 -> {
                    // Setting REPEAT_MODE_ALL + shuffleModeEnabled = true makes it an infinite shuffle loop
                    player.repeatMode = Player.REPEAT_MODE_ALL
                    player.shuffleModeEnabled = true
                    showModeFeedbackPill("Shuffle")
                }
            }
            updatePlaybackModeIcon()
        }
        
        // Favorite button
        binding.btnFavorite.setOnClickListener {
            playHaptic(it)
            val currentPath = player.currentMediaItem?.mediaId ?: return@setOnClickListener
            val song = viewModel.songs.value?.find { it.data == currentPath } ?: return@setOnClickListener
            
            val wasFavorite = viewModel.favorites.value?.any { it.data == currentPath } == true
            viewModel.toggleFavorite(song)
            updateFavoriteIcon(!wasFavorite, animate = true)
        }
        
        // Set initial favorite state
        val initialPath = player.currentMediaItem?.mediaId
        if (initialPath != null) {
            val isFav = viewModel.favorites.value?.any { it.data == initialPath } == true
            updateFavoriteIcon(isFav)
        }

        // SeekBar listeners
        binding.seekBar.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val duration = player.duration
                    if (duration > 0) {
                        binding.tvCurrentTime.text = formatTime((progress / 1000f * duration).toLong())
                    }
                    binding.waveformSeekBar.progress = (progress / 1000f).coerceIn(0f, 1f)
                }
            }

            override fun onStartTrackingTouch(seekBar: android.widget.SeekBar?) {
                isTracking = true
                animateSeekBarExpansion(true)
            }

            override fun onStopTrackingTouch(seekBar: android.widget.SeekBar?) {
                isTracking = false
                animateSeekBarExpansion(false)
                
                if (seekBar != null) {
                    val duration = player.duration
                    if (duration > 0) {
                        val seekPos = (seekBar.progress / 1000f * duration).toLong()
                        player.seekTo(seekPos)
                    }
                }
            }
        })

        // Waveform scrub listeners
        binding.waveformSeekBar.onStartTouch = {
            isWaveformSeeking = true
            binding.waveformSeekBar.animate().scaleY(1.22f).setDuration(180).start()
        }
        binding.waveformSeekBar.onSeekListener = { ratio ->
            val duration = player.duration
            if (duration > 0) {
                val seekPos = (ratio * duration).toLong()
                player.seekTo(seekPos)
                binding.tvCurrentTime.text = formatTime(seekPos)
                binding.seekBar.progress = (ratio * 1000f).toInt().coerceIn(0, 1000)
            }
        }
        binding.waveformSeekBar.onStopTouch = {
            isWaveformSeeking = false
            binding.waveformSeekBar.animate().scaleY(1.0f).setDuration(200).start()
        }

        // Determine initial playback mode
        playbackMode = when {
            player.shuffleModeEnabled -> 3
            player.repeatMode == Player.REPEAT_MODE_ONE -> 2
            player.repeatMode == Player.REPEAT_MODE_ALL -> 1
            else -> 0
        }

        updatePlayPauseIcon(player.isPlaying)
        updatePlaybackModeIcon()
        updateScreenOnState()
        
        player.addListener(playerListener)
    }
    
    private val playerListener = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            if (_binding == null) return
            updateMetadata(mediaItem)
            val player = viewModel.mediaController.value ?: return
            binding.tvTotalTime.text = formatTime(player.duration)
            loadWaveformForTrack(mediaItem?.mediaId)
            
            val currentPath = mediaItem?.mediaId
            val isFav = viewModel.favorites.value?.any { it.data == currentPath } == true
            updateFavoriteIcon(isFav)
            // Lyrics are now observed automatically via viewModel.lyrics logic
        }
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (_binding == null) return
            updatePlayPauseIcon(isPlaying)
            if (isPlaying) {
                binding.seekBar.post(updateProgressAction)
            } else {
                stopBreathingAnimation()
            }
            binding.visualizerView.setPlaying(isPlaying)
            updateScreenOnState()
        }
        override fun onPlaybackStateChanged(playbackState: Int) {
            if (_binding == null) return
            val player = viewModel.mediaController.value ?: return
            if (playbackState == Player.STATE_READY) {
                binding.tvTotalTime.text = formatTime(player.duration)
            }
        }
        override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
            if (_binding == null) return
            val player = viewModel.mediaController.value ?: return
            playbackMode = when {
                shuffleModeEnabled -> 3
                player.repeatMode == Player.REPEAT_MODE_ONE -> 2
                player.repeatMode == Player.REPEAT_MODE_ALL -> 1
                else -> 0
            }
            updatePlaybackModeIcon()
        }
        override fun onRepeatModeChanged(repeatMode: Int) {
            if (_binding == null) return
            val player = viewModel.mediaController.value ?: return
            playbackMode = when {
                player.shuffleModeEnabled -> 3
                repeatMode == Player.REPEAT_MODE_ONE -> 2
                repeatMode == Player.REPEAT_MODE_ALL -> 1
                else -> 0
            }
            updatePlaybackModeIcon()
        }
    }

    private fun updateMetadata(mediaItem: MediaItem?) {
        if (_binding == null) return
        val title = mediaItem?.mediaMetadata?.title?.toString() ?: "Not Playing"
        val artist = mediaItem?.mediaMetadata?.artist?.toString() ?: ""
        
        binding.tvFullTitle.text = title
        binding.tvFullArtist.text = artist
        
        val currentPath = mediaItem?.mediaId
        val ctx = context ?: return
        
        // Resolve song object for deeper metadata (albumId, custom art)
        val song = if (currentPath != null) viewModel.songs.value?.find { it.data == currentPath } else null
        
        // Smart art resolution logic (sync with ImageUtils)
        val customCoverPath = song?.data?.let { path -> 
            val prefs = ctx.getSharedPreferences("custom_covers", android.content.Context.MODE_PRIVATE)
            prefs.getString(path, null)
        }
        
        val imageData: Any = if (customCoverPath != null) {
            java.io.File(customCoverPath)
        } else if (song != null) {
            java.io.File(song.data) // PRIORITY: Load as File so custom CoilAudioFetcher intercepts it!
        } else {
            mediaItem?.mediaMetadata?.artworkUri ?: R.drawable.default_album_art
        }
        
        val request = coil.request.ImageRequest.Builder(ctx)
            .data(imageData)
            .crossfade(true)
            .allowHardware(false) // Required for Palette
            .placeholder(R.drawable.default_album_art)
            .error(R.drawable.default_album_art)
            .target(
                onSuccess = { result ->
                    _binding?.ivFullArt?.setImageDrawable(result)
                    // Extract colors for dynamic background
                    val bitmap = (result as? android.graphics.drawable.BitmapDrawable)?.bitmap
                    if (bitmap != null) {
                        androidx.palette.graphics.Palette.from(bitmap).generate { palette ->
                            if (_binding != null) applyDynamicBackground(palette)
                        }
                    }
                },
                onError = {
                    _binding?.ivFullArt?.setImageResource(R.drawable.default_album_art)
                    if (_binding != null) {
                        applyDynamicBackground(null)
                        updateSeekBarColor(android.graphics.Color.WHITE)
                    }
                }
            )
            .transformations(RoundedCornersTransformation(32f))
            .build()
        
        // CRITICAL: We must use the global Coil ImageLoader which has our custom MP3 Audio Fetcher attached!
        // Instantiating a new ImageLoader() bypasses our initialization in MusicApp.kt.
        coil.Coil.imageLoader(ctx).enqueue(request)

        // Pre-cache adjacent album artwork for ultra-fast, stutter-free track swiping
        prefetchAdjacentArtwork()
    }

    private fun prefetchAdjacentArtwork() {
        val player = viewModel.mediaController.value ?: return
        val ctx = context ?: return
        val nextIdx = player.nextMediaItemIndex
        val prevIdx = player.previousMediaItemIndex
        listOf(nextIdx, prevIdx).forEach { idx ->
            if (idx != androidx.media3.common.C.INDEX_UNSET && idx >= 0 && idx < player.mediaItemCount) {
                val item = player.getMediaItemAt(idx)
                val path = item.mediaId
                val song = if (path != null) viewModel.songs.value?.find { it.data == path } else null
                val customCoverPath = song?.data?.let { songPath ->
                    val prefs = ctx.getSharedPreferences("custom_covers", android.content.Context.MODE_PRIVATE)
                    prefs.getString(songPath, null)
                }
                val data: Any = if (customCoverPath != null) {
                    java.io.File(customCoverPath)
                } else if (song != null) {
                    java.io.File(song.data)
                } else {
                    item.mediaMetadata.artworkUri ?: return@forEach
                }
                val req = coil.request.ImageRequest.Builder(ctx)
                    .data(data)
                    .transformations(RoundedCornersTransformation(32f))
                    .build()
                coil.Coil.imageLoader(ctx).enqueue(req)
            }
        }
    }
    
    private fun isColorDark(color: Int): Boolean {
        return androidx.core.graphics.ColorUtils.calculateLuminance(color) < 0.4
    }
    
    private fun darkenColor(color: Int, factor: Float = 0.5f): Int {
        val hsv = FloatArray(3)
        android.graphics.Color.colorToHSV(color, hsv)
        hsv[2] *= factor // Reduce brightness
        return android.graphics.Color.HSVToColor(hsv)
    }
    
    /** Soften a bright color for use as a pleasant light background. */
    private fun softenColor(color: Int, saturationFactor: Float = 0.7f): Int {
        val hsl = FloatArray(3)
        androidx.core.graphics.ColorUtils.colorToHSL(color, hsl)
        hsl[1] *= saturationFactor  // Reduce saturation to avoid neon-bright backgrounds
        hsl[2] = hsl[2].coerceIn(0.75f, 0.90f)  // Keep lightness in a pleasant range
        return androidx.core.graphics.ColorUtils.HSLToColor(hsl)
    }
    
    /** Derive a rich, dark accent from a bright dominant color (e.g., bright yellow → deep gold). */
    private fun deepenColor(color: Int): Int {
        val hsl = FloatArray(3)
        androidx.core.graphics.ColorUtils.colorToHSL(color, hsl)
        hsl[1] = (hsl[1] * 1.5f).coerceAtMost(1f)  // Boost saturation aggressively for richness
        hsl[2] = 0.22f  // Dark enough to guarantee contrast against light backgrounds
        return androidx.core.graphics.ColorUtils.HSLToColor(hsl)
    }

    private fun applyDynamicBackground(palette: androidx.palette.graphics.Palette?) {
        val ctx = context ?: return
        val defaultColor = com.google.android.material.color.MaterialColors.getColor(
            ctx, com.google.android.material.R.attr.colorSurface, android.graphics.Color.BLACK
        )
        
        if (palette == null) {
            applyMeshBackground(defaultColor, darkenColor(defaultColor, 0.7f), false)
            updateSeekBarColor(android.graphics.Color.WHITE, false)
            _binding?.visualizerView?.setThemeColors(defaultColor, android.graphics.Color.WHITE)
            return
        }
        
        // Extract all palette swatches
        val dominant = palette.getDominantColor(android.graphics.Color.TRANSPARENT)
        val darkVibrant = palette.getDarkVibrantColor(android.graphics.Color.TRANSPARENT)
        val darkMuted = palette.getDarkMutedColor(android.graphics.Color.TRANSPARENT)
        val vibrant = palette.getVibrantColor(android.graphics.Color.TRANSPARENT)
        val lightVibrant = palette.getLightVibrantColor(android.graphics.Color.TRANSPARENT)
        
        // Flagship Apple Music / Spotify approach:
        // Always maintain a rich, ambient dark/deep background so white text, white icons,
        // and white lyrics pop with perfect contrast on every single album cover.
        val dominantLuminance = if (dominant != android.graphics.Color.TRANSPARENT) {
            androidx.core.graphics.ColorUtils.calculateLuminance(dominant)
        } else 0.0
        
        val selectedColor = when {
            dominant != android.graphics.Color.TRANSPARENT && dominantLuminance < 0.35 -> dominant
            dominant != android.graphics.Color.TRANSPARENT -> deepenColor(dominant)
            darkVibrant != android.graphics.Color.TRANSPARENT -> darkVibrant
            darkMuted != android.graphics.Color.TRANSPARENT -> darkMuted
            vibrant != android.graphics.Color.TRANSPARENT -> darkenColor(vibrant, 0.5f)
            else -> defaultColor
        }
        
        // Secondary color for rich vertical gradient depth
        val secondaryColor = when {
            darkMuted != android.graphics.Color.TRANSPARENT && darkMuted != selectedColor -> darkMuted
            darkVibrant != android.graphics.Color.TRANSPARENT && darkVibrant != selectedColor -> darkVibrant
            else -> darkenColor(selectedColor, 0.7f)
        }
        
        applyMeshBackground(selectedColor, secondaryColor, false)
        
        // Helper to choose accent color with good contrast against selectedColor
        fun getHighContrastAccent(bg: Int, candidates: List<Int>, fallback: Int): Int {
            for (color in candidates) {
                if (color == android.graphics.Color.TRANSPARENT) continue
                if (androidx.core.graphics.ColorUtils.calculateContrast(color, bg) >= 3.0) return color
            }
            return fallback
        }
        
        val accentColor = getHighContrastAccent(
            selectedColor,
            listOf(lightVibrant, vibrant),
            android.graphics.Color.WHITE
        )
        
        updateSeekBarColor(accentColor, false)
        _binding?.visualizerView?.setThemeColors(selectedColor, accentColor)
        // Lyrics: Always crisp white for flagship readability and visual unity
        lyricsAdapter.activeColor = android.graphics.Color.WHITE
        updateTextColors(true)
    }
    
    private fun updateTextColors(useLightText: Boolean) {
        val textColor = if (useLightText) android.graphics.Color.WHITE else android.graphics.Color.BLACK
        val secondaryColor = if (useLightText) 0xB3FFFFFF.toInt() else 0xB3000000.toInt() // 70% opacity
        
        // Update title and artist
        binding.tvFullTitle.setTextColor(textColor)
        binding.tvFullArtist.setTextColor(secondaryColor)
        
        // Update time labels
        binding.tvCurrentTime.setTextColor(secondaryColor)
        binding.tvTotalTime.setTextColor(secondaryColor)
        
        // Update header icons (exclude Favorite, it manages its own color)
        val iconTint = android.content.res.ColorStateList.valueOf(textColor)
        binding.btnCollapse.imageTintList = iconTint
        binding.btnMenu.imageTintList = iconTint
        binding.btnPlayPause.imageTintList = iconTint
        binding.btnPrev.imageTintList = iconTint
        binding.btnNext.imageTintList = iconTint
        binding.btnQueue.imageTintList = iconTint
        
        // Re-apply repeat icon color based on new dynamic theme colors
        updatePlaybackModeIcon()
    }

    fun setVisualizerEnabled(enabled: Boolean) {
        _binding?.visualizerView?.setVisualizerEnabled(enabled)
    }

    
    private fun applyMeshBackground(primary: Int, secondary: Int, isLightMode: Boolean = false) {
        if (isLightMode) {
            // Light mode: keep the entire gradient in the same warm color family
            // Use HSL to darken while preserving hue (HSV-based darkenColor strips warmth)
            val hsl = FloatArray(3)
            androidx.core.graphics.ColorUtils.colorToHSL(primary, hsl)
            // Mid-tone: slightly deeper and more saturated
            val midHsl = hsl.copyOf()
            midHsl[1] = (midHsl[1] * 1.1f).coerceAtMost(1f)
            midHsl[2] = (midHsl[2] * 0.85f).coerceAtLeast(0.55f)
            val midColor = androidx.core.graphics.ColorUtils.HSLToColor(midHsl)
            // Bottom: noticeably deeper but still in-family
            val bottomHsl = hsl.copyOf()
            bottomHsl[1] = (bottomHsl[1] * 1.2f).coerceAtMost(1f)
            bottomHsl[2] = (bottomHsl[2] * 0.65f).coerceAtLeast(0.35f)
            val bottomColor = androidx.core.graphics.ColorUtils.HSLToColor(bottomHsl)
            
            val gradient = android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(primary, midColor, bottomColor)
            )
            binding.root.background = gradient
        } else {
            // Dark mode: diagonal gradient fading to black (existing behavior)
            val gradient = android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
                intArrayOf(primary, secondary, android.graphics.Color.BLACK)
            )
            binding.root.background = gradient
        }
        binding.headerView.backgroundTintList = android.content.res.ColorStateList.valueOf(android.graphics.Color.TRANSPARENT)
    }
    
    private fun updateSeekBarColor(color: Int, isLightMode: Boolean = false) {
        // Tint thumb
        binding.seekBar.thumb.setTint(color)
        
        // Tint progress and adapt track background for visibility
        val progressDrawable = binding.seekBar.progressDrawable
        if (progressDrawable is android.graphics.drawable.LayerDrawable) {
            val progressLayer = progressDrawable.findDrawableByLayerId(android.R.id.progress)
            progressLayer?.setTint(color)
            // Adaptive track: 15% black on light backgrounds, 15% white on dark backgrounds
            val trackColor = if (isLightMode) 0x26000000.toInt() else 0x26FFFFFF.toInt()
            val bgLayer = progressDrawable.findDrawableByLayerId(android.R.id.background)
            bgLayer?.setTint(trackColor)
        } else {
            // Fallback if not a LayerDrawable (shouldn't happen with our XML)
            progressDrawable.setTint(color)
        }
        
        // Tint Play/Pause Ring
        binding.playPauseContainer.background?.setTint(color)

        // Tint Waveform Seek Bar
        binding.waveformSeekBar.activeColor = color
        binding.waveformSeekBar.inactiveColor = if (isLightMode) 0x26000000.toInt() else 0x33FFFFFF.toInt()
    }
    


    private fun updatePlayPauseIcon(isPlaying: Boolean) {
        if (_binding == null) return
        val icon = if (isPlaying) R.drawable.ic_pause_rounded else R.drawable.ic_play_rounded
        binding.btnPlayPause.setImageResource(icon)
        updateAlbumArtPlaybackScale(isPlaying, animate = true)
    }

    private fun updatePlaybackModeIcon() {
        if (_binding == null) return
        
        val icon = when (playbackMode) {
            1 -> R.drawable.ic_repeat_all
            2 -> R.drawable.ic_repeat_one
            3 -> R.drawable.ic_shuffle_on
            else -> R.drawable.ic_repeat_off
        }
        binding.btnRepeat.setImageResource(icon)
        
        val isActive = playbackMode != 0
        
        // Active = Theme Accent Color (colorPrimary)
        // Inactive = Solid white/black (colorOnSurface)
        val tintColor = if (isActive) {
            com.google.android.material.color.MaterialColors.getColor(
                requireContext(),
                com.google.android.material.R.attr.colorPrimary,
                0
            )
        } else {
            com.google.android.material.color.MaterialColors.getColor(
                requireContext(),
                com.google.android.material.R.attr.colorOnSurface,
                0
            )
        }
        
        binding.btnRepeat.imageTintList = android.content.res.ColorStateList.valueOf(tintColor)
    }

    private fun showModeFeedbackPill(text: String) {
        val ctx = context ?: return
        android.widget.Toast.makeText(ctx, text, android.widget.Toast.LENGTH_SHORT).show()
    }

    private fun formatTime(ms: Long): String {
        if (ms <= 0) return "0:00"
        val totalSeconds = ms / 1000
        val minutes = totalSeconds / 60
        val seconds = totalSeconds % 60
        return String.format(Locale.getDefault(), "%d:%02d", minutes, seconds)
    }

    override fun onDestroyView() {
        // Cancel all view animations FIRST while binding is still valid
        _binding?.coverView?.animate()?.cancel()
        _binding?.lyricView?.animate()?.cancel()
        _binding?.toggleWrapper?.animate()?.cancel()
        _binding?.lyricsDimmer?.animate()?.cancel()
        _binding?.scrollTimestampContainer?.animate()?.cancel()
        
        // Stop breathing animation
        stopBreathingAnimation()
        
        // Remove all pending Runnables (BEFORE super.onDestroyView detaches views)
        _binding?.seekBar?.removeCallbacks(updateProgressAction)
        hideScrubberRunnable?.let { runnable ->
            _binding?.scrollTimestampContainer?.removeCallbacks(runnable)
        }
        // Also remove from the main handler as a safety net
        _binding?.seekBar?.handler?.removeCallbacks(updateProgressAction)
        
        // Unregister volume warning observer
        seekTrackAnimator?.cancel()
        unregisterVolumeObserver()
        hideVolumeWarningRunnable?.let { _binding?.tvVolumeWarning?.removeCallbacks(it) }
        
        // Remove player listener
        boundPlayer?.removeListener(playerListener)
        boundPlayer = null

        // Stop cue marker observation
        val markerListener = cueMarkersListener
        if (markerListener != null) cueMarkersPlayer?.removeListener(markerListener)
        cueMarkersPlayer = null
        cueMarkersListener = null
        cueMarkersJob?.cancel()
        cueMarkersJob = null
        
        // Null out binding before super to prevent any lingering callbacks
        _binding = null
        
        // Call super LAST, this detaches views from the window hierarchy
        super.onDestroyView()
    }
    
    private fun updateFavoriteIcon(isFavorite: Boolean, animate: Boolean = false) {
        if (_binding == null) return
        binding.btnFavorite.setImageResource(
            if (isFavorite) R.drawable.ic_favorite else R.drawable.ic_favorite_border
        )
        val tintColor = if (isFavorite) {
            requireContext().getColor(R.color.colorRose)
        } else {
            com.google.android.material.color.MaterialColors.getColor(
                requireContext(),
                com.google.android.material.R.attr.colorOnSurface,
                0
            )
        }
        binding.btnFavorite.imageTintList = android.content.res.ColorStateList.valueOf(tintColor)
        
        // Heart explosion animation when favoriting
        if (animate && isFavorite) {
            playHeartExplosionAnimation()
        }
    }
    
    private fun playHeartExplosionAnimation() {
        val btn = binding.btnFavorite
        
        // Scale up animation
        val scaleUp = android.view.animation.ScaleAnimation(
            1f, 1.4f, 1f, 1.4f,
            android.view.animation.Animation.RELATIVE_TO_SELF, 0.5f,
            android.view.animation.Animation.RELATIVE_TO_SELF, 0.5f
        ).apply {
            duration = 150
            fillAfter = true
        }
        
        // Scale down with bounce
        val scaleDown = android.view.animation.ScaleAnimation(
            1.4f, 1f, 1.4f, 1f,
            android.view.animation.Animation.RELATIVE_TO_SELF, 0.5f,
            android.view.animation.Animation.RELATIVE_TO_SELF, 0.5f
        ).apply {
            duration = 200
            interpolator = android.view.animation.OvershootInterpolator(3f)
            fillAfter = true
        }
        
        val animSet = android.view.animation.AnimationSet(false)
        scaleDown.startOffset = 150
        animSet.addAnimation(scaleUp)
        animSet.addAnimation(scaleDown)
        
        btn.startAnimation(animSet)
    }

    private var breathingAnimator: ValueAnimator? = null

    private fun startBreathingAnimation() {
        if (!settingsManager.isAlbumPulsingEnabled) {
            stopBreathingAnimation()
            return
        }
        if (breathingAnimator != null && breathingAnimator!!.isRunning) return
        if (_binding == null) return

        // Respect system "Remove Animations" accessibility setting
        val animatorScale = android.provider.Settings.Global.getFloat(
            requireContext().contentResolver,
            android.provider.Settings.Global.ANIMATOR_DURATION_SCALE,
            1.0f
        )
        if (animatorScale == 0f) return

        breathingAnimator = ValueAnimator.ofFloat(1.0f, 1.03f).apply {
            duration = 1800 // Lively, enthusiastic pulse
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator = android.view.animation.AccelerateDecelerateInterpolator()
            addUpdateListener { animator ->
                if (_binding != null) {
                    val scale = animator.animatedValue as Float
                    binding.ivFullArt.scaleX = scale
                    binding.ivFullArt.scaleY = scale
                }
            }
            start()
        }
    }

    private fun stopBreathingAnimation() {
        breathingAnimator?.cancel()
        breathingAnimator = null
        val b = _binding ?: return
        if (b.ivFullArt.scaleX != 1.0f) {
            b.ivFullArt.animate()
                .scaleX(1.0f)
                .scaleY(1.0f)
                .setDuration(240L)
                .setInterpolator(android.view.animation.DecelerateInterpolator())
                .start()
        }
    }

    private fun playHaptic(view: View) {
        view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
    }

    @Suppress("DEPRECATION")
    private fun isFloatingLyricServiceRunning(): Boolean {
        val manager = requireContext().getSystemService(android.content.Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        for (service in manager.getRunningServices(Int.MAX_VALUE)) {
            if (FloatingLyricService::class.java.name == service.service.className) {
                return true
            }
        }
        return false
    }

    private fun showDesktopLyricsPopup() {
        val ctx = requireContext()
        val dialog = BottomSheetDialog(ctx, R.style.TransparentBottomSheetDialog)
        val sheetView = layoutInflater.inflate(R.layout.bottom_sheet_lyrics_options, null)
        dialog.setContentView(sheetView)

        val switchDesktop = sheetView.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.switchDesktopLyrics)
        val rowDesktop = sheetView.findViewById<View>(R.id.rowDesktopLyrics)
        val rowFont = sheetView.findViewById<View>(R.id.rowFontSize)
        val ivIcon = sheetView.findViewById<ImageView>(R.id.ivDesktopLyricsIcon)

        val isRunning = isFloatingLyricServiceRunning()
        switchDesktop.isChecked = isRunning
        ivIcon.setImageResource(R.drawable.ic_floating_window)

        rowDesktop.setOnClickListener {
            playHaptic(it)
            val currentlyRunning = isFloatingLyricServiceRunning()
            if (currentlyRunning) {
                FloatingLyricService.stop(ctx)
                switchDesktop.isChecked = false
                DeckToast.show(binding.root, "Desktop Lyrics disabled", R.drawable.ic_floating_window)
                dialog.dismiss()
            } else {
                if (android.provider.Settings.canDrawOverlays(ctx)) {
                    FloatingLyricService.start(ctx)
                    switchDesktop.isChecked = true
                    DeckToast.show(binding.root, "Desktop Lyrics enabled", R.drawable.ic_floating_window)
                    dialog.dismiss()
                } else {
                    val intent = android.content.Intent(
                        android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        android.net.Uri.parse("package:${ctx.packageName}")
                    )
                    startActivity(intent)
                    DeckToast.show(binding.root, "Please grant overlay permission", R.drawable.ic_floating_window, isLong = true)
                }
            }
        }

        rowFont.setOnClickListener {
            playHaptic(it)
            dialog.dismiss()
            showFontSizeBottomSheet()
        }

        val rowLyricCard = sheetView.findViewById<View>(R.id.rowLyricCard)
        rowLyricCard?.setOnClickListener {
            playHaptic(it)
            dialog.dismiss()
            LyricCardBottomSheet.newInstance().show(childFragmentManager, "LyricCardBottomSheet")
        }

        val currentSongPath = viewModel.mediaController.value?.currentMediaItem?.mediaId
        val btnOffsetMinus = sheetView.findViewById<android.widget.TextView>(R.id.btnLyricOffsetMinus)
        val btnOffsetPlus = sheetView.findViewById<android.widget.TextView>(R.id.btnLyricOffsetPlus)
        val tvOffsetValue = sheetView.findViewById<android.widget.TextView>(R.id.tvLyricOffsetValue)

        fun renderOffset() {
            val ms = settingsManager.getLyricOffsetMs(currentSongPath)
            val sec = ms / 1000.0
            tvOffsetValue?.text = if (ms > 0) String.format("+%.1fs", sec) else String.format("%.1fs", sec)
            viewModel.mediaController.value?.let { player ->
                val newIndex = lyricsAdapter.updateTime(player.currentPosition + 30 + ms)
                if (newIndex != -1) smoothScrollToCenter(newIndex)
            }
        }
        renderOffset()

        btnOffsetMinus?.setOnClickListener {
            playHaptic(it)
            if (currentSongPath != null) {
                settingsManager.setLyricOffsetMs(currentSongPath, settingsManager.getLyricOffsetMs(currentSongPath) - 100L)
                renderOffset()
            }
        }
        btnOffsetPlus?.setOnClickListener {
            playHaptic(it)
            if (currentSongPath != null) {
                settingsManager.setLyricOffsetMs(currentSongPath, settingsManager.getLyricOffsetMs(currentSongPath) + 100L)
                renderOffset()
            }
        }
        tvOffsetValue?.setOnClickListener {
            playHaptic(it)
            if (currentSongPath != null) {
                settingsManager.setLyricOffsetMs(currentSongPath, 0L)
                renderOffset()
            }
        }

        dialog.show()
    }

    private fun showFontSizeBottomSheet() {
        val dialog = BottomSheetDialog(requireContext(), R.style.TransparentBottomSheetDialog)
        val container = android.widget.LinearLayout(requireContext()).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(24.dpToPx(), 32.dpToPx(), 24.dpToPx(), 32.dpToPx())
            background = androidx.core.content.ContextCompat.getDrawable(context, R.drawable.bg_bottom_sheet_glassmorphic)
        }
        
        // Title
        val title = android.widget.TextView(requireContext()).apply {
            text = "Change font size"
            textSize = 20f
            setTextColor(Color.WHITE)
            gravity = android.view.Gravity.CENTER
            setTypeface(null, android.graphics.Typeface.BOLD)
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.setMargins(0, 0, 0, 32.dpToPx())
            layoutParams = lp
        }
        container.addView(title)
        
        // Slider
        val slider = Slider(requireContext()).apply {
            valueFrom = 0f
            valueTo = 4f
            stepSize = 1f
            value = settingsManager.lyricFontSizeIndex.toFloat()
            
            // Locked solid circular thumb - does not morph or stretch when dragged
            isTickVisible = false
            trackHeight = 6.dpToPx()
            thumbRadius = 10.dpToPx()
            thumbElevation = 2f
            haloRadius = 0 
            
            addOnChangeListener { _, value, _ ->
                val index = value.toInt()
                settingsManager.lyricFontSizeIndex = index
                lyricsAdapter.setFontSizeIndex(index)
            }
        }
        container.addView(slider)
        
        // Labels
        val labelsLayout = android.widget.LinearLayout(requireContext()).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.setMargins(0, 8.dpToPx(), 0, 0)
            layoutParams = lp
        }
        val labels = listOf("Small", "Default", "Medium", "Large", "Extra")
        labels.forEach { labelStr ->
            val v = android.widget.TextView(requireContext()).apply {
                text = labelStr
                textSize = 10f
                setTextColor(0x80FFFFFF.toInt())
                gravity = android.view.Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            labelsLayout.addView(v)
        }
        container.addView(labelsLayout)
        
        // Finish Button
        val btnFinish = com.google.android.material.button.MaterialButton(requireContext()).apply {
            text = "Finish"
            setTextColor(0xFFFA6650.toInt())
            background = null
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT
            )
            lp.setMargins(0, 24.dpToPx(), 0, 0)
            layoutParams = lp
            setOnClickListener { dialog.dismiss() }
        }
        container.addView(btnFinish)
        
        dialog.setContentView(container)
        dialog.show()
    }

    // ============================
    // CUE MARKERS
    // ============================

    private fun setupCueMarkers() {
        renderCueMarkers(emptyList())
        viewModel.mediaController.observe(viewLifecycleOwner) { player ->
            cueMarkersListener?.let { cueMarkersPlayer?.removeListener(it) }
            cueMarkersListener = null
            cueMarkersPlayer = player
            if (player == null) return@observe
            val listener = object : Player.Listener {
                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                    refreshCueMarkers()
                }
            }
            cueMarkersListener = listener
            player.addListener(listener)
            refreshCueMarkers()
        }
    }

    private fun refreshCueMarkers() {
        val path = viewModel.mediaController.value?.currentMediaItem?.mediaId
        if (path.isNullOrEmpty()) {
            cueMarkersPath = null
            cueMarkersJob?.cancel()
            renderCueMarkers(emptyList())
            return
        }
        if (path == cueMarkersPath && cueMarkersJob?.isActive == true) return
        cueMarkersPath = path
        cueMarkersJob?.cancel()
        cueMarkersJob = viewLifecycleOwner.lifecycleScope.launch {
            try {
                cueMarkerDao.observeMarkersForTrack(path).collect { markers ->
                    if (_binding != null && cueMarkersPath == path) renderCueMarkers(markers)
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun renderCueMarkers(markers: List<com.wayne.musicdeck.data.TrackCueMarker>) {
        val b = _binding ?: return
        b.cueMarkersContainer.removeAllViews()
        if (markers.isEmpty()) {
            b.cueMarkersRow.visibility = View.GONE
            return
        }
        b.cueMarkersRow.visibility = View.VISIBLE
        val density = resources.displayMetrics.density
        val padH = (10 * density).toInt()
        val padV = (4 * density).toInt()
        markers.forEach { marker ->
            val chip = android.widget.TextView(requireContext()).apply {
                text = "${marker.label} · ${formatTime(marker.positionMs)}"
                textSize = 11f
                setTextColor(android.graphics.Color.WHITE)
                setBackgroundResource(R.drawable.bg_pill_glassmorphic)
                setPadding(padH, padV, padH, padV)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = (6 * density).toInt() }
                setOnClickListener {
                    val player = viewModel.mediaController.value
                    player?.seekTo(marker.positionMs)
                    // Update the seek bar and time label at once, also when paused.
                    _binding?.let { bb ->
                        val dur = player?.duration ?: 0L
                        if (dur > 0) {
                            bb.seekBar.progress = (marker.positionMs.toFloat() / dur * 1000f).toInt().coerceIn(0, 1000)
                            if (!isWaveformSeeking) {
                                bb.waveformSeekBar.progress = (marker.positionMs.toFloat() / dur).coerceIn(0f, 1f)
                            }
                        }
                        bb.tvCurrentTime.text = formatTime(marker.positionMs)
                    }
                    DeckToast.show(binding.root, "Jumped to ${marker.label}", R.drawable.ic_tune)
                }
                setOnLongClickListener {
                    com.google.android.material.dialog.MaterialAlertDialogBuilder(requireContext())
                        .setTitle("Delete marker?")
                        .setMessage("${marker.label} at ${formatTime(marker.positionMs)}")
                        .setPositiveButton("Delete") { _, _ ->
                            viewLifecycleOwner.lifecycleScope.launch {
                                cueMarkerDao.deleteMarker(marker.id)
                            }
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                    true
                }
            }
            b.cueMarkersContainer.addView(chip)
        }
    }

    // ============================
    // A-B REPEAT LOOPER CONTROLS
    // ============================

    private fun setupAbLoopControls() {
        viewLifecycleOwner.lifecycleScope.launch {
            MusicService.instance?.abLoopState?.collect { state ->
                updateAbLoopUi(state)
            }
        }

        binding.btnAbLoop.setOnClickListener {
            val player = viewModel.mediaController.value ?: return@setOnClickListener
            val currentPos = player.currentPosition
            val service = MusicService.instance
            val currentState = service?.abLoopState?.value ?: MusicService.AbLoopState()

            when {
                // State 0: Point A not set -> Record Point A
                currentState.startMs < 0L -> {
                    playHaptic(it)
                    if (service != null) {
                        service.setAbLoopStart(currentPos)
                    } else {
                        val intent = Intent(requireContext(), MusicService::class.java).apply {
                            action = MusicService.ACTION_SET_AB_LOOP_START
                            putExtra(MusicService.EXTRA_AB_LOOP_POS, currentPos)
                        }
                        requireContext().startService(intent)
                    }
                    val posText = formatTime(currentPos)
                    binding.tvAbLoopLabel.text = "A: $posText"
                    val amberColor = ContextCompat.getColor(requireContext(), R.color.colorAmber)
                    binding.ivAbLoopIcon.imageTintList = android.content.res.ColorStateList.valueOf(amberColor)
                    binding.tvAbLoopLabel.setTextColor(amberColor)
                    DeckToast.show(binding.root, "Point A set at $posText", R.drawable.ic_repeat_ab)
                }

                // State 1: Point A set, not looping -> Record Point B & Start Loop
                !currentState.isLooping && currentState.startMs >= 0L -> {
                    if (currentPos <= currentState.startMs + 250L) {
                        DeckToast.show(binding.root, "Point B must be ahead of Point A", R.drawable.ic_repeat_ab)
                        return@setOnClickListener
                    }
                    com.wayne.musicdeck.utils.HapticManager.performShuffleHaptic(requireContext())
                    if (service != null) {
                        service.setAbLoopEnd(currentPos)
                    } else {
                        val intent = Intent(requireContext(), MusicService::class.java).apply {
                            action = MusicService.ACTION_SET_AB_LOOP_END
                            putExtra(MusicService.EXTRA_AB_LOOP_POS, currentPos)
                        }
                        requireContext().startService(intent)
                    }
                    val aText = formatTime(currentState.startMs)
                    val bText = formatTime(currentPos)
                    DeckToast.show(binding.root, "Looping: $aText ⇄ $bText", R.drawable.ic_repeat_ab)
                }

                // State 2: Looping -> Clear Loop
                else -> {
                    playHaptic(it)
                    if (service != null) {
                        service.clearAbLoop()
                    } else {
                        val intent = Intent(requireContext(), MusicService::class.java).apply {
                            action = MusicService.ACTION_CLEAR_AB_LOOP
                        }
                        requireContext().startService(intent)
                    }
                    DeckToast.show(binding.root, "A-B Loop cleared", R.drawable.ic_repeat_ab)
                }
            }
        }

        binding.btnAbLoop.setOnLongClickListener {
            playHaptic(it)
            val service = MusicService.instance
            if (service != null) {
                service.clearAbLoop()
            } else {
                val intent = Intent(requireContext(), MusicService::class.java).apply {
                    action = MusicService.ACTION_CLEAR_AB_LOOP
                }
                requireContext().startService(intent)
            }
            Toast.makeText(context, "A-B Loop reset", Toast.LENGTH_SHORT).show()
            true
        }
    }

    private fun updateAbLoopUi(state: MusicService.AbLoopState) {
        if (_binding == null) return
        when {
            state.isLooping && state.startMs >= 0L && state.endMs > state.startMs -> {
                binding.btnAbLoop.setBackgroundResource(R.drawable.bg_ab_loop_active)
                val aText = formatTime(state.startMs)
                val bText = formatTime(state.endMs)
                binding.tvAbLoopLabel.text = "$aText ⇄ $bText"
                val activeColor = ContextCompat.getColor(requireContext(), R.color.colorViolet)
                binding.ivAbLoopIcon.imageTintList = android.content.res.ColorStateList.valueOf(activeColor)
                binding.tvAbLoopLabel.setTextColor(activeColor)
            }
            state.startMs >= 0L -> {
                binding.btnAbLoop.setBackgroundResource(R.drawable.bg_pill_glassmorphic)
                val aText = formatTime(state.startMs)
                binding.tvAbLoopLabel.text = "A: $aText"
                val amberColor = ContextCompat.getColor(requireContext(), R.color.colorAmber)
                binding.ivAbLoopIcon.imageTintList = android.content.res.ColorStateList.valueOf(amberColor)
                binding.tvAbLoopLabel.setTextColor(amberColor)
            }
            else -> {
                binding.btnAbLoop.setBackgroundResource(R.drawable.bg_pill_glassmorphic)
                binding.tvAbLoopLabel.text = "A-B Loop"
                val defaultColor = ContextCompat.getColor(requireContext(), R.color.textSecondary)
                binding.ivAbLoopIcon.imageTintList = android.content.res.ColorStateList.valueOf(defaultColor)
                binding.tvAbLoopLabel.setTextColor(defaultColor)
            }
        }
    }

    fun applyPlayerControlVisibility() {
        val b = _binding ?: return
        val showAb = settingsManager.isAbLoopEnabled
        val showAudioBadge = settingsManager.isAudioBadgeEnabled
        val showWaveform = settingsManager.isWaveformScrubBarEnabled

        b.btnAbLoop.visibility = if (showAb) View.VISIBLE else View.GONE
        b.layoutAudioBadge.visibility = if (showAudioBadge) View.VISIBLE else View.GONE
        b.layoutAudioBadgeRow.visibility = if (showAb || showAudioBadge) View.VISIBLE else View.GONE

        b.waveformSeekBar.visibility = if (showWaveform) View.VISIBLE else View.GONE
    }

}
