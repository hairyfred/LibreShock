package uk.hairyfred.libreshock.ui

import android.content.Context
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
}

/** Per-slot phone actions, stored in the app's SharedPreferences.
 *  CLI equivalent: `button --listen --on <slot> <command>`. */
object PhoneActions {
    private const val TAG = "PhoneActions"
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
    fun perform(context: Context, action: PhoneAction) {
        val audio = context.getSystemService(AudioManager::class.java) ?: return
        Log.i(TAG, "Button -> $action")
        when (action) {
            PhoneAction.NONE -> {}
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
