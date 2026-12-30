package com.toromame.edcbtsviewer

import java.nio.charset.Charset

/** MPEG-2 TS 解析 (表示専用)。スクランブル解除はしない。 */
class TsAnalyzer {
    class PidStat(val pid: Int) {
        var packets = 0L
        var ccErrors = 0L
        var scrambled = 0L
        var lastCc = -1
        var typeName: String? = null
    }
    class StreamInfo(val pid: Int, val streamType: Int) {
        val typeName: String get() = streamTypeName(streamType)
    }
    class ServiceInfo(val serviceId: Int) {
        var pmtPid = -1
        var pcrPid = -1
        var name: String? = null
        var provider: String? = null
        var streams: List<StreamInfo> = emptyList()
    }

    @Volatile var totalBytes = 0L; private set
    @Volatile var tsPackets = 0L; private set
    @Volatile var syncLosses = 0L; private set
    @Volatile var skippedBytes = 0L; private set
    @Volatile var ccErrors = 0L; private set
    @Volatile var teiPackets = 0L; private set
    @Volatile var scrambledPackets = 0L; private set
    @Volatile var stride = 188; private set
    @Volatile var synced = false; private set

    val pidStats = HashMap<Int, PidStat>()
    val services = LinkedHashMap<Int, ServiceInfo>()
    private val pmtPidToService = HashMap<Int, Int>()
    private val sectionBuf = HashMap<Int, ByteArray>()
    private var buf = ByteArray(0)
    private var lastPid = -1
    private var lastStat: PidStat? = null
    /**
     * セクション (PAT/SDT/PMT) 解析を行うか。映像再生中は間引いて
     * 受信スレッドを映像経路へ譲る (PAT/PMTは繰り返し来るので取りこぼさない)。
     */
    @Volatile var detailSections = true

    fun reset() {
        synchronized(this) {
            totalBytes = 0; tsPackets = 0; syncLosses = 0; skippedBytes = 0
            ccErrors = 0; teiPackets = 0; scrambledPackets = 0
            stride = 188; synced = false
            pidStats.clear(); services.clear(); pmtPidToService.clear()
            sectionBuf.clear(); buf = ByteArray(0)
            lastPid = -1; lastStat = null
        }
    }

    fun feed(data: ByteArray, off: Int, len: Int) {
        synchronized(this) {
            totalBytes += len
            buf = if (buf.isEmpty()) {
                // 残りが無ければコピーせずそのまま処理 (残り分だけprocessが複製する)
                if (off == 0 && len == data.size) data else data.copyOfRange(off, off + len)
            } else {
                val merged = ByteArray(buf.size + len)
                System.arraycopy(buf, 0, merged, 0, buf.size)
                System.arraycopy(data, off, merged, buf.size, len)
                merged
            }
            process()
            // 未処理分が暴走しないよう上限
            if (buf.size > 1024 * 1024) { skippedBytes += buf.size; buf = ByteArray(0); synced = false }
        }
    }

    /** from以降で同期位置を探す。戻り値はfromからの相対位置、無ければ-1 */
    private fun findSync(b: ByteArray, from: Int): Int {
        // 188 / 192 ストライドで 0x47 が3回続く位置を探す
        for (s in intArrayOf(188, 192)) {
            var i = from
            while (i + 2 * s < b.size) {
                if (b[i] == 0x47.toByte() && b[i + s] == 0x47.toByte() && b[i + 2 * s] == 0x47.toByte()) {
                    stride = s
                    return i - from
                }
                i++
            }
        }
        return -1
    }

    private fun process() {
        var pos = 0
        while (true) {
            if (!synced) {
                val idx = findSync(buf, pos)
                if (idx < 0) {
                    // 同期候補が残る分だけ保持
                    val keep = minOf(buf.size - pos, 2 * 192)
                    skippedBytes += (buf.size - pos - keep)
                    pos = buf.size - keep
                    break
                }
                if (idx > 0) skippedBytes += idx
                pos += idx
                synced = true
            }
            if (buf.size - pos < stride) break
            if (buf[pos] != 0x47.toByte()) {
                synced = false; syncLosses++
                continue
            }
            parsePacket(buf, pos)
            pos += stride
        }
        buf = if (pos >= buf.size) ByteArray(0) else buf.copyOfRange(pos, buf.size)
    }

