package com.camonpro.studio

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.core.view.WindowCompat
import com.camonpro.studio.ui.CameraScreen
import com.camonpro.studio.ui.PermissionGate
import com.camonpro.studio.ui.theme.CamonProTheme

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent {
            CamonProTheme {
                PermissionGate {
                    CameraScreen()
                }
            }
        }
    }
}
