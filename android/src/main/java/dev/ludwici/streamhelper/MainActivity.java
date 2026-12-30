package dev.ludwici.streamhelper;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.os.*;
import android.view.*;
import android.widget.*;

public class MainActivity extends Activity {
    private final Handler ui = new Handler(Looper.getMainLooper());
    private LinearLayout panel;
    private static final int SCAN_REQUEST = 2;
    private String scanned;
    private boolean scanPending;
    private TextView status;
    private Button connect, scanAgain, forget;
    private boolean forceScan;
    private Spinner quality, fps, orientation;
    private TextView modeHint;
    private int revision = -1;
    private boolean wasLive;
    private CheckBox selfie;
    private boolean dimmed;
    private int shown = -1;
    private static final int MINT = 0xff62e5ca;
    private final Runnable refresh = new Runnable() {
        public void run() {
            boolean live = StreamService.running;
            status.setText(StreamService.status);
            boolean saved = savedPair() != null;
            connect.setText(live ? "Остановить" : !saved ? "Сканировать QR-код" : "Подключиться к ПК");
            scanAgain.setVisibility(!live && saved ? View.VISIBLE : View.GONE);
            forget.setVisibility(!live && saved ? View.VISIBLE : View.GONE);
            if (live && (revision != StreamService.revision || !wasLive) && !StreamService.applying) {
                revision = StreamService.revision;
                ui.removeCallbacks(applySelection);
                select(StreamService.mode);
            } else if (!live && wasLive) {
                ui.removeCallbacks(applySelection);
                select(VideoPreferences.load(MainActivity.this));
            }
            wasLive = live;
            boolean enabled = !live || !StreamService.applying;
            quality.setEnabled(enabled);
            fps.setEnabled(enabled);
            orientation.setEnabled(enabled);
            selfie.setEnabled(enabled);
            modeHint.setText((StreamService.available & (1 << (quality.getSelectedItemPosition() * 6 + 4 + (selfie.isChecked() ? 1 : 0)))) == 0
                    ? "60 FPS недоступны для этой камеры и разрешения" : "FPS могут снижаться при слабом освещении");
            if (!live && dimmed) {
                dim(false);
            }
            ui.postDelayed(this, 500);
        }
    };

    private void select(int mode) {
        shown = mode;
        quality.setSelection(CameraModes.base(mode) / 6);
        orientation.setSelection(mode / 18);
        fps.setSelection(mode / 2 % 3);
        selfie.setChecked(mode % 2 == 1);
    }

    private int mode() {
        return quality.getSelectedItemPosition() * 6 + fps.getSelectedItemPosition() * 2 + (selfie.isChecked() ? 1 : 0) + orientation.getSelectedItemPosition() * 18;
    }

    private int dp(int units) {
        return Math.round(units * getResources().getDisplayMetrics().density);
    }