    private fun u8(b: ByteArray, i: Int) = b[i].toInt() and 0xFF

    private fun parsePacket(b: ByteArray, o: Int) {
        tsPackets++
        val tei = (u8(b, o + 1) shr 7) and 1
        val pusi = (u8(b, o + 1) shr 6) and 1
        val pid = ((u8(b, o + 1) and 0x1F) shl 8) or u8(b, o + 2)
        val scrambling = (u8(b, o + 3) shr 6) and 3
        val afc = (u8(b, o + 3) shr 4) and 3
        val cc = u8(b, o + 3) and 0x0F
        if (tei == 1) teiPackets++
        val stat = if (pid == lastPid) lastStat!!
            else pidStats.getOrPut(pid) { PidStat(pid) }.also { lastPid = pid; lastStat = it }
        stat.packets++
        if (scrambling != 0) { stat.scrambled++; scrambledPackets++ }
        val hasPayload = afc == 1 || afc == 3
        if (hasPayload && pid != 0x1FFF) {
            if (stat.lastCc >= 0 && cc != ((stat.lastCc + 1) and 0x0F) && cc != stat.lastCc) {
                stat.ccErrors++; ccErrors++
            }
            stat.lastCc = cc
        }
        if (!hasPayload) return
        var p = o + 4
        if (afc == 3) {
            val afl = u8(b, p)
            p += 1 + afl
            if (p >= o + 188) return
        }
        val payloadLen = o + 188 - p
        if (payloadLen <= 0) return
        // サービス構成が取れるまでは間引かない
        if (!detailSections && services.values.any { it.streams.isNotEmpty() }) return
        val isSectionPid = pid == 0x0000 || pid == 0x0011 || pmtPidToService.containsKey(pid)
        if (!isSectionPid) return
        // セクション組み立て
        var start = p
        if (pusi == 1) {
            val pointer = u8(b, p)
            // pointer 分は前セクションの続き (簡易に捨てる)
            start = p + 1 + pointer
            sectionBuf.remove(pid)
            if (start >= o + 188) return
        }
        val prev = sectionBuf[pid] ?: ByteArray(0)
        val chunkLen = o + 188 - start
        val sec = ByteArray(prev.size + chunkLen)
        System.arraycopy(prev, 0, sec, 0, prev.size)
        System.arraycopy(b, start, sec, prev.size, chunkLen)
        if (sec.size < 3) { sectionBuf[pid] = sec; return }
        val sectionLength = ((u8(sec, 1) and 0x0F) shl 8) or u8(sec, 2)
        val total = 3 + sectionLength
        if (sec.size < total) { sectionBuf[pid] = sec; return }
        sectionBuf.remove(pid)
        parseSection(pid, sec, total)
    }

    private fun parseSection(pid: Int, s: ByteArray, len: Int) {
        val tableId = u8(s, 0)
        when {
            pid == 0x0000 && tableId == 0x00 -> parsePat(s, len)
            pid == 0x0011 && tableId == 0x42 -> parseSdt(s, len)
            pmtPidToService.containsKey(pid) && tableId == 0x02 -> parsePmt(pid, s, len)
        }
    }

    private fun parsePat(s: ByteArray, len: Int) {
        var i = 8
        val end = len - 4
        while (i + 4 <= end) {
            val program = (u8(s, i) shl 8) or u8(s, i + 1)
            val pmtPid = ((u8(s, i + 2) and 0x1F) shl 8) or u8(s, i + 3)
            if (program != 0) {
                val svc = services.getOrPut(program) { ServiceInfo(program) }
                svc.pmtPid = pmtPid
                pmtPidToService[pmtPid] = program
            }
            i += 4
        }
    }

