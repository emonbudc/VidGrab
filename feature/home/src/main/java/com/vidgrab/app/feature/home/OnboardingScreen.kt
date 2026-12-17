package com.vidgrab.app.feature.home

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.vidgrab.app.core.designsystem.PillButton
import com.vidgrab.app.core.designsystem.icon.QtIcons

private class OnboardingStep(val icon: ImageVector, val title: String, val body: String)

private val OnboardingSteps = listOf(
    OnboardingStep(
        QtIcons.Link,
        "Paste or share a link",
        "Copy a video link from YouTube or 1,800+ other sites, then paste it into VidGrab's search box — or share it straight to VidGrab.",
    ),
    OnboardingStep(
        QtIcons.Download,
        "Pick quality and download",
        "Choose the quality and format you want, including audio only. Downloads keep going in the background and land in your library.",
    ),
    OnboardingStep(
        QtIcons.PlayCircle,
        "Watch and listen your way",
        "Play downloads and gallery videos with swipe gestures for brightness, volume and seeking. Prefer buttons? Every gesture has one, and gestures can be turned off in Settings → Player.",
    ),
)

/**
 * Light 3-step first-run intro (fresh installs only; existing users never see it). [onFinish] runs on
 * Skip, on Get started, and is also what the caller wires to the back button.
 */
@Composable
fun OnboardingScreen(onFinish: () -> Unit) {
    var step by remember { mutableIntStateOf(0) }
    val current = OnboardingSteps[step]
    val last = step == OnboardingSteps.lastIndex
    Column(
        Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().padding(horizontal = 24.dp, vertical = 12.dp)
            .testTag("onboarding_root"),
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            TextButton(onClick = onFinish, modifier = Modifier.testTag("onboarding_skip")) { Text("Skip") }
        }
        Spacer(Modifier.weight(1f))
        Box(
            Modifier.size(88.dp).align(Alignment.CenterHorizontally).clip(CircleShape)
                .background(MaterialTheme.colorScheme.primaryContainer),
            contentAlignment = Alignment.Center,
        ) {
            Icon(current.icon, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(42.dp))
        }
        Text(
            current.title,
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(top = 28.dp).testTag("onboarding_title"),
        )
        Text(
            current.body,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
        )
        Spacer(Modifier.weight(1f))
        Row(
            Modifier.fillMaxWidth().padding(bottom = 20.dp),
            horizontalArrangement = Arrangement.Center,
        ) {
            OnboardingSteps.indices.forEach { i ->
                Box(
                    Modifier.padding(horizontal = 4.dp).size(if (i == step) 10.dp else 8.dp).clip(CircleShape)
                        .background(
                            if (i == step) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.surfaceContainerHighest,
                        ),
                )
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            if (step > 0) TextButton(onClick = { step-- }, modifier = Modifier.testTag("onboarding_back")) { Text("Back") }
            Spacer(Modifier.weight(1f))
            PillButton(
                text = if (last) "Get started" else "Next",
                onClick = { if (last) onFinish() else step++ },
                modifier = Modifier.testTag(if (last) "onboarding_get_started" else "onboarding_next"),
            )
        }
    }
}
