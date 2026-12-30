package com.archbox.wayland;

import android.view.Surface;

import java.nio.charset.StandardCharsets;

/**
 * JNI-поверхность встроенного Wayland-композитора (libwnwayland.so).
 *
 * Адаптация для нового приложения (пакет com.archbox.wayland):
 *  - убран GameListener и бенчмарк-вызовы nativeLaunchPresents/nativeBenchmarkPresents -
 *    новому приложению они не нужны;
 *  - оставлены слушатели FirstFrame, PointerLock, Clipboard и TextInput;
 *  - статические колбэки onGameSurface/onGameFrame/onGameProgram сохранены как пустые
 *    заглушки: нативный JNI_OnLoad ищет их через GetStaticMethodID, и без них повиснет
 *    pending exception. Данные наружу не пробрасываются.
 *
 * Один поток композитора живёт весь процесс; каждая сессия начинается с
 * {@link #nativeStartWithSurface} и заканчивается {@link #nativeEndSession}.
 * Колбэки слушателей идут с потока композитора и сами маршалят на UI-поток.
 */
public final class WaylandCompositor {
    static {
        System.loadLibrary("wnwayland");
    }

    private WaylandCompositor() {}

    public static final int HDR_MODE_OFF = 0, HDR_MODE_ON = 1, HDR_MODE_FORCE = 2;

    /** Режимы маппинга выхода (зеркалит vkp_scale_mode в нативном коде). */
    public static final int SCALE_OFF = 0, SCALE_FIT = 1, SCALE_STRETCH = 2, SCALE_FILL = 3, SCALE_INTEGER = 4;
    public static final int ALIGN_CENTER = 0, ALIGN_TOP = 1, ALIGN_BOTTOM = 2;

    /** Срабатывает один раз за сессию, когда первый кадр клиента дошёл до экрана. */
    public interface FirstFrameListener {
        void onFirstFrame();
    }

    /** Программа захватила (locked=true) или отпустила указатель (zwp_pointer_constraints_v1). */
    public interface PointerLockListener {
        void onPointerLock(boolean locked, int x, int y);
    }

    public interface ClipboardListener {
        void onGuestClipboardText(String text);
    }

    public interface TextInputListener {
        void onTextInput(boolean enabled, String program, int x, int y, int w, int h);
    }

    private static volatile FirstFrameListener firstFrameListener;
    private static volatile PointerLockListener pointerLockListener;
    private static volatile ClipboardListener clipboardListener;
    private static volatile TextInputListener textInputListener;

    public static void setFirstFrameListener(FirstFrameListener l) { firstFrameListener = l; }
    public static void setPointerLockListener(PointerLockListener l) { pointerLockListener = l; }
    public static void setClipboardListener(ClipboardListener l) { clipboardListener = l; }
    public static void setTextInputListener(TextInputListener l) { textInputListener = l; }

    /** Сбрасывает все слушатели; вызывать при завершении сессии, чтобы не дёргать мёртвую активити. */
    public static void clearListeners() {
        firstFrameListener = null;
        pointerLockListener = null;
        clipboardListener = null;
        textInputListener = null;
    }

    @SuppressWarnings("unused")
    static void onFirstFramePresented() {
        FirstFrameListener l = firstFrameListener;
        if (l != null) l.onFirstFrame();
    }

    // Заглушки совместимости с JNI_OnLoad (см. комментарий в заголовке класса):
    // нативный код ищет эти статические методы, но слушателей игр здесь больше нет.
    @SuppressWarnings("unused")
    static void onGameSurface(String window, String gpuName) {}

    @SuppressWarnings("unused")
    static void onGameFrame() {}

    @SuppressWarnings("unused")
    static void onGameProgram(int pid, String program) {}

    @SuppressWarnings("unused")
    static void onPointerLock(boolean locked, int x, int y) {
        PointerLockListener l = pointerLockListener;
        if (l != null) l.onPointerLock(locked, x, y);
    }

    @SuppressWarnings("unused")
    static void onClipboardText(byte[] utf8) {
        ClipboardListener l = clipboardListener;
        if (l != null && utf8 != null) l.onGuestClipboardText(new String(utf8, StandardCharsets.UTF_8));
    }

    @SuppressWarnings("unused")
    static void onTextInput(boolean enabled, String program, int x, int y, int w, int h) {
        TextInputListener l = textInputListener;
        if (l != null) l.onTextInput(enabled, program, x, y, w, h);
    }

    private static byte[] utf8(String s) {
        return s == null ? new byte[0] : s.getBytes(StandardCharsets.UTF_8);
    }

    public static void setClipboardText(String text) { nativeSetClipboardText(utf8(text)); }
    public static void textInputCommit(String text) { if (text != null && !text.isEmpty()) nativeTextInputCommit(utf8(text)); }
    public static void textInputPreedit(String text, int cursor) { nativeTextInputPreedit(utf8(text), cursor, cursor); }
    public static void textInputDelete(int before, int after) { nativeTextInputDelete(before, after); }

    /** Относительное движение указателя в пикселях сцены: путь pointer-lock / relative mouse. */
    public static void sendPointerDelta(int dx, int dy) {
        if (dx == 0 && dy == 0) return;
        nativeSendSceneInput(6, dx * 256, dy * 256);
    }

