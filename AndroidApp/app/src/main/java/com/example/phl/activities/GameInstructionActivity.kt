package com.example.phl.activities

import android.app.Activity
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.phl.R
import com.example.phl.activities.unity.getCurrentActivity
import com.example.phl.activities.ui.theme.PHLTheme
import com.example.phl.utils.UnityAPI

class GameInstructionActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            FingerTapSpeedOverlay()
        }
    }
}

/**
 * Pre-game instruction overlay for Game 5 (Finger Tapping - Speed).
 * Copied from the former ShoulderExtensionFlexionOverlay in
 * GameInstructionOverlay.kt before it was restored to the old
 * shoulder extension/flexion content.
 */
@Composable
@Preview(name = "10-inch Tablet Landscape", widthDp = 1200, heightDp = 750)
fun FingerTapSpeedOverlay() {
    var visible by remember { mutableStateOf(true) }
    val activity = getCurrentActivity()
    if (!visible) return
    Box(
        modifier = Modifier
            .fillMaxSize()
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
        ) {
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
                            .clickable {
                                activity?.finish()
                            },
                        tint = Color.White,
                    )
                    Spacer(modifier = Modifier.width(24.dp))
                    Text(
                        text = "Finger Tapping - Speed",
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
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceEvenly
                        ) {
                            Image(
                                painter = painterResource(R.drawable.finger_tap_index),
                                contentDescription = "Index finger tap",
                                modifier = Modifier
                                    .weight(1f)
                                    .aspectRatio(1f),
                                contentScale = ContentScale.Fit,
                            )
                            Image(
                                painter = painterResource(R.drawable.finger_tap_middle),
                                contentDescription = "Middle finger tap",
                                modifier = Modifier
                                    .weight(1f)
                                    .aspectRatio(1f),
                                contentScale = ContentScale.Fit,
                            )
                            Image(
                                painter = painterResource(R.drawable.finger_tap_ring),
                                contentDescription = "Ring finger tap",
                                modifier = Modifier
                                    .weight(1f)
                                    .aspectRatio(1f),
                                contentScale = ContentScale.Fit,
                            )
                            Image(
                                painter = painterResource(R.drawable.finger_tap_pinky),
                                contentDescription = "Pinky finger tap",
                                modifier = Modifier
                                    .weight(1f)
                                    .aspectRatio(1f),
                                contentScale = ContentScale.Fit,
                            )
                        }
                        Spacer(modifier = Modifier.height(16.dp))
                        Text(
                            text = "Quickly tap each finger for each round",
                            color = Color.White,
                            fontSize = 24.sp,
                            fontWeight = FontWeight.Bold,
                            textAlign = TextAlign.Center,
                        )
                    }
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
                    text = "This Finger Tapping test focuses on the tapping speed and rhythm of each finger. It helps us evaluate your capacity to execute rapid, alternating movements using fingers.",
                    color = Color.White,
                    fontSize = 24.sp,
                    modifier = Modifier.padding(horizontal = 16.dp)
                )
                Spacer(modifier = Modifier.height(24.dp))
                Button(
                    onClick = {
//                        UnityAPI.loadGameScene(UnityAPI.Scene.GAME_1)
                        UnityAPI.resumeGame()
                        visible = false
                              },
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
        }
    }
}

@Composable
fun Greeting2(name: String, modifier: Modifier = Modifier) {
    Text(
        text = "Hello $name!",
        modifier = modifier
    )
}

@Composable
fun GreetingPreview2() {
    PHLTheme {
        Greeting2("Android")
    }
}
