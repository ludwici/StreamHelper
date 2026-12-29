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
import java.util.concurrent.*;
import javax.net.ssl.*;

public class StreamService extends Service {
    static volatile boolean running;
    static volatile int mode = 8;
    static volatile String status = "Камера выключена";
    private final BlockingQueue<byte[]> packets = new ArrayBlockingQueue<>(3);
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
        int desired = intent.getIntExtra("mode", 8);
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
        status = "Подключение…";
        cpu = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "StreamHelper:camera");
        wifi = getApplicationContext().getSystemService(WifiManager.class).createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "StreamHelper:video");
        cpu.acquire();
        wifi.acquire();
        new Thread(() -> connect(new Pairing(intent.getStringExtra("pair"))), "Receiver").start();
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

    private void connect(Pairing pairing) {
        IOException last = null;
        for (String host : pairing.hosts) {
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
                        out.writeBytes(pairing.secret);
                        out.flush();
                        if (in.read() != 1) {
                            throw new IOException("Код устарел. Отсканируй новый QR-код");
                        }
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
                                status = "В эфире   •   " + description;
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
        fail(last == null ? new IOException("ПК недоступен") : last);
    }

    private volatile String description;

    private void write(DataOutputStream out) {
        try {
            while (!closed) {
                byte[] packet = packets.take();
                if (packet.length == 1) {
                    out.writeInt(-1 - packet[0]);
                } else {
                    out.writeInt(packet.length);
                    out.write(packet);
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
        if (value < 0 || value >= 18 || closed) {
            return;
        }
        pending = value;
        handler.post(() -> {
            if (!connected || closed || pending != value || (mode == value && capture != null)) {
                return;
            }
            int previous = mode;
            boolean fallback = capture != null;
            try {
                if (capture != null) {
                    capture.close();
                }
                capture = new CameraStream(this, handler);
                capture.start(value);
            } catch (Exception e) {
                capture.close();
                if (fallback) {
                    try {
                        pending = previous;
                        capture = new CameraStream(this, handler);
                        capture.start(previous);
                        new Handler(Looper.getMainLooper()).post(() -> android.widget.Toast.makeText(this, "Режим недоступен, восстановлены настройки", android.widget.Toast.LENGTH_LONG).show());
                        return;
                    } catch (Exception ignored) {
                    }
                }
                fail(e);
            }
        });
    }

    void ready(int value, String description) {
        mode = value;
        this.description = description;
        status = "Ожидаю подтверждения видео от ПК…";
        packets.clear();
        packets.add(new byte[]{(byte) value});
    }

    boolean send(byte[] frame) {
        return packets.offer(frame);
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