    private fun parsePmt(pid: Int, s: ByteArray, len: Int) {
        val serviceId = pmtPidToService[pid] ?: return
        if (len < 12) return
        services[serviceId]?.pcrPid = ((u8(s, 8) and 0x1F) shl 8) or u8(s, 9)
        val programInfoLen = ((u8(s, 10) and 0x0F) shl 8) or u8(s, 11)
        var i = 12 + programInfoLen
        val end = len - 4
        val streams = mutableListOf<StreamInfo>()
        while (i + 5 <= end) {
            val st = u8(s, i)
            val epid = ((u8(s, i + 1) and 0x1F) shl 8) or u8(s, i + 2)
            val esInfoLen = ((u8(s, i + 3) and 0x0F) shl 8) or u8(s, i + 4)
            streams.add(StreamInfo(epid, st))
            pidStats.getOrPut(epid) { PidStat(epid) }.typeName = streamTypeName(st)
            i += 5 + esInfoLen
        }
        services[serviceId]?.streams = streams
    }

    private fun parseSdt(s: ByteArray, len: Int) {
        var i = 11
        val end = len - 4
        while (i + 5 <= end) {
            val serviceId = (u8(s, i) shl 8) or u8(s, i + 1)
            val descLoopLen = ((u8(s, i + 3) and 0x0F) shl 8) or u8(s, i + 4)
            var j = i + 5
            val descEnd = minOf(j + descLoopLen, end)
            while (j + 2 <= descEnd) {
                val tag = u8(s, j); val dlen = u8(s, j + 1)
                if (tag == 0x48 && j + 2 + dlen <= descEnd && dlen >= 2) {
                    var k = j + 3 // service_type を飛ばす
                    val provLen = u8(s, k); k++
                    val prov = s.copyOfRange(k, minOf(k + provLen, j + 2 + dlen)); k += provLen
                    if (k < j + 2 + dlen) {
                        val nameLen = u8(s, k); k++
                        val name = s.copyOfRange(k, minOf(k + nameLen, j + 2 + dlen))
                        val svc = services.getOrPut(serviceId) { ServiceInfo(serviceId) }
                        svc.provider = decodeArib(prov)
                        svc.name = decodeArib(name)
                    }
                }
                j += 2 + dlen
            }
            i += 5 + descLoopLen
        }
    }

