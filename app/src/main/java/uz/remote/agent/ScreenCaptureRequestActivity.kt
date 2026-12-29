package uz.remote.agent

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class ScreenCaptureRequestActivity : AppCompatActivity() {

    private val screenLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            AgentState.screenProjectionResultCode = result.resultCode
            AgentState.screenProjectionData = result.data
            val svcIntent = Intent(this, RemoteControlService::class.java).apply {
                action = RemoteControlService.ACTION_START_SCREEN_NOW
            }
            ContextCompat.startForegroundService(this, svcIntent)
        }
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        screenLauncher.launch(mgr.createScreenCaptureIntent())
    }
}
