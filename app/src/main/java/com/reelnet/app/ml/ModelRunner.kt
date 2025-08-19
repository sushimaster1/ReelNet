package com.reelnet.app.ml

import android.content.Context
import android.content.res.AssetFileDescriptor
import android.util.Log
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.Tensor
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import kotlin.math.exp

/**
 * Runs ReelNet sequence model on-device.
 *
 * Expects input shape [1, T=4, F=64] and outputs logits for 2 classes:
 *   index 0 = non-video, index 1 = video.
 *
 * Supports both INT8 and float32 models. Set [modelAsset] and [usesInt8] accordingly.
 */
class ModelRunner(
    context: Context,
    private val modelAsset: String = "reelnet_int8.tflite",
    private val usesInt8: Boolean = true,
    numThreads: Int = 2
) {
    private val TAG = "ModelRunner"
    private val interpreter: Interpreter
    private val inTensor: Tensor
    private val outTensor: Tensor

    // Cached quantization params (only used for INT8)
    private var inScale = 1.0f
    private var inZero = 0
    private var outScale = 1.0f
    private var outZero = 0

    // Expected dims
    private val T = 4
    private val F = 64

    init {
        val model = loadModel(context, modelAsset)
        val options = Interpreter.Options().apply {
            // XNNPACK is fast on CPU
            setNumThreads(numThreads)
            setUseXNNPACK(true)
        }
        interpreter = Interpreter(model, options)

        // Introspect tensors
        inTensor = interpreter.getInputTensor(0)
        outTensor = interpreter.getOutputTensor(0)

        if (usesInt8) {
            val inQ = inTensor.quantizationParams()
            val outQ = outTensor.quantizationParams()
            inScale = inQ.scale
            inZero = inQ.zeroPoint
            outScale = outQ.scale
            outZero = outQ.zeroPoint
            Log.i(TAG, "INT8 model. inScale=$inScale inZero=$inZero outScale=$outScale outZero=$outZero")
        } else {
            Log.i(TAG, "Float32 model.")
        }

        // Log shapes
        Log.i(TAG, "Input shape: ${inTensor.shape().contentToString()} dtype=${inTensor.dataType()}")
        Log.i(TAG, "Output shape: ${outTensor.shape().contentToString()} dtype=${outTensor.dataType()}")
    }

    /**
     * Predict probability that the sequence is "video/reel".
     * @param seq shape [T=4][F=64]
     * @return p(video) in [0,1]
     */
    fun predictSeq(seq: Array<FloatArray>): Float {
        // Ensure expected dims
        val prepared = ensureShape(seq, T, F)

        return if (usesInt8) {
            runInt8(prepared)
        } else {
            runFloat(prepared)
        }
    }

    // -------------------- Internal helpers --------------------

    private fun runFloat(seq: Array<FloatArray>): Float {
        // Input: float32 [1, T, F]
        val inBuf = ByteBuffer.allocateDirect(4 * T * F).order(ByteOrder.nativeOrder())
        for (t in 0 until T) {
            for (f in 0 until F) {
                inBuf.putFloat(seq[t][f])
            }
        }
        inBuf.rewind()

        // Output: float32 [1, 2]
        val outBuf = ByteBuffer.allocateDirect(4 * 2).order(ByteOrder.nativeOrder())

        interpreter.run(inBuf, outBuf)
        outBuf.rewind()

        val logit0 = outBuf.float
        val logit1 = outBuf.float

        val probs = softmax(floatArrayOf(logit0, logit1))
        return probs[1] // p(video)
    }

    private fun runInt8(seq: Array<FloatArray>): Float {
        // Quantize input to int8 with input quant params
        // Input tensor is [1, T, F] of int8
        val inBuf = ByteBuffer.allocateDirect(T * F).order(ByteOrder.nativeOrder())
        for (t in 0 until T) {
            for (f in 0 until F) {
                val x = seq[t][f]
                // q = round(x / scale + zeroPoint), clamp to [-128,127]
                var q = Math.round(x / inScale + inZero).toInt()
                if (q < -128) q = -128
                if (q > 127) q = 127
                inBuf.put(q.toByte())
            }
        }
        inBuf.rewind()

        // Output: int8 [1, 2]
        val outBuf = ByteBuffer.allocateDirect(2).order(ByteOrder.nativeOrder())

        interpreter.run(inBuf, outBuf)
        outBuf.rewind()

        val q0 = outBuf.get().toInt() // [-128,127]
        val q1 = outBuf.get().toInt()

        // Dequantize logits: y = (q - zeroPoint) * scale
        val logit0 = (q0 - outZero) * outScale
        val logit1 = (q1 - outZero) * outScale

        val probs = softmax(floatArrayOf(logit0, logit1))
        return probs[1] // p(video)
    }

    private fun softmax(logits: FloatArray): FloatArray {
        // Stable softmax
        val m = logits.maxOrNull() ?: 0f
        var sum = 0.0
        val exps = DoubleArray(logits.size)
        for (i in logits.indices) {
            val e = exp((logits[i] - m).toDouble())
            exps[i] = e
            sum += e
        }
        val out = FloatArray(logits.size)
        for (i in logits.indices) {
            out[i] = (exps[i] / sum).toFloat()
        }
        return out
    }

    private fun ensureShape(src: Array<FloatArray>, tExp: Int, fExp: Int): Array<FloatArray> {
        // Pad/truncate to [tExp, fExp] if needed (shouldn't be needed if upstream is correct)
        val out = Array(tExp) { FloatArray(fExp) { 0f } }
        val tMax = minOf(tExp, src.size)
        for (t in 0 until tMax) {
            val row = src[t]
            val fMax = minOf(fExp, row.size)
            // Copy existing
            for (f in 0 until fMax) out[t][f] = row[f]
            // If row shorter than fExp, zeros remain (padding)
        }
        return out
    }

    private fun loadModel(context: Context, assetName: String): MappedByteBuffer {
        val afd: AssetFileDescriptor = context.assets.openFd(assetName)
        FileInputStream(afd.fileDescriptor).use { fis ->
            val channel: FileChannel = fis.channel
            val startOffset = afd.startOffset
            val declaredLength = afd.declaredLength
            return channel.map(FileChannel.MapMode.READ_ONLY, startOffset, declaredLength)
        }
    }

    fun close() {
        try {
            interpreter.close()
        } catch (_: Throwable) { }
    }
}
