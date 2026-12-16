package com.example.phl.activities.rhythm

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
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.phl.R

/**
 * Pre-game instructions for Finger Tapping Rhythm, built to the shared
 * overlay spec (7/5 panels, back arrow + 32sp title, preview + 24sp caption,
 * "Why Should I do this" 36sp, 24sp description, "Let's Begin!").
 *
 * The preview shows the four finger cues in the order they are played, like
 * Game 5's overlay. "Let's Begin!" dismisses the overlay and starts the
 * session; the back arrow finishes the activity. The per-round instruction and
 * score screens in between are plain views in the activity layout.
 */
@Composable
fun RhythmInstructionOverlay(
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
                        text = "Finger Tapping Rhythm",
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
                            text = "Tap each finger to your thumb, then open it wide — " +
                                "in turn, as the icons reach the line",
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
                    text = "This game trains finger rhythm and coordination. Matching each " +
                        "finger's open and closed position to a moving cue helps us measure " +
                        "how quickly and precisely you can control individual fingers.",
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
 * A small mock of the play area — the line, its centre arrow — followed by the
 * four finger cues in play order (the same artwork the rounds use).
 */
@Composable
private fun CuePreview() {
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp),
        ) {
            val cy = size.height * 0.78f
            val cx = size.width / 2f
            drawLine(
                color = Color.White,
                start = Offset(0f, cy),
                end = Offset(size.width, cy),
                strokeWidth = 4f,
            )
            val headHalf = size.height * 0.28f
            val tipY = cy - 4f
            val arrow = Path().apply {
                moveTo(cx, tipY)
                lineTo(cx - headHalf, tipY - headHalf * 1.3f)
                lineTo(cx - headHalf * 0.34f, tipY - headHalf * 1.3f)
                lineTo(cx - headHalf * 0.34f, tipY - headHalf * 2.6f)
                lineTo(cx + headHalf * 0.34f, tipY - headHalf * 2.6f)
                lineTo(cx + headHalf * 0.34f, tipY - headHalf * 1.3f)
                lineTo(cx + headHalf, tipY - headHalf * 1.3f)
                close()
            }
            drawPath(path = arrow, color = Color.White)
        }
        Spacer(modifier = Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RhythmTuning.FINGERS.forEach { finger ->
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Image(
                        painter = painterResource(id = finger.tapIconRes),
                        contentDescription = finger.label,
                        modifier = Modifier.size(110.dp),
                        contentScale = ContentScale.Fit,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = finger.shortLabel,
                        color = Color.White,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
        }
    }
}
