# EDCB TSビューア APK

EDCBのTSをUDP/TCPで受けて映像表示・解析表示するAndroidアプリ。スクランブル解除はしない (解除済みTSのみ表示可)。

## バージョン履歴
- 1.4.2: ワンセグ初期選択回避 (service_type/名前判定、[ワンセグ]表示、フルセグ優先ソート)、映像デコーダエラー復旧 (再初期化→H.264/H.265 SWデコーダ→音声のみ、表示簡潔化)、駒落ち対策 (映像経路優先、統計詳細解析の間引き、PID一覧更新2秒毎、バッファ厚め、コピー削減)、UDP転送修正 (1316B分割送信、ブロードキャスト可、名前解決/接続をワーカースレッド化、Wi-Fi DNS解決、エラー表示)、.lan等の宅内サフィックスをLAN判定に追加
- 1.4.1: Mirakurun接続timeout修正。インターネットなし判定 (?付き) のWi-FiをAndroidが避けてモバイル回線へルーティングする問題へ対策し、LAN宛て通信 (Mirakurun HTTP/ストリーム、EDCB TCP接続、UDP受信・転送) をConnectivityManagerで取得したWi-Fiネットワーク経由に固定 (公開IP/ドメインは既定経路のまま)。接続timeout 8秒・読み取りtimeout分離、エラー表示に接続先URL・例外種別・経路を追加。「この端末」IPはLinkPropertiesから取得し定期更新。URL正規化は全角入力・IPv6にも対応。権限にACCESS_NETWORK_STATE追加 (Wi-Fiネットワーク特定用)
- 1.4.0: Mirakurun対応 (/api/version・/api/services・/api/services/{id}/stream?decode=1、URL保存)、EPG表示 (/api/programs、現在/次番組、取得元切替 Mirakurun/なし)、視聴予約 (ローカル保存、開始時に通知+自動選局。録画予約ではない)、UI刷新 (ダークテーマ・映像中心・EDCB/Mirakurunタブ・詳細折りたたみ)、全画面表示 (横画面・没入モード、タップで操作UI、戻るで解除)
- 1.3.1: UDP受信診断表示 (bind状態/生データグラム数/最終受信)、ビットレート負表示修正、映像待ちオーバーレイ残留修正、映像性能改善 (SW変換の表示サイズ縮小描画・固定小数点化、バッファ/キュー調整、MediaCodec SWデコーダ除外、デコード経路/フレーム落ち表示)
- 1.3.0: MPEG-2ソフトウェアデコード同梱 (HWデコーダ無し端末でも映像表示)
- 1.2.0: 映像表示 (Media3 ExoPlayer、サービス選択、サービス名ARIBデコード修正)
- 1.1.0: SendTSTCPヘッダ除去、ブロードキャスト送信元固定、TCP再待ち受け、診断表示
- 1.0.0: 初版 (UDP/TCP受信・解析表示・転送・テストTS送信)

バージョンは build-apk.sh の VERSION_NAME 1箇所で管理し、出力は
your_files/edcb-ts-viewer-v{VERSION}.apk、versionCodeは major*10000+minor*100+patch。

## できること
- 映像表示: Media3 ExoPlayer + TsExtractorで受信TSを再生 (音声含む、ON/OFF可)。
  サービス選択で対象サービスのPIDだけをプレイヤーへ渡す (PAT書き換え)。
  スクランブルTSの場合は理由を表示。MPEG-1/2映像はハードウェアデコーダが
  無い端末ではソフトウェアデコード (FFmpeg libavcodec同梱、LGPL-2.1+) へ
  自動フォールバックする (HWデコーダがある端末ではそちらを優先)。
  インタレース映像は簡易デインタレース (ライン混合) で表示
- UDP受信: ポート指定 (既定1234) で待ち受け。ブロードキャスト/ユニキャスト両対応、Wi-Fiマルチキャストロック取得。
  複数チューナーのブロードキャスト混線防止のため最初の送信元に固定 (3秒途絶で切替可)、
  データグラム数/サイズ/他送信元無視数を表示
- TCP受信: ホスト:ポートへ接続 (既定ポート22000、EDCBのplain TCP送信範囲)、または待ち受け (切断後も再待ち受け)。
  EDCB SendTSTCPの8バイトヘッダ (既定TCPポート2230等、22000-22999以外) は自動判定して除去
