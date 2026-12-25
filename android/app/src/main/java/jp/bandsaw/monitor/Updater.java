package jp.bandsaw.monitor;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * アプリの更新。GitHub の最新リリースの版を調べ、新しければブラウザでダウンロードする。
 * （自分でインストールする方式は Play プロテクトに有害アプリと判定されるため使わない）
 * 版の確認は、PLC用のWi-Fi（インターネットなし）につないだままでも、モバイルデータなど
 * インターネットに出られる回線を探して使う。
 */
public final class Updater {
    private static final String BASE = "https://github.com/deekuyuuta-blip/bandsaw/releases/latest/download/";

    private Updater() {
    }

    public interface OnNewer {
        void on(String name);
    }

    /** 新しい版があるかだけ調べる（何も表示しない）。あれば UIスレッドで知らせる */
    public static void peek(Activity a, OnNewer cb) {
        new Thread(() -> {
            try {
                String[] v = new String(get(a, BASE + "version.txt", null), StandardCharsets.UTF_8).trim().split("\\s+");
                int code = Integer.parseInt(v[0]);
                int my = a.getPackageManager().getPackageInfo(a.getPackageName(), 0).versionCode;
                if (code > my) {
                    String name = v.length > 1 ? v[1] : "";
                    a.runOnUiThread(() -> {
                        if (!a.isFinishing()) cb.on(name);
                    });
                }
            } catch (Exception ignored) {
                // インターネットにつながらないときは何もしない
            }
        }).start();
    }

    /** 更新を確認し、新しい版があれば確認のうえインストールする */
    public static void check(Activity a) {
        AlertDialog wait = new AlertDialog.Builder(a, android.R.style.Theme_Material_Dialog_Alert).setTitle("アプリの更新")
                .setMessage("最新版を確認しています…").setCancelable(true).show();
        new Thread(() -> {
            try {
                String[] v = new String(get(a, BASE + "version.txt", null), StandardCharsets.UTF_8).trim().split("\\s+");
                int code = Integer.parseInt(v[0]);
                String name = v.length > 1 ? v[1] : "?";
                PackageInfo me = a.getPackageManager().getPackageInfo(a.getPackageName(), 0);
                int myCode = me.versionCode;
                a.runOnUiThread(() -> {
                    wait.dismiss();
                    if (a.isFinishing()) return;
                    if (code <= myCode) {
                        new AlertDialog.Builder(a, android.R.style.Theme_Material_Dialog_Alert).setTitle("アプリの更新")
                                .setMessage("最新版です（" + me.versionName + "）")
                                .setPositiveButton("OK", null).show();
                        return;
                    }
                    new AlertDialog.Builder(a, android.R.style.Theme_Material_Dialog_Alert).setTitle("アプリの更新")
                            .setMessage("新しい版があります。\n\n今: " + me.versionName + "\n新: " + name
                                    + "\n\nブラウザで新しい版をダウンロードします。終わったら開いてインストールしてください。"
                                    + "\nインストール中は打音の監視と PLC との通信が止まります。鋸を止めているときに行い、終わったら監視を始め直してください。"
                                    + "\n（設定・帯鋸の基準・履歴はそのまま残ります）")
                            .setPositiveButton("ダウンロード", (d, w) -> download(a))
                            .setNegativeButton("あとで", null).show();
                });
            } catch (Exception e) {
                a.runOnUiThread(() -> {
                    wait.dismiss();
                    if (!a.isFinishing()) fail(a, "最新版を確認できません", e);
                });
            }
        }).start();
    }

    /** ブラウザで最新版をダウンロードする（インストールはいつもどおり手で行う） */
    private static void download(Activity a) {
        try {
            a.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(BASE + "bandsaw.apk")));
        } catch (Exception e) {
            fail(a, "ブラウザを開けません", e);
        }
    }

    private interface Progress {
        void on(int pct);
    }

    /** インターネットに出られる回線（PLC用Wi-Fiではなく）を選ぶ */
    private static Network internet(Context c) {
        ConnectivityManager cm = (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return null;
        Network best = null;
        for (Network n : cm.getAllNetworks()) {
            NetworkCapabilities nc = cm.getNetworkCapabilities(n);
            if (nc == null || !nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue;
            if (nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) return n;
            if (best == null) best = n;
        }
        return best;
    }

    private static byte[] get(Context c, String url, Progress p) throws IOException {
        Network net = internet(c);
        for (int hop = 0; hop < 6; hop++) {
            URL u = new URL(url);
            HttpURLConnection h = (HttpURLConnection) (net != null ? net.openConnection(u) : u.openConnection());
            h.setInstanceFollowRedirects(false);
            h.setConnectTimeout(15000);
            h.setReadTimeout(30000);
            int rc = h.getResponseCode();
            if (rc >= 300 && rc < 400) {
                url = new URL(u, h.getHeaderField("Location")).toString();
                h.disconnect();
                continue;
            }
            if (rc != 200) throw new IOException("HTTP " + rc);
            int len = h.getContentLength();
            try (InputStream in = h.getInputStream()) {
                ByteArrayOutputStream bo = new ByteArrayOutputStream(Math.max(len, 1024));
                byte[] buf = new byte[65536];
                int r, last = -1;
                while ((r = in.read(buf)) > 0) {
                    bo.write(buf, 0, r);
                    if (p != null && len > 0) {
                        int pct = (int) (bo.size() * 100L / len);
                        if (pct != last) p.on(last = pct);
                    }
                }
                return bo.toByteArray();
            } finally {
                h.disconnect();
            }
        }
        throw new IOException("転送先が多すぎます");
    }

    private static void fail(Activity a, String title, Exception e) {
        new AlertDialog.Builder(a, android.R.style.Theme_Material_Dialog_Alert).setTitle(title)
                .setMessage("インターネットにつながる回線（モバイルデータなど）があるか確認してください。\n\n" + e)
                .setPositiveButton("OK", null).show();
    }
}
