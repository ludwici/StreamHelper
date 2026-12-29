package dev.ludwici.streamhelper;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.os.*;
import com.google.zxing.integration.android.IntentIntegrator;
import com.google.zxing.integration.android.IntentResult;
import android.view.*;
import android.widget.*;

public class MainActivity extends Activity {
    private final Handler ui = new Handler(Looper.getMainLooper());
    private LinearLayout panel;
    private String scanned;
    private TextView status;
    private Button connect;
    private Spinner quality, fps;
    private CheckBox selfie;
    private boolean dimmed;
    private int shown = -1;
    private static final int MINT = 0xff62e5ca;
    private final Runnable refresh = new Runnable() {
        public void run() {
            boolean live = StreamService.running;
            status.setText(StreamService.status);
            connect.setText(live ? "Остановить" : "Сканировать QR-код");
            if (live && shown != StreamService.mode) {
                select(StreamService.mode);
            }
            if (!live && dimmed) {
                dim(false);
            }
            ui.postDelayed(this, 500);
        }
    };

    private void select(int mode) {
        shown = mode;
        quality.setSelection(mode / 6);
        fps.setSelection(mode / 2 % 3);
        selfie.setChecked(mode % 2 == 1);
    }

    private int mode() {
        return quality.getSelectedItemPosition() * 6 + fps.getSelectedItemPosition() * 2 + (selfie.isChecked() ? 1 : 0);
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
        label("Подключение по Wi-Fi", 14, 0xffa2b7ca);
        connect = button("Сканировать QR-код", v -> {
            if (StreamService.running) {
                stopService(new Intent(this, StreamService.class));
            } else if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(Build.VERSION.SDK_INT >= 33 ? new String[]{Manifest.permission.CAMERA, Manifest.permission.POST_NOTIFICATIONS} : new String[]{Manifest.permission.CAMERA}, 1);
            } else {
                scan();
            }
        });
        connect.setBackgroundColor(MINT);
        connect.setTextColor(0xff101822);
        label("Видео   /   положи телефон горизонтально", 14, 0xffa2b7ca);
        quality = choices("640 × 480", "1280 × 720", "1920 × 1080");
        fps = choices("15 FPS", "30 FPS", "60 FPS");
        selfie = add(new CheckBox(this));
        selfie.setText("Фронтальная камера");
        select(StreamService.mode);
        button("Применить параметры", v -> {
            if (StreamService.running) {
                shown = -1;
                startService(new Intent(this, StreamService.class).setAction("apply").putExtra("mode", mode()));
            } else {
                Toast.makeText(this, "Параметры применятся при подключении", Toast.LENGTH_SHORT).show();
            }
        });
        button("Затемнить экран", v -> {
            if (StreamService.running) {
                dim(true);
            }
        });
        label("После начала передачи можно заблокировать телефон кнопкой питания. Остановить камеру можно из уведомления.", 14, 0xffa2b7ca);
    }

    private void scan() {
        new IntentIntegrator(this).setDesiredBarcodeFormats(IntentIntegrator.QR_CODE)
                .setPrompt("Наведи камеру на QR-код в StreamHelper на ПК")
                .setBeepEnabled(false).setBarcodeImageEnabled(false).initiateScan();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        IntentResult result = IntentIntegrator.parseActivityResult(requestCode, resultCode, data);
        if (result == null) {
            super.onActivityResult(requestCode, resultCode, data);
            return;
        }
        if (result.getContents() != null) {
            try {
                new Pairing(result.getContents());
                scanned = result.getContents();
            } catch (IllegalArgumentException e) {
                Toast.makeText(this, "Нужен QR-код из StreamHelper 0.2 на ПК", Toast.LENGTH_LONG).show();
            }
        }
    }

    @Override
    public void onRequestPermissionsResult(int id, String[] permissions, int[] results) {
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
            scan();
        } else {
            Toast.makeText(this, "Нужен доступ к камере", Toast.LENGTH_LONG).show();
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
        if (scanned != null && !StreamService.running) {
            startForegroundService(new Intent(this, StreamService.class).putExtra("pair", scanned).putExtra("mode", mode()));
        }
        scanned = null;
        refresh.run();
    }

    @Override
    protected void onPause() {
        ui.removeCallbacks(refresh);
        super.onPause();
    }
}
