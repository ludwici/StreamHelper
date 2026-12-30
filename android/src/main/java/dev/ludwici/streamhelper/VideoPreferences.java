package dev.ludwici.streamhelper;

import android.content.Context;
import android.content.SharedPreferences;

final class VideoPreferences {
    static final int DEFAULT_MODE = 8;
    private static final String FILE = "video";
    private static final String MODE = "mode";

    private VideoPreferences() {}

    static int validMode(int mode) {
        return CameraModes.supported(CameraModes.ALL, mode) ? mode : DEFAULT_MODE;
    }

    static int load(Context context) {
        try {
            return validMode(preferences(context).getInt(MODE, DEFAULT_MODE));
        } catch (ClassCastException e) {
            return DEFAULT_MODE;
        }
    }

    static void save(Context context, int mode) {
        if (!CameraModes.supported(CameraModes.ALL, mode)) {
            return;
        }
        SharedPreferences prefs = preferences(context);
        if (load(context) != mode) {
            prefs.edit().putInt(MODE, mode).apply();
        }
    }

    private static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }
}
