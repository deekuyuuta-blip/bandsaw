package jp.bandsaw.monitor;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiNetworkSpecifier;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import java.io.IOException;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.ByteBuffer;

/**
 * PLC 側の Wi-Fi を離さないようにし、PLC との通信をその回線に結びつける。
 * インターネットのない Wi-Fi でも、モバイルデータの方へ流れないようにする。
 */
final class WifiHold implements Slmp.Binder {
    private final ConnectivityManager cm;
    private final String host, ssid, pass;
    private final SlmpClient.Listener log;
    private ConnectivityManager.NetworkCallback hold, join;
    private volatile Network joined;
    private volatile boolean closed = false;
    /** 最後にわかった電波の強さ dBm（0＝不明） */
    private volatile int rssi = 0;
    private final Handler main = new Handler(Looper.getMainLooper());

    WifiHold(Context c, String host, String ssid, String pass, SlmpClient.Listener log) {
        cm = c.getApplicationContext().getSystemService(ConnectivityManager.class);
        this.host = host; this.ssid = ssid; this.pass = pass; this.log = log;
    }

    private static NetworkRequest.Builder wifiRequest() {
        return new NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
    }

    void start() {
        try {
            hold = new ConnectivityManager.NetworkCallback() {
                @Override public void onCapabilitiesChanged(Network n, NetworkCapabilities nc) {
                    if (Build.VERSION.SDK_INT < 29 || !(nc.getTransportInfo() instanceof WifiInfo)) return;
                    int r = ((WifiInfo) nc.getTransportInfo()).getRssi();
                    if (r < 0 && r > -127) rssi = r;
                }
                @Override public void onLost(Network n) {
                    log.event("Wi-Fi が切れました（直前の電波 " + (rssi == 0 ? "不明" : rssi + "dBm") + "）。つながり次第、自動で再開します");
                    rssi = 0;
                }
            };
            cm.requestNetwork(wifiRequest().build(), hold);
        } catch (RuntimeException e) { hold = null; }
        if (!ssid.isEmpty() && Build.VERSION.SDK_INT >= 29 && plcNetwork() == null) joinSsid();
    }

    /** 指定の Wi-Fi につなぐ（Android が確認の画面を出す） */
    private void joinSsid() {
        try {
            WifiNetworkSpecifier.Builder b = new WifiNetworkSpecifier.Builder().setSsid(ssid);
            if (!pass.isEmpty()) b.setWpa2Passphrase(pass);
            join = new ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(Network n) { joined = n; log.event("Wi-Fi「" + ssid + "」に接続しました"); }
                @Override public void onLost(Network n) {
                    joined = null;
                    main.postDelayed(() -> rejoin(1), 3000);
                }
                @Override public void onUnavailable() { log.event("Wi-Fi「" + ssid + "」に接続できませんでした（近くにない・パスワード違い・許可しなかった）"); }
            };
            cm.requestNetwork(wifiRequest().setNetworkSpecifier(b.build()).build(), join, 60_000);
        } catch (RuntimeException e) {
            join = null;
            log.event("Wi-Fi「" + ssid + "」に接続できません: " + e.getMessage());
        }
    }

    /** 指定の Wi-Fi が切れたら、つなぎ直しを頼む（3回まで。確認の画面が出続けないように） */
    private void rejoin(int count) {
        if (closed || joined != null || plcNetwork() != null) return;
        if (count > 3) { log.event("Wi-Fi「" + ssid + "」に戻れません。アプリを開いて監視を始め直してください"); return; }
        drop(join);
        joinSsid();
        main.postDelayed(() -> rejoin(count + 1), 65_000);
    }

    private void drop(ConnectivityManager.NetworkCallback c) {
        if (c != null) try { cm.unregisterNetworkCallback(c); } catch (RuntimeException ignored) { }
    }

    void close() {
        closed = true;
        drop(hold);
        drop(join);
        hold = null; join = null; joined = null;
    }

    /** PLC と同じサブネットの回線（VPN は除く）。なければ null */
    private Network plcNetwork() {
        try {
            if (!host.matches("\\d+\\.\\d+\\.\\d+\\.\\d+")) return null;
            int t = ByteBuffer.wrap(InetAddress.getByName(host).getAddress()).getInt();
            for (Network n : cm.getAllNetworks()) {
                NetworkCapabilities nc = cm.getNetworkCapabilities(n);
                LinkProperties p = cm.getLinkProperties(n);
                if (p == null || nc == null || nc.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue;
                for (LinkAddress la : p.getLinkAddresses()) {
                    byte[] a = la.getAddress().getAddress();
                    int pre = la.getPrefixLength();
                    if (a.length != 4 || pre <= 0) continue;
                    int mask = pre >= 32 ? -1 : -1 << (32 - pre);
                    if ((ByteBuffer.wrap(a).getInt() & mask) == (t & mask)) return n;
                }
            }
        } catch (Exception ignored) { }
        return null;
    }

    private Network pick() {
        if (joined != null) return joined;
        Network n = plcNetwork();
        if (n != null) return n;
        try {
            for (Network w : cm.getAllNetworks()) {
                NetworkCapabilities nc = cm.getNetworkCapabilities(w);
                if (nc != null && nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return w;
            }
        } catch (RuntimeException ignored) { }
        return null;
    }

    @Override public void bind(DatagramSocket s) throws IOException {
        Network n = pick();
        if (n == null) throw new IOException("Wi-Fi につながっていません");
        n.bindSocket(s);
    }

    @Override public void bind(Socket s) throws IOException {
        Network n = pick();
        if (n == null) throw new IOException("Wi-Fi につながっていません");
        n.bindSocket(s);
    }
}
