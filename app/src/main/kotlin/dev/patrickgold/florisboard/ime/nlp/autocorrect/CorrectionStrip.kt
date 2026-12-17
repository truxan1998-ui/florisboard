/*
 * Copyright 2026 The FlorisBoard Contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package dev.patrickgold.florisboard.ime.nlp.autocorrect

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.patrickgold.florisboard.keyboardManager

/**
 * The strip with up to three words shown above the keyboard right after an autocorrection:
 * the typed word, the applied correction and an alternative. It does not depend on the smartbar settings.
 */
@Composable
fun CorrectionStrip() {
    val context = LocalContext.current
    val keyboardManager by context.keyboardManager()
    val items by keyboardManager.correctionUiFlow.collectAsState()
    if (items.isEmpty()) return
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(44.dp)
            .background(Color(0xFF263238)),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        for (item in items) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clickable { keyboardManager.selectCorrectionSlot(item.slot) },
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                BasicText(
                    text = item.text.toString(),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = TextStyle(
                        color = if (item.selected) Color.White else Color(0xFFB0BEC5),
                        fontSize = 18.sp,
                        fontWeight = if (item.selected) FontWeight.Bold else FontWeight.Normal,
                    ),
                )
                if (item.selected) {
                    BasicText(
                        text = "●",
                        style = TextStyle(color = Color(0xFF80CBC4), fontSize = 8.sp),
                    )
                }
            }
        }
    }
}