    companion object {
        fun knownPidName(pid: Int): String? = when (pid) {
            0x0000 -> "PAT"; 0x0001 -> "CAT"; 0x0010 -> "NIT"; 0x0011 -> "SDT/BAT"
            0x0012 -> "EIT"; 0x0013 -> "RST"; 0x0014 -> "TDT/TOT"; 0x001F -> "SIT"
            0x1FFF -> "NULL"; else -> null
        }
        fun streamTypeName(t: Int): String = when (t) {
            0x01 -> "MPEG1映像"; 0x02 -> "MPEG2映像"; 0x03 -> "MP3音声"; 0x04 -> "MP3音声"
            0x05 -> "私的セクション"; 0x06 -> "私的PES(字幕/データ等)"; 0x0D -> "DSM-CC"
            0x0F -> "AAC音声(ADTS)"; 0x11 -> "AAC音声(LATM)"; 0x1B -> "H.264映像"
            0x24 -> "H.265映像"; 0x42 -> "AVS映像"; 0x7F -> "IPMP"
            else -> "type 0x%02X".format(t)
        }
        /**
         * ARIB STD-B24 8単位符号の簡易デコード。
         * SDTサービス名等の初期状態は G0=漢字, G1=英数, G2=半角カナ。
         * ESCによる集合指定、SI/SOロッキングシフト、SS2/SS3に対応する。
         */
        fun decodeArib(bytes: ByteArray): String {
            // 集合種別: 0=漢字(2バイト) 1=英数 2=半角カナ 3=ひらがな 4=カタカナ
            val sets = intArrayOf(0, 1, 2, 3) // G0,G1,G2,G3
            var gl = 0 // GLに呼び出されている集合 (初期G0=漢字)
            fun jisPair(a: Int, b: Int): String {
                val pair = byteArrayOf(0x1B, 0x24, 0x42, a.toByte(), b.toByte(), 0x1B, 0x28, 0x42)
                return String(pair, Charset.forName("ISO-2022-JP"))
            }
            fun decodeOne(set: Int, bytes: ByteArray, i: Int, gr: Boolean): Pair<String, Int> {
                val c = bytes[i].toInt() and 0xFF
                val v = if (gr) c and 0x7F else c
                return when (set) {
                    0 -> { // 漢字
                        if (v in 0x21..0x7E && i + 1 < bytes.size) {
                            val c2 = bytes[i + 1].toInt() and 0xFF
                            val v2 = if (gr) c2 and 0x7F else c2
                            if (v2 in 0x21..0x7E) jisPair(v, v2) to 2 else "" to 1
                        } else "" to 1
                    }
                    1 -> if (v in 0x20..0x7E) v.toChar().toString() to 1 else "" to 1
                    2 -> if (v in 0x21..0x5F) (0xFF61 + (v - 0x21)).toChar().toString() to 1 else "" to 1
                    3 -> if (v in 0x21..0x7E) jisPair(0x24, v) to 1 else "" to 1 // JIS 4区ひらがな
                    4 -> if (v in 0x21..0x7E) jisPair(0x25, v) to 1 else "" to 1 // JIS 5区カタカナ
                    else -> "" to 1
                }
            }
            fun setFromFinal(final: Int, multiByte: Boolean): Int = when {
                multiByte -> 0 // ESC $ B / ESC $ ( D 等は漢字
                final == 0x42 || final == 0x4A -> 1 // B,J 英数
                final == 0x49 -> 2 // I 半角カナ
                final == 0x48 -> 3 // H ひらがな
                final == 0x4B -> 4 // K カタカナ
                else -> 1
            }
            return try {
                val sb = StringBuilder()
                var i = 0
                while (i < bytes.size) {
                    val c = bytes[i].toInt() and 0xFF
                    when {
                        c == 0x1B && i + 1 < bytes.size -> {
                            val a = bytes[i + 1].toInt() and 0xFF
                            when (a) {
                                0x24 -> { // ESC $ ... 漢字集合の指定
                                    if (i + 3 < bytes.size &&
                                        (bytes[i + 2].toInt() and 0xFF) in 0x28..0x2B) {
                                        val g = (bytes[i + 2].toInt() and 0xFF) - 0x28
                                        sets[g] = 0; i += 4
                                    } else if (i + 2 < bytes.size) {
                                        sets[0] = 0; i += 3
                                    } else i = bytes.size
                                }
                                in 0x28..0x2B -> { // ESC ( ) * + : G0-G3指定
                                    if (i + 2 < bytes.size) {
                                        sets[a - 0x28] = setFromFinal(bytes[i + 2].toInt() and 0xFF, false)
                                        i += 3
                                    } else i = bytes.size
                                }
                                else -> i += 2
                            }
                        }
                        c == 0x0F -> { gl = 0; i++ } // SI: G0をGLへ
                        c == 0x0E -> { gl = 1; i++ } // SO: G1をGLへ
                        c == 0x8E && i + 1 < bytes.size -> { // SS2: G2を1文字
                            val (t, n) = decodeOne(sets[2], bytes, i + 1, bytes[i + 1].toInt() and 0x80 != 0)
                            sb.append(t); i += 1 + n
                        }
                        c == 0x8F && i + 1 < bytes.size -> { // SS3: G3を1文字
                            val (t, n) = decodeOne(sets[3], bytes, i + 1, bytes[i + 1].toInt() and 0x80 != 0)
                            sb.append(t); i += 1 + n
                        }
                        c in 0x20..0x7E -> {
                            val (t, n) = decodeOne(sets[gl], bytes, i, false)
                            sb.append(t); i += n
                        }
                        c >= 0xA1 -> { // GR: G1を呼び出し。半角カナ範囲はカナ優先
                            if (sets[1] == 1 && c in 0xA1..0xDF) {
                                sb.append((0xFF61 + (c - 0xA1)).toChar()); i++
                            } else {
                                val (t, n) = decodeOne(sets[1], bytes, i, true)
                                sb.append(t); i += n
                            }
                        }
                        else -> i++ // 制御符号等は読み飛ばす
                    }
                }
                val out = sb.toString().trim()
                if (out.isEmpty() || out.contains('\uFFFD'))
                    bytes.joinToString("") { "%02X".format(it) } else out
            } catch (e: Exception) {
                bytes.joinToString("") { "%02X".format(it) }
            }
        }
    }
}

