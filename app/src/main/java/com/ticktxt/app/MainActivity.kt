package com.ticktxt.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModelProvider
import com.ticktxt.app.core.reminders.AlarmBroadcastReceiver
import com.ticktxt.app.ui.screens.MainScreen
import com.ticktxt.app.ui.screens.TickViewModel
import com.ticktxt.app.ui.theme.TickTxtTheme

class MainActivity : ComponentActivity() {

    private var incomingSharedTextState = mutableStateOf<String?>(null)
    private var quickAddRequestNonce = mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        AlarmBroadcastReceiver.ensureChannel(this)

        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1001)
        }

        handleIncomingIntent(intent)
        val viewModel = ViewModelProvider(this)[TickViewModel::class.java]

        setContent {
            val uiState by viewModel.uiState.collectAsState()
            val incomingSharedText by incomingSharedTextState
            val quickAddNonce by quickAddRequestNonce

            TickTxtTheme(
                themeMode = uiState.settings.themeMode,
                fontMode = uiState.settings.fontMode
            ) {
                MainScreen(
                    viewModel = viewModel,
                    initialSharedText = incomingSharedText,
                    quickAddNonce = quickAddNonce,
                    onConsumeSharedText = { incomingSharedTextState.value = null }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        if (intent.action == ACTION_QUICK_ADD) {
            quickAddRequestNonce.intValue += 1
            return
        }
        extractSharedText(intent)?.let { text ->
            incomingSharedTextState.value = text
        }
    }

    private fun extractSharedText(intent: Intent): String? {
        return when (intent.action) {
            Intent.ACTION_SEND,
            "com.google.android.gms.actions.CREATE_NOTE" -> {
                val text = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim().orEmpty()
                val subject = intent.getStringExtra(Intent.EXTRA_SUBJECT)?.trim().orEmpty()
                when {
                    text.isNotEmpty() && subject.isNotEmpty() && !text.startsWith(subject, ignoreCase = true) -> "$subject $text"
                    text.isNotEmpty() -> text
                    subject.isNotEmpty() -> subject
                    else -> null
                }
            }
            else -> null
        }
    }

    companion object {
        const val ACTION_QUICK_ADD = "com.ticktxt.app.ACTION_QUICK_ADD"
    }
}

class TickApplication : android.app.Application() {
    override fun onCreate() {
        super.onCreate()
        AlarmBroadcastReceiver.ensureChannel(this)
    }
}
