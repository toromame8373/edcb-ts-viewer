package com.toromame.edcbtsviewer

/** Mirakurun API (BonDriver_Mirakurun相当のHTTP API) の最小実装。バイナリ流用なし。 */
data class MiraService(
    val id: Long,
    val serviceId: Int,
    val networkId: Int,
    val name: String,
    val channelType: String,
    val channel: String,
    /** SDT service_type (0x01=デジタルTV, 0x02=音声, 0xC0=データ/ワンセグ)。不明は-1 */
    val serviceType: Int = -1,
    val remoteControlKeyId: Int = 0,
) {
    /** ワンセグ (部分受信) らしいサービスか。type 0xC0はデータ放送と共通のため名前でも判定 */
    val isOneSeg: Boolean get() =
        name.contains("携帯") || name.contains("ワンセグ") || name.contains("1seg", true)
    /** 0xC0だが名前でワンセグと断定できないもの (データ放送含む) */
    val isDataLike: Boolean get() = serviceType == 0xC0 && !isOneSeg
    /** 初期選択・並び順の優先度。小さいほど優先 (フルセグTVを先頭に) */
    val priority: Int get() = when {
        isOneSeg -> 4
        serviceType == 0x01 -> 0
        serviceType == 0xA1 -> 1
        serviceType == 0x02 || serviceType == 0xA2 -> 2
        serviceType == 0xC0 -> 3
        serviceType == -1 -> 1 // 種別不明は名前判定のみで中位
        else -> 3
    }
    val label: String get() = buildString {
        if (channelType.isNotEmpty()) append(channelType).append(' ')
        if (name.isNotEmpty()) append(name).append(' ')
        if (isOneSeg) append("[ワンセグ] ")
        else if (isDataLike) append("[データ/ワンセグ] ")
        append("(sid=").append(serviceId).append(')')
    }
}

object Mirakurun {
    /** 入力を http://host:40772 形式へ正規化する。不正なら null。 */
    fun normalizeBaseUrl(input: String): String? {
        // 全角英数字・記号 (IME入力) を半角へ寄せる
        var s = input.trim().map { c ->
            when (c) {
                in '０'..'９' -> '0' + (c - '０')
                in 'ａ'..'ｚ' -> 'a' + (c - 'ａ')
                in 'Ａ'..'Ｚ' -> 'A' + (c - 'Ａ')
                '：' -> ':'; '．' -> '.'; '／' -> '/'; '－' -> '-'
                else -> c
            }
        }.joinToString("").trimEnd('/')
        if (s.isEmpty()) return null
        if (!s.contains("://")) s = "http://$s"
        // パス部分 (/api 等) は切り捨てる
        val schemeEnd = s.indexOf("://") + 3
        val pathStart = s.indexOf('/', schemeEnd)
        if (pathStart >= 0) s = s.substring(0, pathStart)
        val authority = s.substring(schemeEnd)
        if (authority.isEmpty() || authority.contains(' ') || authority.contains('@')) return null
        // host / port 分解 ([IPv6]:port 形式にも対応)
        val host: String
        val portPart: String
        if (authority.startsWith("[")) {
            val close = authority.indexOf(']')
            if (close < 0) return null
            host = authority.substring(1, close)
            val rest = authority.substring(close + 1)
            portPart = if (rest.isEmpty()) "" else if (rest.startsWith(":")) rest.substring(1) else return null
        } else {
            host = authority.substringBefore(':')
            portPart = authority.substringAfter(':', "")
        }
        if (host.isEmpty()) return null
        if (portPart.isEmpty()) {
            s = "$s:40772"
        } else if (portPart.toIntOrNull() !in 1..65535) {
            return null
        }
        return s
    }

    /**
     * LAN宛てホストか判定する。LAN宛てはWi-Fiネットワーク経由に固定する
     * (インターネットなし判定のWi-FiをAndroidが避けてモバイル回線へ
     *  ルーティングすると、宅内サーバーへ届かずtimeoutになるため)。
     * 公開IP/ドメインは既定経路のままにする (VPN/外部サーバーを壊さない)。
     */
    fun isLanHost(hostIn: String): Boolean {
        val host = hostIn.trim().trim('[', ']').lowercase()
        if (host.isEmpty()) return false
        if (host == "localhost" || !host.contains('.')) return true
        // 宅内DNSで使われるサフィックス (.lan等)。公開ドメインではない
        if (listOf(".local", ".lan", ".home", ".internal", ".intranet", ".localdomain")
                .any { host.endsWith(it) }) return true
        if (host.contains(':')) {
            // IPv6: リンクローカル/ユニークローカル/ループバックのみLAN扱い
            return host == "::1" || host.startsWith("fe8") || host.startsWith("fe9") ||
                host.startsWith("fea") || host.startsWith("feb") ||
                host.startsWith("fc") || host.startsWith("fd")
        }
        val parts = host.split('.')
        if (parts.size != 4) return false
        val octets = parts.map { it.toIntOrNull() ?: return false }
        if (octets.any { it !in 0..255 }) return false
        return when (octets[0]) {
            10, 127 -> true
            172 -> octets[1] in 16..31
            192 -> octets[1] == 168
            169 -> octets[1] == 254
            100 -> octets[1] in 64..127 // CGNAT (Tailscale等)
            else -> false
        }
    }

