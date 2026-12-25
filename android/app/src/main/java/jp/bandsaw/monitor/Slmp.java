package jp.bandsaw.monitor;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;

/**
 * 三菱 SLMP のクライアント（アプリから PLC へ読み書きしに行く側）。SLMPモニタと同じ通信方法。
 *  ・UDP / TCP、交信データコード バイナリ / ASCII
 *  ・4E フレーム（通し番号で古い応答を見分ける）。応答がなければ 3E でも試す
 *  ・リモートパスワードの解除・ロック（1630 / 1631）
 * 扱うのはワードデバイスの一括読出し（0401）・一括書込み（1401）だけ。
 */
public final class Slmp implements AutoCloseable {
    public static final String[] DEVICES = {"D", "W", "R", "ZR"};
    private static final int[] CODES = {0xA8, 0xB4, 0xAF, 0xB0};
    private static final int TIMEOUT_MS = 1000;

    /** ソケットを使う回線（PLC 側の Wi-Fi など）に結びつける。Android 用 */
    public interface Binder {
        void bind(DatagramSocket s) throws IOException;
        void bind(Socket s) throws IOException;
    }

    /** PLC が異常終了コードを返した（通信自体はできている） */
    public static final class PlcError extends IOException {
        public final int end;
        PlcError(int end) {
            super(String.format(Locale.ROOT, "PLCが異常応答 %04X%s", end, hint(end)));
            this.end = end;
        }
        public boolean password() { return end >= 0xC200 && end <= 0xC2FF; }
    }

    private final String host;
    private final int port;
    private final boolean udp, ascii;
    private final Binder binder;
    private boolean use4e = true, everOk = false;
    private int serial = 0;
    private DatagramSocket ds;
    private Socket ts;

    public Slmp(String host, int port, boolean udp, boolean ascii, Binder binder) {
        this.host = host; this.port = port; this.udp = udp; this.ascii = ascii; this.binder = binder;
    }

    public static int deviceCode(String dev) {
        for (int i = 0; i < DEVICES.length; i++) if (DEVICES[i].equalsIgnoreCase(dev)) return CODES[i];
        throw new IllegalArgumentException("未対応のデバイス: " + dev);
    }

    private static String hint(int end) {
        if (end >= 0xC200 && end <= 0xC2FF) return "（リモートパスワードを確認）";
        switch (end) {
            case 0xC059: return "（PLCがこのコマンドに対応していない）";
            case 0xC051: case 0xC056: return "（デバイス番号が範囲外）";
            case 0xC055: return "（PLC の設定で RUN中書込みが禁止）";
            default: return end >= 0x4000 && end < 0x5000 ? "（PLC側の設定を確認）" : "";
        }
    }

    // ------------------------------------------------------------ 使う側の入口
    public synchronized void writeWords(String dev, int head, short[] w) throws IOException {
        byte[] d = new byte[2 * w.length];
        for (int i = 0; i < w.length; i++) { d[2 * i] = (byte) w[i]; d[2 * i + 1] = (byte) (w[i] >> 8); }
        request(command(0x1401, spec(dev, head), le16(w.length), d));
    }

    public synchronized short[] readWords(String dev, int head, int n) throws IOException {
        byte[] r = request(command(0x0401, spec(dev, head), le16(n)));
        if (r.length < 2 * n) throw new IOException("応答のデータが足りません");
        short[] w = new short[n];
        for (int i = 0; i < n; i++) w[i] = (short) u16(r, 2 * i);
        return w;
    }

    public synchronized void unlock(String pw) throws IOException { password(0x1630, pw); }

    public synchronized void lock(String pw) throws IOException { password(0x1631, pw); }

    private void password(int cmd, String pw) throws IOException {
        byte[] b = pw.getBytes(StandardCharsets.US_ASCII);
        request(command(cmd, le16(b.length), b));
    }

    @Override
    public synchronized void close() {
        if (ds != null) ds.close();
        ds = null;
        try { if (ts != null) ts.close(); } catch (IOException ignored) { }
        ts = null;
    }

    public boolean isOpen() { return ds != null || ts != null; }