    private <T extends View> T add(T v) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, -2);
        p.topMargin = dp(10);
        panel.addView(v, p);
        return v;
    }

    private TextView label(String text, int size, int color) {
        TextView view = add(new TextView(this));
        view.setText(text);
        view.setTextSize(size);
        view.setTextColor(color);
        return view;
    }

    private Spinner choices(String... options) {
        Spinner view = add(new Spinner(this));
        view.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, options));
        view.setMinimumHeight(dp(48));
        return view;
    }

    private Button button(String title, View.OnClickListener action) {
        Button b = add(new Button(this));
        b.setAllCaps(false);
        b.setText(title);
        b.setOnClickListener(action);
        return b;
    }

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        ScrollView scroll = new ScrollView(this);
        panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(24), dp(30), dp(24), dp(36));
        scroll.addView(panel);
        scroll.setBackgroundColor(0xff101822);
        scroll.setOnApplyWindowInsetsListener((v, w) -> {
            v.setPadding(w.getSystemWindowInsetLeft(), w.getSystemWindowInsetTop(), w.getSystemWindowInsetRight(), w.getSystemWindowInsetBottom());
            return w;
        });
        setContentView(scroll);
        label("StreamHelper", 30, -1).setTypeface(Typeface.DEFAULT_BOLD);
        status = label(StreamService.status, 16, MINT);
        label("Телефон и ПК должны быть в одной сети Wi-Fi", 14, 0xffa2b7ca);
        connect = button("Сканировать QR-код", v -> {
            if (StreamService.running) {
                stopService(new Intent(this, StreamService.class));
            } else {
                connectOrScan(false);
            }
        });
        scanAgain = button("Сканировать QR-код", v -> connectOrScan(true));
        forget = button("Забыть ПК", v -> {
            new android.app.AlertDialog.Builder(this).setMessage("Удалить сохранённое подключение?")
                    .setPositiveButton("Забыть", (dialog, which) -> {
                        getSharedPreferences(StreamService.TRUST_PREFS, MODE_PRIVATE).edit().remove(StreamService.TRUST_KEY).apply();
                        StreamService.status = "Камера выключена";
                    }).setNegativeButton("Отмена", null).show();
        });
        scanAgain.setVisibility(View.GONE);
        forget.setVisibility(View.GONE);
        connect.setBackgroundColor(MINT);
        connect.setTextColor(0xff101822);
        label("Видео", 14, 0xffa2b7ca);
        quality = choices("640 × 480", "1280 × 720", "1920 × 1080");
        fps = choices("15 FPS", "30 FPS", "60 FPS");
        orientation = choices("Горизонтальная", "Вертикальная");
        selfie = add(new CheckBox(this));
        selfie.setText("Фронтальная камера");
        fps.setAdapter(new ArrayAdapter<String>(this, android.R.layout.simple_spinner_dropdown_item, new String[]{"15 FPS", "30 FPS", "60 FPS"}) {
            @Override
            public boolean areAllItemsEnabled() { return false; }
            @Override
            public boolean isEnabled(int i) {
                int candidate = quality.getSelectedItemPosition() * 6 + i * 2 + (selfie.isChecked() ? 1 : 0);
                return CameraModes.supported(StreamService.available, candidate);
            }
            @Override
            public View getDropDownView(int position, View convertView, ViewGroup parent) {
                View view = super.getDropDownView(position, convertView, parent);
                view.setAlpha(isEnabled(position) ? 1f : .4f);
                return view;
            }
        });
        modeHint = label("", 14, 0xffa2b7ca);
        select(StreamService.running ? StreamService.mode : VideoPreferences.load(this));
        AdapterView.OnItemSelectedListener listener = new AdapterView.OnItemSelectedListener() {
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                ui.removeCallbacks(applySelection);
                ui.post(applySelection);
            }
            public void onNothingSelected(AdapterView<?> parent) {}
        };
        quality.setOnItemSelectedListener(listener);
        fps.setOnItemSelectedListener(listener);
        orientation.setOnItemSelectedListener(listener);
        selfie.setOnCheckedChangeListener((v, checked) -> {
            ui.removeCallbacks(applySelection);
            ui.post(applySelection);
        });
        button("Затемнить экран", v -> {
            if (StreamService.running) {
                dim(true);
            }
        });

    }

    private final Runnable applySelection = () -> {
        if (quality == null || orientation == null || fps == null || selfie == null
                || (StreamService.running && StreamService.applying) || mode() == shown) {
            return;
        }
        int desired = CameraModes.nearest(StreamService.available, mode());
        if (desired < 0) {
            return;
        }
        select(desired);
        if (StreamService.running) {
            startService(new Intent(this, StreamService.class).setAction("apply").putExtra("mode", desired));
        } else {
            VideoPreferences.save(this, desired);
        }
    };

    private String savedPair() {
        String value = getSharedPreferences(StreamService.TRUST_PREFS, MODE_PRIVATE)
                .getString(StreamService.TRUST_KEY, null);
        try {
            return new Pairing(value).remembered ? value : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private void connectOrScan(boolean scanNew) {
        forceScan = scanNew;
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, 1);
            return;
        }
        String saved = scanNew ? null : savedPair();
        if (saved != null) {
            scanned = saved;
            startPendingStream();
        } else {
            scan();
        }
    }

    private void scan() {
        try {
            startActivityForResult(new Intent(this, QrScannerActivity.class), SCAN_REQUEST);
        } catch (RuntimeException e) {
            android.util.Log.e("StreamHelper", "Cannot open QR scanner", e);
            Toast.makeText(this, "Не удалось открыть сканер", Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != SCAN_REQUEST || resultCode != RESULT_OK || data == null) {
            return;
        }
        try {
            String value = data.getStringExtra(QrScannerActivity.RESULT);
            if (new Pairing(value).remembered) { throw new IllegalArgumentException(); }
            scanned = value;
        } catch (IllegalArgumentException e) {
            Toast.makeText(this, "Нужен QR-код из StreamHelper на ПК", Toast.LENGTH_LONG).show();
        }
    }

    @Override
    public void onRequestPermissionsResult(int id, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(id, permissions, results);
        if (id == 1) {
            if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                scanPending = true;
                ui.post(this::openPendingScanner);
            } else {
                Toast.makeText(this, "Нужен доступ к камере", Toast.LENGTH_LONG).show();
            }
        } else if (id == 3) {
            ui.post(this::startPendingStream);
        }
    }

    private void openPendingScanner() {
        if (scanPending && hasWindowFocus() && !isFinishing()) {
            scanPending = false;
            connectOrScan(forceScan);
        }
    }

    private void startPendingStream() {
        if (scanned == null || !hasWindowFocus() || StreamService.running || isFinishing()) {
            return;
        }
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                && !getPreferences(0).getBoolean("notificationAsked", false)) {
            getPreferences(0).edit().putBoolean("notificationAsked", true).apply();
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 3);
            return;
        }
        String value = scanned;
        scanned = null;
        applySelection.run();
        int desired = mode();
        VideoPreferences.save(this, desired);
        try {
            startForegroundService(new Intent(this, StreamService.class).putExtra("pair", value).putExtra("mode", desired));
        } catch (RuntimeException e) {
            android.util.Log.e("StreamHelper", "Cannot start stream", e);
            Toast.makeText(this, "Не удалось запустить трансляцию: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    @Override
    public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (focused) {
            openPendingScanner();
            startPendingStream();
        }
    }

    private void dim(boolean enable) {
        dimmed = enable;
        WindowManager.LayoutParams attrs = getWindow().getAttributes();
        attrs.screenBrightness = enable ? 0.01f : -1;
        getWindow().setAttributes(attrs);
        panel.setAlpha(enable ? 0.05f : 1);
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent e) {
        if (dimmed) {
            if (e.getAction() == MotionEvent.ACTION_UP) {
                dim(false);
            }
            return true;
        }
        return super.dispatchTouchEvent(e);
    }

    @Override
    protected void onResume() {
        super.onResume();
        ui.post(this::openPendingScanner);
        ui.post(this::startPendingStream);
        refresh.run();
    }

    @Override
    protected void onPause() {
        ui.removeCallbacks(refresh);
        ui.removeCallbacks(applySelection);
        applySelection.run();
        ui.removeCallbacks(applySelection);
        super.onPause();
    }
}
