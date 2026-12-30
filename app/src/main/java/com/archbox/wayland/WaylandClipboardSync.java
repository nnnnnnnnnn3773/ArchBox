package com.archbox.wayland;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

/**
 * Держит буфер обмена Android и выбор Wayland-гостя в синхронности (только текст, в обе стороны).
 * Android скрывает изменения буфера от фоновых приложений, поэтому {@link #refresh()} перечитывает
 * его при возобновлении и получении фокуса окном. Текст, пришедший от гостя, обратно не пушится.
 *
 * Адаптация: пакет переименован в com.archbox.wayland, логика оригинала не менялась.
 */
public final class WaylandClipboardSync implements WaylandCompositor.ClipboardListener,
        ClipboardManager.OnPrimaryClipChangedListener {
    private static final String TAG = "WaylandClipboard";

    private final Context context;
    private final ClipboardManager clipboard;
    private final Handler main = new Handler(Looper.getMainLooper());
    private String lastFromGuest;   // защита от эха: последний текст от гостя
    private String lastToGuest;     // последний текст, отправленный гостю
    private boolean started;

    public WaylandClipboardSync(Activity activity) {
        context = activity.getApplicationContext();
        clipboard = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
    }

    /** Регистрирует оба направления. Вызывать, когда композитор поднят (главный поток). */
    public void start() {
        if (started || clipboard == null) return;
        started = true;
        WaylandCompositor.setClipboardListener(this);
        clipboard.addPrimaryClipChangedListener(this);
        refresh();
    }

    public void stop() {
        if (!started) return;
        started = false;
        WaylandCompositor.setClipboardListener(null);
        if (clipboard != null) clipboard.removePrimaryClipChangedListener(this);
    }

    /** Перечитывает буфер Android и отдаёт новый текст гостю (resume / фокус окна). */
    public void refresh() {
        if (!started || clipboard == null) return;
        String text = currentText();
        if (text == null) return;
        if (text.equals(lastFromGuest) || text.equals(lastToGuest)) return;
        lastToGuest = text;
        WaylandCompositor.setClipboardText(text);
    }

    private String currentText() {
        try {
            if (!clipboard.hasPrimaryClip()) return null;
            ClipData clip = clipboard.getPrimaryClip();
            if (clip == null || clip.getItemCount() == 0) return null;
            CharSequence cs = clip.getItemAt(0).coerceToText(context);
            return cs == null ? null : cs.toString();
        } catch (Exception e) {
            Log.w(TAG, "clipboard read failed", e);
            return null;
        }
    }

    @Override
    public void onPrimaryClipChanged() {
        refresh();
    }

    @Override
    public void onGuestClipboardText(String text) {
        if (text == null || clipboard == null) return;
        main.post(() -> {
            lastFromGuest = text;
            try {
                clipboard.setPrimaryClip(ClipData.newPlainText("Wayland guest", text));
            } catch (Exception e) {
                Log.w(TAG, "clipboard write failed", e);
            }
        });
    }
}
