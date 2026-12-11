package com.ghaccel.app

/**
 * 极简 DNS 编解码 + IPv4/UDP 组包工具。
 * 只处理应用需要的部分：解析查询、构造 A 记录应答、封装回包。
 */
object Dns {

    const val FAKE_DNS_IP = "10.111.222.3"

    class Query(
        val srcIp: String,
        val srcPort: Int,
        /** 完整的 DNS 消息（查询），已复制，可跨线程使用 */
        val dnsMessage: ByteArray,
        /** 问题段结束位置（含 qtype/qclass），构造应答时直接复用问题段 */
        val questionEnd: Int,
        val domain: String,
        val qType: Int
    )

    /** 解析一个完整的 IPv4+UDP DNS 查询包；不是发往假 DNS 的 UDP/53 时返回 null */
    fun parseQuery(packet: ByteArray, length: Int): Query? {
        if (length < 28) return null
        if ((packet[0].toInt() shr 4) != 4) return null          // 仅 IPv4
        if ((packet[9].toInt() and 0xFF) != 17) return null      // 仅 UDP
        val srcIp = ipToString(packet, 12)
        val dstIp = ipToString(packet, 16)
        if (dstIp != FAKE_DNS_IP) return null

        val srcPort = u16(packet, 22)
        val dstPort = u16(packet, 24)
        if (dstPort != 53) return null

        val msg = packet.copyOfRange(28, length)
        if (msg.size < 18) return null
        val qdCount = u16(msg, 4)
        if (qdCount < 1) return null

        var idx = 12
        val sb = StringBuilder()
        while (idx < msg.size) {
            val len = msg[idx].toInt() and 0xFF
            if (len == 0) { idx += 1; break }
            if (idx + 1 + len > msg.size) return null
            if (sb.isNotEmpty()) sb.append('.')
            sb.append(String(msg, idx + 1, len, Charsets.US_ASCII))
            idx += 1 + len
        }
        if (idx + 4 > msg.size) return null
        val qType = u16(msg, idx)
        return Query(
            srcIp = srcIp,
            srcPort = srcPort,
            dnsMessage = msg,
            questionEnd = idx + 4,
            domain = sb.toString().lowercase(),
            qType = qType
        )
    }

    /**
     * 构造 DNS 应答消息。
     * @param ip 非 null 时附加一条 A 记录；为 null 时返回 0 条记录的 NOERROR 应答（客户端会回退到 A 查询）。
     */
    fun buildAnswerMessage(queryDns: ByteArray, questionEnd: Int, ip: ByteArray?): ByteArray {
        val question = queryDns.copyOfRange(0, questionEnd)
        val rr = 16
        val total = 12 + question.size + if (ip != null) rr else 0
        val msg = ByteArray(total)
        msg[0] = queryDns[0]; msg[1] = queryDns[1]   // 事务 ID
        msg[2] = 0x81.toByte(); msg[3] = 0x80.toByte()  // QR=1 RD=1 RA=1, rcode=0
        msg[4] = 0; msg[5] = 1                        // QDCOUNT=1
        msg[6] = 0; msg[7] = if (ip != null) 1 else 0 // ANCOUNT
        System.arraycopy(question, 0, msg, 12, question.size)
        if (ip != null) {
            var o = 12 + question.size
            msg[o] = 0xC0.toByte(); msg[o + 1] = 0x0C       // NAME: 指向问题段
            msg[o + 2] = 0; msg[o + 3] = 1                   // TYPE=A
            msg[o + 4] = 0; msg[o + 5] = 1                   // CLASS=IN
            msg[o + 6] = 0; msg[o + 7] = 0                   // TTL 300s
            msg[o + 8] = 0x01.toByte(); msg[o + 9] = 0x2C
            msg[o + 10] = 0; msg[o + 11] = 4                 // RDLENGTH
            System.arraycopy(ip, 0, msg, o + 12, 4)          // RDATA
        }
        return msg
    }

    /** 把 DNS 应答消息封装成完整的 IPv4+UDP 回包（源=假 DNS，目的=客户端） */
    fun wrapReply(query: Query, dnsMessage: ByteArray): ByteArray {
        val udpLen = 8 + dnsMessage.size
        val totalLen = 20 + udpLen
        val out = ByteArray(totalLen)
        out[0] = 0x45
        out[1] = 0
        out[2] = (totalLen shr 8).toByte(); out[3] = totalLen.toByte()
        out[4] = 0; out[5] = 0; out[6] = 0; out[7] = 0   // id / flags / frag
        out[8] = 64                                       // TTL
        out[9] = 17                                       // proto = UDP
        putIp(out, 12, FAKE_DNS_IP)
        putIp(out, 16, query.srcIp)
        // UDP
        out[20] = 0; out[21] = 53                         // src port
        out[22] = (query.srcPort shr 8).toByte(); out[23] = query.srcPort.toByte()
        out[24] = (udpLen shr 8).toByte(); out[25] = udpLen.toByte()
        // UDP 校验和置 0（IPv4 允许）
        System.arraycopy(dnsMessage, 0, out, 28, dnsMessage.size)
        val cs = ipChecksum(out, 20)
        out[10] = (cs shr 8).toByte(); out[11] = cs.toByte()
        return out
    }

    fun ipToBytes(ip: String): ByteArray {
        val parts = ip.split(".")
        return byteArrayOf(
            parts[0].trim().toInt().toByte(),
            parts[1].trim().toInt().toByte(),
            parts[2].trim().toInt().toByte(),
            parts[3].trim().toInt().toByte()
        )
    }

    private fun u16(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 8) or (b[off + 1].toInt() and 0xFF)

    private fun ipToString(b: ByteArray, off: Int): String =
        "${b[off].toInt() and 0xFF}.${b[off + 1].toInt() and 0xFF}.${b[off + 2].toInt() and 0xFF}.${b[off + 3].toInt() and 0xFF}"

    private fun putIp(b: ByteArray, off: Int, ip: String) {
        val parts = ip.split(".")
        for (i in 0 until 4) b[off + i] = parts[i].trim().toInt().toByte()
    }

    private fun ipChecksum(header: ByteArray, len: Int): Int {
        var sum = 0L
        var i = 0
        while (i < len) {
            sum += u16(header, i)
            i += 2
        }
        while ((sum shr 16) != 0L) sum = (sum and 0xFFFF) + (sum shr 16)
        return (sum.inv().toInt() and 0xFFFF)
    }
}
