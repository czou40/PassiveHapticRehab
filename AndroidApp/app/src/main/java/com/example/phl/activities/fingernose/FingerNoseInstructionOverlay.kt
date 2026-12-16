package com.example.phl.activities.fingernose

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.phl.R

/**
 * Pre-game instructions for Finger-to-Nose → Tablet, built to the shared
 * overlay spec (7/5 panels, back arrow + 32sp title, preview + 24sp caption,
 * "Why Should I do this" 36sp, 24sp description, "Let's Begin!").
 *
 * "Let's Begin!" dismisses the overlay and starts the session; the back arrow
 * finishes the activity.
 */
@Composable
fun FingerNoseInstructionOverlay(
    onBack: () -> Unit,
    onBegin: () -> Unit,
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
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(0.dp, 24.dp),
                    verticalAlignment = Alignment.CenterVertically,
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
                        text = "Finger-to-Nose",
                        fontSize = 32.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                    )
                }
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CuePreview()
                        Spacer(modifier = Modifier.height(16.dp))
                        Text(
                            text = "Touch your nose, then tap the moving target — " +
                                "one hand at a time",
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
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    text = "Why Should I do this",
                    color = Color.White,
                    fontSize = 36.sp,
                    fontWeight = FontWeight.Bold,
                )
                Spacer(modifier = Modifier.height(16.dp))
                Text(
                    text = "Touching your nose and then a target on the screen checks " +
                        "upper-limb coordination: how smoothly and accurately you can " +
                        "bring your finger to a point in space, and how well you judge " +
                        "where that point is. It is a standard test of arm and hand " +
                        "control.",
                    color = Color.White,
                    fontSize = 24.sp,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
                Spacer(modifier = Modifier.height(24.dp))
                Button(
                    onClick = onBegin,
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFFFC167)),
                    modifier = Modifier.padding(16.dp),
                ) {
                    Text(
                        text = "Let's Begin!",
                        color = Color(0xFF5B2626),
                        fontSize = 32.sp,
                        modifier = Modifier.padding(64.dp, 16.dp),
                    )
                }
            }
        }
    }
}

/**
 * Preview: the finger-to-nose icon with an arrow to a mock target, so the
 * two-step sequence reads before the patient starts.
 */
@Composable
private fun CuePreview() {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Image(
                painter = painterResource(id = R.drawable.finger_to_nose_icon_compressed),
                contentDescription = "Touch your nose",
                modifier = Modifier.size(190.dp),
                contentScale = ContentScale.Fit,
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "1. Touch your nose",
                color = Color.White,
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
            )
        }

        Text(
            text = "→",
            color = Color.White,
            fontSize = 40.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(horizontal = 12.dp),
        )

        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Canvas(
                modifier = Modifier.size(190.dp),
            ) {
                val r = size.minDimension / 2f
                val c = Offset(size.width / 2f, size.height / 2f)
                drawCircle(color = Color(0x33FFC167), radius = r * 0.94f, center = c)
                drawCircle(
                    color = Color(0xFFFFC167),
                    radius = r * 0.94f,
                    center = c,
                    style = Stroke(width = 6f),
                )
                val tick = Path().apply {
                    moveTo(c.x - r * 0.34f, c.y - 0.02f * r)
                    lineTo(c.x - r * 0.08f, c.y + r * 0.28f)
                    lineTo(c.x + r * 0.38f, c.y - r * 0.30f)
                }
                drawPath(
                    path = tick,
                    color = Color(0xFFFFF3D6),
                    style = Stroke(width = 8f, cap = StrokeCap.Round),
                )
            }
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "2. Tap the target",
                color = Color.White,
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
            )
        }
    }
}