/**
 * EDCB SendTSTCP のTCPヘッダ除去。
 * EDCBはTCP送信時、既定ポート2230等では8バイトヘッダ
 * (リトルエンディアン DWORD dwCount + DWORD payloadSize) を付ける。
 * ポート22000-22999ではヘッダなしの生TS。UDPは常にヘッダなし生TS
 * (SendTSTCPMain.cpp: AddSendAddrUdpでbSuppressHeader=true)。
 * 先頭を見て自動判定し、ヘッダありならペイロードだけを返す。
 */
class SendTsTcpHeaderStripper {
    var headerDetected = false; private set
    var headersStripped = 0L; private set
    private var decided = false
    private var buf = ByteArray(0)
    private var remainingPayload = 0
    private var lastCount = -1L

    fun reset() {
        headerDetected = false; headersStripped = 0
        decided = false; buf = ByteArray(0); remainingPayload = 0; lastCount = -1
    }

    private fun le32(b: ByteArray, o: Int): Long =
        (b[o].toLong() and 0xFF) or ((b[o + 1].toLong() and 0xFF) shl 8) or
        ((b[o + 2].toLong() and 0xFF) shl 16) or ((b[o + 3].toLong() and 0xFF) shl 24)

    /** ヘッダとして妥当か: payloadSizeが188の倍数で上限48128、直後が同期バイト */
    private fun plausibleHeader(b: ByteArray, o: Int): Boolean {
        if (b.size - o < 9) return false
        val size = le32(b, o + 4)
        if (size < 188 || size > 48128 || size % 188L != 0L) return false
        if (b[o + 8] != 0x47.toByte()) return false
        val count = le32(b, o)
        // dwCountは0x01000000から始まり1ずつ増える (旧版は0から)
        if (lastCount >= 0 && count != lastCount + 1 && count != 0L && count != 0x01000000L) return false
        return true
    }

    /** 入力を処理し、TSペイロードだけを返す。判定不能な先頭分は内部に保持する。 */
    fun feed(data: ByteArray, off: Int, len: Int): ByteArray {
        if (decided && !headerDetected) return data.copyOfRange(off, off + len)
        val merged = ByteArray(buf.size + len)
        System.arraycopy(buf, 0, merged, 0, buf.size)
        System.arraycopy(data, off, merged, buf.size, len)
        buf = merged
        if (!decided) {
            if (buf.isNotEmpty() && buf[0] == 0x47.toByte()) {
                decided = true; headerDetected = false
                val out = buf; buf = ByteArray(0); return out
            }
            if (buf.size < 9) return ByteArray(0)
            if (plausibleHeader(buf, 0)) {
                decided = true; headerDetected = true
            } else {
                // ヘッダでも同期バイトでもない: 生TSとして解析側の再同期に任せる
                decided = true; headerDetected = false
                val out = buf; buf = ByteArray(0); return out
            }
        }
        val out = java.io.ByteArrayOutputStream()
        var pos = 0
        while (true) {
            if (remainingPayload == 0) {
                if (buf.size - pos < 8) break
                if (!plausibleHeader(buf, pos)) {
                    // 同期喪失: 次の妥当なヘッダ位置まで読み飛ばす
                    var found = -1
                    var i = pos + 1
                    while (i + 9 <= buf.size) { if (plausibleHeader(buf, i)) { found = i; break }; i++ }
                    if (found < 0) { pos = maxOf(pos, buf.size - 8); break }
                    pos = found
                    continue
                }
                lastCount = le32(buf, pos)
                remainingPayload = le32(buf, pos + 4).toInt()
                headersStripped++
                pos += 8
            }
            val avail = buf.size - pos
            if (avail <= 0) break
            val n = minOf(avail, remainingPayload)
            out.write(buf, pos, n)
            pos += n; remainingPayload -= n
        }
        buf = if (pos >= buf.size) ByteArray(0) else buf.copyOfRange(pos, buf.size)
        return out.toByteArray()
    }
}

