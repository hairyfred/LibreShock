package uk.hairyfred.libreshock.ui

import android.content.SharedPreferences
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import kotlinx.coroutines.launch
import uk.hairyfred.libreshock.ble.ButtonAction
import uk.hairyfred.libreshock.ble.ButtonBinding
import uk.hairyfred.libreshock.ble.ButtonSlot
import uk.hairyfred.libreshock.LibreShockApp
import uk.hairyfred.libreshock.ble.ShockDevice
import uk.hairyfred.libreshock.server.ApiAuth
import uk.hairyfred.libreshock.server.RemoteApiService

private const val PREF_PREFIX = "button_binding_"

/** Advanced setting: let one button do a watch action and a phone action at
 *  once. Off (default): the picker is a single choice. */
const val PREF_BUTTON_BOTH_ACTIONS = "button_both_actions"

@Composable
fun ButtonsScreen(
    device: ShockDevice,
    prefs: SharedPreferences,
    padding: PaddingValues,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val phoneActions = remember {
        val map = mutableStateMapOf<ButtonSlot, PhoneAction>()
        ButtonSlot.entries.forEach { map[it] = PhoneActions.load(prefs, it) }
        map
    }
    var background by remember { mutableStateOf(prefs.getBoolean(ApiAuth.PREF_BG_ALARMS, false)) }
    var askBackground by remember { mutableStateOf(false) }
    val needsBackground = !background && phoneActions.values.any { it != PhoneAction.NONE }

    fun turnOnBackground() {
        prefs.edit { putBoolean(ApiAuth.PREF_BG_ALARMS, true) }
        background = true
        // Restart so the service re-reads its settings.
        RemoteApiService.stop(context)
        RemoteApiService.start(context)
    }

    // Load all 6 slot bindings from prefs into a live state map.
    val bindings = remember {
        val map = mutableStateMapOf<ButtonSlot, ButtonBinding>()
        ButtonSlot.entries.forEach { map[it] = loadBinding(prefs, it) }
        map
    }

    var editing by remember { mutableStateOf<ButtonSlot?>(null) }
    var savingError by remember { mutableStateOf<String?>(null) }
    // null = reading, true = showing the watch's settings, false = it didn't
    // answer, so the rows show what this app last saved.
    var readFromWatch by remember { mutableStateOf<Boolean?>(null) }

    // Show what the watch actually does, not just what this app last set:
    // buttons changed in the vendor app (or never set here) used to show as
    // "Disabled".
    LaunchedEffect(Unit) {
        val read = try { device.readButtons() } catch (_: Exception) { null }
        read?.forEach { (slot, binding) ->
            bindings[slot] = binding
            saveBinding(prefs, slot, binding)
        }
        readFromWatch = read != null
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(padding)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            "The watch has three buttons (top, middle, lower). Tap any row " +
            "to change what a short or long press does.",
            style = MaterialTheme.typography.bodyMedium,
        )
        if (needsBackground) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Phone actions stop when you close the app",
                        style = MaterialTheme.typography.titleSmall)
                    Text("Turn on \"Run in the background\" to keep them working " +
                        "(shows a silent notification).",
                        style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(onClick = { turnOnBackground() }) { Text("Turn on") }
                }
            }
        }
        when (readFromWatch) {
            null -> Text("Reading the buttons from the watch...",
                style = MaterialTheme.typography.bodySmall)
            false -> Text("The watch didn't answer, so this shows the last settings saved " +
                "from this app. Wake the watch and reopen this screen to refresh.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error)
            true -> {}
        }
        ButtonCard("Top Button", ButtonSlot.TOP_SHORT, ButtonSlot.TOP_LONG, bindings, phoneActions) { editing = it }
        ButtonCard("Middle Button", ButtonSlot.MID_SHORT, ButtonSlot.MID_LONG, bindings, phoneActions) { editing = it }
        ButtonCard("Lower Button", ButtonSlot.LOWER_SHORT, ButtonSlot.LOWER_LONG, bindings, phoneActions) { editing = it }
        Text(
            "A button can control your phone instead of the watch: play/pause, " +
                "next/previous track, volume, or run a Tasker task (Tasker 1-3).",
            style = MaterialTheme.typography.bodySmall,
        )
        savingError?.let {
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
        }
    }

    editing?.let { slot ->
        BindingPickerDialog(
            slot = slot,
            initial = bindings[slot] ?: ButtonBinding(),
            initialPhone = phoneActions[slot] ?: PhoneAction.NONE,
            allowBoth = prefs.getBoolean(PREF_BUTTON_BOTH_ACTIONS, false),
            onDismiss = { editing = null },
            onConfirm = { newBinding, newPhone ->
                editing = null
                if (newPhone != phoneActions[slot]) {
                    phoneActions[slot] = newPhone
                    PhoneActions.save(prefs, slot, newPhone)
                    (context.applicationContext as LibreShockApp).updateButtonListening()
                    if (newPhone != PhoneAction.NONE && !background) askBackground = true
                }
                if (newBinding != bindings[slot]) {
                    bindings[slot] = newBinding
                    saveBinding(prefs, slot, newBinding)
                    scope.launch {
                        val ok = try { device.setButton(slot, newBinding) } catch (_: Exception) { false }
                        if (!ok) savingError = "Failed to update ${slot.displayName}"
                    }
                }
            },
        )
    }

    if (askBackground) {
        AlertDialog(
            onDismissRequest = { askBackground = false },
            title = { Text("Keep working in the background?") },
            text = {
                Text("Phone actions only work while LibreShock is open. Turn on " +
                    "\"Run in the background\" so they keep working after you close " +
                    "the app. It shows a silent notification and can be turned off in " +
                    "Settings.")
            },
            confirmButton = {
                TextButton(onClick = { askBackground = false; turnOnBackground() }) { Text("Turn on") }
            },
            dismissButton = {
                TextButton(onClick = { askBackground = false }) { Text("Not now") }
            },
        )
    }
}

