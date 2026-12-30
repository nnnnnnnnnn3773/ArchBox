package com.archbox.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text

// STUB: placeholder so the scaffold builds standalone (:app:assembleDebug).
// Replace with the real UI module's MainActivity when modules are merged;
// keep the class name/package so the manifest entry stays valid.
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Surface {
                    Text("ArchBox")
                }
            }
        }
    }
}
