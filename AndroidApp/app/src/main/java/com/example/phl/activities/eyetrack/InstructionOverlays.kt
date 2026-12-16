package com.example.phl.activities.eyetrack

import androidx.compose.foundation.background
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.phl.R

/**
 * Pre-game instruction overlays for the pure-Android tests (eye tracking,
 * reading). They use the same "system" as the Unity games' overlays
 * (FingerTapSpeedOverlay / ShoulderExtensionFlexionOverlay): a full-screen
 * Compose overlay added on top of the activity content, a dark 7/5th left
 * panel with a back arrow + title + preview, a teal 5/5th right panel with
 * the "why" and the "Let's Begin!" button. Tapping the button dismisses the
 * overlay and the activity starts its test.
 */

/** Common "Let's Begin!" button, identical to the Game 5 / shoulder overlays. */
@Composable
private fun LetUsBeginButton(onClick: () -> Unit) {
    Button(
        onClick = onClick,
        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFFFC167)),
        modifier = Modifier.padding(16.dp)
    ) {
        Text(
            text = "Let's Begin!",
            color = Color(0xFF5B2626),
            fontSize = 32.sp,
            modifier = Modifier.padding(64.dp, 16.dp)
        )
    }
}

@Composable
fun EyeTrackingInstructionOverlay(
    onBack: () -> Unit,
    onBegin: (pattern: EyeTrackingPattern, durationMs: Long) -> Unit
) {
    var selectedPattern by remember { mutableStateOf(EyeTrackingPattern.CIRCLE) }
    var durationMs by remember { mutableStateOf(30_000L) }

    Box(modifier = Modifier.fillMaxSize()) {
        Row(modifier = Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier
                    .weight(7f)
                    .fillMaxHeight()
                    .background(Color(0f, 0f, 0f, 0.5f))
                    .padding(16.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(0.dp, 24.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        painter = painterResource(id = R.drawable.baseline_arrow_back_24),
                        contentDescription = null,
                        modifier = Modifier
                            .size(32.dp)
                            .clickable { onBack() },
                        tint = Color.White,
                    )
                    Spacer(modifier = Modifier.width(24.dp))
                    Text(
                        text = "Eye Tracking Test",
                        fontSize = 32.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                    )
                }
                AndroidView(
                    factory = {
                        EyeTrackingView(it).apply {
                            // Transparent background: just the shape, drawn
                            // in solid white, over the left panel.
                            guideAlpha = 1f
                            targetColor = android.graphics.Color.WHITE
                            pattern = selectedPattern
                        }
                    },
                    update = { it.pattern = selectedPattern },
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                )
            }

            Column(
                modifier = Modifier
                    .weight(5f)
                    .fillMaxHeight()
                    .background(Color(0xFF2F8A78))
                    .padding(16.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = "Why Should I do this",
                    color = Color.White,
                    fontSize = 36.sp,
                    fontWeight = FontWeight.Bold
                )
                Spacer(modifier = Modifier.height(16.dp))
                Text(
                    text = "Follow the moving dot with your eyes while a short video of your face is recorded. Keep your face in front of the camera: if we lose sight of it, the target pauses until you are in frame again.",
                    color = Color.White,
                    fontSize = 24.sp,
                    modifier = Modifier.padding(horizontal = 16.dp)
                )
                Spacer(modifier = Modifier.height(24.dp))

                Text(
                    text = "Movement pattern",
                    color = Color.White,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 8.dp)
                )
                EyeTrackingPattern.values().forEach { pattern ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(start = 8.dp)
                    ) {
                        RadioButton(
                            selected = selectedPattern == pattern,
                            onClick = { selectedPattern = pattern },
                            modifier = Modifier.padding(end = 8.dp)
                        )
                        Text(
                            text = pattern.label,
                            color = Color.White,
                            fontSize = 18.sp,
                        )
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))
                Text(
                    text = "Duration",
                    color = Color.White,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 8.dp)
                )
                Row(modifier = Modifier.padding(start = 8.dp)) {
                    (listOf(15_000L to "15 s", 30_000L to "30 s", 60_000L to "60 s")).forEach { (ms, label) ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .weight(1f)
                                .padding(end = 12.dp)
                        ) {
                            RadioButton(
                                selected = durationMs == ms,
                                onClick = { durationMs = ms },
                                modifier = Modifier.padding(end = 8.dp)
                            )
                            Text(
                                text = label,
                                color = Color.White,
                                fontSize = 18.sp,
                            )
                        }
                    }
                }

                LetUsBeginButton { onBegin(selectedPattern, durationMs) }
            }
        }
    }
}

@Composable
fun ReadingInstructionOverlay(
    onBack: () -> Unit,
    onBegin: () -> Unit
) {
    Box(modifier = Modifier.fillMaxSize()) {
        Row(modifier = Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier
                    .weight(7f)
                    .fillMaxHeight()
                    .background(Color(0f, 0f, 0f, 0.5f))
                    .padding(16.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(0.dp, 24.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        painter = painterResource(id = R.drawable.baseline_arrow_back_24),
                        contentDescription = null,
                        modifier = Modifier
                            .size(32.dp)
                            .clickable { onBack() },
                        tint = Color.White,
                    )
                    Spacer(modifier = Modifier.width(24.dp))
                    Text(
                        text = "Reading Test",
                        fontSize = 32.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                    )
                }
                Box(
                    modifier = Modifier
                        .fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    Image(
                        painter = painterResource(id = R.drawable.reading_test_icon),
                        contentDescription = null,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(320.dp)
                    )
                }
            }

            Column(
                modifier = Modifier
                    .weight(5f)
                    .fillMaxHeight()
                    .background(Color(0xFF2F8A78))
                    .padding(16.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = "Why Should I do this",
                    color = Color.White,
                    fontSize = 36.sp,
                    fontWeight = FontWeight.Bold
                )
                Spacer(modifier = Modifier.height(16.dp))
                Text(
                    text = "Read the passage out loud at your normal pace. A video of your face — with sound — is recorded, so your doctor can watch how your eyes move while you read. Keep your face in front of the camera. Tap “Done reading” when you reach the end.",
                    color = Color.White,
                    fontSize = 24.sp,
                    modifier = Modifier.padding(horizontal = 16.dp)
                )
                Spacer(modifier = Modifier.height(24.dp))
                LetUsBeginButton(onBegin)
            }
        }
    }
}
