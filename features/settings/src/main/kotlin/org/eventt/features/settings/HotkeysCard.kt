package org.eventt.features.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.eventt.core.database.StaticDataDao
import org.eventt.core.model.HotkeyBindings
import org.eventt.core.model.HotkeyCombo
import org.eventt.settings.generated.resources.*
import org.eventt.ui.common.*
import org.jetbrains.compose.resources.stringResource

/**
 * Rebind the three global hotkeys by pressing the wanted combination: any mix of Ctrl/Alt/Shift
 * plus a letter or F1–F12 (at least one modifier — a bare letter grabbed system-wide would
 * swallow normal typing). Changes are saved and re-registered immediately.
 */
@Composable
internal fun HotkeysCard() {
    var queueCombo by remember { mutableStateOf(HotkeyCombo.QUEUE_DEFAULT) }
    var prevQueueCombo by remember { mutableStateOf(HotkeyCombo.QUEUE_PREV_DEFAULT) }
    var overlayCombo by remember { mutableStateOf(HotkeyCombo.OVERLAY_DEFAULT) }

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            queueCombo =
                HotkeyCombo.parse(StaticDataDao.getSetting(HotkeyBindings.QUEUE_KEY_SETTING))
                    ?: HotkeyCombo.QUEUE_DEFAULT
            prevQueueCombo =
                HotkeyCombo.parse(StaticDataDao.getSetting(HotkeyBindings.QUEUE_PREV_KEY_SETTING))
                    ?: HotkeyCombo.QUEUE_PREV_DEFAULT
            overlayCombo =
                HotkeyCombo.parse(StaticDataDao.getSetting(HotkeyBindings.OVERLAY_KEY_SETTING))
                    ?: HotkeyCombo.OVERLAY_DEFAULT
        }
    }

    suspend fun save(
        settingKey: String,
        combo: HotkeyCombo,
    ) {
        withContext(Dispatchers.IO) { StaticDataDao.setSetting(settingKey, combo.serialize()) }
        HotkeyBindings.applyChange?.invoke()
    }

    Section(stringResource(Res.string.global_hotkeys), stringResource(Res.string.global_hotkeys_desc)) {
        HotkeyCaptureRow(
            label = stringResource(Res.string.hotkey_cycle_queue),
            combo = queueCombo,
            takenCombos = listOf(prevQueueCombo, overlayCombo),
            onPick = { queueCombo = it },
            settingKey = HotkeyBindings.QUEUE_KEY_SETTING,
            save = ::save,
        )
        HotkeyCaptureRow(
            label = stringResource(Res.string.hotkey_cycle_queue_prev),
            combo = prevQueueCombo,
            takenCombos = listOf(queueCombo, overlayCombo),
            onPick = { prevQueueCombo = it },
            settingKey = HotkeyBindings.QUEUE_PREV_KEY_SETTING,
            save = ::save,
        )
        HotkeyCaptureRow(
            label = stringResource(Res.string.hotkey_toggle_calc),
            combo = overlayCombo,
            takenCombos = listOf(queueCombo, prevQueueCombo),
            onPick = { overlayCombo = it },
            settingKey = HotkeyBindings.OVERLAY_KEY_SETTING,
            save = ::save,
        )
    }
}

// Compose desktop Keys in HotkeyCombo.KEYS order: A..Z, then F1..F12 — index i binds KEYS[i].
private val BINDABLE_KEYS =
    listOf(
        Key.A,
        Key.B,
        Key.C,
        Key.D,
        Key.E,
        Key.F,
        Key.G,
        Key.H,
        Key.I,
        Key.J,
        Key.K,
        Key.L,
        Key.M,
        Key.N,
        Key.O,
        Key.P,
        Key.Q,
        Key.R,
        Key.S,
        Key.T,
        Key.U,
        Key.V,
        Key.W,
        Key.X,
        Key.Y,
        Key.Z,
        Key.F1,
        Key.F2,
        Key.F3,
        Key.F4,
        Key.F5,
        Key.F6,
        Key.F7,
        Key.F8,
        Key.F9,
        Key.F10,
        Key.F11,
        Key.F12,
    )

@Composable
private fun HotkeyCaptureRow(
    label: String,
    combo: HotkeyCombo,
    takenCombos: List<HotkeyCombo>,
    onPick: (HotkeyCombo) -> Unit,
    settingKey: String,
    save: suspend (String, HotkeyCombo) -> Unit,
) {
    var capturing by remember { mutableStateOf(false) }
    var hint by remember { mutableStateOf<String?>(null) }
    var pendingSave by remember { mutableStateOf<HotkeyCombo?>(null) }
    val hintKeys = stringResource(Res.string.hotkey_hint_keys)
    val hintModifier = stringResource(Res.string.hotkey_hint_modifier)
    val hintTaken = stringResource(Res.string.hotkey_hint_taken)
    val focusRequester = remember { FocusRequester() }

    LaunchedEffect(pendingSave) {
        pendingSave?.let {
            save(settingKey, it)
            pendingSave = null
        }
    }
    LaunchedEffect(capturing) {
        if (capturing) focusRequester.requestFocus()
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column {
            Text(label, style = MaterialTheme.typography.bodyMedium)
            hint?.let {
                Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
            }
        }
        OutlinedButton(
            onClick = {
                capturing = true
                hint = null
            },
            modifier =
                Modifier
                    .focusRequester(focusRequester)
                    .onFocusChanged { if (!it.isFocused) capturing = false }
                    .onPreviewKeyEvent { event ->
                        if (!capturing) return@onPreviewKeyEvent false
                        if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent true
                        val idx = BINDABLE_KEYS.indexOf(event.key)
                        when {
                            event.key == Key.Escape -> {
                                capturing = false
                            }

                            idx == -1 -> {
                                // Modifier keydowns pass silently while the user forms the chord;
                                // anything else that isn't a letter or F-key can't be bound.
                                val isModifier =
                                    event.key == Key.CtrlLeft ||
                                        event.key == Key.CtrlRight ||
                                        event.key == Key.AltLeft ||
                                        event.key == Key.AltRight ||
                                        event.key == Key.ShiftLeft ||
                                        event.key == Key.ShiftRight
                                if (!isModifier) hint = hintKeys
                            }

                            else -> {
                                val picked =
                                    HotkeyCombo(
                                        ctrl = event.isCtrlPressed,
                                        alt = event.isAltPressed,
                                        shift = event.isShiftPressed,
                                        key = HotkeyCombo.KEYS[idx],
                                    )
                                when {
                                    !picked.ctrl && !picked.alt && !picked.shift -> {
                                        hint = hintModifier
                                    }

                                    picked in takenCombos -> {
                                        hint = hintTaken
                                    }

                                    else -> {
                                        onPick(picked)
                                        pendingSave = picked
                                        hint = null
                                        capturing = false
                                    }
                                }
                            }
                        }
                        true // swallow everything while capturing
                    },
        ) {
            Text(if (capturing) stringResource(Res.string.press_keys) else combo.label)
        }
    }
}
