package com.yagay.yauto.ui.editor

import android.view.KeyEvent
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.yagay.yauto.core.model.ConfigValue
import com.yagay.yauto.core.registry.FieldSchema
import com.yagay.yauto.ui.design.R as TextR

internal val commonAndroidKeys = listOf(
    KeyEvent.KEYCODE_VOLUME_UP to TextR.string.feature_android_input_keyevent_field_key_option_volume_up,
    KeyEvent.KEYCODE_VOLUME_DOWN to TextR.string.feature_android_input_keyevent_field_key_option_volume_down,
    KeyEvent.KEYCODE_VOLUME_MUTE to TextR.string.feature_android_input_keyevent_field_key_option_volume_mute,
    KeyEvent.KEYCODE_POWER to TextR.string.editor_key_power,
    KeyEvent.KEYCODE_CAMERA to TextR.string.feature_android_input_keyevent_field_key_option_camera,
    KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE to TextR.string.feature_android_input_keyevent_field_key_option_media_play_pause,
    KeyEvent.KEYCODE_MEDIA_NEXT to TextR.string.feature_android_input_keyevent_field_key_option_media_next,
    KeyEvent.KEYCODE_MEDIA_PREVIOUS to TextR.string.feature_android_input_keyevent_field_key_option_media_previous,
    KeyEvent.KEYCODE_BACK to TextR.string.feature_android_input_keyevent_field_key_option_back,
    KeyEvent.KEYCODE_HOME to TextR.string.feature_android_input_keyevent_field_key_option_home,
    KeyEvent.KEYCODE_APP_SWITCH to TextR.string.feature_android_input_keyevent_field_key_option_recents,
    KeyEvent.KEYCODE_ENTER to TextR.string.feature_android_input_keyevent_field_key_option_enter,
    KeyEvent.KEYCODE_TAB to TextR.string.feature_android_input_keyevent_field_key_option_tab,
    KeyEvent.KEYCODE_ESCAPE to TextR.string.feature_android_input_keyevent_field_key_option_escape,
)

internal fun isAndroidKeyCodeField(descriptorId: String, fieldKey: String): Boolean = when (descriptorId) {
    "android.event.hardware_key" -> fieldKey == "keyCode"
    "android.input.keyevent" -> fieldKey == "keyCode" || fieldKey == "customKeyCode"
    else -> false
}

@Composable
internal fun androidKeyLabel(code: Int): String {
    val resource = commonAndroidKeys.firstOrNull { it.first == code }?.second
    val name = if (resource != null) {
        stringResource(resource)
    } else {
        val platformName = KeyEvent.keyCodeToString(code)
        if (platformName.startsWith("KEYCODE_") && code != KeyEvent.KEYCODE_UNKNOWN) {
            platformName.removePrefix("KEYCODE_").replace('_', ' ')
        } else {
            stringResource(TextR.string.editor_key_unknown)
        }
    }
    return stringResource(TextR.string.editor_key_name_code, name, code)
}

@Composable
internal fun localizedEditorFieldValue(
    descriptorId: String?,
    field: FieldSchema?,
    value: ConfigValue,
): String {
    if (descriptorId != null && field is FieldSchema.Choice && value is ConfigValue.StringValue) {
        return localizedChoiceOptionShared(descriptorId, field.key, value.value)
    }
    if (descriptorId != null && field is FieldSchema.Number && value is ConfigValue.NumberValue &&
        isAndroidKeyCodeField(descriptorId, field.key)
    ) {
        return androidKeyLabel(value.value.toInt())
    }
    return localizedConfigValue(value)
}
