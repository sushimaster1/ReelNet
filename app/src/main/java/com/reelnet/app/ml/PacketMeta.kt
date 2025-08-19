package com.reelnet.app.ml

data class PacketMeta(
    val timestampNanos: Long,
    val ipVersion: Int,          // 4 or 6
    val proto: Int,              // 6=TCP, 17=UDP
    val uplink: Boolean,         // true: device -> network; false: network -> device
    val bytes: Int,              // bytes on the wire for this IP packet
    val srcIp: Int? = null,      // IPv4 only for now
    val dstIp: Int? = null,
    val srcPort: Int? = null,
    val dstPort: Int? = null
)

data class FlowKey(
    val proto: Int, val srcIp: Int, val srcPort: Int, val dstIp: Int, val dstPort: Int
)
