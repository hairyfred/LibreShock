package uk.hairyfred.libreshock.ui

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.media.AudioManager
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import androidx.core.content.edit
import uk.hairyfred.libreshock.ble.ButtonSlot

/** What the phone does when a watch button is pressed. Independent of what
 *  the watch itself does for that button (bind it to "Disabled" on the
 *  watch so the press only controls the phone). */
enum class PhoneAction(val displayName: String, val keyCode: Int?) {
    NONE("Nothing", null),
    PLAY_PAUSE("Play / pause", KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE),
    NEXT("Next track", KeyEvent.KEYCODE_MEDIA_NEXT),
    PREVIOUS("Previous track", KeyEvent.KEYCODE_MEDIA_PREVIOUS),
    VOLUME_UP("Volume up", null),
    VOLUME_DOWN("Volume down", null),
    /** Broadcast [PhoneActions.taskerAction] for Tasker, MacroDroid,
     *  Automate etc. Three so different buttons can run different tasks.
     *  CLI equivalent: `button --listen --run SLOT CMD`. */
    TASKER_1("Tasker 1", null),
    TASKER_2("Tasker 2", null),
    TASKER_3("Tasker 3", null);

    /** 1-3 for the Tasker actions, else null. */
    val taskerNumber: Int? get() = when (this) {
        TASKER_1 -> 1; TASKER_2 -> 2; TASKER_3 -> 3; else -> null
    }
}

/** Per-slot phone actions, stored in the app's SharedPreferences.
 *  CLI equivalent: `button --listen --run <slot> <command>`. */
object PhoneActions {
    private const val TAG = "PhoneActions"

    /** Broadcast action for Tasker 1-3, e.g. uk.hairyfred.libreshock.TASKER_1.
     *  In Tasker: Profile → Event → System → Intent Received, Action = this.
     *  Extras (Tasker variables): %slot (top-short, mid-long, ... same names
     *  as the CLI), %button (top / mid / lower), %press (short / long). */
    fun taskerAction(n: Int) = "uk.hairyfred.libreshock.TASKER_$n"

    /** CLI-style name: TOP_SHORT -> "top-short". */
    fun slotName(slot: ButtonSlot): String = slot.name.lowercase().replace('_', '-')

    private fun key(slot: ButtonSlot) = "button_phone_action_${slot.name}"

    fun load(prefs: SharedPreferences, slot: ButtonSlot): PhoneAction =
        prefs.getString(key(slot), null)
            ?.let { runCatching { PhoneAction.valueOf(it) }.getOrNull() }
            ?: PhoneAction.NONE

    fun save(prefs: SharedPreferences, slot: ButtonSlot, action: PhoneAction) =
        prefs.edit { putString(key(slot), action.name) }

    fun anyAssigned(prefs: SharedPreferences): Boolean =
        ButtonSlot.entries.any { load(prefs, it) != PhoneAction.NONE }

    /** Send the media key / volume change. Media keys go to whichever app
     *  is playing (Spotify, YouTube, ...); no extra permission needed. */
    fun perform(context: Context, slot: ButtonSlot, action: PhoneAction) {
        val audio = context.getSystemService(AudioManager::class.java) ?: return
        uk.hairyfred.libreshock.ble.EventLog.log("Button ${slotName(slot)} -> $action")
        when (action) {
            PhoneAction.NONE -> {}
            PhoneAction.TASKER_1, PhoneAction.TASKER_2, PhoneAction.TASKER_3 -> {
                val name = slotName(slot)
                context.sendBroadcast(Intent(taskerAction(action.taskerNumber!!))
                    .putExtra("slot", name)
                    .putExtra("button", name.substringBefore('-'))
                    .putExtra("press", name.substringAfter('-')))
            }
            PhoneAction.VOLUME_UP -> audio.adjustStreamVolume(
                AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
            PhoneAction.VOLUME_DOWN -> audio.adjustStreamVolume(
                AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
            else -> action.keyCode?.let { code ->
                val now = SystemClock.uptimeMillis()
                audio.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0))
                audio.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, code, 0))
            }
        }
    }
}
