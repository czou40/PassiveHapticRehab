package com.example.phl.activities

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.Toast
import androidx.camera.view.PreviewView
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ComposeView
import com.example.phl.activities.FingerTapSpeedOverlay
import com.example.phl.activities.unity.ShoulderExtensionFlexionOverlay
import com.example.phl.services.MediaPipeService
import com.example.phl.utils.PermissionManager
import com.example.phl.utils.UnityAPI
import com.unity3d.player.IUnityPlayerSupport
import com.unity3d.player.UnityPlayer
import com.unity3d.player.UnityPlayerGameActivity
import com.example.phl.utils.UnityAPI.Scene
import com.example.phl.views.HandLandmarkerOverlayView
import com.example.phl.views.HolisticOverlayView
import com.example.phl.views.PoseLandmarkerOverlayView
import com.example.phl.R

class MainUnityActivity : UnityPlayerGameActivity() {


    private var serviceBinder: MediaPipeService.LocalBinder? = null
    private var isBound: Boolean = false
    private var previewView: PreviewView? = null
    private var overlayView: HolisticOverlayView? = null
    private var handOverlayView: ImageView? = null

    // Which pre-game instruction overlay to draw over the Unity frame;
    // driven by the "loadScene" intent extra from TestListActivity.
    private val instructionScene = mutableStateOf<Scene?>(null)

    private val cameraImageHeight = 480
    private val cameraImageWidth = 640

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(className: ComponentName, service: IBinder) {
            val binder = service as MediaPipeService.LocalBinder
            this@MainUnityActivity.serviceBinder = binder
            isBound = true
            binder.setActivityContext(this@MainUnityActivity)
            binder.setStartStreamingWhenReady(true, previewView, cameraImageWidth, cameraImageHeight, overlayView)
        }

        override fun onServiceDisconnected(arg0: ComponentName) {
            isBound = false
            this@MainUnityActivity.serviceBinder = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        // Setup activity layout
//        addControlsToUnityFrame()
        addCameraPreviewToUnityFrame()
        instructionScene.value = intent?.extras?.getString("loadScene")?.let { runCatching { Scene.valueOf(it) }.getOrNull() }
        addComposeViewToUnityFrame()

    }

    override fun onResume() {
        super.onResume()
        val intent = intent
        handleIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        val hasPermission = PermissionManager.checkAndRequestCameraPermission(this)
        if (!hasPermission) {
            Toast.makeText(this, "Camera permission is required", Toast.LENGTH_SHORT).show()
            finish()
        }
        Intent(this, MediaPipeService::class.java).also { intent ->
            bindService(intent, connection, Context.BIND_AUTO_CREATE)
        }
    }

