package com.bisto.screenrecorder.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bisto.screenrecorder.core.StrKey

/**
 * First-run onboarding: three cards (consent/privacy, modes, customize).
 * Shown until [onDone] persists `onboardingDone`; re-openable from
 * Settings → Appearance. Pure UI — no permissions are requested here.
 */
@Composable
fun Onboarding(onDone: () -> Unit) {
    val cards = listOf(
        Triple("●", StrKey.ONBOARDING_1_TITLE, StrKey.ONBOARDING_1_BODY),
        Triple("◆", StrKey.ONBOARDING_2_TITLE, StrKey.ONBOARDING_2_BODY),
        Triple("🎨", StrKey.ONBOARDING_3_TITLE, StrKey.ONBOARDING_3_BODY),
    )
    var page by remember { mutableIntStateOf(0) }
    val haptic = rememberHaptic()
    val (glyph, titleKey, bodyKey) = cards[page]

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("◆ Leklaro Recorder", fontWeight = FontWeight.Bold, fontSize = 22.sp)
        Text(tr(StrKey.TAGLINE), color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontSize = 13.sp)
        Spacer(Modifier.height(28.dp))
        Card(
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surface),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                Modifier.padding(28.dp).fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Text(
                    glyph, fontSize = 52.sp,
                    color = if (page == 0) LeklaroColors.RecordRed
                    else MaterialTheme.colorScheme.primary,
                )
                Text(tr(titleKey), fontWeight = FontWeight.Bold, fontSize = 20.sp,
                    textAlign = TextAlign.Center)
                Text(tr(bodyKey), color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 15.sp, textAlign = TextAlign.Center)
            }
        }
        Spacer(Modifier.height(20.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            cards.indices.forEach { index ->
                Box(
                    Modifier.size(if (index == page) 12.dp else 8.dp)
                        .clip(CircleShape)
                        .background(
                            if (index == page) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.outline),
                )
            }
        }
        Spacer(Modifier.height(24.dp))
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedButton(onClick = { haptic(); onDone() }) { Text(tr(StrKey.SKIP)) }
            Button(onClick = {
                haptic()
                if (page < cards.lastIndex) page++ else onDone()
            }) {
                Text(if (page < cards.lastIndex) tr(StrKey.NEXT) else tr(StrKey.GET_STARTED))
            }
        }
        Spacer(Modifier.height(12.dp))
        Text(tr(StrKey.CONSENT_NOTE),
            color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp,
            textAlign = TextAlign.Center)
    }
}
