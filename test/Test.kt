package com.toromame.edcbtsviewer

fun check(cond: Boolean, msg: String) {
    println((if (cond) "OK  " else "FAIL") + " " + msg)
    if (!cond) kotlin.system.exitProcess(1)
}

fun main() {
    val a = TsAnalyzer()
    val packets = TestTs.generate()
    // ゴミを前置して同期探索も確認、分割投入でTCP的な部分受信も確認
    val all = byteArrayOf(0x00, 0x11, 0x22) + packets.fold(ByteArray(0)) { acc, p -> acc + p }
    var i = 0
    while (i < all.size) {
        val n = minOf(1000, all.size - i)
        a.feed(all, i, n)
        i += n
    }
    check(a.synced, "同期OK stride=${a.stride}")
    check(a.tsPackets == packets.size.toLong(), "パケット数 ${a.tsPackets} == ${packets.size}")
    check(a.ccErrors == 0L, "CCエラー0 (${a.ccErrors})")
    check(a.scrambledPackets == 0L, "スクランブル0")
    val svc = a.services[0x0400]
    check(svc != null, "PATからサービス検出")
    check(svc!!.pmtPid == 0x0100, "PMT PID 0x0100 (${svc.pmtPid})")
    check(svc.streams.size == 2, "PMTストリーム2本 (${svc.streams.size})")
    check(svc.streams[0].typeName.contains("H.264"), "映像種別 ${svc.streams[0].typeName}")
    check(svc.streams[1].typeName.contains("AAC"), "音声種別 ${svc.streams[1].typeName}")
    check(svc.name == "TestService", "SDTサービス名 ${svc.name}")
    check(svc.provider == "TEST", "SDT事業者名 ${svc.provider}")
    check((a.pidStats[0x1FFF]?.packets ?: 0) == 80L, "NULL PID 80 (${a.pidStats[0x1FFF]?.packets})")

    // CCエラー検出: 同じCCを飛ばす
    val b = TsAnalyzer()
    val p0 = packets[0].copyOf(); val p1 = packets[0].copyOf()
    p1[3] = (0x10 or 5).toByte() // cc 0 -> 5 に飛ばす
    b.feed(p0 + p1, 0, 376)
    // 同期には3パケット必要なのでもう1つ
    val c = TsAnalyzer()
    c.feed(p0 + p1 + packets[0], 0, 564)
    check(c.ccErrors >= 1, "CCエラー検出 (${c.ccErrors})")

    // スクランブルフラグ検出
    val d = TsAnalyzer()
    val sp = packets[0].copyOf(); sp[3] = (0x80 or 0x10).toByte()
    d.feed(sp + sp + sp, 0, 564)
    check(d.scrambledPackets == 3L, "スクランブル検出 (${d.scrambledPackets})")

    // ARIB簡易デコード: 半角カナ + ASCII
    val kana = TsAnalyzer.decodeArib(byteArrayOf(0xB6.toByte(), 0xB7.toByte()))
    check(kana == "ｶｷ", "半角カナ $kana")
    // SendTSTCP TCPヘッダ除去: ヘッダ付きを細切れ投入
    fun le32(v: Long) = byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())
    val payload1 = packets.subList(0, 7).fold(ByteArray(0)) { acc, p -> acc + p }
    val payload2 = packets.subList(7, 10).fold(ByteArray(0)) { acc, p -> acc + p }
    val framed = le32(0x01000000) + le32(payload1.size.toLong()) + payload1 +
        le32(0x01000001) + le32(payload2.size.toLong()) + payload2
    val stripper = SendTsTcpHeaderStripper()
    var stripped = ByteArray(0)
    var j = 0
    while (j < framed.size) {
        val n = minOf(100, framed.size - j)
        stripped += stripper.feed(framed, j, n)
        j += n
    }
    check(stripper.headerDetected, "TCPヘッダ検出")
    check(stripper.headersStripped == 2L, "ヘッダ除去2件 (${stripper.headersStripped})")
    check(stripped.contentEquals(payload1 + payload2), "ヘッダ除去後のペイロード一致 (${stripped.size})")
    val e = TsAnalyzer(); e.feed(stripped, 0, stripped.size)
    check(e.tsPackets == 10L && e.syncLosses == 0L, "除去後TS解析 10pkt 同期喪失0 (${e.tsPackets}/${e.syncLosses})")

    // ヘッダなし生TSはそのまま通る
    val plain = SendTsTcpHeaderStripper()
    val plainOut = plain.feed(payload1, 0, payload1.size)
    check(!plain.headerDetected && plainOut.contentEquals(payload1), "生TS素通し")

    // UDP送信元固定: 別送信元は無視、タイムアウト後は切替
    val lock = UdpSourceLock(3000)
    check(lock.accept("192.168.1.10:5000", 0), "送信元A受付")
    check(lock.accept("192.168.1.10:5000", 100), "送信元A継続")
    check(!lock.accept("192.168.1.11:5000", 200), "送信元B無視")
    check(lock.ignoredPackets == 1L, "無視数1")
    check(lock.accept("192.168.1.11:5000", 4000), "タイムアウト後Bへ切替")
    // ARIB: 初期状態は漢字集合 (ESCなしの漢字2バイト列)
    // 「総合」= JIS 0x417D 0x3947
    val kanjiName = TsAnalyzer.decodeArib(byteArrayOf(0x41, 0x6D, 0x39, 0x67))
    check(kanjiName == "総合", "ARIB漢字初期状態 $kanjiName")
    // ESC ( B で英数へ切替
    val mixed = TsAnalyzer.decodeArib(byteArrayOf(0x1B, 0x28, 0x42) +
        "BS11".toByteArray(Charsets.US_ASCII) + byteArrayOf(0x1B, 0x24, 0x42, 0x41, 0x6D))
    check(mixed == "BS11総", "ARIB英数+漢字切替 $mixed")
    // SOでG1(英数)へ、SIでG0(漢字)へ戻る
    val shift = TsAnalyzer.decodeArib(byteArrayOf(0x0E) + "AB".toByteArray(Charsets.US_ASCII) +
        byteArrayOf(0x0F, 0x41, 0x6D))
    check(shift == "AB総", "ARIB SI/SO $shift")

    // PlayerFeed: NULL除去と整列
    val feed = PlayerFeed()
    val tsBytes = packets.fold(ByteArray(0)) { acc, pk -> acc + pk }
    feed.offer(tsBytes, 0, tsBytes.size)
    var fed = ByteArray(0)
    while (true) { val c = feed.take(10) ?: break; fed += c }
    check(fed.size == tsBytes.size - 80 * 188, "PlayerFeed NULL除去 ${fed.size}")
    val fa = TsAnalyzer(); fa.feed(fed, 0, fed.size)
    check(fa.services[0x0400]?.streams?.size == 2, "PlayerFeed通過後もPAT/PMT解析可")

    // PlayerFeed: サービス選択フィルタ (対象外PIDを落としPATを書き換える)
    val feed2 = PlayerFeed()
    feed2.selectedServiceId = 0x0400
    feed2.selectedPmtPid = 0x0100
    feed2.allowedPids = setOf(0x0000, 0x0100, 0x0011, 0x0111, 0x0112)
    // 対象外PID 0x0200 のパケットを混ぜる
    val alien = packets[0].copyOf()
    alien[1] = (0x40 or 0x02).toByte(); alien[2] = 0x00
    val mixed2 = alien + tsBytes
    // 分割投入でも整列すること
    feed2.offer(mixed2, 0, 100)
    feed2.offer(mixed2, 100, mixed2.size - 100)
    var fed2 = ByteArray(0)
    while (true) { val c = feed2.take(10) ?: break; fed2 += c }
    val fb = TsAnalyzer(); fb.feed(fed2, 0, fed2.size)
    check(fb.pidStats[0x0200] == null, "PlayerFeed対象外PID除去")
    check(fb.services[0x0400]?.pmtPid == 0x0100, "PlayerFeed書き換えPAT解析可")
    check(fb.ccErrors == 0L, "PlayerFeed CCエラー0 (${fb.ccErrors})")


    // Mirakurun API解析
    check(Mirakurun.normalizeBaseUrl("192.168.1.10") == "http://192.168.1.10:40772", "Mirakurun URL正規化")
    check(Mirakurun.normalizeBaseUrl("192.168.1.10:40772") == "http://192.168.1.10:40772", "Mirakurun URL スキームなしIP:ポート (実入力形式)")
    check(Mirakurun.normalizeBaseUrl(" 192.168.1.10:40772/ ") == "http://192.168.1.10:40772", "Mirakurun URL 空白/末尾スラッシュ")
    check(Mirakurun.normalizeBaseUrl("１９２．１６８．１．１０：４０７７２") == "http://192.168.1.10:40772", "Mirakurun URL 全角入力")
    check(Mirakurun.normalizeBaseUrl("[fe80::1]:40772") == "http://[fe80::1]:40772", "Mirakurun URL IPv6")
    check(Mirakurun.normalizeBaseUrl("192.168.1.10:99999") == null, "Mirakurun URL ポート範囲外")
    // LAN判定 (Wi-Fi経路固定の対象)
    check(Mirakurun.isLanHost("192.168.1.10"), "LAN判定 192.168")
    check(Mirakurun.isLanHost("10.0.0.5") && Mirakurun.isLanHost("172.16.0.1") && Mirakurun.isLanHost("172.31.255.1"), "LAN判定 プライベート")
    check(!Mirakurun.isLanHost("172.32.0.1") && !Mirakurun.isLanHost("8.8.8.8"), "LAN判定 公開IPは対象外")
    check(Mirakurun.isLanHost("raspberrypi.local") && Mirakurun.isLanHost("pi"), "LAN判定 .local/単名")
    check(!Mirakurun.isLanHost("example.com"), "LAN判定 公開ドメインは対象外")
    check(Mirakurun.isLanHost("100.64.0.1") && !Mirakurun.isLanHost("100.128.0.1"), "LAN判定 CGNAT範囲")
    check(Mirakurun.normalizeBaseUrl("http://pi.local:40772/api/") == "http://pi.local:40772", "Mirakurun URLパス除去")
    check(Mirakurun.normalizeBaseUrl("") == null, "Mirakurun URL空")
    check(Mirakurun.parseVersion("""{"current":"3.9.0","latest":"3.9.1"}""") == "3.9.0 (最新 3.9.1)", "Mirakurun version解析")
    val svcJson = """[{"id":3273602080,"serviceId":2080,"networkId":32736,"name":"関西テレビ１","channel":{"type":"GR","channel":"17"}},
      {"id":400065,"serviceId":101,"networkId":4,"name":"NHK BS","channel":{"type":"BS","channel":"BS15_0"}}]"""
    val svcs = Mirakurun.parseServices(svcJson)
    check(svcs.size == 2 && svcs[0].channelType == "GR" && svcs[0].name == "関西テレビ１", "Mirakurun services解析 ${svcs.map { it.label }}")
    check(Mirakurun.streamUrl("http://h:40772", 123, true) == "http://h:40772/api/services/123/stream?decode=1", "Mirakurun stream URL")
    val progJson = """[{"id":1,"serviceId":2080,"startAt":1000,"duration":3600000,"name":"番組A","description":"概要A"},
      {"id":2,"serviceId":2080,"startAt":3601000,"duration":1800000,"name":"番組B"},
      {"id":3,"serviceId":999,"startAt":1000,"duration":1000,"name":"他局"}]"""
    val progs = parseMiraPrograms(progJson, 2080)
    check(progs.size == 2 && progs[0].name == "番組A", "EPG programs解析")
    val (nowP, nextP) = nowNextPrograms(progs, 2000)
    check(nowP?.name == "番組A" && nextP?.name == "番組B", "EPG 現在/次")

    // ワンセグ回避: type 0xC0/携帯名は後ろへ、初期選択はフルセグ
    val svcJson2 = """[
      {"id":1,"serviceId":43392,"networkId":32724,"name":"NHK携帯G・神戸","type":192,"remoteControlKeyId":1,"channel":{"type":"GR","channel":"26"}},
      {"id":2,"serviceId":1024,"networkId":32724,"name":"NHK総合・神戸","type":1,"remoteControlKeyId":1,"channel":{"type":"GR","channel":"26"}},
      {"id":3,"serviceId":1032,"networkId":32724,"name":"NHK Eテレ神戸","type":1,"remoteControlKeyId":2,"channel":{"type":"GR","channel":"13"}},
      {"id":4,"serviceId":9999,"networkId":32724,"name":"データ放送","type":192,"channel":{"type":"GR","channel":"26"}}
    ]"""
    val svcs2 = Mirakurun.parseServices(svcJson2)
    check(svcs2[0].name == "NHK総合・神戸" && svcs2[0].serviceType == 1,
        "ワンセグ回避ソート先頭フルセグ ${svcs2.map { it.label }}")
    check(svcs2.last().isOneSeg, "ワンセグ判定 ${svcs2.last().label}")
    check(svcs2.last().label.contains("[ワンセグ]"), "ワンセグラベル ${svcs2.last().label}")
    check(Mirakurun.defaultServiceIndex(svcs2) == 0, "初期選択フルセグ")
    check(svcs2.first { it.name == "データ放送" }.isDataLike, "データ判定")
    // channel内type文字列と最上位type数値の取り違えがないこと
    check(svcs2.all { it.channelType == "GR" }, "channel type解析")
    check(Mirakurun.isLanHost("example.lan"), "LAN判定 .lan")
    check(Mirakurun.isLanHost("server.home") && !Mirakurun.isLanHost("example.co.jp"), "LAN判定 .home/公開")

    // UDP転送分割: 64KB級チャンクが1316Bデータグラムへ、端数持ち越し
    val fwd = UdpForwardBuffer()
    val big = ByteArray(188 * 100) { 0xFF.toByte() }
    for (i in 0 until 100) { big[i * 188] = 0x47 }
    var dgs = fwd.offer(big, 0, big.size)
    check(dgs.all { it.size == 1316 }, "UDP分割1316B ${dgs.map { it.size }}")
    check(dgs.size == 14, "UDP分割数14 (${dgs.size})") // 98パケット分、2パケット持ち越し
    dgs = fwd.offer(big, 0, 188 * 5)
    check(dgs.size == 1 && dgs[0].size == 1316, "UDP持ち越し結合 (${dgs.size})")
    val flushed = fwd.flush()
    check(flushed != null && flushed.size == 0 || flushed == null || flushed.size % 188 == 0,
        "UDP flush 188倍数 ${flushed?.size}")
    // 非整列入力 (先頭ゴミ) でも同期して分割
    val fwd2 = UdpForwardBuffer()
    val garbage = byteArrayOf(1, 2, 3) + big
    val dgs2 = fwd2.offer(garbage, 0, garbage.size)
    check(dgs2.isNotEmpty() && dgs2[0][0] == 0x47.toByte(), "UDP非整列同期")
    // 小さい入力は持ち越し、flushで188倍数だけ出る
    val fwd3 = UdpForwardBuffer()
    check(fwd3.offer(big, 0, 188 * 3).isEmpty(), "UDP小入力持ち越し")
    check(fwd3.flush()?.size == 188 * 3, "UDP flush 3パケット")

    // 統計間引き中もパケット数は数える
    val thin = TsAnalyzer()
    thin.detailSections = false
    thin.feed(tsBytes, 0, tsBytes.size)
    check(thin.tsPackets == packets.size.toLong(), "間引き中も計数 ${thin.tsPackets}")
    check(thin.services[0x0400]?.streams?.size == 2, "構成取得前は間引かない")

    println("ALL TESTS PASSED")
}
