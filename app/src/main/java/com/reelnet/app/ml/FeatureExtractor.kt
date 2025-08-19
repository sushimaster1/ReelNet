package com.reelnet.app.ml

import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/**
 * Windowed feature extractor for encrypted traffic classification.
 * Window = windowSec (e.g., 2s), hop = hopSec (e.g., 0.5s).
 */
class FeatureExtractor(private val windowSec: Double, private val hopSec: Double) {
    private val featureDim = 64
    private var windowStartNs: Long = -1L
    private val windowLenNs = (windowSec * 1_000_000_000.0).toLong()
    private val hopLenNs = (hopSec * 1_000_000_000.0).toLong()

    // rolling counters within current window
    private var upBytes = 0L
    private var downBytes = 0L
    private var udpPkts = 0
    private var tcpPkts = 0
    private var newFlows = 0
    private var activeFlows = 0

    // packet size histogram (approx MTU bins)
    private val bins = IntArray(8) // 0:<=200, 1:<=400, ... 6:<=1400, 7:>1400

    // simple burst stats via inter-arrival time (IAT) approx
    private var lastPktNs: Long = -1L
    private var iatSum = 0.0
    private var iatCount = 0

    // flows active (rough)
    private val flowBytes = HashMap<FlowKey, Long>()

    fun hopMs(): Double = hopSec * 1000.0

    fun resetWindow(t0: Long) {
        windowStartNs = t0
        upBytes = 0; downBytes = 0
        udpPkts = 0; tcpPkts = 0
        newFlows = 0; activeFlows = 0
        bins.fill(0)
        lastPktNs = -1L; iatSum = 0.0; iatCount = 0
        flowBytes.clear()
    }

    fun ingest(meta: PacketMeta) {
        if (windowStartNs < 0) windowStartNs = meta.timestampNanos
        if (meta.uplink) upBytes += meta.bytes else downBytes += meta.bytes
        when (meta.proto) {
            6 -> tcpPkts++
            17 -> udpPkts++
        }
        // hist
        val b = meta.bytes
        val idx = min(7, b / 200)
        bins[idx]++

        // IAT
        if (lastPktNs > 0) {
            val iat = (meta.timestampNanos - lastPktNs).coerceAtLeast(1)
            iatSum += iat.toDouble() / 1_000_000.0 // ms
            iatCount++
        }
        lastPktNs = meta.timestampNanos

        // flows
        if (meta.srcIp != null && meta.dstIp != null && meta.srcPort != null && meta.dstPort != null) {
            val k = FlowKey(meta.proto, meta.srcIp, meta.srcPort, meta.dstIp, meta.dstPort)
            val prev = flowBytes.put(k, (flowBytes[k] ?: 0L) + meta.bytes)
            if (prev == null) newFlows++
        }
        activeFlows = flowBytes.size
    }

    /**
     * When caller decides the window has completed, build features.
     */
    fun buildFeatures(nowNs: Long): FloatArray {
        val f = FloatArray(featureDim) { 0f }
        val durSec = max(1e-6, (nowNs - windowStartNs).toDouble() / 1_000_000_000.0)

        val downKBps = downBytes / 1024.0 / durSec
        val upKBps = upBytes / 1024.0 / durSec
        val totalKBps = (downBytes + upBytes) / 1024.0 / durSec
        val dirRatio = if ((upBytes + downBytes) > 0) upBytes.toDouble() / (upBytes + downBytes) else 0.0

        // 0-7 basic rates / directionality
        f[0] = downKBps.toFloat()
        f[1] = upKBps.toFloat()
        f[2] = totalKBps.toFloat()
        f[3] = dirRatio.toFloat()
        f[4] = udpPkts.toFloat()
        f[5] = tcpPkts.toFloat()
        f[6] = newFlows.toFloat()
        f[7] = activeFlows.toFloat()

        // 8-15 packet size histogram normalized
        val totalPkts = bins.sum().coerceAtLeast(1)
        for (i in 0 until 8) f[8 + i] = bins[i] / totalPkts.toFloat()

        // 16-19 IAT stats (mean only for now)
        val iatMeanMs = if (iatCount > 0) (iatSum / iatCount) else 0.0
        f[16] = iatMeanMs.toFloat()

        // 20-31 simple logs (log1p)
        f[20] = ln1pFloat(downKBps)
        f[21] = ln1pFloat(upKBps)
        f[22] = ln1pFloat(totalKBps)
        f[23] = ln1pFloat(udpPkts.toDouble())
        f[24] = ln1pFloat(tcpPkts.toDouble())
        f[25] = ln1pFloat(activeFlows.toDouble())

        // rest zero for now; you can extend with autocorr, HHI, retrans hints, etc.

        // Min-max style clamp for early model robustness
        for (i in f.indices) f[i] = f[i].coerceIn(-1e6f, 1e6f)
        return f
    }

    private fun ln1pFloat(x: Double): Float = ln(1.0 + max(0.0, x)).toFloat()

    // KEEP: mock generator for dev/demo
    fun nextMockWindow(stressed: Boolean): FloatArray {
        val base = if (stressed) 0.6f else 0.3f
        return FloatArray(featureDim) { (base + (Math.random() * 0.2)).toFloat() }
    }
}
