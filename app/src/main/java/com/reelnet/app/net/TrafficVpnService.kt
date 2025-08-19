package com.reelnet.app.net

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import com.reelnet.app.R
import com.reelnet.app.ml.DecisionSmoother
import com.reelnet.app.ml.FeatureExtractor
import com.reelnet.app.ml.FlowKey
import com.reelnet.app.ml.ModelRunner
import com.reelnet.app.ml.PacketMeta
import com.reelnet.app.util.UiBus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.DatagramChannel
import kotlin.math.max

class TrafficVpnService : VpnService() {

    private var vpnInterface: ParcelFileDescriptor? = null
    private var tunIn: FileInputStream? = null
    private var tunOut: FileOutputStream? = null

    // Manage our own job so we can cancel without needing kotlinx.coroutines.cancel import
    private val serviceJob = SupervisorJob()
    private val scope = CoroutineScope(serviceJob + Dispatchers.Default)

    private lateinit var extractor: FeatureExtractor
    private lateinit var runner: ModelRunner
    private lateinit var smoother: DecisionSmoother

    // Minimal UDP forwarder map
    private val udpMap = HashMap<FlowKey, DatagramChannel>()

    // Session logging
    private lateinit var csvLogger: com.reelnet.app.util.CsvLogger
    private lateinit var sessionId: String

    // Last 4 windows → [4 x 64] sequence for the model
    private val seqBuf: ArrayDeque<FloatArray> = ArrayDeque(4)

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForeground(1, buildNotification("Starting…"))

        extractor = FeatureExtractor(windowSec = 2.0, hopSec = 0.5)
        runner = ModelRunner(applicationContext) // int8 model from assets by default
        smoother = DecisionSmoother()

        sessionId = System.currentTimeMillis().toString()
        csvLogger = com.reelnet.app.util.CsvLogger(applicationContext, sessionId)

