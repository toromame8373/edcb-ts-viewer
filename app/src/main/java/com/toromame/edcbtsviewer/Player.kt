package com.toromame.edcbtsviewer

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.io.ByteArrayOutputStream
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit

/**
 * 受信TSをExoPlayerへ渡すためのキュー付きフィード。
 * - NULLパケットは落とす
 * - サービス選択時は対象サービスのPAT(書き換え)/PMT/ストリームPIDだけを通す
 * - キューが上限を超えたら古い分を捨てて遅延の肥大を防ぐ
 */
class PlayerFeed(private val maxBytes: Int = 12 * 1024 * 1024) {
    private val queue = LinkedBlockingDeque<ByteArray>()
    @Volatile var queuedBytes = 0L; private set
    @Volatile var droppedBytes = 0L; private set
    @Volatile var closed = false; private set

    @Volatile var selectedServiceId = -1
    @Volatile var selectedPmtPid = -1
    @Volatile var allowedPids: Set<Int> = emptySet()

    private var leftover = ByteArray(0)
    private var patCc = 0

    fun reset() {
        synchronized(this) {
            queue.clear(); queuedBytes = 0; droppedBytes = 0
            closed = false; leftover = ByteArray(0); patCc = 0
        }
    }

    fun close() { closed = true }

    /** 受信スレッドから呼ぶ。188バイト単位に整列してからキューへ入れる。 */
    fun offer(data: ByteArray, off: Int, len: Int) {
        if (closed || len <= 0) return
        val out: ByteArray
        synchronized(this) {
            // 残りが無ければ入力を直接走査し、出力へのコピー1回だけにする
            val merged: ByteArray
            val base: Int
            if (leftover.isEmpty()) {
                merged = data; base = off
            } else {
                merged = ByteArray(leftover.size + len)
                System.arraycopy(leftover, 0, merged, 0, leftover.size)
                System.arraycopy(data, off, merged, leftover.size, len)
                base = 0
            }
            val end = base + (if (leftover.isEmpty()) len else merged.size)
            var pos = base
            // 同期探索 (0x47が188間隔で3回)。先頭で取れていれば即進む
            if (end - pos >= 188 * 3 &&
                !(merged[pos] == 0x47.toByte() && merged[pos + 188] == 0x47.toByte() &&
                    merged[pos + 376] == 0x47.toByte())) {
                var sync = -1
                var i = pos
                while (i + 188 * 2 < end) {
                    if (merged[i] == 0x47.toByte() && merged[i + 188] == 0x47.toByte() &&
                        merged[i + 376] == 0x47.toByte()) { sync = i; break }
                    i++
                }
                if (sync < 0) {
                    // 同期が取れない分は捨てて末尾だけ保持
                    leftover = merged.copyOfRange(maxOf(base, end - 376), end)
                    return
                }
                pos = sync
            }
            val outBuf = ByteArray(end - pos)
            var outPos = 0
            while (end - pos >= 188) {
                if (merged[pos] != 0x47.toByte()) break
                val pid = ((merged[pos + 1].toInt() and 0x1F) shl 8) or (merged[pos + 2].toInt() and 0xFF)
                when {
                    pid == 0x1FFF -> { /* NULLは落とす */ }
                    pid == 0x0000 && selectedServiceId > 0 && selectedPmtPid > 0 -> {
                        System.arraycopy(
                            buildPatPacket(selectedServiceId, selectedPmtPid, patCc++ and 0xF),
                            0, outBuf, outPos, 188)
                        outPos += 188
                    }
                    selectedServiceId > 0 && allowedPids.isNotEmpty() && pid !in allowedPids -> { /* 他サービス */ }
                    else -> {
                        System.arraycopy(merged, pos, outBuf, outPos, 188)
                        outPos += 188
                    }
                }
                pos += 188
            }
            leftover = if (pos >= end) ByteArray(0) else merged.copyOfRange(pos, end)
            out = if (outPos == outBuf.size) outBuf else outBuf.copyOf(outPos)
        }
        if (out.isEmpty()) return
        synchronized(queue) {
            while (queuedBytes + out.size > maxBytes) {
                val old = queue.pollFirst() ?: break
                queuedBytes -= old.size; droppedBytes += old.size
            }
            queue.offerLast(out)
            queuedBytes += out.size
        }
    }

    /** DataSource側から呼ぶ。データが来るまで待つ。close後はnull。 */
    fun take(timeoutMs: Long): ByteArray? {
        val chunk = try {
            queue.pollFirst(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return null
        }
        if (chunk != null) synchronized(queue) { queuedBytes -= chunk.size }
        return chunk
    }

    fun clearQueue() {
        synchronized(queue) { queue.clear(); queuedBytes = 0 }
        synchronized(this) { leftover = ByteArray(0) }
    }

    companion object {
        fun buildPatPacket(serviceId: Int, pmtPid: Int, cc: Int): ByteArray {
            // section: table 0x00, tsid=1, ver0, program=serviceId -> pmtPid
            val body = byteArrayOf(0x00, 0, 0, 0x00, 0x01, 0xC1.toByte(), 0x00, 0x00,
                (serviceId shr 8).toByte(), serviceId.toByte(),
                (0xE0 or (pmtPid shr 8)).toByte(), pmtPid.toByte())
            val secLen = body.size - 3 + 4
            body[1] = (0xB0 or (secLen shr 8)).toByte(); body[2] = (secLen and 0xFF).toByte()
            var crc = -1
            for (byte in body) {
                crc = crc xor ((byte.toInt() and 0xFF) shl 24)
                repeat(8) { crc = if (crc < 0) (crc shl 1) xor 0x04C11DB7 else crc shl 1 }
            }
            val section = body + byteArrayOf(
                (crc shr 24).toByte(), (crc shr 16).toByte(), (crc shr 8).toByte(), crc.toByte())
            val p = ByteArray(188) { 0xFF.toByte() }
            p[0] = 0x47; p[1] = 0x40; p[2] = 0x00; p[3] = (0x10 or cc).toByte(); p[4] = 0
            System.arraycopy(section, 0, p, 5, section.size)
            return p
        }
    }
}

/** PlayerFeedをExoPlayerのDataSourceとして読む。ライブストリーム前提で長さ不定。 */
class QueueDataSource(private val feed: PlayerFeed) : DataSource {
    private var uri: Uri? = null
    private var current: ByteArray? = null
    private var pos = 0
    @Volatile private var opened = false

    override fun addTransferListener(transferListener: TransferListener) {}
    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        opened = true
        return C.LENGTH_UNSET.toLong()
    }
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        while (true) {
            val cur = current
            if (cur != null && pos < cur.size) {
                val n = minOf(length, cur.size - pos)
                System.arraycopy(cur, pos, buffer, offset, n)
                pos += n
                return n
            }
            if (!opened || feed.closed) return C.RESULT_END_OF_INPUT
            if (Thread.currentThread().isInterrupted) return C.RESULT_END_OF_INPUT
            val next = feed.take(200) ?: continue
            current = next; pos = 0
        }
    }
    override fun getUri(): Uri? = uri
    override fun getResponseHeaders(): Map<String, List<String>> = emptyMap()
    override fun close() { opened = false; current = null; pos = 0 }
}
