package jp.bandsaw.pc;

import javax.swing.JOptionPane;
import javax.swing.SwingUtilities;
import java.awt.Component;
import java.awt.Desktop;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;

/** アプリの更新。GitHub の版番号を調べ、新しければブラウザでダウンロードする（入れ替えは手で行う） */
final class Updater {
    private static final String BASE = "https://github.com/deekuyuuta-blip/bandsaw/releases/download/pc/";
    /** 今の版（jpackage で作った exe が教えてくれる。開発中は 0） */
    static final String VERSION = System.getProperty("jpackage.app-version", "0");

    private Updater() {}

    /** a が b より新しいか（1.0.10 > 1.0.9） */
    static boolean newer(String a, String b) {
        String[] x = a.split("\\."), y = b.split("\\.");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            int p = i < x.length ? Integer.parseInt(x[i]) : 0, q = i < y.length ? Integer.parseInt(y[i]) : 0;
            if (p != q) return p > q;
        }
        return false;
    }

    private static String latest() throws IOException {
        HttpURLConnection h = (HttpURLConnection) URI.create(BASE + "pc-version.txt").toURL().openConnection();
        h.setConnectTimeout(10000);
        h.setReadTimeout(10000);
        try {
            if (h.getResponseCode() != 200) throw new IOException("HTTP " + h.getResponseCode());
            String v = new String(h.getInputStream().readNBytes(100), StandardCharsets.UTF_8).trim();
            if (!v.matches("\\d+(\\.\\d+)*")) throw new IOException("版番号が読めません");
            return v;
        } finally {
            h.disconnect();
        }
    }

    private static void background(Runnable r) {
        Thread t = new Thread(r, "updater");
        t.setDaemon(true);
        t.start();
    }

    /** 新しい版があるかだけ調べる。あれば画面のスレッドで知らせる */
    static void peek(Consumer<String> onNewer) {
        background(() -> {
            try {
                String v = latest();
                if (newer(v, VERSION)) SwingUtilities.invokeLater(() -> onNewer.accept(v));
            } catch (Exception ignored) { }      // インターネットにつながらないときは何もしない
        });
    }

    static void check(Component owner) {
        background(() -> {
            try {
                String v = latest();
                SwingUtilities.invokeLater(() -> ask(owner, v));
            } catch (Exception e) {
                SwingUtilities.invokeLater(() -> JOptionPane.showMessageDialog(owner,
                        "最新版を確認できません。インターネットにつながっているか確認してください。\n\n" + e, "アプリの更新", JOptionPane.WARNING_MESSAGE));
            }
        });
    }

    private static void ask(Component owner, String v) {
        if (!newer(v, VERSION)) {
            JOptionPane.showMessageDialog(owner, "最新版です（" + VERSION + "）", "アプリの更新", JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        int r = JOptionPane.showConfirmDialog(owner, "新しい版があります。\n\n今: " + VERSION + "\n新: " + v
                + "\n\nブラウザで zip（約100MB）をダウンロードします。\n終わったら、鋸を止めているときにこのアプリを終了し、\n展開した BandsawMonitor フォルダを今のフォルダと入れ替えてください。\n"
                + "（設定・帯鋸の基準・履歴はそのまま残ります）\n\nダウンロードしますか？", "アプリの更新", JOptionPane.YES_NO_OPTION);
        if (r != JOptionPane.YES_OPTION) return;
        try {
            Desktop.getDesktop().browse(URI.create(BASE + "bandsaw-pc-win64.zip"));
        } catch (Exception e) {
            JOptionPane.showInputDialog(owner, "ブラウザを開けません。次のアドレスを開いてください。", BASE + "bandsaw-pc-win64.zip");
        }
    }
}