/**
 * UDP送信元の固定。ブロードキャストでは複数チューナー/複数EDCBのTSが
 * 同じポートに混ざり得るため、最初の送信元だけを受け付け、
 * 一定時間途絶えたら次の送信元へ切り替える。
 */
class UdpSourceLock(private val timeoutMs: Long = 3000) {
    var lockedSource: String? = null; private set
    var ignoredPackets = 0L; private set
    private var lastSeenMs = 0L

    fun reset() { lockedSource = null; ignoredPackets = 0; lastSeenMs = 0 }

    /** trueなら受け付ける */
    fun accept(source: String, nowMs: Long): Boolean {
        val cur = lockedSource
        if (cur == null || cur == source || nowMs - lastSeenMs > timeoutMs) {
            lockedSource = source; lastSeenMs = nowMs
            return true
        }
        ignoredPackets++
        return false
    }
}

/** テスト送信用の合成TS生成 */
object TestTs {
    fun generate(): List<ByteArray> {
        val out = mutableListOf<ByteArray>()
        var ccPat = 0; var ccPmt = 0; var ccSdt = 0; var ccNull = 0
        repeat(20) {
            out.add(packet(0x0000, patSection(), ccPat++ and 0xF))
            out.add(packet(0x0100, pmtSection(), ccPmt++ and 0xF))
            out.add(packet(0x0011, sdtSection(), ccSdt++ and 0xF))
            repeat(4) { out.add(nullPacket(ccNull++ and 0xF)) }
        }
        return out
    }
    private fun packet(pid: Int, section: ByteArray, cc: Int): ByteArray {
        val p = ByteArray(188) { 0xFF.toByte() }
        p[0] = 0x47; p[1] = (0x40 or (pid shr 8)).toByte(); p[2] = (pid and 0xFF).toByte()
        p[3] = (0x10 or cc).toByte()
        p[4] = 0 // pointer_field
        System.arraycopy(section, 0, p, 5, minOf(section.size, 183))
        return p
    }
    private fun nullPacket(cc: Int): ByteArray {
        val p = ByteArray(188) { 0xFF.toByte() }
        p[0] = 0x47; p[1] = 0x1F; p[2] = 0xFF.toByte(); p[3] = (0x10 or cc).toByte()
        return p
    }
    private fun withCrc(body: ByteArray): ByteArray {
        // section_length を埋める
        val secLen = body.size - 3 + 4
        body[1] = (0xB0 or (secLen shr 8)).toByte(); body[2] = (secLen and 0xFF).toByte()
        var crc = -1
        for (byte in body) {
            crc = crc xor ((byte.toInt() and 0xFF) shl 24)
            repeat(8) { crc = if (crc < 0) (crc shl 1) xor 0x04C11DB7 else crc shl 1 }
        }
        return body + byteArrayOf(
            (crc shr 24).toByte(), (crc shr 16).toByte(), (crc shr 8).toByte(), crc.toByte())
    }
    private fun patSection(): ByteArray {
        // table 0x00, tsid=1, ver0, program 0x0400 -> PMT pid 0x0100
        return withCrc(byteArrayOf(0x00, 0, 0, 0x00, 0x01, 0xC1.toByte(), 0x00, 0x00,
            0x04, 0x00, 0xE1.toByte(), 0x00))
    }
    private fun pmtSection(): ByteArray {
        // table 0x02, program 0x0400, PCR pid 0x0111, video 0x1B pid 0x0111, audio 0x0F pid 0x0112
        return withCrc(byteArrayOf(0x02, 0, 0, 0x04, 0x00, 0xC1.toByte(), 0x00, 0x00,
            0xE1.toByte(), 0x11, 0xF0.toByte(), 0x00,
            0x1B, 0xE1.toByte(), 0x11, 0xF0.toByte(), 0x00,
            0x0F, 0xE1.toByte(), 0x12, 0xF0.toByte(), 0x00))
    }
    private fun sdtSection(): ByteArray {
        // 初期状態は漢字集合なので英数はESC ( Bで指定する
        val prov = byteArrayOf(0x1B, 0x28, 0x42) + "TEST".toByteArray(Charsets.US_ASCII)
        val name = byteArrayOf(0x1B, 0x28, 0x42) + "TestService".toByteArray(Charsets.US_ASCII)
        val desc = byteArrayOf(0x48, (3 + prov.size + name.size).toByte(), 0x01,
            prov.size.toByte()) + prov + byteArrayOf(name.size.toByte()) + name
        val svc = byteArrayOf(0x04, 0x00, 0xFC.toByte(),
            (0x80 or (desc.size shr 8)).toByte(), (desc.size and 0xFF).toByte()) + desc
        return withCrc(byteArrayOf(0x42, 0, 0, 0x00, 0x01, 0xC1.toByte(), 0x00, 0x00,
            0x00, 0x01, 0xFF.toByte()) + svc)
    }
}

