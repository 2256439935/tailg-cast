package com.tailg.cast

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.tailg.cast.ui.CastApp
import com.tailg.cast.ui.theme.TailgCastTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 启动即检查无障碍；没开就在后台用 Root/Shizuku 自动开启。
        NavAccessibility.autoEnableOnStart(this)
        enableEdgeToEdge()
        setContent {
            TailgCastTheme {
                CastApp()
            }
        }
    }
}
