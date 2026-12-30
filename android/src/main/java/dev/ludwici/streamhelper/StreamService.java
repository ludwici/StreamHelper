package dev.ludwici.streamhelper;

import android.app.*;
import android.content.Intent;
import android.net.*;
import android.net.wifi.WifiManager;
import android.os.*;

import java.io.*;
import java.net.*;
import java.security.MessageDigest;
import java.security.cert.*;
import java.util.Locale;
import java.util.LinkedHashSet;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;
import javax.net.ssl.*;

public class StreamService extends Service {
    static volatile boolean running;
    static volatile int mode = VideoPreferences.DEFAULT_MODE;
    static volatile int available = CameraModes.ALL;
    static volatile int revision;
    static volatile boolean applying;
    static final String TRUST_PREFS = "trusted_pc";
    static final String TRUST_KEY = "pair";
    private CameraModes modes;
    private int activeMode = -1;
    private int starting = -1;
    private int sensorRotation = 90;
    private int rejected = -1;
    static volatile String status = "Камера выключена";
    private static final class Packet {
        final byte[] frame;
        final int[] control;
        Packet(byte[] frame, int[] control) {
            this.frame = frame;
            this.control = control;
        }
    }
    private final BlockingQueue<Packet> packets = new ArrayBlockingQueue<>(3);
    private final HandlerThread thread = new HandlerThread("Camera");
    private Handler handler;
    private CameraStream capture;
    private PowerManager.WakeLock cpu;
    private WifiManager.WifiLock wifi;
    private volatile Socket socket;
    private volatile boolean closed;
    private volatile boolean connected;
    private volatile int pending;
    private Thread writer;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        thread.start();
        handler = new Handler(thread.getLooper());
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || "stop".equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        int desired = VideoPreferences.validMode(intent.getIntExtra("mode", VideoPreferences.load(this)));
        if ("apply".equals(intent.getAction()) || running) {
            if (running) {
                change(desired);
            } else {
                stopSelf();
            }
            return START_NOT_STICKY;
        }
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel("video", "Камера", NotificationManager.IMPORTANCE_LOW));
        int options = PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT;
        PendingIntent stop = PendingIntent.getService(this, 1, new Intent(this, StreamService.class).setAction("stop"), options);
        PendingIntent open = PendingIntent.getActivity(this, 2, new Intent(this, MainActivity.class), options);
        startForeground(7, new Notification.Builder(this, "video").setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentTitle("StreamHelper").setContentText("Камера по Wi-Fi").setContentIntent(open)
                .setOngoing(true).addAction(new Notification.Action.Builder(null, "Остановить", stop).build()).build());
        running = true;
        mode = pending = desired;
        applying = true;
        status = "Подключение…";
        cpu = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "StreamHelper:camera");
        wifi = getApplicationContext().getSystemService(WifiManager.class).createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "StreamHelper:video");
        cpu.acquire();
        wifi.acquire();
        new Thread(() -> {
            try {
                connect(new Pairing(intent.getStringExtra("pair")));
            } catch (Exception e) {
                fail(e);
            }
        }, "Receiver").start();
        return START_NOT_STICKY;
    }

    private Network localWifi(InetAddress ip) throws IOException {
        ConnectivityManager manager = getSystemService(ConnectivityManager.class);
        for (Network net : manager.getAllNetworks()) {
            NetworkCapabilities caps = manager.getNetworkCapabilities(net);
            LinkProperties props = manager.getLinkProperties(net);
            if (caps == null || props == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) {
                continue;
            }
            for (RouteInfo route : props.getRoutes()) {
                if (!route.hasGateway() && !route.isDefaultRoute() && route.matches(ip)) {
                    return net;
                }
            }
        }
        throw new IOException("ПК должен быть в той же сети Wi-Fi");
    }

    private static SSLSocket secure(Socket raw, String host, String token) throws Exception {
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, new TrustManager[]{new X509TrustManager() {
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }

            public void checkClientTrusted(X509Certificate[] chain, String auth) throws CertificateException {
                throw new CertificateException();
            }

            public void checkServerTrusted(X509Certificate[] chain, String auth) throws CertificateException {
                try {
                    byte[] hash = MessageDigest.getInstance("SHA-256").digest(chain[0].getEncoded());
                    StringBuilder fingerprint = new StringBuilder();
                    for (int i = 0; i < hash.length; i++) {
                        fingerprint.append(String.format(Locale.ROOT, "%02X", hash[i]));
                    }
                    if (!token.equals(fingerprint.toString())) {
                        throw new CertificateException("Сертификат ПК изменился. Отсканируй QR-код заново");
                    }
                } catch (java.security.NoSuchAlgorithmException e) {
                    throw new CertificateException(e);
                }
            }
        }}, null);
        SSLSocket tls = (SSLSocket) context.getSocketFactory().createSocket(raw, host, 48721, true);
        tls.startHandshake();
        return tls;
    }

    private LinkedHashSet<String> addresses(Pairing pairing) {
        LinkedHashSet<String> hosts = new LinkedHashSet<>();
        if (pairing.remembered && !closed) {
            status = "Поиск сохранённого ПК…";
            ConnectivityManager manager = getSystemService(ConnectivityManager.class);
            byte[] request = ("SH4?" + pairing.fingerprint).getBytes(StandardCharsets.US_ASCII);
            String expected = "SH4!" + pairing.fingerprint;
            for (Network network : manager.getAllNetworks()) {
                NetworkCapabilities caps = manager.getNetworkCapabilities(network);
                LinkProperties props = manager.getLinkProperties(network);
                if (caps == null || props == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                        || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) {
                    continue;
                }
                try (DatagramSocket discovery = new DatagramSocket(null)) {
                    discovery.setBroadcast(true);
                    discovery.bind(new InetSocketAddress(0));
                    network.bindSocket(discovery);
                    discovery.setSoTimeout(350);
                    for (LinkAddress address : props.getLinkAddresses()) {
                        byte[] ip = address.getAddress().getAddress();
                        int prefix = address.getPrefixLength();
                        if (ip.length != 4 || prefix < 1 || prefix > 30) {
                            continue;
                        }
                        int value = java.nio.ByteBuffer.wrap(ip).getInt();
                        int broadcast = value | (-1 >>> prefix);
                        InetAddress target = InetAddress.getByAddress(java.nio.ByteBuffer.allocate(4).putInt(broadcast).array());
                        discovery.send(new DatagramPacket(request, request.length, target, 48722));
                    }
                    long deadline = SystemClock.elapsedRealtime() + 900;
                    while (!closed && SystemClock.elapsedRealtime() < deadline && hosts.size() < 4) {
                        try {
                            DatagramPacket reply = new DatagramPacket(new byte[128], 128);
                            discovery.receive(reply);
                            if (reply.getPort() == 48722 && expected.equals(new String(reply.getData(), 0, reply.getLength(), StandardCharsets.US_ASCII))) {
                                localWifi(reply.getAddress());
                                hosts.add(reply.getAddress().getHostAddress());
                                break;
                            }
                        } catch (SocketTimeoutException e) {
                            // Wait until the bounded discovery deadline.
                        }
                    }
                } catch (IOException | RuntimeException e) {
                    // The last authenticated address remains available even if broadcast is blocked.
                }
            }
        }
        java.util.Collections.addAll(hosts, pairing.hosts);
        return hosts;
    }

    private void connect(Pairing pairing) {
        try {
            modes = CameraModes.discover(this);
            available = modes.mask();
            if (available == 0) {
                throw new IOException("Нет поддерживаемых режимов камеры H.264");
            }
        } catch (Exception e) {
            fail(e);
            return;
        }
        IOException last = null;
        for (String host : addresses(pairing)) {
            if (closed) {
                return;
            }
            try {
                InetAddress ip = InetAddresses.parseNumericAddress(host);
                Network network = localWifi(ip);
                try (Socket raw = network.getSocketFactory().createSocket()) {
                    socket = raw;
                    if (closed) {
                        return;
                    }
                    raw.setTcpNoDelay(true);
                    raw.setSendBufferSize(128 * 1024);
                    raw.setSoTimeout(8000);
                    raw.connect(new InetSocketAddress(ip, 48721), 2500);
                    try (SSLSocket tls = secure(raw, host, pairing.fingerprint)) {
                        DataInputStream in = new DataInputStream(tls.getInputStream());
                        DataOutputStream out = new DataOutputStream(new BufferedOutputStream(tls.getOutputStream(), 16384));
                        out.writeByte(pairing.remembered ? 'R' : 'P');
                        out.writeBytes(pairing.secret);
                        out.flush();
                        if (in.read() != 1) {
                            throw new IOException("ПК не доверяет этому подключению. Отсканируй QR-код");
                        }
                        String token = pairing.secret;
                        if (!pairing.remembered) {
                            byte[] bytes = new byte[32];
                            in.readFully(bytes);
                            token = new String(bytes, StandardCharsets.US_ASCII);
                            if (!token.matches("[0-9A-F]{32}")) {
                                throw new IOException("Ошибка ключа подключения");
                            }
                        }
                        getSharedPreferences(TRUST_PREFS, MODE_PRIVATE).edit()
                                .putString(TRUST_KEY, pairing.remember(host, token)).apply();
                        connected = true;
                        tls.setSoTimeout(0);
                        status = "ПК подключён · запуск камеры…";
                        writer = new Thread(() -> write(out), "Video");
                        writer.start();
                        change(pending);
                        while (!closed) {
                            int command = in.readInt();
                            if (command == -1) {
                                int size = in.readUnsignedShort();
                                if (size > 2048) {
                                    throw new IOException("Ошибка протокола");
                                }
                                byte[] text = new byte[size];
                                in.readFully(text);
                                throw new IOException(new String(text, java.nio.charset.StandardCharsets.UTF_8));
                            } else if (command == -2) {
                                handler.post(() -> {
                                    if (capture != null && !closed) {
                                        capture.sync();
                                    }
                                });
                            } else if (command == -3) {
                                status = "В эфире   •   до " + CameraModes.fps(mode) + " FPS";
                            } else {
                                change(command);
                            }
                        }
                        return;
                    }
                }
            } catch (Exception e) {
                if (connected) {
                    fail(e instanceof EOFException ? new IOException("ПК закрыл соединение. Проверь статус на ПК") : e);
                    return;
                }
                if (socket != null && socket.isConnected()) {
                    last = e instanceof IOException ? (IOException) e : new IOException(e);
                } else if (last == null) {
                    last = new IOException("Проверь Wi-Fi и доступ к ПК в домашней сети", e);
                }
            }
        }
        if (pairing.remembered && !closed) {
            fail(new IOException("Не удалось подключиться к сохранённому ПК. Попробуй снова или отсканируй QR-код"));
        } else {
            fail(last == null ? new IOException("ПК недоступен") : last);
        }
    }

    private volatile String description;

    private void write(DataOutputStream out) {
        try {
            while (!closed) {
                Packet packet = packets.take();
                if (packet.control != null) {
                    for (int value : packet.control) {
                        out.writeInt(value);
                    }
                } else {
                    out.writeInt(packet.frame.length);
                    out.write(packet.frame);
                }
                out.flush();
            }
        } catch (Exception e) {
            if (!closed) {
                handler.postDelayed(() -> fail(new IOException("Передача прервана. Проверь Wi-Fi и статус на ПК", e)), 750);
            }
        }
    }

    private void change(int value) {
        if (value < 0 || value >= 36 || closed) {
            return;
        }
        pending = value;
        applying = true;
        handler.post(this::applyPending);
    }

    private void applyPending() {
        if (!connected || closed || starting != -1) {
            return;
        }
        int value = pending;
        if (!CameraModes.supported(available, value)) {
            rejected = value;
            value = activeMode >= 0 ? mode : CameraModes.nearest(available, value);
            if (value < 0) {
                fail(new IOException("Нет доступного режима камеры"));
                return;
            }
            pending = value;
        }
        int base = CameraModes.base(value);
        if (activeMode == base && capture != null) {
            publish(value);
            capture.sync();
            return;
        }
        if (capture != null) {
            capture.close();
        }
        activeMode = -1;
        starting = base;
        capture = new CameraStream(this, handler);
        try {
            capture.start(base, modes.profiles[base]);
        } catch (Exception e) {
            captureFailed(capture, e);
        }
    }

    void captureFailed(CameraStream source, Exception error) {
        if (source != capture || closed) {
            return;
        }
        android.util.Log.e("StreamHelper", "Camera mode " + starting, error);
        if (starting < 0) {
            fail(error);
            return;
        }
        rejected = starting + (pending >= 18 ? 18 : 0);
        available &= ~(1 << starting);
        capture.close();
        capture = null;
        starting = -1;
        if (!CameraModes.supported(available, pending)) {
            pending = CameraModes.supported(available, mode) ? mode : CameraModes.nearest(available, pending);
        }
        if (pending < 0) {
            fail(error);
        } else {
            handler.post(this::applyPending);
        }
    }

    void ready(int value, int rotation, String description) {
        activeMode = value;
        starting = -1;
        sensorRotation = rotation;
        this.description = description;
        if (CameraModes.base(pending) != value) {
            handler.post(this::applyPending);
            return;
        }
        publish(pending);
    }

    private void publish(int value) {
        if (closed) {
            return;
        }
        VideoPreferences.save(this, value);
        mode = value;
        revision++;
        applying = false;
        status = rejected >= 0 ? "Режим недоступен · " + CameraModes.fps(rejected) + " FPS. Выбран доступный режим"
                : "Ожидаю подтверждения видео от ПК…";
        packets.clear();
        packets.add(new Packet(null, new int[]{-100, available, -101, sensorRotation, -102, rejected, -1 - mode}));
        rejected = -1;
    }

    boolean send(byte[] frame) {
        if (starting >= 0 || activeMode < 0 || CameraModes.base(mode) != activeMode) {
            return false;
        }
        return packets.offer(new Packet(frame, null));
    }

    synchronized void fail(Exception e) {
        if (!closed) {
            closed = true;
            status = "Отключено · " + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            stopSelf();
        }
    }

    @Override
    public void onDestroy() {
        if (!closed) {
            status = "Камера выключена";
        }
        closed = true;
        running = false;
        applying = false;
        if (writer != null) {
            writer.interrupt();
        }
        try {
            if (socket != null) {
                socket.close();
            }
        } catch (IOException ignored) {
        }
        handler.post(() -> {
            if (capture != null) {
                capture.close();
            }
            thread.quitSafely();
        });
        if (wifi != null && wifi.isHeld()) {
            wifi.release();
        }
        if (cpu != null && cpu.isHeld()) {
            cpu.release();
        }
        super.onDestroy();
    }
}
