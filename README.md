# 帯鋸打音モニター

帯鋸の溶接部などにき裂が入ると、き裂部がガイドやホイールを通るたびに「カチッ」と鳴ります。
この音は帯鋸1周（全長 ÷ 鋸速度）ごとに繰り返すので、スマホのマイクで拾った音を周波数分析し、
帯鋸1周の周波数とその2倍に鋭い山が続いていないかを常時監視します。

**アプリ:** https://deekuyuuta-blip.github.io/bandsaw/ （Android の Chrome で開く）

## 構成

| パス | 内容 |
|---|---|
| `index.html` | スマホ用アプリ本体（1ファイル。`build.py` で生成） |
| `src/core.js` | 判定ロジック（フィルタ・FFT・スコア・帯鋸ごとの基準） |
| `src/ui.html` | 画面 |
| `build.py` | `src/` から `index.html` を作る |
| `python/` | PC 用の監視ソフト（カメラ RTSP・マイク・録画ファイル） |

## 2026/10/27 CAM9 録画での検証

| 時間帯 | 30秒平均スコア | 判定 |
|---|---|---|
| 11:57〜12:02 午前・切削中 | 最大 5.9dB | 発報なし |
| 12:58:53〜 昼休み明け、溶接部の割れの打音 | 上昇 | 12:58:59 警報 |
| 13:08:50 | | 破断（警報から約10分） |
| 15:27 交換後 | 最大 4.9dB | 発報なし |

## 判定

- 注意: 30秒平均 ≥ 8dB かつ 周波数の安定度 ≥ 0.7
- 警報: 30秒平均 ≥ 11dB（安定度 ≥ 0.7）、または 瞬時 ≥ 14dB が1.5秒続く
- 「帯鋸を交換した」で、その帯鋸の最初の10分を基準として学習し、以後は「固定値」と「基準＋上昇幅」の大きい方で判定

このアプリは補助的な予兆検知です。非常停止やカバーなどの安全装置の代わりにはなりません。

## Android アプリ (APK)

画面を消しても監視を続けるアプリです。

**ダウンロード:** https://github.com/deekuyuuta-blip/bandsaw/releases/latest/download/bandsaw.apk

| パス | 内容 |
|---|---|
| `android/` | Android アプリのソース（Java） |
| `android/app/src/main/java/jp/bandsaw/monitor/Core.java` | 判定ロジック（Web 版 `src/core.js` と同じ処理） |
| `.github/workflows/android.yml` | `android/` を更新すると APK を自動ビルドしてリリースに置く |

`android/app/bandsaw.keystore` は上書きインストールのための署名用の鍵です（社内用）。

## PLC との連携（三菱・シンプルCPU通信）

アプリが SLMP サーバーとして待ち受け、PLC がシンプルCPU通信で状態（5語）を読みに来ます。PLC 側でポートを開けたり外部からの書込みを許可したりする必要はありません。設定とラダー例は [docs/PLC接続.md](docs/PLC接続.md)。

アプリから PLC へ読み書きしに行く方式（SLMP、バイナリ／ASCII、リモートパスワード対応）も選べます。

## PC 版（Windows）

Android 版と同じ判定・PLC 連携（シンプルCPU通信／書込み）・グラフ履歴に加え、カメラ音声（RTSP）入力と録画ファイルの検証ができます。

**ダウンロード:** https://github.com/deekuyuuta-blip/bandsaw/releases/download/pc/bandsaw-pc-win64.zip
（展開して `BandsawMonitor.exe` を起動。Java 実行環境と ffmpeg 同梱）

| パス | 内容 |
|---|---|
| `pc/src/` | PC 版のソース（Java / Swing）。判定・SLMP・履歴は `android/…/monitor/` の共通コードを使う |
| `.github/workflows/pc.yml` | Windows 版を自動ビルドして `pc` リリースに置く |
