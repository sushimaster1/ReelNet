package com.reelnet.app.ml

class DecisionSmoother {
    private var state = Label.NON_VIDEO
    private var aboveCount = 0
    private var belowCount = 0

    enum class Label { NON_VIDEO, VIDEO }

    fun update(pVideo: Float): String {
        when {
            pVideo > 0.7f -> { aboveCount++; belowCount = 0 }
            pVideo < 0.3f -> { belowCount++; aboveCount = 0 }
            else -> { aboveCount = 0; belowCount = 0 }
        }
        if (aboveCount >= 1) state = Label.VIDEO
        if (belowCount >= 2) state = Label.NON_VIDEO
        return if (state == Label.VIDEO) "REEL/VIDEO" else "NON-VIDEO"
    }
}