/**
 * UDP転送用にTSを1316バイト (7パケット、EDCBのUDPPacket=7相当) の
 * データグラムへ分割する。受信チャンク (最大64KB) をそのまま1データグラムで
 * 送るとIPフラグメントで欠落し、65507バイト超は送信自体が失敗するため。
 * 188境界に整列し、端数は次回へ持ち越す。
 */
class UdpForwardBuffer(private val datagramBytes: Int = 7 * 188) {
    private var pending = ByteArray(0)
    var datagrams = 0L; private set

    fun reset() { pending = ByteArray(0); datagrams = 0 }

    /** dataを投入し、送信すべきデータグラム列を返す */
    fun offer(data: ByteArray, off: Int, len: Int): List<ByteArray> {
        if (len <= 0) return emptyList()
        val merged = if (pending.isEmpty()) {
            if (off == 0 && len == data.size) data else data.copyOfRange(off, off + len)
        } else {
            val m = ByteArray(pending.size + len)
            System.arraycopy(pending, 0, m, 0, pending.size)
            System.arraycopy(data, off, m, pending.size, len)
            m
        }
        // 同期位置まで読み飛ばす (0x47が188間隔で2回)
        var pos = 0
        if (merged.size >= 376 && !(merged[0] == 0x47.toByte() && merged[188] == 0x47.toByte())) {
            var found = -1
            var i = 0
            while (i + 188 < merged.size) {
                if (merged[i] == 0x47.toByte() && merged[i + 188] == 0x47.toByte()) { found = i; break }
                i++
            }
            if (found < 0) {
                pending = merged.copyOfRange(maxOf(0, merged.size - 188), merged.size)
                return emptyList()
            }
            pos = found
        }
        val out = mutableListOf<ByteArray>()
        while (merged.size - pos >= datagramBytes) {
            out.add(merged.copyOfRange(pos, pos + datagramBytes))
            pos += datagramBytes
        }
        // 188未満の端数と、データグラムに満たない分は持ち越す。
        // ただし持ち越しが膨らまないよう、7パケット未満でも188の倍数分は
        // 次の投入で即送れる形で保持するだけ (上限はdatagramBytes未満)。
        pending = if (pos >= merged.size) ByteArray(0)
            else merged.copyOfRange(pos, merged.size)
        datagrams += out.size
        return out
    }

    /** 持ち越し分 (188の倍数分) を最後のデータグラムとして返す */
    fun flush(): ByteArray? {
        val n = pending.size / 188 * 188
        if (n <= 0) { pending = ByteArray(0); return null }
        val out = pending.copyOfRange(0, n)
        pending = ByteArray(0)
        datagrams++
        return out
    }
}
