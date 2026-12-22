package com.cornerstone.keyboard.ui

// Same shapes as the app's KeyboardSurface.kt, without the Compose file around them.
data class SwipePoint(val x: Float, val y: Float, val tMs: Long = 0L)

data class NormalizedKeyCenter(val char: Char, val x: Float, val y: Float)
