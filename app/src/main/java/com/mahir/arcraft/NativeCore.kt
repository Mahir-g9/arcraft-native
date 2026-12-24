package com.mahir.arcraft

object NativeCore {
    init {
        System.loadLibrary("arcraft_core")
    }

    @JvmStatic
    external fun generateChunk(seed: Long, cx: Int, cz: Int, flat: Boolean, feat: Boolean): FloatArray

    @JvmStatic
    external fun heightAt(seed: Long, x: Int, z: Int, flat: Boolean): Int
}
