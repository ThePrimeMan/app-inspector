package com.dyary.inspector

import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import com.dyary.inspector.ui.InspectorRoot

class MainActivity : ComponentActivity() {
    private val viewModel: MainViewModel by viewModels()

    private val appListPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { viewModel.loadApps() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { InspectorRoot(viewModel) }
        if (savedInstanceState == null) requestXiaomiAppListPermission()
    }

    override fun onResume() {
        super.onResume()
        viewModel.refresh()
    }

    /** Only some Xiaomi ROMs define this permission; elsewhere this does nothing. */
    private fun requestXiaomiAppListPermission() {
        val name = "com.android.permission.GET_INSTALLED_APPS"
        val exists = runCatching { packageManager.getPermissionInfo(name, 0) }.isSuccess
        if (exists && checkSelfPermission(name) != PackageManager.PERMISSION_GRANTED) {
            appListPermission.launch(name)
        }
    }
}
