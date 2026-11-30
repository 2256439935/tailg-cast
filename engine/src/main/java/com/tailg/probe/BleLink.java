package com.tailg.probe;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 车机的 BLE 通道（完全对齐官方 BleConnectWrapper + WriteThread(ir) + ByteUtils(l2) + BleServiceHelper(z1)）。
 *
 * <pre>
 * service   0000e0ff-3c17-d293-8e48-14fe2e4da212（找不到换 ...213）
 * write     0000ffe1-0000-1000-8000-00805f9b34fb  writeType=1 (WRITE_TYPE_NO_RESPONSE)
 * notify    0000ffe2-0000-1000-8000-00805f9b34fb  + CCCD 2902
 * 连接顺序  connectGatt -> requestConnectionPriority(HIGH) -> discoverServices(5s超时重试)
 *           -> onServicesDiscovered(setWriteType(1) + enableNotify + writeDescriptor)
 *           -> onDescriptorWrite -> requestMtu(247, 失败按 m-m/10 递减, 3.5s超时)
 *           -> onMtuChanged -> 通道就绪(发 msg_id=13 / TUC GET / PAIR get_pairinfo / CAR_INFO)
 * TX 封包   l2.a((json + "\0").getBytes(UTF-8)) 加2字节校验和，按100字节切分，
 *           每包104字节: [0xFE, seqHi, seqLo, payload(<=100), 0xFF, 0x00...]，
 *           由 onCharacteristicWrite 回调驱动串行发送（3s超时兜底）。
 * RX 解包   纯 JSON 文本，按 '{' ... '}' 平衡括号切包。
 * </pre>
 */
public final class BleLink {

    private static final UUID SVC1 = UUID.fromString("0000e0ff-3c17-d293-8e48-14fe2e4da212");
    private static final UUID SVC2 = UUID.fromString("0000e0ff-3c17-d293-8e48-14fe2e4da213");
    private static final UUID WRITE = UUID.fromString("0000ffe1-0000-1000-8000-00805f9b34fb");
    private static final UUID NOTIFY = UUID.fromString("0000ffe2-0000-1000-8000-00805f9b34fb");
    private static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    /** 官方 R2.array.rg_hd_map_item = 247。 */
    private static final int TARGET_MTU = 247;
    /** 官方 discoverServices 重试延迟 5000ms (handler msg 15)。 */
    private static final long DISCOVER_RETRY_MS = 5000L;
    /** 官方 MTU 设置超时 3500ms (R2.color.material_dynamic_neutral40 = 3500, handler msg 6)。 */
    private static final long MTU_TIMEOUT_MS = 3500L;
    /** 官方通道就绪后 10s 无任何数据回复则断开重连 (BleConnectWrapper handler msg 7)。 */
    private static final long NO_DATA_WATCHDOG_MS = 10000L;
    /** 官方 onCharacteristicWrite 超时兜底 3000ms (ir.java:265)。 */
    private static final long WRITE_ACK_TIMEOUT_MS = 3000L;
    /** 官方单包最大载荷 100 字节，整包固定 104 字节 (ir.java:698-702)。 */
    private static final int OFFICIAL_CHUNK_PAYLOAD = 100;
    private static final int OFFICIAL_PACKET_SIZE = 104;
    /** 已发包缓存上限（用于响应车机 packet_loss_index / cur_package_index 重传）。 */
    private static final int SENT_HISTORY_CAP = 256;
    private static final int MAX_RESEND_BURST = 32;

    public static volatile boolean connected;
    private static volatile boolean connecting;
    private static volatile boolean want;
    private static volatile String targetName;
    private static volatile Context appCtx;
    private static volatile Thread scanThread;
    private static volatile BluetoothAdapter activeAdapter;
    private static volatile ScanCallback activeScanCallback;
    private static volatile BluetoothDevice target;
    private static volatile BluetoothGatt gatt;
    private static volatile BluetoothGattCharacteristic writeChar;
    private static volatile int mtu = 23;
    private static volatile boolean servicesDiscovered;
    private static volatile boolean descriptorReady;
    private static volatile boolean mtuReady;
    private static volatile boolean probed;

