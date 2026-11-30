package uk.hairyfred.libreshock.ui

import androidx.compose.material3.Slider
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import kotlin.math.roundToInt

/** Intensity step size, matching the vendor app's sliders (0, 10, ... 100%). */
const val INTENSITY_STEP = 10

/** Snap an intensity to the nearest [INTENSITY_STEP] within 0..100. */
fun snapIntensity(value: Float): Float =
    ((value / INTENSITY_STEP).roundToInt() * INTENSITY_STEP).coerceIn(0, 100).toFloat()

/** 0-100% intensity slider that moves in 10% steps like the vendor app.
 *  Values are rounded exactly so float snapping (69.99...) never shows as 69%. */
@Composable
fun IntensitySlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    Slider(
        value = value,
        onValueChange = { onValueChange(snapIntensity(it)) },
        valueRange = 0f..100f,
        steps = 100 / INTENSITY_STEP - 1,
        modifier = modifier,
    )
}