- 転送: 受信TSを指定先へUDP/TCP転送。テストTS (合成PAT/PMT/SDT/NULL) の送信も可能
- 表示: ビットレート、総量、TSパケット数、同期状態 (188/192ストライド自動判定)、
  同期喪失/スキップ/CCエラー/TEI/スクランブルパケット数、
  PAT/PMTからサービスとストリーム種別、SDTサービス名 (ARIB簡易デコード)、
  PID一覧と各PIDのレート (上位40)
- この端末のIPv4アドレスを画面上部に表示

## 使い方
1. スマホとEDCB PCを同じLANに置く
2. アプリで「UDP受信開始」 (ポート1234)
3. EDCB側 EpgDataCap_Bon のネットワーク設定でUDP送信先に「スマホIP:1234」を追加し、
   EpgTimerSrv側でUDP送信を許可する。ブロードキャスト宛 (255.255.255.255:1234、
   Broadcastチェック) でも受信できる
   - EDCBのUDPはヘッダなし生TS (188バイト単位)。1データグラム最大は
     UDPPacket設定×188バイトで既定128=24064バイト。Wi-FiではIPフラグメントで
     欠落しやすいので UDPPacket=7 (1316バイト) 推奨
   - 送信ポートは使用中だと最大+29までずれる (BON_NW_PORT_RANGE=30)
   - スクランブル表示が多い場合はEDCB側のスクランブル解除設定/B-CAS側の問題で、
     このアプリは解除しない。PAT/PMT/SDTは平文なのでサービス名は出る
4. TCPの場合はEDCBのTCP送信先をスマホIP:22000にしてアプリで「TCP待ち受け」、
   またはEDCB側が待ち受けている先へアプリから「TCP接続して受信」

## 権限
INTERNET / ACCESS_NETWORK_STATE (Wi-Fiネットワーク特定・LAN経路固定用) / ACCESS_WIFI_STATE / CHANGE_WIFI_MULTICAST_STATE / POST_NOTIFICATIONS (視聴予約の開始通知用) のみ。
外部通信はユーザーが指定した宛先のみ。

## ビルド
```
bash build-apk.sh
```
Gradleなし手動ビルド (redmi-mdm/tools の aapt2/d8/kotlinc を再利用)。Media3 1.4.1等のAAR/JARはlibs/に同梱。
MPEG-2 SWデコーダはFFmpeg 7.1.1を最小構成 (mpeg2video/mpeg1videoデコーダのみ、LGPL) で
NDKビルドし libmpeg2sw.so として同梱 (arm64-v8a/armeabi-v7a/x86_64)。
ビルド手順: native-build/build-ffmpeg.sh → native-build/build-native.sh (build-apk.shから自動実行)。
ライセンス文はAPK内 assets/FFmpeg-LICENSE-LGPLv2.1.txt と assets/NOTICE.txt。
成果物: `../your_files/edcb-ts-viewer.apk`、デバッグ鍵署名、apksigner verify (v2/v3) 済み。
minSdk 26 / targetSdk 34。

## 検証
- 合成TS単体テスト (`test/Test.kt`): 同期探索、PAT/PMT/SDT解析、CCエラー検出、
  スクランブルフラグ検出、ARIB半角カナ、SendTSTCPヘッダ除去 (細切れ投入)、
  UDP送信元固定 — 全合格
- EDCBソース (xtne6f/EDCB 0957752) と照合済み: UDP生TS/最大24064B、
  TCPヘッダ有無のポート条件、既定ポート UDP1234/TCP2230
- 合成TS (ffmpeg生成 H.264+AAC / MPEG-2+AAC) をPlayerFeed経由でTsExtractorに
  通し、映像/音声トラック検出とサンプル抽出を確認 (JVM上)
- 合成MPEG-2 (1440x1080i、Bフレーム有) をホストビルドした同構成libavcodecで
  パーサ→デコードし、44フレーム (EOS分除く全数)・インタレース検出・PTS単調増加を確認
- 実機未確認: SWデコード版のインストール、HWデコーダ無し端末での映像/音声再生と同期、転送

## ライセンス
本アプリ本体は GPL-3.0-only (LICENSE参照)。
同梱のFFmpeg libavcodec/libavutil (libmpeg2sw.so、MPEG-1/2デコーダのみ) は
LGPL-2.1-or-later で、ライセンス文は native-build/COPYING.LGPLv2.1、
ソースは https://ffmpeg.org/releases/ffmpeg-7.1.1.tar.xz 、
ビルド構成は native-build/build-ffmpeg.sh を参照。
Media3等の同梱AAR/JAR (libs/) は各ライブラリのライセンス (Apache-2.0等) に従う。