    fun versionUrl(base: String) = "$base/api/version"
    fun servicesUrl(base: String) = "$base/api/services"
    fun streamUrl(base: String, serviceId: Long, decode: Boolean) =
        "$base/api/services/$serviceId/stream" + if (decode) "?decode=1" else ""

    /** {"current":"3.9.0","latest":"3.9.0"} 等から表示用文字列を作る */
    fun parseVersion(json: String): String? {
        val cur = stringField(json, "current") ?: return null
        val latest = stringField(json, "latest")
        return if (latest != null && latest != cur) "$cur (最新 $latest)" else cur
    }

    /**
     * /api/services の配列を解析する。
     * 各要素: {"id":..., "serviceId":..., "networkId":..., "name":"...",
     *          "channel":{"type":"GR","channel":"27"}, ...}
     */
    fun parseServices(json: String): List<MiraService> {
        val result = mutableListOf<MiraService>()
        for (obj in topLevelObjects(json)) {
            val id = longField(obj, "id") ?: continue
            val serviceId = longField(obj, "serviceId")?.toInt() ?: continue
            val networkId = longField(obj, "networkId")?.toInt() ?: 0
            val name = stringField(obj, "name") ?: ""
            val channelObj = nestedObject(obj, "channel")
            val type = channelObj?.let { stringField(it, "type") } ?: ""
            val channel = channelObj?.let { stringField(it, "channel") } ?: ""
            // "type" はchannel内の文字列と衝突するため最上位キーだけを見る
            val serviceType = topLevelLongField(obj, "type")?.toInt() ?: -1
            val remoteKey = topLevelLongField(obj, "remoteControlKeyId")?.toInt() ?: 0
            result.add(MiraService(id, serviceId, networkId, name, type, channel,
                serviceType, remoteKey))
        }
        val order = mapOf("GR" to 0, "BS" to 1, "CS" to 2, "SKY" to 3)
        // フルセグTVを前に、ワンセグ/データを後ろに。同一優先度内はリモコン番号順
        return result.sortedWith(compareBy(
            { order[it.channelType] ?: 9 }, { it.priority },
            { if (it.remoteControlKeyId in 1..12) it.remoteControlKeyId else 99 },
            { it.serviceId }, { it.id }))
    }

    /** 初期選択すべきサービスの添字 (フルセグTV優先、無ければワンセグ以外) */
    fun defaultServiceIndex(services: List<MiraService>): Int {
        if (services.isEmpty()) return -1
        val full = services.indexOfFirst { it.priority == 0 }
        if (full >= 0) return full
        val nonOneSeg = services.indexOfFirst { !it.isOneSeg && it.serviceType != 0xC0 }
        return if (nonOneSeg >= 0) nonOneSeg else 0
    }

    /** オブジェクト最上位 (深さ1) の数値フィールドだけを取る */
    internal fun topLevelLongField(obj: String, key: String): Long? {
        var depth = 0; var inStr = false; var esc = false; var i = 0
        while (i < obj.length) {
            val c = obj[i]
            if (inStr) {
                if (esc) esc = false
                else if (c == '\\') esc = true
                else if (c == '"') inStr = false
                i++; continue
            }
            when (c) {
                '"' -> {
                    if (depth == 1) {
                        // キー文字列の終端を探す
                        var j = i + 1
                        while (j < obj.length && obj[j] != '"') {
                            if (obj[j] == '\\') j++
                            j++
                        }
                        val k = obj.substring(i + 1, minOf(j, obj.length))
                        var m = j + 1
                        while (m < obj.length && obj[m].isWhitespace()) m++
                        if (k == key && m < obj.length && obj[m] == ':') {
                            m++
                            while (m < obj.length && obj[m].isWhitespace()) m++
                            var n = m
                            if (n < obj.length && obj[n] == '-') n++
                            val start = n
                            while (n < obj.length && obj[n].isDigit()) n++
                            if (n > start) return obj.substring(m, n).toLongOrNull()
                            return null
                        }
                        i = j + 1; continue
                    }
                    inStr = true; i++
                }
                '{', '[' -> { depth++; i++ }
                '}', ']' -> { depth--; i++ }
                else -> i++
            }
        }
        return null
    }

