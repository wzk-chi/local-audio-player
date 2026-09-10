package com.localaudio.player

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.localaudio.player.app.AppEffect
import com.localaudio.player.app.AppEvent
import com.localaudio.player.app.AppViewModel
import com.localaudio.player.app.AppViewModelFactory
import com.localaudio.player.ui.app.LocalAudioRoute
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val viewModel: AppViewModel by viewModels {
        AppViewModelFactory((application as LocalAudioApplication).container)
    }

    private val folderPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        uri?.let { viewModel.onEvent(AppEvent.FolderSelected(it)) }
    }

    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        viewModel.onEvent(AppEvent.NotificationPermissionHandled)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setShowWhenLocked(viewModel.settings.value.showWhenLocked)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                viewModel.onEvent(AppEvent.Back)
            }
        })
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.settings
                        .map { it.showWhenLocked }
                        .distinctUntilChanged()
                        .collect(::setShowWhenLocked)
                }
                launch {
                    viewModel.effects.collect { effect ->
                        when (effect) {
                            AppEffect.OpenFolderPicker -> folderPicker.launch(null)
                            AppEffect.RequestNotificationPermission -> requestNotificationPermission()
                            is AppEffect.ShowMessage -> Toast.makeText(
                                this@MainActivity,
                                effect.message,
                                Toast.LENGTH_SHORT,
                            ).show()
                            is AppEffect.OpenUrl -> openExternalUrl(effect.url)
                        }
                    }
                }
            }
        }
        setContent {
            LocalAudioRoute(
                viewModel = viewModel,
                onDarkThemeChanged = ::applyWindowAppearance,
            )
        }
        viewModel.onEvent(AppEvent.EnsureNotificationPermission)
    }

    override fun onStop() {
        viewModel.onAppBackground()
        super.onStop()
    }

    private fun applyWindowAppearance(dark: Boolean) {
        val systemBarStyle = if (dark) {
            SystemBarStyle.dark(Color.TRANSPARENT)
        } else {
            SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
        }
        enableEdgeToEdge(
            statusBarStyle = systemBarStyle,
            navigationBarStyle = systemBarStyle,
        )
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            viewModel.onEvent(AppEvent.NotificationPermissionHandled)
        }
    }

    private fun openExternalUrl(url: String) {
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }.onFailure {
            Toast.makeText(
                this,
                getString(R.string.about_open_url_failed),
                Toast.LENGTH_SHORT,
            ).show()
        }
    }
}
