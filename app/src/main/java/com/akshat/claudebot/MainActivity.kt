package com.akshat.claudebot

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.size
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

class MainActivity : ComponentActivity() {
    private lateinit var body: BodyController

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            body.start()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        body = BodyController(this)

        val perms = mutableListOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT >= 31) perms += Manifest.permission.BLUETOOTH_CONNECT
        permissionLauncher.launch(perms.toTypedArray())

        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                App(body) { url -> startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (::body.isInitialized) body.onResume()
    }

    override fun onDestroy() {
        body.shutdown()
        super.onDestroy()
    }
}

@Composable
fun App(body: BodyController, openUrl: (String) -> Unit) {
    val state by body.state.collectAsState()
    val update by body.update.collectAsState()
    var showSettings by remember { mutableStateOf(false) }

    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = { body.onTouched() },
                    onLongPress = { showSettings = true },
                )
            }
    ) {
        RobotFace(state.emotion, state.speaking, Modifier.fillMaxSize())

        if (!state.speaking && state.hearing.isNotBlank()) {
            Text(
                "\u201C${state.hearing}\u201D",
                color = Color(0x8866CCFF),
                fontSize = 14.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(horizontal = 48.dp, vertical = 24.dp),
            )
        }

        if (state.speaking && state.caption.isNotBlank()) {
            Text(
                state.caption,
                color = Color(0x99FFFFFF),
                fontSize = 14.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(horizontal = 48.dp, vertical = 24.dp),
            )
        }

        // Mic on/off button (bottom-right). Muted = robot stops listening until you tap again.
        Box(
            Modifier
                .align(Alignment.BottomEnd)
                .padding(14.dp)
                .size(54.dp)
                .clip(CircleShape)
                .background(if (state.micOn) Color(0x2233CC77) else Color(0x55FF4444))
                .border(1.5.dp, if (state.micOn) Color(0x8833CC77) else Color(0xCCFF5555), CircleShape)
                .clickable { body.toggleMic() },
            contentAlignment = Alignment.Center,
        ) {
            Text(if (state.micOn) "\uD83C\uDFA4" else "\uD83D\uDD07", fontSize = 22.sp)
        }

        Text(
            "brain ${if (state.wifi) "●" else "○"}   body ${if (state.bt) "●" else "○"}   ear ${if (!state.micOn) "muted" else if (state.listening) "●" else "○"}${if (state.lastReplyMs > 0) "   ${"%.1f".format(state.lastReplyMs / 1000.0)}s" else ""}${when (state.mode) { "off" -> ""; "home" -> "   going home"; "calibrate" -> "   calibrating"; else -> "   ${state.mode}ing" }}   v${BuildConfig.VERSION_CODE}",
            color = Color(0x66FFFFFF),
            fontSize = 11.sp,
            modifier = Modifier.align(Alignment.BottomStart).padding(10.dp),
        )
    }

    if (showSettings) {
        SettingsDialog(body, onClose = { showSettings = false })
    }

    update?.let { info ->
        AlertDialog(
            onDismissRequest = { body.dismissUpdate() },
            title = { Text("Update available: v${info.code}") },
            text = { Text(info.notes.ifBlank { "A newer ClaudeBot app is ready." }.take(400)) },
            confirmButton = {
                TextButton(onClick = {
                    body.dismissUpdate()
                    openUrl(info.url)
                }) { Text("Update") }
            },
            dismissButton = { TextButton(onClick = { body.dismissUpdate() }) { Text("Later") } },
        )
    }
}

@Composable
fun SettingsDialog(body: BodyController, onClose: () -> Unit) {
    var server by remember { mutableStateOf(body.serverUrl) }
    var robot by remember { mutableStateOf(body.robotName) }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("ClaudeBot settings  (v${BuildConfig.VERSION_NAME})") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(server, { server = it }, label = { Text("Laptop brain address") }, singleLine = true)
                Text("Found automatically when the brain is running on the same Wi-Fi.", fontSize = 11.sp)
                OutlinedTextField(robot, { robot = it }, label = { Text("Robot Bluetooth name") }, singleLine = true)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { body.testVoice() }) { Text("Test voice") }
                    TextButton(onClick = { body.checkUpdateNow() }) { Text("Check update") }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                body.saveSettings(server, robot)
                onClose()
            }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onClose) { Text("Close") } },
    )
}