    // ---- 最小JSON走査 (文字列内の括弧/エスケープを考慮) ----

    /** 配列直下のオブジェクト文字列を列挙する */
    internal fun topLevelObjects(json: String): List<String> {
        val out = mutableListOf<String>()
        var i = 0
        while (i < json.length) {
            if (json[i] == '{') {
                val end = objectEnd(json, i)
                if (end < 0) break
                out.add(json.substring(i, end + 1))
                i = end + 1
            } else i++
        }
        return out
    }

    private fun objectEnd(s: String, start: Int): Int {
        var depth = 0; var inStr = false; var esc = false
        for (i in start until s.length) {
            val c = s[i]
            if (inStr) {
                if (esc) esc = false
                else if (c == '\\') esc = true
                else if (c == '"') inStr = false
            } else when (c) {
                '"' -> inStr = true
                '{' -> depth++
                '}' -> { depth--; if (depth == 0) return i }
            }
        }
        return -1
    }

    /** "key": の直後の値開始位置。ネスト内も含め最初の一致 (id等は先頭付近にある前提) */
    private fun valueStart(obj: String, key: String): Int {
        val pat = "\"$key\""
        var idx = obj.indexOf(pat)
        while (idx >= 0) {
            var i = idx + pat.length
            while (i < obj.length && (obj[i] == ' ' || obj[i] == '\t' || obj[i] == '\n' || obj[i] == '\r')) i++
            if (i < obj.length && obj[i] == ':') {
                i++
                while (i < obj.length && obj[i].isWhitespace()) i++
                return i
            }
            idx = obj.indexOf(pat, idx + 1)
        }
        return -1
    }

    internal fun longField(obj: String, key: String): Long? {
        val i = valueStart(obj, key)
        if (i < 0) return null
        var j = i
        if (j < obj.length && obj[j] == '-') j++
        val start = j
        while (j < obj.length && obj[j].isDigit()) j++
        if (j == start) return null
        return obj.substring(i, j).toLongOrNull()
    }

    internal fun stringField(obj: String, key: String): String? {
        val i = valueStart(obj, key)
        if (i < 0 || i >= obj.length || obj[i] != '"') return null
        val sb = StringBuilder()
        var j = i + 1
        while (j < obj.length) {
            val c = obj[j]
            when {
                c == '"' -> return sb.toString()
                c == '\\' && j + 1 < obj.length -> {
                    when (val e = obj[j + 1]) {
                        'n' -> sb.append('\n'); 't' -> sb.append('\t'); 'r' -> sb.append('\r')
                        'u' -> {
                            val hex = obj.substring(j + 2, minOf(j + 6, obj.length))
                            hex.toIntOrNull(16)?.let { sb.append(it.toChar()) }
                            j += 4
                        }
                        else -> sb.append(e)
                    }
                    j += 2
                }
                else -> { sb.append(c); j++ }
            }
        }
        return null
    }

    private fun nestedObject(obj: String, key: String): String? {
        val i = valueStart(obj, key)
        if (i < 0 || i >= obj.length || obj[i] != '{') return null
        val end = objectEnd(obj, i)
        return if (end < 0) null else obj.substring(i, end + 1)
    }
}

data class MiraProgram(
    val id: Long,
    val serviceId: Int,
    val startAt: Long,
    val duration: Long,
    val name: String,
    val description: String,
) {
    val endAt: Long get() = startAt + duration
}

fun MirakurunProgramsUrl(base: String) = "$base/api/programs"

fun parseMiraPrograms(json: String, serviceId: Int): List<MiraProgram> {
    val out = mutableListOf<MiraProgram>()
    for (obj in Mirakurun.topLevelObjects(json)) {
        val sid = Mirakurun.longField(obj, "serviceId")?.toInt() ?: continue
        if (serviceId > 0 && sid != serviceId) continue
        val startAt = Mirakurun.longField(obj, "startAt") ?: continue
        val duration = Mirakurun.longField(obj, "duration") ?: 0L
        out.add(MiraProgram(
            id = Mirakurun.longField(obj, "id") ?: 0L,
            serviceId = sid,
            startAt = startAt,
            duration = duration,
            name = Mirakurun.stringField(obj, "name") ?: "",
            description = Mirakurun.stringField(obj, "description") ?: "",
        ))
    }
    return out.sortedBy { it.startAt }
}

/** 現在番組と次番組を返す */
fun nowNextPrograms(programs: List<MiraProgram>, nowMs: Long): Pair<MiraProgram?, MiraProgram?> {
    val now = programs.lastOrNull { it.startAt <= nowMs && nowMs < it.endAt }
    val next = programs.firstOrNull { it.startAt > nowMs }
    return now to next
}
