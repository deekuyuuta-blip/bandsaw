package jp.bandsaw.monitor;

import java.io.IOException;

/**
 * SLMP でアプリから PLC へ読み書きしに行く方式（SLMPモニタと同じ向き）。Android 非依存。
 * PLC の先頭デバイス head から、
 *   head+0〜+19  状態（アプリが書く。commands=false なら +0〜+4 だけ）
 *   head+20〜+39 指令（アプリが読むだけ。commands=true のとき）
 * を 0.5 秒ごとにやり取りする。それ以外のデバイスには触らない。
 */
public final class SlmpClient implements PlcLink.Memory {
    public static final int PERIOD_MS = 500, STATUS_ONLY = 5;

    public interface Listener { void event(String msg); }

    private final Slmp slmp;
    private final String dev, pw;
    private final int head;
    private final boolean commands;
    private final Listener listener;
    private final short[] mem = new short[PlcLink.READ_POINTS + PlcLink.WRITE_POINTS];
    private final Object wake = new Object();
    private final Thread thread;
    private volatile int reads = 0;
    private volatile boolean stop = false, ok = false;
    private volatile String error = "";

    public SlmpClient(Slmp slmp, String dev, int head, String password, boolean commands, Listener l) {
        this.slmp = slmp; this.dev = dev; this.head = head; this.pw = password == null ? "" : password;
        this.commands = commands; this.listener = l;
        thread = new Thread(this::loop, "slmp-client");
        thread.setDaemon(true);
    }

    public void start() { thread.start(); }

    // ---- PlcLink.Memory（0〜39 番地）
    @Override public void setWords(int a, short[] w) { synchronized (mem) { System.arraycopy(w, 0, mem, a, w.length); } }
    @Override public short getWord(int a) { synchronized (mem) { return mem[a]; } }
    @Override public int writeCount() { return reads; }

    public boolean ok() { return ok; }

    public String status() {
        String r = dev + (("W".equals(dev)) ? Integer.toHexString(head).toUpperCase() : String.valueOf(head));
        if (ok) return "PLC と通信中: " + slmp.describe() + " " + r + "〜" + (commands ? "（指令も受ける）" : "（状態だけ書く）");
        if (error.isEmpty()) return "PLC に接続しています… " + slmp.describe();
        return "PLC と通信できません（" + error + "）" + slmp.describe();
    }

    /** 状態を「停止」にして終わる。後始末は通信スレッドが行う（待つなら join） */
    public void close() {
        stop = true;
        synchronized (wake) { wake.notifyAll(); }
    }

    public void join(long ms) {
        try { thread.join(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    private void loop() {
        boolean unlocked = false;
        while (!stop) {
            long wait = PERIOD_MS;
            long t0 = System.nanoTime();
            try {
                if (!pw.isEmpty() && !unlocked) {
                    try {
                        slmp.unlock(pw);
                    } catch (Slmp.PlcError e) {
                        if (!e.password()) throw e;
                        // 違うパスワードを送り続けない。設定を保存し直すまで止まる
                        fail("リモートパスワードが違います。設定で入れ直してください");
                        slmp.close();
                        return;
                    }
                    unlocked = true;
                }
                slmp.writeWords(dev, head, status20());
                if (commands) {
                    short[] r = slmp.readWords(dev, head + PlcLink.WRITE_OFFSET, PlcLink.WRITE_POINTS);
                    setWords(PlcLink.WRITE_OFFSET, r);
                    reads++;
                }
                if (!ok) { ok = true; error = ""; listener.event("PLC と通信できました " + slmp.describe()); }
            } catch (Slmp.PlcError e) {
                if (e.password()) unlocked = false;       // PLC の再起動などでロックされた → 次に解除し直す
                fail(e.password() && pw.isEmpty() ? "リモートパスワードがかかっています。設定で入力してください" : e.getMessage());
                wait = 3000;
            } catch (IOException | RuntimeException e) {
                fail(e.getMessage() == null ? e.toString() : e.getMessage());
                slmp.close();                             // 回線が変わっても、つなぎ直しで戻れるように
                unlocked = false;
                wait = 1000;
            }
            wait -= (System.nanoTime() - t0) / 1_000_000L;
            synchronized (wake) {
                if (!stop) try { wake.wait(Math.max(20, wait)); } catch (InterruptedException e) { stop = true; }
            }
        }
        if (ok) {
            try {
                short[] w = status20();
                w[0] = 0;                                 // 停止
                w[4] = 0;
                if (w.length > 8) w[8] = 0;
                slmp.writeWords(dev, head, w);
                if (unlocked) slmp.lock(pw);
            } catch (IOException | RuntimeException ignored) { }
        }
        ok = false;
        slmp.close();
    }

    private short[] status20() {
        short[] w = new short[commands ? PlcLink.READ_POINTS : STATUS_ONLY];
        synchronized (mem) { System.arraycopy(mem, 0, w, 0, w.length); }
        return w;
    }

    private void fail(String msg) {
        boolean first = ok || error.isEmpty();
        ok = false;
        error = msg;
        if (first) listener.event("PLC と通信できません: " + msg);
    }
}
