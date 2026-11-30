package com.webfilter.agent.vpn

/**
 * IP packet parsing and building for the userspace forwarder. Pure JVM, no Android types.
 * Addresses are raw byte arrays (4 or 16 bytes) so the same code serves IPv4 and IPv6.
 */
const val PROTO_ICMP = 1
const val PROTO_TCP = 6
const val PROTO_UDP = 17
const val PROTO_ICMPV6 = 58

const val FLAG_FIN = 0x01
const val FLAG_SYN = 0x02
const val FLAG_RST = 0x04
const val FLAG_PSH = 0x08
const val FLAG_ACK = 0x10

/** A parsed IP header. The L4 bytes are `buf[l4Off until l4Off + l4Len]`. */
class IpPacket(
    val buf: ByteArray,
    val length: Int,
    val version: Int,
    val src: ByteArray,
    val dst: ByteArray,
    val proto: Int,
    val l4Off: Int,
    val l4Len: Int,
    /** True for an IPv4 fragment or an IPv6 fragment header: not reassembled, dropped by the engine. */
    val fragment: Boolean,
)

class TcpSegment(
    val srcPort: Int, val dstPort: Int, val seq: Int, val ack: Int, val flags: Int, val window: Int,
    /** MSS option of a SYN, or 0. */
    val mss: Int,
    val dataOff: Int, val dataLen: Int,
) {
    fun has(flag: Int) = flags and flag != 0
}

class UdpDatagram(val srcPort: Int, val dstPort: Int, val dataOff: Int, val dataLen: Int)

object Packets {
    private var idCounter = 0

    fun u16(b: ByteArray, o: Int) = ((b[o].toInt() and 0xff) shl 8) or (b[o + 1].toInt() and 0xff)
    fun u32(b: ByteArray, o: Int) =
        ((b[o].toInt() and 0xff) shl 24) or ((b[o + 1].toInt() and 0xff) shl 16) or
            ((b[o + 2].toInt() and 0xff) shl 8) or (b[o + 3].toInt() and 0xff)

    fun put16(b: ByteArray, o: Int, v: Int) {
        b[o] = (v ushr 8).toByte(); b[o + 1] = v.toByte()
    }

    fun put32(b: ByteArray, o: Int, v: Int) {
        b[o] = (v ushr 24).toByte(); b[o + 1] = (v ushr 16).toByte(); b[o + 2] = (v ushr 8).toByte(); b[o + 3] = v.toByte()
    }

    /** Parses the IP header of `buf[0 until len]`; null when it is not a well-formed IPv4/IPv6 packet. */
    fun parse(buf: ByteArray, len: Int): IpPacket? {
        if (len < 1 || len > buf.size) return null
        return when ((buf[0].toInt() and 0xff) ushr 4) {
            4 -> parse4(buf, len)
            6 -> parse6(buf, len)
            else -> null
        }
    }

    private fun parse4(b: ByteArray, len: Int): IpPacket? {
        if (len < 20) return null
        val ihl = (b[0].toInt() and 0x0f) * 4
        if (ihl < 20 || ihl > len) return null
        val total = u16(b, 2)
        if (total < ihl || total > len) return null
        val fragField = u16(b, 6)
        val fragment = (fragField and 0x2000) != 0 || (fragField and 0x1fff) != 0
        return IpPacket(
            b, total, 4, b.copyOfRange(12, 16), b.copyOfRange(16, 20), b[9].toInt() and 0xff,
            ihl, total - ihl, fragment,
        )
    }

    private fun parse6(b: ByteArray, len: Int): IpPacket? {
        if (len < 40) return null
        val payload = u16(b, 4)
        val total = 40 + payload
        if (total > len) return null
        var next = b[6].toInt() and 0xff
        var off = 40
        var fragment = false
        var guard = 0
        while ((next == 0 || next == 43 || next == 60 || next == 44) && guard++ < 6) {
            if (off + 8 > total) return null
            if (next == 44) {
                fragment = true
                next = b[off].toInt() and 0xff
                off += 8
            } else {
                val l = ((b[off + 1].toInt() and 0xff) + 1) * 8
                next = b[off].toInt() and 0xff
                off += l
            }
        }
        if (off > total) return null
        return IpPacket(b, total, 6, b.copyOfRange(8, 24), b.copyOfRange(24, 40), next, off, total - off, fragment)
    }

    fun parseTcp(p: IpPacket): TcpSegment? {
        if (p.proto != PROTO_TCP || p.l4Len < 20) return null
        val b = p.buf
        val o = p.l4Off
        val hl = ((b[o + 12].toInt() and 0xf0) ushr 4) * 4
        if (hl < 20 || hl > p.l4Len) return null
        var mss = 0
        var i = o + 20
        val end = o + hl
        while (i < end) {
            val kind = b[i].toInt() and 0xff
            if (kind == 0) break
            if (kind == 1) { i++; continue }
            if (i + 1 >= end) break
            val l = b[i + 1].toInt() and 0xff
            if (l < 2 || i + l > end) break
            if (kind == 2 && l == 4) mss = u16(b, i + 2)
            i += l
        }
        return TcpSegment(
            u16(b, o), u16(b, o + 2), u32(b, o + 4), u32(b, o + 8), b[o + 13].toInt() and 0x3f, u16(b, o + 14),
            mss, o + hl, p.l4Len - hl,
        )
    }

    fun parseUdp(p: IpPacket): UdpDatagram? {
        if (p.proto != PROTO_UDP || p.l4Len < 8) return null
        val o = p.l4Off
        val l = u16(p.buf, o + 4)
        if (l < 8 || l > p.l4Len) return null
        return UdpDatagram(u16(p.buf, o), u16(p.buf, o + 2), o + 8, l - 8)
    }

