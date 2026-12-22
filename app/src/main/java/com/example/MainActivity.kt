package com.example

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.app.CutFrameApplication
import com.example.app.CutFrameNavHost
import com.example.app.PendingSharePayload
import com.example.app.RayPreloaderScreen
import com.example.core.designsystem.CutFrameTheme
import com.example.core.model.MediaType
import com.example.core.model.ThemeMode
import com.example.core.util.CrashReportStore
import com.example.domain.model.UserPreferences
import com.example.engine.media.MediaUrlResolver

class MainActivity : ComponentActivity() {

    private val pendingShareState = mutableStateOf<PendingSharePayload?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handleIncomingIntent(intent)

        val container = (application as CutFrameApplication).container

        setContent {
            val preferences by container.preferencesRepository.userPreferences
                .collectAsStateWithLifecycle(initialValue = UserPreferences())

            var showPreloader by rememberSaveable { mutableStateOf(true) }
            var lastCrashReport by remember { mutableStateOf(CrashReportStore.readLastReport(this@MainActivity)) }
            val pendingShare by pendingShareState

            val isDark = when (preferences.themeMode) {
                ThemeMode.DARK -> true
                ThemeMode.LIGHT -> false
                ThemeMode.SYSTEM -> isSystemInDarkTheme()
            }

            LaunchedEffect(isDark) {
                val controller = WindowCompat.getInsetsController(window, window.decorView)
                controller.isAppearanceLightStatusBars = !isDark
                controller.isAppearanceLightNavigationBars = !isDark
            }

            CutFrameTheme(themeMode = preferences.themeMode) {
                Box(modifier = Modifier.fillMaxSize()) {
                    CutFrameNavHost(
                        container = container,
                        pendingShare = pendingShare,
                        onConsumePendingShare = { pendingShareState.value = null }
                    )

                    AnimatedVisibility(
                        visible = showPreloader,
                        enter = fadeIn(animationSpec = tween(150)),
                        exit = fadeOut(animationSpec = tween(350))
                    ) {
                        RayPreloaderScreen(
                            onFinished = { showPreloader = false }
                        )
                    }

                    val crashText = lastCrashReport
                    if (!showPreloader && crashText != null) {
                        AlertDialog(
                            onDismissRequest = {
                                CrashReportStore.clear(this@MainActivity)
                                lastCrashReport = null
                            },
                            title = { Text("Previous Crash Log") },
                            text = {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(max = 320.dp)
                                        .verticalScroll(rememberScrollState())
                                ) {
                                    SelectionContainer {
                                        Text(
                                            text = crashText,
                                            style = MaterialTheme.typography.bodySmall.copy(
                                                fontFamily = FontFamily.Monospace
                                            )
                                        )
                                    }
                                }
                            },
                            confirmButton = {
                                Button(
                                    onClick = {
                                        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                        clipboard?.setPrimaryClip(
                                            ClipData.newPlainText("Ray Crash Report", crashText)
                                        )
                                        Toast.makeText(this@MainActivity, "Crash log copied", Toast.LENGTH_SHORT).show()
                                    },
                                    modifier = Modifier.testTag("copy_crash_report_button")
                                ) {
                                    Text("Copy Log", maxLines = 1, softWrap = false)
                                }
                            },
                            dismissButton = {
                                TextButton(
                                    onClick = {
                                        CrashReportStore.clear(this@MainActivity)
                                        lastCrashReport = null
                                    },
                                    modifier = Modifier.testTag("dismiss_crash_report_button")
                                ) {
                                    Text("Dismiss", maxLines = 1, softWrap = false)
                                }
                            }
                        )
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        val mimeType = intent.type.orEmpty()
        if (mimeType.startsWith("text/")) {
            val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
            val normalized = MediaUrlResolver.normalizeUrlInput(sharedText) ?: sharedText.trim()
            if (normalized.isNotEmpty()) {
                pendingShareState.value = PendingSharePayload.SharedTextUrl(normalized)
            }
        } else if (mimeType.startsWith("video/") || mimeType.startsWith("audio/")) {
            val streamUri: Uri? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(Intent.EXTRA_STREAM)
            }
            if (streamUri != null) {
                val type = if (mimeType.startsWith("audio/")) MediaType.AUDIO else MediaType.VIDEO
                pendingShareState.value = PendingSharePayload.SharedMediaUri(streamUri, type)
            }
        }
    }
}