        scope.launch { mainLoop() }
    }

    override fun onDestroy() {
        super.onDestroy()

        // Stop coroutines
        serviceJob.cancel()

        // UI state
        UiBus.setRunning(false)

        // Close resources
        udpMap.values.forEach { safeClose(it) }
        udpMap.clear()

        try { tunIn?.close() } catch (_: Throwable) {}
        try { tunOut?.close() } catch (_: Throwable) {}
        try { vpnInterface?.close() } catch (_: Throwable) {}
        vpnInterface = null
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Keep service running unless explicitly stopped
        return START_STICKY
    }

    private suspend fun mainLoop() {
        UiBus.setRunning(true)

        var windowStart = System.nanoTime()
        extractor.resetWindow(windowStart)

        while (scope.isActive) {
            val state = UiBus.currentState()
            if (state.stressed) {
                // CAPTURE MODE: read packets via TUN
                ensureTunEstablished()
                val tin = tunIn
                if (tin == null) {
                    delay(50)
                    continue
                }

                val buf = ByteArray(65535)
                val hopEndNs = System.nanoTime() + (extractor.hopMs() * 1_000_000.0).toLong()

                while (System.nanoTime() < hopEndNs) {
                    val n = try { tin.read(buf) } catch (_: Throwable) { -1 }
                    if (n <= 0) break
                    parseAndMaybeForwardIPv4(buf, n)
                }

                // Build features for this hop
                val features = extractor.buildFeatures(System.nanoTime())

                // Sequence buffer maintenance
                seqBuf.addLast(features)
                if (seqBuf.size > 4) seqBuf.removeFirst()

                // Optional ground-truth logging
                val nowNs = System.nanoTime()
                val userLabel = if (UiBus.currentState().videoGroundTruth) 1 else 0
                scope.launch(Dispatchers.IO) {
                    try { csvLogger.appendWindow(sessionId, nowNs, features, userLabel) } catch (_: Throwable) {}
                }

                // Predict when 4 windows are ready; neutral otherwise
                val prob = seqArrayOrNull()?.let { runner.predictSeq(it) } ?: 0.5f
                val label = smoother.update(prob)
                UiBus.emit(prob, label)
                updateNotification("$label (${String.format("%.2f", prob)})")

                // Slide window
                windowStart += (extractor.hopMs() * 1_000_000.0).toLong()
                extractor.resetWindow(windowStart)

            } else {
                // MIRROR MODE: synthetic features at hop cadence
                val features = extractor.nextMockWindow(false)

                val nowNs = System.nanoTime()
                val userLabel = if (UiBus.currentState().videoGroundTruth) 1 else 0
                scope.launch(Dispatchers.IO) {
                    try { csvLogger.appendWindow(sessionId, nowNs, features, userLabel) } catch (_: Throwable) {}
                }

                seqBuf.addLast(features)
                if (seqBuf.size > 4) seqBuf.removeFirst()

                val prob = seqArrayOrNull()?.let { runner.predictSeq(it) } ?: 0.5f
                val label = smoother.update(prob)
                UiBus.emit(prob, label)
                updateNotification("$label (${String.format("%.2f", prob)})")

                delay(max(100L, extractor.hopMs().toLong()))
            }
        }
    }

    private fun ensureTunEstablished() {
        if (vpnInterface != null) return

        val builder = Builder()
            .setSession("ReelNetCapture")
            .addAddress("10.0.0.2", 24)
            .addRoute("0.0.0.0", 0) // route all IPv4

        // Prefer only YouTube app traffic; ignore if not present
        try { builder.addAllowedApplication("com.google.android.youtube") } catch (_: Throwable) {}

        vpnInterface = builder.establish()
        vpnInterface?.fileDescriptor?.let { fd ->
            tunIn = FileInputStream(fd)
            tunOut = FileOutputStream(fd)
        }
    }

    /** IPv4 parser + minimal UDP forwarder */
    private fun parseAndMaybeForwardIPv4(buf: ByteArray, n: Int) {
        if (n < 20) return
        val bb = ByteBuffer.wrap(buf, 0, n).order(ByteOrder.BIG_ENDIAN)
        val vihl = bb.get(0).toInt()
        val version = (vihl ushr 4) and 0xF
        if (version != 4) return
        val ihl = (vihl and 0x0F) * 4
        if (n < ihl) return

        val totalLen = bb.getShort(2).toInt() and 0xFFFF
        val proto = bb.get(9).toInt() and 0xFF
        val src = bb.getInt(12)
        val dst = bb.getInt(16)

        val now = System.nanoTime()

        when (proto) {
            6 -> { // TCP — counted only
                extractor.ingest(PacketMeta(now, 4, 6, true, totalLen, src, dst, null, null))
            }
            17 -> { // UDP — forward uplink, echo downlink if received
                if (n < ihl + 8) return
                val udpOff = ihl
                val srcPort = (bb.getShort(udpOff).toInt() and 0xFFFF)
                val dstPort = (bb.getShort(udpOff + 2).toInt() and 0xFFFF)
                val udpLen = (bb.getShort(udpOff + 4).toInt() and 0xFFFF)
                val payloadOff = udpOff + 8
                val payloadLen = udpLen - 8
                if (payloadLen <= 0 || payloadOff + payloadLen > n) return

                extractor.ingest(PacketMeta(now, 4, 17, true, totalLen, src, dst, srcPort, dstPort))

                forwardUdpUplink(
                    FlowKey(17, src, srcPort, dst, dstPort),
                    buf,
                    payloadOff,
                    payloadLen,
                    dst,
                    dstPort
                )
            }
            else -> Unit
        }
    }

    private fun forwardUdpUplink(
        key: FlowKey,
        payloadBuf: ByteArray,
        off: Int,
        len: Int,
        dstIp: Int,
        dstPort: Int
    ) {
        val ch = udpMap.getOrPut(key) {
            DatagramChannel.open().apply {
                configureBlocking(false)
                // Prevent routing this socket through our own VPN
                this@TrafficVpnService.protect(this.socket())
                connect(InetSocketAddress(ipv4IntToInet(dstIp), dstPort))
            }
        }

        try {
            ch.write(ByteBuffer.wrap(payloadBuf, off, len))
        } catch (_: Throwable) {
            safeClose(ch); udpMap.remove(key); return
        }

        // Non-blocking read for downlink
        try {
            val recvBuf = ByteBuffer.allocate(65535)
            val read = ch.read(recvBuf)
            if (read > 0) {
                recvBuf.flip()
                val data = ByteArray(read)
                recvBuf.get(data)

                // Write downlink back to TUN
                val pkt = buildIpv4UdpPacket(
                    srcIp = key.dstIp,
                    dstIp = key.srcIp,
                    srcPort = key.dstPort,
                    dstPort = key.srcPort,
                    payload = data
                )
                tunOut?.write(pkt)

                // Ingest downlink features
                extractor.ingest(
                    PacketMeta(
                        System.nanoTime(), 4, 17, false,
                        pkt.size, key.dstIp, key.srcIp, key.dstPort, key.srcPort
                    )
                )
            }
        } catch (_: Throwable) {
            // ignore
        }
    }

    private fun buildIpv4UdpPacket(
        srcIp: Int,
        dstIp: Int,
        srcPort: Int,
        dstPort: Int,
        payload: ByteArray
    ): ByteArray {
        val ihl = 20
        val udph = 8
        val totalLen = ihl + udph + payload.size
        val bb = ByteBuffer.allocate(totalLen).order(ByteOrder.BIG_ENDIAN)
        // IPv4 header
        bb.put(((4 shl 4) or (ihl / 4)).toByte()) // version + IHL
        bb.put(0) // DSCP/ECN
        bb.putShort(totalLen.toShort())
        bb.putShort(0) // ID
        bb.putShort(0x4000.toShort()) // don't fragment
        bb.put(64.toByte()) // TTL
        bb.put(17.toByte()) // UDP
        bb.putShort(0) // checksum placeholder
        bb.putInt(srcIp)
        bb.putInt(dstIp)
        // UDP header
        bb.putShort(srcPort.toShort())
        bb.putShort(dstPort.toShort())
        bb.putShort((udph + payload.size).toShort())
        bb.putShort(0) // UDP checksum (0 allowed for IPv4)
        // Payload
        bb.put(payload)

        // IPv4 header checksum
        bb.rewind()
        var sum = 0
        for (i in 0 until ihl step 2) {
            if (i == 10) continue
            val v = ((bb.get(i).toInt() and 0xFF) shl 8) or (bb.get(i + 1).toInt() and 0xFF)
            sum += v
            sum = (sum and 0xFFFF) + (sum ushr 16)
        }
        sum = sum.inv() and 0xFFFF
        bb.putShort(10, sum.toShort())

        return bb.array()
    }

    private fun ipv4IntToInet(ip: Int): InetAddress {
        val b = byteArrayOf(
            ((ip ushr 24) and 0xFF).toByte(),
            ((ip ushr 16) and 0xFF).toByte(),
            ((ip ushr 8) and 0xFF).toByte(),
            (ip and 0xFF).toByte()
        )
        return InetAddress.getByAddress(b)
    }

    private fun safeClose(ch: DatagramChannel?) {
        try { ch?.close() } catch (_: Throwable) {}
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                "reelnet_cap",
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply { description = getString(R.string.notif_channel_desc) }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        return NotificationCompat.Builder(this, "reelnet_cap")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("ReelNet")
            .setContentText(text)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(1, buildNotification(text))
    }

    /** Return a fresh [4][64] array when we have 4 windows; else null */
    private fun seqArrayOrNull(): Array<FloatArray>? {
        if (seqBuf.size < 4) return null
        val last4 = seqBuf.takeLast(4)
        return Array(4) { i -> last4[i].copyOf() }
    }
}