    // ---- checksums -------------------------------------------------------------------------------------------------

    fun sum(b: ByteArray, off: Int, len: Int, seed: Long = 0): Long {
        var s = seed
        var i = off
        val end = off + len
        while (i + 1 < end) {
            s += ((b[i].toInt() and 0xff) shl 8) or (b[i + 1].toInt() and 0xff)
            i += 2
        }
        if (i < end) s += (b[i].toInt() and 0xff) shl 8
        return s
    }

    fun fold(sum: Long): Int {
        var s = sum
        while (s ushr 16 != 0L) s = (s and 0xffff) + (s ushr 16)
        return (s.toInt().inv()) and 0xffff
    }

    private fun pseudo(src: ByteArray, dst: ByteArray, proto: Int, l4Len: Int): Long {
        var s = sum(src, 0, src.size) + sum(dst, 0, dst.size)
        s += proto
        s += l4Len and 0xffff
        s += (l4Len ushr 16) and 0xffff
        return s
    }

    /** Checksum of an L4 segment in `b[off until off+len]` with its checksum field zeroed. */
    fun l4Checksum(src: ByteArray, dst: ByteArray, proto: Int, b: ByteArray, off: Int, len: Int): Int =
        fold(sum(b, off, len, pseudo(src, dst, proto, len)))

    /** True when the L4 checksum of a received packet verifies. */
    fun l4Valid(p: IpPacket): Boolean {
        val s = sum(p.buf, p.l4Off, p.l4Len, pseudo(p.src, p.dst, p.proto, p.l4Len))
        return fold(s) == 0
    }

    // ---- building --------------------------------------------------------------------------------------------------

    private fun ipHeader(ver: Int, src: ByteArray, dst: ByteArray, proto: Int, l4Len: Int): ByteArray {
        val hl = if (ver == 4) 20 else 40
        val b = ByteArray(hl + l4Len)
        if (ver == 4) {
            b[0] = 0x45
            put16(b, 2, b.size)
            synchronized(this) { idCounter = (idCounter + 1) and 0xffff; put16(b, 4, idCounter) }
            put16(b, 6, 0x4000)
            b[8] = 64
            b[9] = proto.toByte()
            System.arraycopy(src, 0, b, 12, 4)
            System.arraycopy(dst, 0, b, 16, 4)
            put16(b, 10, fold(sum(b, 0, 20)))
        } else {
            b[0] = 0x60
            put16(b, 4, l4Len)
            b[6] = proto.toByte()
            b[7] = 64
            System.arraycopy(src, 0, b, 8, 16)
            System.arraycopy(dst, 0, b, 24, 16)
        }
        return b
    }

    fun buildTcp(
        ver: Int, src: ByteArray, srcPort: Int, dst: ByteArray, dstPort: Int, seq: Int, ack: Int, flags: Int,
        window: Int, mssOption: Int, data: ByteArray?, dataOff: Int, dataLen: Int,
    ): ByteArray {
        val opt = if (mssOption > 0) 4 else 0
        val l4Len = 20 + opt + dataLen
        val b = ipHeader(ver, src, dst, PROTO_TCP, l4Len)
        val o = b.size - l4Len
        put16(b, o, srcPort); put16(b, o + 2, dstPort)
        put32(b, o + 4, seq); put32(b, o + 8, ack)
        b[o + 12] = (((20 + opt) / 4) shl 4).toByte()
        b[o + 13] = flags.toByte()
        put16(b, o + 14, window.coerceIn(0, 0xffff))
        if (opt != 0) {
            b[o + 20] = 2; b[o + 21] = 4; put16(b, o + 22, mssOption)
        }
        if (dataLen > 0) System.arraycopy(data!!, dataOff, b, o + 20 + opt, dataLen)
        put16(b, o + 16, l4Checksum(src, dst, PROTO_TCP, b, o, l4Len))
        return b
    }

    fun buildUdp(
        ver: Int, src: ByteArray, srcPort: Int, dst: ByteArray, dstPort: Int, data: ByteArray, dataOff: Int, dataLen: Int,
    ): ByteArray {
        val l4Len = 8 + dataLen
        val b = ipHeader(ver, src, dst, PROTO_UDP, l4Len)
        val o = b.size - l4Len
        put16(b, o, srcPort); put16(b, o + 2, dstPort); put16(b, o + 4, l4Len)
        System.arraycopy(data, dataOff, b, o + 8, dataLen)
        var c = l4Checksum(src, dst, PROTO_UDP, b, o, l4Len)
        if (c == 0) c = 0xffff
        put16(b, o + 6, c)
        return b
    }

    /** ICMP (v4) "port unreachable" or ICMPv6 "destination unreachable, port unreachable" for `orig`, sent from its destination. */
    fun buildPortUnreachable(orig: IpPacket): ByteArray {
        return if (orig.version == 4) {
            val quote = minOf(orig.l4Off + 8, orig.length)
            val l4Len = 8 + quote
            val b = ipHeader(4, orig.dst, orig.src, PROTO_ICMP, l4Len)
            val o = 20
            b[o] = 3; b[o + 1] = 3
            System.arraycopy(orig.buf, 0, b, o + 8, quote)
            put16(b, o + 2, fold(sum(b, o, l4Len)))
            b
        } else {
            val quote = minOf(orig.length, 1232)
            val l4Len = 8 + quote
            val b = ipHeader(6, orig.dst, orig.src, PROTO_ICMPV6, l4Len)
            val o = 40
            b[o] = 1; b[o + 1] = 4
            System.arraycopy(orig.buf, 0, b, o + 8, quote)
            put16(b, o + 2, l4Checksum(orig.dst, orig.src, PROTO_ICMPV6, b, o, l4Len))
            b
        }
    }
}
