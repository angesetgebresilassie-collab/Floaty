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
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import rikka.shizuku.Shizuku

data class AppEntry(val label: String, val pkg: String)

class MainActivity : ComponentActivity() {

    private var status by mutableStateOf("Checking Shizuku…")
    private var ready by mutableStateOf(false)

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            Shell.service = IUserService.Stub.asInterface(binder)
            ready = true
            status = "Ready"
        }
        override fun onServiceDisconnected(name: ComponentName?) {
            Shell.service = null
            ready = false
            status = "Shizuku service disconnected"
        }
    }

    private val binderListener = Shizuku.OnBinderReceivedListener { check() }
    private val permListener = Shizuku.OnRequestPermissionResultListener { _, result ->
        if (result == PackageManager.PERMISSION_GRANTED) bind() else status = "Shizuku permission denied"
    }

    private fun check() {
        if (!Shizuku.pingBinder()) { status = "Start Shizuku first"; return }
        if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) bind()
        else Shizuku.requestPermission(0)
    }

    private fun bind() {
        val args = Shizuku.UserServiceArgs(ComponentName(packageName, UserService::class.java.name))
            .daemon(false).processNameSuffix("floaty").debuggable(false).version(1)
        Shizuku.bindUserService(args, conn)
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
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            return
        }
        startService(Intent(this, FloatingService::class.java).putExtra("pkg", pkg))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Shizuku.addBinderReceivedListenerSticky(binderListener)
        Shizuku.addRequestPermissionResultListener(permListener)
        val apps = loadApps()
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(Modifier.fillMaxSize()) {
                    Column(Modifier.padding(16.dp).statusBarsPadding()) {
                        Text("Floaty", style = MaterialTheme.typography.headlineMedium)
                        Text(status, style = MaterialTheme.typography.bodyMedium)
                        Spacer(Modifier.height(12.dp))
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
                }
            }
        }
    }

    override fun onDestroy() {
        Shizuku.removeBinderReceivedListener(binderListener)
        Shizuku.removeRequestPermissionResultListener(permListener)
        super.onDestroy()
    }
}
