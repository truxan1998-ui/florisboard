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

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.patrickgold.florisboard.ime.theme.FlorisImeUi
import dev.patrickgold.florisboard.keyboardManager
import org.florisboard.lib.snygg.SnyggSelector
import org.florisboard.lib.snygg.ui.SnyggColumn
import org.florisboard.lib.snygg.ui.SnyggRow
import org.florisboard.lib.snygg.ui.SnyggSpacer
import org.florisboard.lib.snygg.ui.SnyggText

/**
 * The strip with up to three words shown above the keyboard right after an autocorrection:
 * the typed word, the applied correction and an alternative. It is drawn with the same theme elements as the
 * smartbar suggestions (so it matches the keyboard colors), but does not depend on the smartbar settings.
 */
@Composable
fun CorrectionStrip() {
    val context = LocalContext.current
    val keyboardManager by context.keyboardManager()
    val items by keyboardManager.correctionUiFlow.collectAsState()
    if (items.isEmpty()) return

    val wordElement = FlorisImeUi.SmartbarCandidateWord.elementName
    SnyggRow(
        elementName = FlorisImeUi.SmartbarCandidatesRow.elementName,
        modifier = Modifier
            .fillMaxWidth()
            .height(30.dp),
        horizontalArrangement = Arrangement.Start,
    ) {
        for ((n, item) in items.withIndex()) {
            if (n > 0) {
                SnyggSpacer(
                    elementName = FlorisImeUi.SmartbarCandidateSpacer.elementName,
                    modifier = Modifier
                        .width(1.dp)
                        .fillMaxHeight(0.6f)
                        .align(Alignment.CenterVertically),
                )
            }
            // The selected word is drawn like a pressed / auto-commit suggestion.
            val attributes = mapOf("auto-commit" to if (item.selected) 1 else 0)
            val selector = if (item.selected) SnyggSelector.PRESSED else SnyggSelector.NONE
            SnyggRow(
                elementName = wordElement,
                attributes = attributes,
                selector = selector,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clickable { keyboardManager.selectCorrectionSlot(item.slot) },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SnyggColumn(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    SnyggText(
                        elementName = "$wordElement-text",
                        attributes = attributes,
                        selector = selector,
                        text = item.text.toString(),
                    )
                }
            }
        }
    }
}
