package com.wayne.musicdeck

import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.wayne.musicdeck.utils.ScrobbleManager
import kotlinx.coroutines.launch

/** Handles the Last.fm browser callback: musicdeck://lastfm?token=... */
class LastFmAuthActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val token = intent?.data?.getQueryParameter("token").orEmpty()
        if (token.isBlank()) {
            Toast.makeText(this, "Last.fm authorization was cancelled", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        lifecycleScope.launch {
            val user = ScrobbleManager.completeLastFmAuth(applicationContext, token)
            Toast.makeText(
                this@LastFmAuthActivity,
                if (user != null) "Last.fm connected as $user"
                else "Last.fm sign-in failed. Check your API key and secret",
                Toast.LENGTH_LONG
            ).show()
            finish()
        }
    }
}