    private static final StringBuilder RX = new StringBuilder();
    private static final Object TX_LOCK = new Object();
    private static final Object WRITE_ACK_LOCK = new Object();
    private static volatile boolean writeInFlight;
    private static int txSeq = 0;
    private static final LinkedHashMap<Integer, byte[]> SENT_HISTORY =
            new LinkedHashMap<Integer, byte[]>(SENT_HISTORY_CAP + 1, 0.75f, false) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<Integer, byte[]> eldest) {
                    return size() > SENT_HISTORY_CAP;
                }
            };

    private static volatile Handler mainHandler;
    private static final ExecutorService BLE_WORK = Executors.newSingleThreadExecutor();
    private static Runnable pendingDiscoverRetry;
    private static Runnable pendingMtuTimeout;
    private static Runnable pendingNoDataWatchdog;

    private static Handler mainHandler() {
        Handler h = mainHandler;
        if (h == null) {
            synchronized (BleLink.class) {
                h = mainHandler;
                if (h == null) {
                    h = new Handler(Looper.getMainLooper());
                    mainHandler = h;
                }
            }
        }
        return h;
    }

    private BleLink() {
    }

    /** 持续监听并扫描 name（车机蓝牙名 = 热点名 = TL_xxx），找到就连，断线自动重扫。 */
    public static synchronized void start(final Context ctx, final String name) {
        if (ctx == null || name == null || name.length() == 0) return;
        appCtx = ctx.getApplicationContext();
        if (want && name.equals(targetName)) {
            if (connected || connecting || (scanThread != null && scanThread.isAlive())) {
                return;
            }
        } else if (targetName != null && !name.equals(targetName)) {
            stop();
            appCtx = ctx.getApplicationContext();
        }
        want = true;
        targetName = name;
        ensureScanLoop();
    }

    /** 停止 BLE 扫描并断开当前连接。 */
    public static synchronized void stop() {
        want = false;
        targetName = null;
        stopActiveScan();
        cancelTimers();
        Thread t = scanThread;
        scanThread = null;
        if (t != null) t.interrupt();
        BluetoothGatt g = gatt;
        gatt = null;
        if (g != null) {
            try {
                g.disconnect();
            } catch (Throwable ignored) {
            }
            try {
                g.close();
            } catch (Throwable ignored) {
            }
        }
        resetLinkState();
    }

    private static void resetLinkState() {
        connected = false;
        connecting = false;
        target = null;
        writeChar = null;
        servicesDiscovered = false;
        descriptorReady = false;
        mtuReady = false;
        probed = false;
        mtu = 23;
        synchronized (RX) {
            RX.setLength(0);
        }
        synchronized (TX_LOCK) {
            txSeq = 0;
            SENT_HISTORY.clear();
        }
        signalWriteComplete();
    }

    private static void cancelTimers() {
        Handler h = mainHandler;
        Runnable r1 = pendingDiscoverRetry;
        pendingDiscoverRetry = null;
        if (r1 != null && h != null) h.removeCallbacks(r1);
        Runnable r2 = pendingMtuTimeout;
        pendingMtuTimeout = null;
        if (r2 != null && h != null) h.removeCallbacks(r2);
        Runnable r3 = pendingNoDataWatchdog;
        pendingNoDataWatchdog = null;
        if (r3 != null && h != null) h.removeCallbacks(r3);
    }

    private static void cancelNoDataWatchdog() {
        Runnable r = pendingNoDataWatchdog;
        pendingNoDataWatchdog = null;
        Handler h = mainHandler;
        if (r != null && h != null) h.removeCallbacks(r);
    }

    private static void signalWriteComplete() {
        synchronized (WRITE_ACK_LOCK) {
            writeInFlight = false;
            WRITE_ACK_LOCK.notifyAll();
        }
    }

    private static synchronized void stopActiveScan() {
        BluetoothAdapter ad = activeAdapter;
        ScanCallback cb = activeScanCallback;
        activeAdapter = null;
        activeScanCallback = null;
        if (ad != null && cb != null) {
            try {
                ad.getBluetoothLeScanner().stopScan(cb);
            } catch (Throwable ignored) {
            }
        }
    }

    private static synchronized void ensureScanLoop() {
        if (!want || connected) return;
        if (scanThread != null && scanThread.isAlive()) return;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                String lastSkip = null;
                int missCount = 0;
                while (want && !connected) {
                    if (connecting) {
                        sleepStep(1000);
                        continue;
                    }
                    final Context ctx = appCtx;
                    final String name = targetName;
                    if (ctx == null || name == null || name.length() == 0) break;
                    try {
                        BluetoothManager bm = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
                        final BluetoothAdapter ad = bm == null ? null : bm.getAdapter();
                        if (ad == null) {
                            if (!"no_bt".equals(lastSkip)) {
                                LogSink.line("BLE", "本机没有蓝牙");
                                lastSkip = "no_bt";
                            }
                            return;
                        }
                        if (!ad.isEnabled()) {
                            if (!"bt_off".equals(lastSkip)) {
                                LogSink.line("BLE", "蓝牙没开，等待开启后继续监听");
                                lastSkip = "bt_off";
                            }
                            sleepStep(5000);
                            continue;
                        }
                        if (ad.getBluetoothLeScanner() == null) {
                            if (!"no_scanner".equals(lastSkip)) {
                                LogSink.line("BLE", "BLE 扫描器暂不可用，稍后重试");
                                lastSkip = "no_scanner";
                            }
                            sleepStep(5000);
                            continue;
                        }
                        lastSkip = null;
                        final ScanSettings st = new ScanSettings.Builder()
                                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build();
                        final ScanCallback cb = new ScanCallback() {
                            @Override
                            public void onScanResult(int type, ScanResult r) {
                                if (!want) return;
                                BluetoothDevice d = r.getDevice();
                                String n = null;
                                try {
                                    n = d.getName();
                                } catch (Throwable ignored) {
                                }
                                if (n != null && n.equals(name)) {
                                    if (connecting || connected || (target != null && target.equals(d))) return;
                                    connecting = true;
                                    target = d;
                                    LogSink.line("BLE", "扫到 " + n + " " + d.getAddress() + "，连接");
                                    stopActiveScan();
                                    connect(ctx, d);
                                }
                            }
                        };
                        if (missCount == 0) {
                            LogSink.line("BLE", "开始监听扫描 " + name);
                        }
                        synchronized (BleLink.class) {
                            if (!want || connected || connecting) break;
                            activeAdapter = ad;
                            activeScanCallback = cb;
                        }
                        ad.getBluetoothLeScanner().startScan(null, st, cb);
                        long deadline = System.currentTimeMillis() + 12000;
                        while (want && !connected && !connecting && System.currentTimeMillis() < deadline) {
                            sleepStep(500);
                        }
                        stopActiveScan();
                        if (want && !connected && !connecting) {
                            missCount++;
                            if (missCount == 1 || missCount % 5 == 0) {
                                LogSink.line("BLE", "未扫到 " + name + "（第 " + missCount + " 轮），继续监听");
                            }
                            long waitUntil = System.currentTimeMillis() + 4000;
                            while (want && !connected && !connecting && System.currentTimeMillis() < waitUntil) {
                                sleepStep(500);
                            }
                        } else {
                            missCount = 0;
                        }
                    } catch (Throwable t) {
                        stopActiveScan();
                        String msg = String.valueOf(t);
                        if (!msg.equals(lastSkip)) {
                            LogSink.line("BLE", "扫描失败 " + t);
                            lastSkip = msg;
                        }
                        sleepStep(5000);
                    }
                }
            }
        }, "ble-scan");
        t.setDaemon(true);
        scanThread = t;
        t.start();
    }

    private static void sleepStep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }

    private static void requestMtuWithFallback(BluetoothGatt g, int requested) {
        if (g == null || g != gatt || requested < 23) return;
        try {
            if (!g.requestMtu(requested)) {
                int next = requested - (requested / 10);
                LogSink.line("BLE", "requestMtu(" + requested + ") 返回 false，降级重试 " + next);
                if (next < requested) {
                    requestMtuWithFallback(g, next);
                }
            }
        } catch (Throwable t) {
            LogSink.line("BLE", "requestMtu(" + requested + ") 异常 " + t);
        }
    }

    private static void disconnectGatt(BluetoothGatt g, String reason) {
        LogSink.line("BLE", "主动断开: " + reason);
        cancelTimers();
        try {
            if (g != null) g.disconnect();
        } catch (Throwable ignored) {
        }
    }

    private static void onChannelReady(final BluetoothGatt g) {
        if (g != gatt || connected || !descriptorReady || !mtuReady) return;
        cancelTimers();
        connecting = false;
        connected = true;
        LogSink.line("BLE", "通道就绪 mtu=" + mtu);
        // 对齐官方 BleConnectWrapper.java:391-393 (msg 7): 10s 内无任何数据回复则断开重连
        pendingNoDataWatchdog = new Runnable() {
            @Override
            public void run() {
                if (g == gatt && connected && want) {
                    disconnectGatt(g, "10s无数据回复(看门狗)");
                }
            }
        };
        mainHandler().postDelayed(pendingNoDataWatchdog, NO_DATA_WATCHDOG_MS);
        // 官方 BleConnectWrapper.j() -> J() + i() -> H(): 查版本(msg_id=13)、TUC GET、PAIR get_pairinfo，再查 CAR_INFO
        BLE_WORK.execute(new Runnable() {
            @Override
            public void run() {
                if (!connected || gatt != g) return;
                send("{\"msg_id\":13}");
                send("{\"msg_id\":27,\"func\":\"TUC\",\"act\":\"GET\"}");
                send("{\"msg_id\":27,\"func\":\"PAIR\",\"act\":\"get_pairinfo\"}");
                send("{\"msg_id\":27,\"func\":\"CAR_INFO\",\"act\":\"get_car_info\"}");
            }
        });
    }

    private static void connect(Context ctx, BluetoothDevice d) {
        try {
            gatt = d.connectGatt(ctx, false, new BluetoothGattCallback() {
                @Override
                public void onConnectionStateChange(final BluetoothGatt g, int status, int newState) {
                    LogSink.line("BLE", "连接状态 status=" + status + " state=" + newState);
                    if (newState == 2) {
                        if (g != gatt) return;
                        servicesDiscovered = false;
                        descriptorReady = false;
                        mtuReady = false;
                        mtu = 23;
                        synchronized (TX_LOCK) {
                            txSeq = 0;
                        }
                        // 对齐官方 BleConnectWrapper.onConnectionStateChange(line 347): 先拉高连接优先级
                        try {
                            boolean prio = g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH);
                            LogSink.line("BLE", "requestConnectionPriority(HIGH)=" + prio);
                        } catch (Throwable ignored) {
                        }
                        // 对齐官方 BleConnectWrapper.onConnect(line 295-297): 先 discoverServices，5s 超时重试一次
                        try {
                            boolean ok = g.discoverServices();
                            LogSink.line("BLE", "discoverServices=" + ok);
                        } catch (Throwable e) {
                            LogSink.line("BLE", "discoverServices 失败 " + e);
                        }
                        cancelTimers();
                        pendingDiscoverRetry = new Runnable() {
                            @Override
                            public void run() {
                                if (g == gatt && !servicesDiscovered && want) {
                                    LogSink.line("BLE", "discoverServices 5s 未回调，重试");
                                    try {
                                        g.discoverServices();
                                    } catch (Throwable ignored) {
                                    }
                                }
                            }
                        };
                        mainHandler().postDelayed(pendingDiscoverRetry, DISCOVER_RETRY_MS);
                    } else if (newState == 0) {
                        cancelTimers();
                        try {
                            g.close();
                        } catch (Throwable ignored) {
                        }
                        if (gatt == g) {
                            gatt = null;
                            resetLinkState();
                        }
                        if (want) {
                            ensureScanLoop();
                        }
                    }
                }

                @Override
                public void onServicesDiscovered(BluetoothGatt g, int status) {
                    if (g != gatt) return;
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        disconnectGatt(g, "onServicesDiscovered status=" + status);
                        return;
                    }
                    if (servicesDiscovered) return;
                    servicesDiscovered = true;
                    if (pendingDiscoverRetry != null) {
                        mainHandler().removeCallbacks(pendingDiscoverRetry);
                        pendingDiscoverRetry = null;
                    }
                    BluetoothGattService svc = g.getService(SVC1);
                    if (svc == null) svc = g.getService(SVC2);
                    if (svc == null) {
                        disconnectGatt(g, "没找到 e0ff 服务");
                        return;
                    }
                    writeChar = svc.getCharacteristic(WRITE);
                    BluetoothGattCharacteristic notify = svc.getCharacteristic(NOTIFY);
                    if (writeChar == null || notify == null) {
                        disconnectGatt(g, "缺 ffe1/ffe2 特征");
                        return;
                    }
                    // 对齐官方 BleConnectWrapper.java:478: writeType = 1 (WRITE_TYPE_NO_RESPONSE)
                    writeChar.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE);
                    // 对齐官方 z1.a(gatt, service): 开启通知并写 CCCD 2902
                    if (!g.setCharacteristicNotification(notify, true)) {
                        disconnectGatt(g, "setCharacteristicNotification 失败");
                        return;
                    }
                    BluetoothGattDescriptor desc = notify.getDescriptor(CCCD);
                    if (desc == null) {
                        disconnectGatt(g, "没有 CCCD 描述符");
                        return;
                    }
                    desc.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                    if (!g.writeDescriptor(desc)) {
                        disconnectGatt(g, "writeDescriptor 返回 false");
                        return;
                    }
                    LogSink.line("BLE", "已开通知，等待 CCCD 写入完成");
                }

                @Override
                public void onDescriptorWrite(final BluetoothGatt g, BluetoothGattDescriptor d, int status) {
                    if (g != gatt || !CCCD.equals(d.getUuid())) return;
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        disconnectGatt(g, "CCCD 写入失败 status=" + status);
                        return;
                    }
                    descriptorReady = true;
                    if (mtuReady) {
                        onChannelReady(g);
                        return;
                    }
                    // 对齐官方 BleConnectWrapper.java:394-395: CCCD 完成后再请求 MTU=247，3.5s 超时保护
                    LogSink.line("BLE", "CCCD 就绪，请求 MTU=" + TARGET_MTU);
                    if (pendingMtuTimeout != null) {
                        mainHandler().removeCallbacks(pendingMtuTimeout);
                    }
                    pendingMtuTimeout = new Runnable() {
                        @Override
                        public void run() {
                            if (g == gatt && !mtuReady && want) {
                                disconnectGatt(g, "MTU 设置超时(3.5s)");
                            }
                        }
                    };
                    mainHandler().postDelayed(pendingMtuTimeout, MTU_TIMEOUT_MS);
                    requestMtuWithFallback(g, TARGET_MTU);
                }

                @Override
                public void onMtuChanged(BluetoothGatt g, int m, int status) {
                    if (g != gatt) return;
                    LogSink.line("BLE", "onMtuChanged status=" + status + " mtu=" + m);
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        int next = m - (m / 10);
                        if (next >= 23 && next < m) {
                            requestMtuWithFallback(g, next);
                        }
                        return;
                    }
                    if (pendingMtuTimeout != null) {
                        mainHandler().removeCallbacks(pendingMtuTimeout);
                        pendingMtuTimeout = null;
                    }
                    mtu = m;
                    mtuReady = true;
                    if (descriptorReady) {
                        onChannelReady(g);
                    }
                }

                @Override
                public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        LogSink.line("BLE", "onCharacteristicWrite 失败 status=" + status);
                    }
                    signalWriteComplete();
                }

                @Override
                public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
                    byte[] v = c.getValue();
                    if (v == null) return;
                    // 对齐官方 BleConnectWrapper.java:1287 (d(7)): 收到车机数据即取消 10s 无数据看门狗
                    cancelNoDataWatchdog();
                    LogSink.raw("BLE", "RX", v);
                    onBytes(v);
                }
            }, BluetoothDevice.TRANSPORT_LE);
        } catch (Throwable t) {
            connecting = false;
            target = null;
            LogSink.line("BLE", "connectGatt 失败 " + t);
        }
    }

    /** 收到的是纯 JSON 文本，可能被 MTU 切碎，按括号平衡切包。 */
    private static void onBytes(byte[] v) {
        String s = new String(v, StandardCharsets.UTF_8);
        synchronized (RX) {
            RX.append(s);
            String all = RX.toString();
            int start = all.indexOf('{');
            while (start >= 0) {
                int depth = 0;
                int end = -1;
                for (int i = start; i < all.length(); i++) {
                    char ch = all.charAt(i);
                    if (ch == '{') depth++;
                    else if (ch == '}') {
                        depth--;
                        if (depth == 0) {
                            end = i;
                            break;
                        }
                    }
                }
                if (end < 0) break;
                String js = all.substring(start, end + 1);
                logQuiet(js);
                ProbeService.onCarJson(js, "BLE");
                handleProtocolControl(js);
                if (js.contains("send_pairresult")) {
                    BLE_WORK.execute(new Runnable() {
                        @Override
                        public void run() {
                            probeOnce();
                        }
                    });
                }
                all = all.substring(end + 1);
                start = all.indexOf('{');
            }
            RX.setLength(0);
            RX.append(all.length() > 8192 ? all.substring(all.length() - 8192) : all);
        }
    }

    private static String lastLogged = "";
    private static int repeat;

    /** msg_id 10 / MOTOR_SIGNAL 一秒好几条，原样落盘日志会被刷爆。 */
    private static void logQuiet(String js) {
        String one = js.replaceAll("\\s+", "");
        if (one.equals(lastLogged)) {
            repeat++;
            if (repeat % 100 == 0) LogSink.line("BLE<<", "同上 ×" + (repeat + 1));
            return;
        }
        lastLogged = one;
        repeat = 0;
        LogSink.line("BLE<<", js);
    }

    /** 配对成功后再问一圈，看这台车机到底支持哪几条（只读，只发一次）。 */
    private static void probeOnce() {
        if (probed || !connected) return;
        probed = true;
        String[] qs = {
                "{\"msg_id\":27,\"func\":\"SIM\",\"act\":\"REQUEST\"}",
                "{\"msg_id\":27,\"func\":\"TBOX\",\"act\":\"get_sn\"}",
                "{\"msg_id\":27,\"func\":\"THEME\",\"act\":\"get_pairinfo\"}",
                "{\"msg_id\":27,\"func\":\"AUTOOFF\",\"act\":\"get_auto_off_status\"}",
                "{\"msg_id\":27,\"func\":\"ROAD_NAVI\",\"act\":\"get_status\"}",
                "{\"msg_id\":27,\"func\":\"TIRE\",\"act\":\"get_data\"}",
                "{\"msg_id\":27,\"func\":\"CAR_INFO\",\"act\":\"get_car_info\"}",
        };
        for (String q : qs) {
            if (!connected) return;
            send(q);
            sleepStep(150);
        }
        LogSink.line("BLE", "探测指令已发完，看哪些有回包");
    }

    /**
     * 对齐官方 l2.a((json + "\0").getBytes(UTF-8)) + ir.java:688-708 + vf.java:39-44。
     *
     * <ol>
     *   <li>raw = (json + "\0").getBytes(UTF_8)</li>
     *   <li>sum = (byte) Σ raw[i]; cs0 = ((sum & 0xF0) >> 4) | 0x80; cs1 = (sum & 0x0F) | 0x80</li>
     *   <li>framed = jsonBytes + [cs0, cs1, 0x00]</li>
     *   <li>按 maxPayload(官方100字节，若 MTU<107 则按 mtu-7 降级) 切分，每帧：
     *       [0xFE, seqHi, seqLo, chunk..., 0xFF, (0x00 padding to 104 if MTU>=107)]</li>
     * </ol>
     */
    static byte[][] buildTxFrames(String json, int startSeq, int currentMtu) {
        byte[] raw = (json + "\u0000").getBytes(StandardCharsets.UTF_8);
        byte sum = 0;
        for (byte b : raw) {
            sum = (byte) (sum + b);
        }
        byte cs0 = (byte) (((sum & 0xF0) >> 4) | 0x80);
        byte cs1 = (byte) ((sum & 0x0F) | 0x80);

        byte[] framed = new byte[raw.length + 2];
        System.arraycopy(raw, 0, framed, 0, raw.length);
        framed[raw.length - 1] = cs0;
        framed[raw.length] = cs1;
        framed[raw.length + 1] = 0;

        int maxWriteLen = Math.max(20, currentMtu - 3);
        int maxPayload = (maxWriteLen >= OFFICIAL_PACKET_SIZE)
                ? OFFICIAL_CHUNK_PAYLOAD
                : Math.max(16, maxWriteLen - 4);
        int count = (framed.length + maxPayload - 1) / maxPayload;
        byte[][] packets = new byte[count][];
        int seq = startSeq & 0xFFFF;
        for (int idx = 0, off = 0; idx < count; idx++, off += maxPayload) {
            int len = Math.min(maxPayload, framed.length - off);
            int pktSize = (maxWriteLen >= OFFICIAL_PACKET_SIZE) ? OFFICIAL_PACKET_SIZE : (len + 4);
            byte[] pkt = new byte[pktSize];
            pkt[0] = (byte) 0xFE;
            pkt[1] = (byte) ((seq >> 8) & 0xFF);
            pkt[2] = (byte) (seq & 0xFF);
            System.arraycopy(framed, off, pkt, 3, len);
            pkt[len + 3] = (byte) 0xFF;
            packets[idx] = pkt;
            seq = (seq + 1) & 0xFFFF;
        }
        return packets;
    }

    /** 发一条 JSON（按官方 0xFE..0xFF 104B 封包 + onCharacteristicWrite 回调驱动串行写）。 */
    public static boolean send(String json) {
        if (json == null || json.length() == 0) return false;
        BluetoothGatt g = gatt;
        BluetoothGattCharacteristic w = writeChar;
        if (g == null || w == null || !connected) return false;

        synchronized (TX_LOCK) {
            g = gatt;
            w = writeChar;
            if (g == null || w == null || !connected) return false;
            byte[][] packets = buildTxFrames(json, txSeq, mtu);
            try {
                for (byte[] part : packets) {
                    if (!connected || g != gatt || w != writeChar) return false;
                    LogSink.raw("BLE", "TX", part);
                    synchronized (WRITE_ACK_LOCK) {
                        writeInFlight = true;
                    }
                    if (!writePacketWithRetry(g, w, part)) {
                        signalWriteComplete();
                        LogSink.line("BLE>>", "写入失败 " + json);
                        return false;
                    }
                    awaitWriteComplete();
                    SENT_HISTORY.put(txSeq & 0xFFFF, part);
                    txSeq = (txSeq + 1) & 0xFFFF;
                }
                LogSink.line("BLE>>", json);
                return true;
            } catch (Throwable t) {
                signalWriteComplete();
                LogSink.line("BLE>>", "发送失败 " + t);
                return false;
            }
        }
    }

    /** 处理车机上报的 BLE 丢包/续传索引（msg_id=10, item=9 packet_loss_index / item=13 cur_package_index）。 */
    private static void handleProtocolControl(String js) {
        if (!js.contains("packet_loss_index") && !js.contains("cur_package_index")) return;
        try {
            JSONObject obj = new JSONObject(js);
            if (obj.optInt("msg_id") != 10) return;
            int item = obj.optInt("item", -1);
            final int resendSeq;
            final String reason;
            if (item == 9 && obj.has("packet_loss_index")) {
                resendSeq = obj.optInt("packet_loss_index", -1);
                reason = "packet_loss_index";
            } else if (item == 13 && obj.has("cur_package_index")) {
                resendSeq = obj.optInt("cur_package_index", -1);
                reason = "cur_package_index";
            } else {
                return;
            }
            if (resendSeq < 0) return;
            BLE_WORK.execute(new Runnable() {
                @Override
                public void run() {
                    resendFrom(resendSeq, reason);
                }
            });
        } catch (Throwable ignored) {
        }
    }

    /** 按包序收集需要重传的已发包（纯逻辑，供单测直接验证）。 */
    static List<byte[]> collectResendPackets(Map<Integer, byte[]> history, int startSeq, int currentNextSeq, int maxBurst) {
        List<byte[]> out = new ArrayList<>();
        int start = startSeq & 0xFFFF;
        int end = currentNextSeq & 0xFFFF;
        int distance = (end - start) & 0xFFFF;
        if (distance == 0 || distance > SENT_HISTORY_CAP) {
            return out;
        }
        int limit = Math.min(distance, maxBurst);
        for (int i = 0; i < limit; i++) {
            int seq = (start + i) & 0xFFFF;
            byte[] pkt = history.get(seq);
            if (pkt != null) {
                out.add(pkt);
            }
        }
        return out;
    }

    private static void resendFrom(int startSeq, String reason) {
        BluetoothGatt g = gatt;
        BluetoothGattCharacteristic w = writeChar;
        if (g == null || w == null || !connected) return;
        synchronized (TX_LOCK) {
            g = gatt;
            w = writeChar;
            if (g == null || w == null || !connected) return;
            List<byte[]> toResend = collectResendPackets(SENT_HISTORY, startSeq, txSeq, MAX_RESEND_BURST);
            if (toResend.isEmpty()) return;
            LogSink.line("BLE", "收到 " + reason + "=" + startSeq + "，重传 " + toResend.size() + " 包");
            try {
                for (byte[] pkt : toResend) {
                    if (!connected || g != gatt || w != writeChar) return;
                    LogSink.raw("BLE", "TX", pkt);
                    synchronized (WRITE_ACK_LOCK) {
                        writeInFlight = true;
                    }
                    if (!writePacketWithRetry(g, w, pkt)) {
                        signalWriteComplete();
                        LogSink.line("BLE", "重传写入失败");
                        return;
                    }
                    awaitWriteComplete();
                }
            } catch (Throwable t) {
                signalWriteComplete();
                LogSink.line("BLE", "重传异常 " + t);
            }
        }
    }

    private static boolean writePacketWithRetry(BluetoothGatt g, BluetoothGattCharacteristic w, byte[] part) {
        for (int attempt = 0; attempt < 5; attempt++) {
            if (!connected || g != gatt || w != writeChar) return false;
            if (!w.setValue(part)) {
                sleepStep(5);
                continue;
            }
            if (g.writeCharacteristic(w)) {
                return true;
            }
            sleepStep(30);
        }
        return false;
    }

    private static void awaitWriteComplete() {
        long deadline = System.currentTimeMillis() + WRITE_ACK_TIMEOUT_MS;
        synchronized (WRITE_ACK_LOCK) {
            while (writeInFlight && connected) {
                long remain = deadline - System.currentTimeMillis();
                if (remain <= 0) {
                    writeInFlight = false;
                    LogSink.line("BLE", "onCharacteristicWrite 超时 3s，继续下一包");
                    break;
                }
                try {
                    WRITE_ACK_LOCK.wait(remain);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
    }
}