    public String describe() {
        return host + ":" + port + "（" + (udp ? "UDP" : "TCP") + "・" + (ascii ? "ASCII" : "バイナリ") + "）";
    }

    // ------------------------------------------------------------ 要求の組み立て（監視タイマ〜データ）
    private static byte[] le16(int v) { return new byte[]{(byte) v, (byte) (v >> 8)}; }

    private static int u16(byte[] b, int i) { return (b[i] & 0xFF) | ((b[i + 1] & 0xFF) << 8); }

    private static byte[] spec(String dev, int head) {
        return new byte[]{(byte) head, (byte) (head >> 8), (byte) (head >> 16), (byte) deviceCode(dev)};
    }

    private static byte[] command(int cmd, byte[]... parts) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        put(b, le16(4));                    // 監視タイマ 4 × 250ms = 1秒
        put(b, le16(cmd));
        put(b, le16(0));                    // サブコマンド 0000（ワード単位）
        for (byte[] p : parts) put(b, p);
        return b.toByteArray();
    }

    private static void put(ByteArrayOutputStream o, byte[] b) { o.write(b, 0, b.length); }

    private byte[] frame(byte[] cmd, int ser) {
        if (ascii) return asciiFrame(cmd, ser);
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        if (use4e) { put(b, new byte[]{0x54, 0}); put(b, le16(ser)); put(b, le16(0)); }
        else put(b, new byte[]{0x50, 0});
        put(b, new byte[]{0, (byte) 0xFF, (byte) 0xFF, 3, 0});   // ネットワーク, PC, ユニットI/O 03FF, 局番
        put(b, le16(cmd.length));
        put(b, cmd);
        return b.toByteArray();
    }

    /** バイナリで組んだ要求を、同じ内容の ASCII の要求に直す */
    private byte[] asciiFrame(byte[] cmd, int ser) {
        int c = u16(cmd, 2);
        StringBuilder s = new StringBuilder(hex4(u16(cmd, 0)) + hex4(c) + hex4(u16(cmd, 4)));
        if (c == 0x1630 || c == 0x1631) {
            int n = u16(cmd, 6);
            s.append(hex4(n)).append(new String(cmd, 8, n, StandardCharsets.US_ASCII));
        } else {
            int no = u16(cmd, 6) | ((cmd[8] & 0xFF) << 16), n = u16(cmd, 10);
            switch (cmd[9] & 0xFF) {
                case 0xA8: s.append(String.format(Locale.ROOT, "D*%06d", no)); break;
                case 0xAF: s.append(String.format(Locale.ROOT, "R*%06d", no)); break;
                case 0xB4: s.append(String.format(Locale.ROOT, "W*%06X", no)); break;
                default: throw new IllegalArgumentException("ASCII では ZR は使えません（D / W / R を使ってください）");
            }
            s.append(hex4(n));
            if (c == 0x1401) for (int i = 0; i < n; i++) s.append(hex4(u16(cmd, 12 + 2 * i)));
        }
        String h = use4e ? "5400" + hex4(ser) + "0000" : "5000";
        return (h + "00FF03FF00" + hex4(s.length()) + s).getBytes(StandardCharsets.US_ASCII);
    }

    private static String hex4(int v) { return String.format(Locale.ROOT, "%04X", v & 0xFFFF); }

    // ------------------------------------------------------------ 送受信
    private byte[] request(byte[] cmd) throws IOException {
        IOException last = null;
        for (int i = 0; i < 3; i++) {
            serial = (serial + 1) & 0xFFFF;
            try {
                byte[] r = udp ? exchangeUdp(frame(cmd, serial), serial) : exchangeTcp(frame(cmd, serial), serial);
                everOk = true;
                int end = u16(r, 0);
                if (end != 0) throw new PlcError(end);
                return Arrays.copyOfRange(r, 2, r.length);
            } catch (PlcError e) {
                throw e;
            } catch (IOException e) {
                last = e;
                if (!udp) break;            // TCP はつなぎ直しから（リモートパスワードの解除もやり直す）
            }
        }
        if (!everOk) use4e = !use4e;        // 一度もつながっていなければ、次はもう一方のフレームで試す
        throw last;
    }

    private byte[] exchangeUdp(byte[] f, int ser) throws IOException {
        if (ds == null) {
            DatagramSocket s = new DatagramSocket();
            try {
                if (binder != null) binder.bind(s);
                s.connect(new InetSocketAddress(InetAddress.getByName(host), port));
            } catch (IOException e) { s.close(); throw e; }
            ds = s;
        }
        byte[] buf = new byte[2048];
        ds.setSoTimeout(1);                 // 遅れて届いた古い応答を捨てる
        try { for (int i = 0; i < 20; i++) ds.receive(new DatagramPacket(buf, buf.length)); } catch (SocketTimeoutException ignored) { }
        ds.send(new DatagramPacket(f, f.length));
        long until = System.nanoTime() + TIMEOUT_MS * 1_000_000L;
        while (true) {
            int left = (int) ((until - System.nanoTime()) / 1_000_000L);
            if (left <= 0) throw new IOException("応答なし");
            ds.setSoTimeout(left);
            DatagramPacket p = new DatagramPacket(buf, buf.length);
            try { ds.receive(p); } catch (SocketTimeoutException e) { throw new IOException("応答なし"); }
            byte[] r = parse(buf, p.getLength(), ser);
            if (r != null) return r;
        }
    }

    private byte[] exchangeTcp(byte[] f, int ser) throws IOException {
        if (ts == null) {
            Socket s = new Socket();
            try {
                if (binder != null) binder.bind(s);
                s.connect(new InetSocketAddress(InetAddress.getByName(host), port), 2000);
                s.setSoTimeout(2000);
                s.setTcpNoDelay(true);
            } catch (IOException e) { s.close(); throw e; }
            ts = s;
        }
        OutputStream o = ts.getOutputStream();
        o.write(f);
        o.flush();
        InputStream in = ts.getInputStream();
        int hl = headLen();
        for (int i = 0; i < 5; i++) {
            byte[] h = readFully(in, hl);
            int len;
            try { len = ascii ? Integer.parseInt(new String(h, hl - 4, 4, StandardCharsets.US_ASCII), 16) : u16(h, hl - 2); }
            catch (NumberFormatException e) { throw new IOException("想定外の応答（交信データコードを確認）"); }
            byte[] a = Arrays.copyOf(h, hl + len);
            System.arraycopy(readFully(in, len), 0, a, hl, len);
            byte[] r = parse(a, a.length, ser);
            if (r != null) return r;
        }
        throw new IOException("想定外の応答");
    }

    /** 応答のデータ長の欄までの長さ（ASCII は文字数） */
    private int headLen() { return (use4e ? 13 : 9) * (ascii ? 2 : 1); }

    /** 応答から「終了コード（2バイト）＋データ」を取り出す。違う応答なら null */
    private byte[] parse(byte[] a, int n, int ser) {
        int hl = headLen();
        try {
            if (n < hl + (ascii ? 4 : 2)) return null;
            if (!ascii) {
                if ((a[0] & 0xFF) != (use4e ? 0xD4 : 0xD0) || a[1] != 0) return null;
                if (use4e && u16(a, 2) != ser) return null;
                int len = u16(a, hl - 2);
                return len < 2 || hl + len > n ? null : Arrays.copyOfRange(a, hl, hl + len);
            }
            String t = new String(a, 0, n, StandardCharsets.US_ASCII);
            if (!t.startsWith(use4e ? "D400" : "D000")) return null;
            if (use4e && Integer.parseInt(t.substring(4, 8), 16) != ser) return null;
            int len = Integer.parseInt(t.substring(hl - 4, hl), 16);
            if (len < 4 || hl + len > n) return null;
            int end = Integer.parseInt(t.substring(hl, hl + 4), 16);
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            put(b, le16(end));
            if (end == 0) for (int i = hl + 4; i + 4 <= hl + len; i += 4) put(b, le16(Integer.parseInt(t.substring(i, i + 4), 16)));
            return b.toByteArray();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static byte[] readFully(InputStream in, int n) throws IOException {
        byte[] b = new byte[n];
        for (int got = 0; got < n; ) {
            int r = in.read(b, got, n - got);
            if (r < 0) throw new EOFException("PLCが接続を閉じました");
            got += r;
        }
        return b;
    }
}
