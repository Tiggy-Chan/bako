package com.tiggy.bako.data

enum class ImageEnhanceAction(val wire: String) {
    Upscale4x("upscale_4x"),
    RemoveBackground("remove_bg"),
    InpaintMask("inpaint"),
    ControlNetCanny("controlnet_canny")
}

data class MaskStroke(
    /** Normalized [0f..1f] coordinates relative to image bounds. */
    val points: List<Pair<Float, Float>>,
    /** Brush diameter as a fraction of min(width, height). */
    val brushFraction: Float,
    val erase: Boolean = false
)
