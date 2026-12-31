package com.wayne.musicdeck

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import androidx.fragment.app.activityViewModels

class ToolsBottomSheetFragment : BottomSheetDialogFragment() {
    
    private var _binding: com.wayne.musicdeck.databinding.FragmentToolsBinding? = null // Layout needed
    private val binding get() = _binding!!
    private val viewModel: MainViewModel by activityViewModels()

    private val exportBackupLauncher = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) {
            viewModel.exportBackup(uri)
        }
    }

    private val importBackupLauncher = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            viewModel.importBackup(uri)
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = com.wayne.musicdeck.databinding.FragmentToolsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        
        binding.btnRescan.setOnClickListener { 
            viewModel.loadPlaylists()
            viewModel.loadSongs()
            com.wayne.musicdeck.utils.DeckToast.show(activity, "Scanning library...", R.drawable.ic_refresh)
            dismiss()
        }
        
        binding.btnBackup.setOnClickListener {
            val dateStr = java.text.SimpleDateFormat("yyyyMMdd_HHmm", java.util.Locale.getDefault()).format(java.util.Date())
            exportBackupLauncher.launch("MusicDeck_Backup_$dateStr.deckbackup")
        }
        
        binding.btnRestore.setOnClickListener {
            importBackupLauncher.launch(arrayOf("application/json", "text/*", "*/*"))
        }
        
        binding.btnTheme.setOnClickListener {
            dismiss()
            ThemeSelectionBottomSheet().show(parentFragmentManager, "theme")
        }
        
        binding.btnSmartOrganize.setOnClickListener {
            dismiss()
            SmartOrganizeBottomSheet().show(parentFragmentManager, "smart_organize")
        }
        
        binding.btnInsights.setOnClickListener {
            dismiss()
            startActivity(android.content.Intent(context, InsightsActivity::class.java))
        }

        binding.btnSmartPlaylist.setOnClickListener {
            showSmartPlaylistsDialog()
        }

        binding.btnScrobbling.setOnClickListener {
            showScrobblingDialog()
        }

        binding.btnAbout.setOnClickListener {
            dismiss()
            LegalBottomSheetFragment().show(parentFragmentManager, "legal")
        }

        binding.btnFeatures.setOnClickListener {
            dismiss()
            FeaturesBottomSheetFragment().show(parentFragmentManager, "features")
        }
        
        // Observe backup result
        viewModel.backupResult.observe(viewLifecycleOwner) { result ->
            if (!result.isNullOrEmpty()) {
                android.widget.Toast.makeText(context, result, android.widget.Toast.LENGTH_SHORT).show()
                viewModel.clearBackupResult()
            }
        }
    }
    
    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun showSmartPlaylistsDialog() {
        val ctx = context ?: return
        val container = android.widget.LinearLayout(ctx).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        fun render() {
        container.removeAllViews()
        val existing = com.wayne.musicdeck.data.SmartPlaylistStore.getAll(ctx)
        if (existing.isEmpty()) {
            container.addView(android.widget.TextView(ctx).apply {
                text = "No custom smart playlists yet."
                setTextColor(android.graphics.Color.GRAY)
            })
        }
        existing.forEach { item ->
            val row = android.widget.LinearLayout(ctx).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(0, dp(6), 0, dp(6))
            }
            val texts = android.widget.LinearLayout(ctx).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                layoutParams = android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            texts.addView(android.widget.TextView(ctx).apply {
                text = item.name
                textSize = 15f
                setTextColor(android.graphics.Color.WHITE)
            })
            texts.addView(android.widget.TextView(ctx).apply {
                text = com.wayne.musicdeck.data.SmartPlaylistStore.describeRules(item.rules)
                textSize = 11f
                setTextColor(android.graphics.Color.GRAY)
            })
            row.addView(texts)
            row.addView(android.widget.TextView(ctx).apply {
                text = "Delete"
                textSize = 13f
                setTextColor(android.graphics.Color.parseColor("#F87171"))
                setPadding(dp(12), dp(6), 0, dp(6))
                setOnClickListener {
                    viewModel.deleteCustomSmartPlaylist(item.id) { render() }
                    android.widget.Toast.makeText(ctx, "Deleted ${item.name}", android.widget.Toast.LENGTH_SHORT).show()
                }
            })
            container.addView(row)
        }
        container.addView(android.widget.TextView(ctx).apply {
            text = "＋ Create New Smart Playlist"
            textSize = 15f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(androidx.core.content.ContextCompat.getColor(ctx, R.color.colorNeon))
            setPadding(0, dp(16), 0, dp(8))
            setOnClickListener { showCreateSmartPlaylistDialog { render() } }
        })
        }
        render()
        val scroll = android.widget.ScrollView(ctx).apply { addView(container) }
        com.google.android.material.dialog.MaterialAlertDialogBuilder(ctx)
            .setTitle("Smart Playlists")
            .setView(scroll)
            .setPositiveButton("Close", null)
            .show()
    }

    private fun showCreateSmartPlaylistDialog(onCreated: () -> Unit = {}) {
        val ctx = context ?: return
        val container = android.widget.LinearLayout(ctx).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        fun editText(hint: String, numeric: Boolean = true): android.widget.EditText =
            android.widget.EditText(ctx).apply {
                this.hint = hint
                inputType = if (numeric) android.text.InputType.TYPE_CLASS_NUMBER
                    else android.text.InputType.TYPE_CLASS_TEXT
                textSize = 14f
            }
        val etName = editText("Playlist name", numeric = false)
        container.addView(etName)
        val cbUnplayed = android.widget.CheckBox(ctx).apply {
            text = "Only songs never played"
            setTextColor(android.graphics.Color.WHITE)
        }
        container.addView(cbUnplayed)
        val cbLossless = android.widget.CheckBox(ctx).apply {
            text = "Lossless only (FLAC, WAV, ALAC)"
            setTextColor(android.graphics.Color.WHITE)
        }
        container.addView(cbLossless)
        val etMinPlays = editText("Minimum play count (optional)")
        container.addView(etMinPlays)
        val etAddedDays = editText("Added in last N days (optional)")
        container.addView(etAddedDays)
        val etMinDur = editText("Minimum length in minutes (optional)")
        container.addView(etMinDur)
        val etMaxDur = editText("Maximum length in minutes (optional)")
        container.addView(etMaxDur)
        val etMinBpm = editText("Minimum BPM (from tags, optional)")
        container.addView(etMinBpm)
        val etMaxBpm = editText("Maximum BPM (from tags, optional)")
        container.addView(etMaxBpm)
        val etLimit = editText("Max songs (default 50)").apply { setText("50") }
        container.addView(etLimit)
        val scroll = android.widget.ScrollView(ctx).apply { addView(container) }
        com.google.android.material.dialog.MaterialAlertDialogBuilder(ctx)
            .setTitle("New Smart Playlist")
            .setView(scroll)
            .setPositiveButton("Create") { _, _ ->
                val name = etName.text.toString().trim().ifEmpty { "Smart Playlist" }
                val rules = com.wayne.musicdeck.data.SmartPlaylistRules(
                    unplayedOnly = cbUnplayed.isChecked,
                    minPlayCount = etMinPlays.text.toString().toIntOrNull() ?: 0,
                    addedWithinDays = etAddedDays.text.toString().toIntOrNull() ?: 0,
                    losslessOnly = cbLossless.isChecked,
                    minDurationMinutes = etMinDur.text.toString().toIntOrNull() ?: 0,
                    maxDurationMinutes = etMaxDur.text.toString().toIntOrNull() ?: 0,
                    minBpm = etMinBpm.text.toString().toIntOrNull() ?: 0,
                    maxBpm = etMaxBpm.text.toString().toIntOrNull() ?: 0,
                    limit = (etLimit.text.toString().toIntOrNull() ?: 50).coerceIn(1, 500)
                )
                viewModel.saveCustomSmartPlaylist(name, rules) { onCreated() }
                android.widget.Toast.makeText(ctx, "Smart playlist '$name' created", android.widget.Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showScrobblingDialog() {
        val ctx = context ?: return
        val sm = com.wayne.musicdeck.utils.SettingsManager(ctx)
        val container = android.widget.LinearLayout(ctx).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        fun field(hint: String, value: String?, password: Boolean = false) =
            android.widget.EditText(ctx).apply {
                this.hint = hint
                setText(value.orEmpty())
                textSize = 14f
                isSingleLine = true
                inputType = if (password)
                    android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
                else android.text.InputType.TYPE_CLASS_TEXT
            }
        fun section(title: String) = android.widget.TextView(ctx).apply {
            text = title
            textSize = 16f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(android.graphics.Color.WHITE)
            setPadding(0, dp(12), 0, dp(4))
        }
        fun statusLine() = android.widget.TextView(ctx).apply {
            textSize = 12f
            setPadding(0, dp(4), 0, dp(4))
        }

        // ListenBrainz
        container.addView(section("ListenBrainz"))
        val tvLbStatus = statusLine()
        fun refreshLbStatus() {
            val connected = !sm.listenBrainzToken.isNullOrBlank()
            val user = sm.listenBrainzUser
            tvLbStatus.text = if (connected) "Connected" + (if (!user.isNullOrBlank()) " as $user" else "") else "Not connected"
            tvLbStatus.setTextColor(android.graphics.Color.parseColor(if (connected) "#4ADE80" else "#9CA3AF"))
        }
        container.addView(tvLbStatus)
        val etLbToken = field("User token (listenbrainz.org settings)", sm.listenBrainzToken)
        container.addView(etLbToken)
        val etLbUser = field("Username (optional)", sm.listenBrainzUser)
        container.addView(etLbUser)
        container.addView(android.widget.Button(ctx).apply {
            text = "Save ListenBrainz"
            setOnClickListener {
                sm.listenBrainzToken = etLbToken.text.toString().trim().ifEmpty { null }
                sm.listenBrainzUser = etLbUser.text.toString().trim().ifEmpty { null }
                refreshLbStatus()
                android.widget.Toast.makeText(ctx, "ListenBrainz saved", android.widget.Toast.LENGTH_SHORT).show()
            }
        })
        refreshLbStatus()

        // Last.fm
        container.addView(section("Last.fm"))
        val tvLfmStatus = statusLine()
        val btnDisconnectLfm = android.widget.Button(ctx).apply {
            text = "Disconnect Last.fm"
            setOnClickListener {
                sm.lastFmSessionKey = null
                sm.lastFmUser = null
                visibility = View.GONE
                tvLfmStatus.text = "Not connected"
                tvLfmStatus.setTextColor(android.graphics.Color.parseColor("#9CA3AF"))
                android.widget.Toast.makeText(ctx, "Last.fm disconnected", android.widget.Toast.LENGTH_SHORT).show()
            }
        }
        fun refreshLfmStatus() {
            val ready = !sm.lastFmSessionKey.isNullOrBlank()
            val keyOk = !sm.lastFmApiKey.isNullOrBlank() && !sm.lastFmApiSecret.isNullOrBlank()
            tvLfmStatus.text = when {
                ready -> "Connected as ${sm.lastFmUser ?: "Last.fm user"}"
                keyOk -> "API key saved. Tap Connect to authorize in the browser."
                else -> "Not connected"
            }
            tvLfmStatus.setTextColor(android.graphics.Color.parseColor(if (ready) "#4ADE80" else "#9CA3AF"))
            btnDisconnectLfm.visibility = if (ready) View.VISIBLE else View.GONE
        }
        container.addView(tvLfmStatus)
        container.addView(android.widget.TextView(ctx).apply {
            text = "Create a free API account at last.fm/api/account/create. Callback URL is not needed."
            textSize = 11f
            setTextColor(android.graphics.Color.GRAY)
        })
        val etLfmKey = field("Last.fm API key", sm.lastFmApiKey)
        container.addView(etLfmKey)
        val etLfmSecret = field("Last.fm API secret", sm.lastFmApiSecret, password = true)
        container.addView(etLfmSecret)
        container.addView(android.widget.Button(ctx).apply {
            text = "Save & Connect Last.fm"
            setOnClickListener {
                val key = etLfmKey.text.toString().trim()
                val secret = etLfmSecret.text.toString().trim()
                sm.lastFmApiKey = key.ifEmpty { null }
                sm.lastFmApiSecret = secret.ifEmpty { null }
                refreshLfmStatus()
                if (key.isNotEmpty()) {
                    try {
                        startActivity(android.content.Intent(
                            android.content.Intent.ACTION_VIEW,
                            android.net.Uri.parse(com.wayne.musicdeck.utils.ScrobbleManager.lastFmAuthUrl(key))
                        ))
                        android.widget.Toast.makeText(ctx, "Authorize MusicDeck in the browser, then come back", android.widget.Toast.LENGTH_LONG).show()
                    } catch (e: Exception) {
                        android.widget.Toast.makeText(ctx, "Could not open browser: ${e.message}", android.widget.Toast.LENGTH_SHORT).show()
                    }
                }
            }
        })
        container.addView(btnDisconnectLfm)
        refreshLfmStatus()

        container.addView(android.widget.TextView(ctx).apply {
            text = "MusicDeck also keeps sending scrobbles to apps like Pano Scrobbler."
            textSize = 11f
            setTextColor(android.graphics.Color.GRAY)
            setPadding(0, dp(12), 0, 0)
        })

        val scroll = android.widget.ScrollView(ctx).apply { addView(container) }
        com.google.android.material.dialog.MaterialAlertDialogBuilder(ctx)
            .setTitle("Scrobbling")
            .setView(scroll)
            .setPositiveButton("Done", null)
            .show()
    }

    private fun showAboutDialog() {
        val ctx = context ?: return
        val version = try {
            ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName
        } catch (e: Exception) {
            "2.5.0"
        }
        
        val message = """
            |MusicDeck v$version
            |Made by the MusicDeck Team
            |
            |Lyrics are graciously powered by LRCLIB.
            |
            |Privacy Policy
            |All of your music and personal data strictly remain on your device. We do not track, collect, or share your data with any third parties. Internet access is utilized solely to provide metadata and real-time lyrics for an enhanced playback experience.
        """.trimMargin()
        
        com.google.android.material.dialog.MaterialAlertDialogBuilder(ctx)
            .setTitle("About MusicDeck")
            .setMessage(message)
            .setPositiveButton("Got it!", null)
            .show()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