@Composable
private fun ButtonCard(
    title: String,
    shortSlot: ButtonSlot,
    longSlot: ButtonSlot,
    bindings: Map<ButtonSlot, ButtonBinding>,
    phoneActions: Map<ButtonSlot, PhoneAction>,
    onTap: (ButtonSlot) -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(vertical = 12.dp)) {
            Text(
                title,
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
            Spacer(Modifier.height(4.dp))
            BindingRow("Quick press", bindings[shortSlot] ?: ButtonBinding(),
                phoneActions[shortSlot] ?: PhoneAction.NONE) { onTap(shortSlot) }
            HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
            BindingRow("Long press", bindings[longSlot] ?: ButtonBinding(),
                phoneActions[longSlot] ?: PhoneAction.NONE) { onTap(longSlot) }
        }
    }
}

@Composable
private fun BindingRow(label: String, binding: ButtonBinding, phone: PhoneAction, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Column(horizontalAlignment = Alignment.End) {
            // A phone-only button shows just the phone action, not "Disabled".
            if (phone == PhoneAction.NONE || binding.action != ButtonAction.DISABLED) {
                Text(binding.summary(), style = MaterialTheme.typography.bodyMedium)
            }
            if (phone != PhoneAction.NONE) {
                Text("Phone: ${phone.displayName}",
                    style = if (binding.action == ButtonAction.DISABLED) MaterialTheme.typography.bodyMedium
                            else MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary)
            }
        }
    }
}

@Composable
private fun BindingPickerDialog(
    slot: ButtonSlot,
    initial: ButtonBinding,
    initialPhone: PhoneAction,
    allowBoth: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (ButtonBinding, PhoneAction) -> Unit,
) {
    var phone by remember { mutableStateOf(initialPhone) }

    // Single-choice mode (default): picking a phone action turns the watch
    // side off, and picking a watch action clears the phone side, so only
    // one dot is ever shown.
    var selected by remember {
        mutableStateOf(if (!allowBoth && initialPhone != PhoneAction.NONE) ButtonAction.DISABLED else initial.action)
    }
    fun pickWatch(a: ButtonAction) { selected = a; if (!allowBoth) phone = PhoneAction.NONE }
    fun pickPhone(a: PhoneAction) { phone = a; if (!allowBoth && a != PhoneAction.NONE) selected = ButtonAction.DISABLED }
    fun watchDot(a: ButtonAction) = selected == a && (allowBoth || phone == PhoneAction.NONE)
    var count by remember { mutableStateOf(initial.count.toFloat()) }
    var intensity by remember { mutableStateOf(initial.intensity.toFloat()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Assign ${slot.displayName}") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text("On the watch", style = MaterialTheme.typography.titleSmall)
                ButtonAction.entries.forEach { action ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .selectable(selected = watchDot(action), onClick = { pickWatch(action) })
                            .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = watchDot(action), onClick = { pickWatch(action) })
                        Spacer(Modifier.height(0.dp))
                        Text(action.displayName, style = MaterialTheme.typography.bodyMedium)
                    }
                }
                if (selected.isStim) {
                    Spacer(Modifier.height(8.dp))
                    Text("Repetition — ${count.toInt()}", style = MaterialTheme.typography.bodySmall)
                    Slider(
                        value = count,
                        onValueChange = { count = it },
                        valueRange = 1f..15f,
                    )
                    Text("Intensity — ${intensity.toInt()}%", style = MaterialTheme.typography.bodySmall)
                    IntensitySlider(
                        value = intensity,
                        onValueChange = { intensity = it },
                    )
                }
                Spacer(Modifier.height(8.dp))
                Text("On your phone", style = MaterialTheme.typography.titleSmall)
                // Single-choice mode has no "Nothing" here: the watch's
                // Disabled already means the button does nothing.
                PhoneAction.entries.filter { allowBoth || it != PhoneAction.NONE }.forEach { a ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .selectable(selected = phone == a, onClick = { pickPhone(a) })
                            .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = phone == a, onClick = { pickPhone(a) })
                        Text(a.displayName, style = MaterialTheme.typography.bodyMedium)
                    }
                }
                phone.taskerNumber?.let { n ->
                    Text(
                        "In Tasker: Profile → Event → System → Intent Received, Action " +
                            "${PhoneActions.taskerAction(n)}. Works with MacroDroid and " +
                            "other automation apps too.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                onConfirm(
                    ButtonBinding(
                        action = selected,
                        count = count.toInt().coerceIn(1, 15),
                        intensity = intensity.toInt().coerceIn(0, 100),
                    ),
                    phone,
                )
            }) { Text("Save") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

private fun loadBinding(prefs: SharedPreferences, slot: ButtonSlot): ButtonBinding {
    val key = PREF_PREFIX + slot.name
    val actionName = prefs.getString("${key}_action", ButtonAction.DISABLED.name) ?: ButtonAction.DISABLED.name
    val action = runCatching { ButtonAction.valueOf(actionName) }.getOrDefault(ButtonAction.DISABLED)
    return ButtonBinding(
        action = action,
        count = prefs.getInt("${key}_count", 1),
        intensity = prefs.getInt("${key}_intensity", 50),
    )
}

private fun saveBinding(prefs: SharedPreferences, slot: ButtonSlot, binding: ButtonBinding) {
    val key = PREF_PREFIX + slot.name
    prefs.edit {
        putString("${key}_action", binding.action.name)
        putInt("${key}_count", binding.count)
        putInt("${key}_intensity", binding.intensity)
    }
}
