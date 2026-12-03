package com.androidharness.app.ui.gecko

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import com.androidharness.app.ui.theme.HarnessTheme

/**
 * The user's own browser screen.
 *
 * It exists because android.webkit.WebView cannot run extensions at all. Gecko
 * can, so this one screen hosts GeckoView; the preview sheet and the agent's
 * browser_* tools stay on the WebView they already drive.
 */
class GeckoBrowserActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val initialUrl = intent?.dataString ?: intent?.getStringExtra(EXTRA_URL).orEmpty()
        setContent {
            HarnessTheme {
                GeckoBrowserScreen(initialUrl = initialUrl, onClose = { finish() })
            }
        }
    }

    companion object {
        private const val EXTRA_URL = "com.androidharness.app.extra.GECKO_URL"

        fun intent(context: Context, url: String? = null): Intent =
            Intent(context, GeckoBrowserActivity::class.java).apply {
                if (!url.isNullOrBlank()) putExtra(EXTRA_URL, url)
            }
    }
}