    override fun onStop() {
        super.onStop()
        if (isFinishing) {
            if (isBound) {
                unbindService(connection)
                isBound = false
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
        setIntent(intent)
    }

    fun doQuit() {
        if (isBound) {
            unbindService(connection)
            isBound = false
        }
        finish()
    }

    fun handleIntent(intent: Intent?) {
        if (intent == null || intent.extras == null) return

        if (intent.extras!!.containsKey("doQuit")) {
            doQuit()
        }

        if (intent.extras!!.containsKey("loadScene")) {
            val scene = Scene.valueOf(intent.extras!!.getString("loadScene")!!)
            instructionScene.value = scene
            UnityAPI.loadStartScene(scene)
        }
    }

    override fun onUnityPlayerQuitted() {
        super.onUnityPlayerQuitted()
        Log.i("MainUnityActivity", "UnityPlayer quitted")
        if (isBound) {
            unbindService(connection)
            isBound = false
        }
        finish()
    }

    override fun onUnityPlayerUnloaded() {
        super.onUnityPlayerUnloaded()
        Log.i("MainUnityActivity", "UnityPlayer unloaded")
        if (isBound) {
            unbindService(connection)
            isBound = false
        }
        finish()
    }

    @Suppress("unused")
    fun receiveCommand(command: String) {
        Log.d("MainUnityActivity", "Received command: $command")
        UnityAPI.processCommand(applicationContext, command, object : UnityAPI.CommandCallback {
            override fun onSuccess(message: String, operation: UnityAPI.CallBackOperation) {
                Log.d("UnityAPI", "Command processed successfully: $message")
                when (operation) {
                    UnityAPI.CallBackOperation.LOAD_PROGRESS_VISUALIZATION -> {
                        val intent = Intent(
                            this@MainUnityActivity,
                            ProgressVisualizationActivity::class.java
                        )
                        startActivity(intent)
                        doQuit()
                    }

                    UnityAPI.CallBackOperation.SHOW_GAME_RESULTS -> {
                        // Only Game 5 (Finger Tapping) has a results screen today;
                        // its session was already persisted before this callback.
                        if (isGame5Payload(message)) {
                            Game5ProgressActivity.launch(this@MainUnityActivity, message)
                        } else {
                            Log.w("UnityAPI", "SHOW_GAME_RESULTS for unmapped game, skipping results screen")
                        }
                        doQuit()
                    }

                    UnityAPI.CallBackOperation.QUIT -> {
                        doQuit()
                    }
                    UnityAPI.CallBackOperation.NONE -> {}
                }
            }

            override fun onFailure(error: String, operation: UnityAPI.CallBackOperation, message: String) {
                Log.e("UnityAPI", "Command processing failed: $error")
                when (operation) {
                    UnityAPI.CallBackOperation.LOAD_PROGRESS_VISUALIZATION -> {
                        val intent = Intent(
                            this@MainUnityActivity,
                            ProgressVisualizationActivity::class.java
                        )
                        startActivity(intent)
                        doQuit()
                    }

                    UnityAPI.CallBackOperation.SHOW_GAME_RESULTS -> {
                        // The save failed, but the session was played: still show
                        // the score so the player never loses the result screen.
                        if (isGame5Payload(message)) {
                            Game5ProgressActivity.launch(this@MainUnityActivity, message)
                        } else {
                            Log.w("UnityAPI", "SHOW_GAME_RESULTS failed and no Game 5 payload to show: $error")
                        }
                        doQuit()
                    }

                    UnityAPI.CallBackOperation.QUIT -> {
                        doQuit()
                    }
                    UnityAPI.CallBackOperation.NONE -> {}
                }
            }
        })
    }

    /**
     * True when the score payload belongs to Game 5 (Finger Tapping).
     * Tolerates both wire formats: newer Unity builds send
     * `"game": "Game5"` while JsonUtility-based builds serialize the enum
     * as its ordinal (`"game": 5`). As a last resort, `fingerTapCount`
     * only exists on Game 5 payloads.
     */
    private fun isGame5Payload(json: String?): Boolean {
        val map = runCatching {
            com.google.gson.Gson().fromJson(json, Map::class.java) as? Map<*, *>
        }.getOrNull() ?: return false
        val game = map["game"]
        if (game?.toString() == "Game5") return true
        if (game is Number && game.toLong() == 5L) return true
        return (map["fingerTapCount"] as? List<*>)?.isNotEmpty() == true
    }

    @SuppressLint("RtlHardcoded")
    private fun addCameraPreviewToUnityFrame() {
        val unityPlayer = (UnityPlayer.currentActivity as IUnityPlayerSupport).unityPlayerConnection
        val layout = unityPlayer.frameLayout
        previewView = PreviewView(unityPlayer.context).apply {
            layoutParams = FrameLayout.LayoutParams(cameraImageWidth, cameraImageHeight, Gravity.BOTTOM or Gravity.RIGHT)
            scaleType = PreviewView.ScaleType.FIT_START
        }

        overlayView = HolisticOverlayView(unityPlayer.context, null).apply {
            layoutParams = FrameLayout.LayoutParams(cameraImageWidth, cameraImageHeight, Gravity.BOTTOM or Gravity.RIGHT)
        }

        // Hand-shape overlay shown on top of the camera preview while the
        // Game 5 "palm facing the screen" instruction is on screen.
        handOverlayView = ImageView(unityPlayer.context).apply {
            val w = (cameraImageWidth * 0.01f).toInt()
            val h = (cameraImageHeight * 0.01f).toInt()
            layoutParams = FrameLayout.LayoutParams(w, h, Gravity.BOTTOM or Gravity.RIGHT)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageResource(R.drawable.hand_outstretched)
            alpha = 0.7f
            visibility = View.GONE
        }

        layout.addView(previewView)
        layout.addView(overlayView)
        layout.addView(handOverlayView)

        // The Unity RawImage camera preview lives in the same bottom-right
        // corner; this view stack draws over it, so the hand guidance must
        // be rendered here to be visible on device.
    }

    /**
     * Called from Unity (Game5Workflow) when the hand-position instruction
     * starts/ends. Shows the hand overlay in the upper-right third of the
     * camera preview, or hides it. The preview itself is never resized.
     */
    fun setHandGuidance(enabled: Boolean) {
        val hand = handOverlayView ?: return

        runOnUiThread {
            // Center of the upper-right third of the preview (from its
            // top-left); the hand box is 45% of the preview size.
            val w = cameraImageWidth
            val h = cameraImageHeight
            val hw = (w * 0.45f).toInt()
            val hh = (h * 0.45f).toInt()
            val cx = (w * (2f / 3f)).toInt()
            val cy = (h / 3f).toInt()
            (hand.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                lp.width = hw
                lp.height = hh
                lp.rightMargin = (w - cx - hw / 2).coerceAtLeast(0)
                lp.bottomMargin = (h - cy - hh / 2).coerceAtLeast(0)
                hand.layoutParams = lp
            }
            hand.visibility = if (enabled) View.VISIBLE else View.GONE
        }
    }

    private fun addComposeViewToUnityFrame() {
        val unityPlayer = (UnityPlayer.currentActivity as IUnityPlayerSupport).unityPlayerConnection
        val layout = unityPlayer.frameLayout

        val composeView = ComposeView(unityPlayer.context).apply {
            setContent {
                when (instructionScene.value) {
                    Scene.GAME_5 -> FingerTapSpeedOverlay()
                    Scene.GAME_1 -> ShoulderExtensionFlexionOverlay()
                    else -> Unit
                }
            }
        }
        layout.addView(composeView, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))
    }


//    private fun addControlsToUnityFrame() {
//        val unityPlayer = (UnityPlayer.currentActivity as IUnityPlayerSupport).unityPlayerConnection
//        val layout = unityPlayer.frameLayout
//        val startStreamingButton = Button(this)
//        startStreamingButton.text = "Start Camera"
//        startStreamingButton.x = 10f
//        startStreamingButton.y = 500f
//        startStreamingButton.setOnClickListener { serviceBinder?.startStreaming() }
//        layout.addView(startStreamingButton, 300, 200)
//
//        val sendMsgButton = Button(this)
//        sendMsgButton.text = "Send Msg"
//        sendMsgButton.x = 320f
//        sendMsgButton.y = 500f
//        sendMsgButton.setOnClickListener {
//            UnityPlayer.UnitySendMessage(
//                "Control", "ReceiveCommand", "load Game1"
//            )
//        }
//        layout.addView(sendMsgButton, 300, 200)
//
//        val unloadButton = Button(this)
//        unloadButton.text = "Unload UnityPlayer"
//        unloadButton.x = 630f
//        unloadButton.y = 500f
//
//        unloadButton.setOnClickListener { unityPlayer.unload() }
//        layout.addView(unloadButton, 350, 200)
//
//        val finishButton = Button(this)
//        finishButton.text = "Activity Finish"
//        finishButton.x = 630f
//        finishButton.y = 800f
//
//        finishButton.setOnClickListener { finish() }
//        layout.addView(finishButton, 300, 200)
//    }
}