    private static native void nativeSetClipboardText(byte[] utf8);
    private static native void nativeTextInputCommit(byte[] utf8);
    private static native void nativeTextInputPreedit(byte[] utf8, int cursorBegin, int cursorEnd);
    private static native void nativeTextInputDelete(int before, int after);

    // Жизненный цикл. Настройки сессии (скрытие shell, размер/частота выхода, лимит FPS,
    // zero-copy, UBWC) сохраняются до старта; поток композитора читает их на ходу.
    public static native boolean nativeIsRunning();
    public static native boolean nativeAwaitReady(int timeoutMs);
    public static native void nativeSetLogDir(String dir);
    public static native void nativeStart(String xdgRuntimeDir);
    public static native int nativeStartWithSurface(Surface surface, String xdgRuntimeDir,
                                                    String driverPath, String libraryName,
                                                    String nativeLibDir);
    public static native void nativeSetSurface(Surface surface);
    public static native void nativeEndSession();
    /** setpriority() для собственного процесса/потока, только повышение. Возвращает итоговый nice; 100 = неизвестно. */
    public static native int nativeRaisePriority(int tid, int nice);

    // Ввод. Типы scene input: 2 = move to a,b; 3 = evdev-кнопка a нажата (b=1) или отпущена;
    // 4 = шаги колеса (отрицательно = вверх); 6 = относительное движение a,b в 1/256 px.
    public static native void nativeSendPointer(int action, int x, int y);
    public static native void nativeSendKey(int evdev, int state);
    public static native void nativeSendSceneInput(int type, int a, int b);
    public static native void nativeVsync(long frameTimeNanos);

    // Выход.
    public static native void nativeSetHideShell(boolean hide);
    public static native void nativeSetOutputRefreshRate(float hz);
    public static native void nativeSetOutputSize(int width, int height);
    public static native void nativeSetScaleMode(int scaleMode, int alignment);
    public static native void nativeSetFpsLimit(int fps);
    public static native void nativeSetLayerFrameRate(float hz);

    // Zero-copy слой вывода и раскладка буферов.
    public static native void nativeSetZeroCopy(boolean on);
    public static native int nativeZeroCopyFrames();
    public static native int nativeZeroCopyLastFrameAgeMs();
    public static native void nativeSetUbwc(boolean on);
    public static native void nativeSetNoRenderNode(boolean on);

    // Строки сессионного лога из Java.
    public static native void nativeLogDisplay(String message);
    public static native void nativeLogPerf(String message);
    public static native void nativeLogColor(String message);
    public static native void nativeLog(String area, String message);

    // Ниже: нативные экспорты сохранены для совместимости с libwnwayland; новому
    // приложению они не обязательны (HDR, экранные эффекты, framegen).
    public static native void nativeSetHdrRequest(int mode, String source, boolean dxvkHdr, boolean zeroCopyForced);
    public static native void nativeSetHdrDisplay(int displayId, String name, String formats, boolean hdr10,
                                                  float maxLuminance, float maxAverageLuminance, float minLuminance,
                                                  boolean hdrSdrRatioAvailable, float hdrSdrRatio, int apiLevel);
    public static native void nativeHdrSdrRatioSample(float ratio, boolean listener);
    public static native int nativeHdrLastFrameAgeMs();
    public static native int nativeHdrGateState();
    public static native void nativeHdrSessionEnd();
    public static native boolean nativeHdrOnScreen();
    public static native void nativeSetHdrSdrWhite(float nits);
    public static native void nativeSetHdrOutput(boolean on);
    public static native boolean nativeHdrOutput();
    public static native boolean nativeHdrToneMappedOnScreen();
    public static native int nativeHdrState();
    public static native void nativeHdrEnvSample(int thermalStatus, float thermalHeadroom, int brightness, int brightnessMode);
    public static native void nativeSetHdrHighestRatio(float ratio);
    public static native float nativeHdrScreenHeadroom();
    public static native String nativeHdrScreenHeadroomWhy();
    public static native void nativeHdrNoteHeadroomRequest(float ratio);

    public static native void nativeSetUpscaler(int mode);
    public static native void nativeSetUpscaleSharpness(int sharpness);
    public static native void nativeSetCas(boolean enabled, int sharpness);
    public static native void nativeSetHdr(boolean enabled);
    public static native void nativeSetDeband(boolean enabled, int strength);
    public static native void nativeSetScreenEffects(float brightness, float contrast, float gamma, float saturation,
                                                     boolean fxaa, boolean toon, boolean crt, boolean ntsc);
    public static native void nativeSetLookName(String name);

    public static final int ENGINE_LSFG = 0;
    public static final int ENGINE_DIS = 1;
    public static final int ENGINE_WFG = ENGINE_DIS;

    public static native void nativeSetFrameGenEngine(int kind);
    public static native void nativeSetFrameGenArmed(boolean armed, int multiplier);
    public static native void nativeSetLsfgCachePath(String path);
    public static native void nativeSetFrameGenTuning(float flowScale, float refreshHz);
    public static native void nativeSetEngineTuning(int flowMinSide, int targetFps);
    public static native int nativeFrameGenProblem();
    public static native String nativeFrameGenCapsReason();
    public static native float[] nativeFrameGenStats();
    public static native long nativeFrameGenPresentedFrames();
    public static native long nativeFrameGenGeneratedFrames();
}
