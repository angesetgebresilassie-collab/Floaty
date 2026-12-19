package com.floaty.app

import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.IBinder
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import rikka.shizuku.Shizuku

data class AppEntry(val label: String, val pkg: String)

class MainActivity : ComponentActivity() {

    private var status by mutableStateOf("Checking Shizuku…")
    private var ready by mutableStateOf(false)
    private var freeform by mutableStateOf(true)

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            Shell.service = IUserService.Stub.asInterface(binder)
            ready = true
            status = "Ready"
            AppLog.d("Shizuku user service connected")
        }
        override fun onServiceDisconnected(name: ComponentName?) {
            Shell.service = null
            ready = false
            status = "Shizuku service disconnected"
            AppLog.d("Shizuku user service disconnected")
        }
    }

    private val binderListener = Shizuku.OnBinderReceivedListener {
        AppLog.d("Shizuku binder received")
        check()
    }
    private val permListener = Shizuku.OnRequestPermissionResultListener { _, result ->
        AppLog.d("Shizuku permission result: ${if (result == PackageManager.PERMISSION_GRANTED) "granted" else "denied"}")
        if (result == PackageManager.PERMISSION_GRANTED) bind() else status = "Shizuku permission denied"
    }

    private fun check() {
        if (!Shizuku.pingBinder()) {
            status = "Start Shizuku first"
            AppLog.d("Shizuku not running (ping failed)")
            return
        }
        if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) bind()
        else {
            AppLog.d("Requesting Shizuku permission")
            Shizuku.requestPermission(0)
        }
    }

    private fun bind() {
        try {
            // Version changes on every install, so Shizuku restarts the service process
            // with the new code instead of reusing a stale one from the previous build.
            val ver = (packageManager.getPackageInfo(packageName, 0).lastUpdateTime / 1000L).toInt()
            AppLog.d("Binding Shizuku user service (version $ver)")
            val args = Shizuku.UserServiceArgs(ComponentName(packageName, UserService::class.java.name))
                .daemon(false).processNameSuffix("floaty").debuggable(false).version(ver)
            Shizuku.bindUserService(args, conn)
        } catch (e: Throwable) {
            AppLog.d("ERROR bindUserService: $e")
        }
    }

    private fun loadApps(): List<AppEntry> {
        val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return packageManager.queryIntentActivities(i, 0)
            .map { AppEntry(it.loadLabel(packageManager).toString(), it.activityInfo.packageName) }
            .filter { it.pkg != packageName }
            .sortedBy { it.label.lowercase() }
    }

    private fun open(pkg: String) {
        if (!Settings.canDrawOverlays(this)) {
            AppLog.d("Overlay permission missing, opening settings")
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            return
        }
        val target = if (freeform) FreeformService::class.java else FloatingService::class.java
        AppLog.d("Mode: ${if (freeform) "Route 1 freeform window" else "Route 2 virtual display"}")
        startService(Intent(this, target).putExtra("pkg", pkg))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Shizuku.addBinderReceivedListenerSticky(binderListener)
        Shizuku.addRequestPermissionResultListener(permListener)
        val apps = loadApps()
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(Modifier.fillMaxSize()) {
                    var showLog by remember { mutableStateOf(false) }
                    Column(Modifier.padding(16.dp).statusBarsPadding().navigationBarsPadding()) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text("Floaty", style = MaterialTheme.typography.headlineMedium, modifier = Modifier.weight(1f))
                            TextButton(onClick = { showLog = !showLog }) { Text(if (showLog) "Apps" else "Logs") }
                        }
                        if (showLog) LogScreen() else AppsScreen(apps)
                    }
                }
            }
        }
    }

    @Composable
    private fun AppsScreen(apps: List<AppEntry>) {
        Text(status, style = MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    if (freeform) "Freeform windows (Route 1)" else "Virtual display (Route 2)",
                    style = MaterialTheme.typography.bodyLarge
                )
                Text(
                    if (freeform) "Resizable, the app re-lays itself out" else "Fixed layout, needs phone support",
                    style = MaterialTheme.typography.bodySmall
                )
            }
            Switch(checked = freeform, onCheckedChange = { freeform = it })
        }
        Spacer(Modifier.height(8.dp))
        if (!ready) Button(onClick = { check() }) { Text("Connect Shizuku") }
        LazyColumn {
            items(apps) { app ->
                Text(
                    app.label,
                    Modifier.fillMaxWidth().clickable(enabled = ready) { open(app.pkg) }
                        .padding(vertical = 14.dp),
                    style = MaterialTheme.typography.bodyLarge
                )
            }
        }
    }

    // ColumnScope receiver so Modifier.weight() is available.
    @Composable
    private fun ColumnScope.LogScreen() {
        val clipboard = LocalClipboardManager.current
        val ctx = LocalContext.current
        val scroll = rememberScrollState()
        val lines = AppLog.lines
        val text = lines.joinToString("\n")

        LaunchedEffect(lines.size) { scroll.scrollTo(scroll.maxValue) }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { clipboard.setText(AnnotatedString(AppLog.text())) }) { Text("Copy all") }
            OutlinedButton(onClick = {
                val send = Intent(Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(Intent.EXTRA_TEXT, AppLog.text())
                ctx.startActivity(Intent.createChooser(send, "Share log"))
            }) { Text("Share") }
            OutlinedButton(onClick = { AppLog.clear() }) { Text("Clear") }
        }
        Spacer(Modifier.height(8.dp))
        Text("${lines.size} entries. Long-press the text to select part of it.", style = MaterialTheme.typography.bodySmall)
        Spacer(Modifier.height(8.dp))
        SelectionContainer(Modifier.weight(1f).fillMaxWidth()) {
            Text(
                text.ifEmpty { "Log is empty." },
                Modifier.verticalScroll(scroll),
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                lineHeight = 15.sp
            )
        }
    }

    override fun onDestroy() {
        Shizuku.removeBinderReceivedListener(binderListener)
        Shizuku.removeRequestPermissionResultListener(permListener)
        super.onDestroy()
    }
}
