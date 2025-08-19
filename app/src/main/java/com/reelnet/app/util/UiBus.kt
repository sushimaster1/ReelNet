package com.reelnet.app.util

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

object UiBus {
    data class State(
        val probability: Float,
        val label: String,
        val running: Boolean,
        val stressed: Boolean,
        val videoGroundTruth: Boolean   // ✅ new: user label for data collection
    )

    private val _stream = MutableStateFlow(State(0f, "-", false, false, false))
    val stream = _stream.asStateFlow()

    fun emit(prob: Float, label: String) {
        _stream.value = _stream.value.copy(probability = prob, label = label)
    }
    fun setRunning(running: Boolean) {
        _stream.value = _stream.value.copy(running = running)
    }
    fun toggleStress() {
        _stream.value = _stream.value.copy(stressed = !_stream.value.stressed)
    }
    fun reset() { _stream.value = State(0f, "-", false, false, false) }

    fun setVideoGroundTruth(isVideo: Boolean) {
        _stream.value = _stream.value.copy(videoGroundTruth = isVideo)
    }
    fun toggleVideoGroundTruth() {
        _stream.value = _stream.value.copy(videoGroundTruth = !_stream.value.videoGroundTruth)
    }

    fun currentState() = _stream.value
}
