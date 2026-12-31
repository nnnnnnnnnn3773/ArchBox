package com.archbox.wayland;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Choreographer;
import android.view.SurfaceHolder;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;

import java.io.File;

/**
 * Одна сессия на встроенном Wayland-композиторе: SurfaceView вывода, оверлейный указатель,
 * синхронизация буфера обмена и IME, подача vsync и мост ввода.
 *
 * Адаптация для нового приложения:
 *  - конструктор больше не принимает XServer/WinHandler из CronyX - ввод хост шлёт
 *    напрямую через {@link #sendTouch}, {@link #sendKey}, {@link #sendPointerMove},
 *    {@link #sendPointerButton} и {@link #sendPointerDelta};
 *  - убраны игровые/бенчмарк-колбэки Host (onGameSurface/onGameFrame/onGameProgram);
 *    остались onPointerLockChanged, onFirstFrame и onFirstFrameTimeout;
 *  - курсор позиционируется по Config.outputWidth/outputHeight локально, без
 *    ViewTransformation/Container.
 *
 * Нативный композитор переживает активити; {@link #detach()} освобождает виды и слушатели
 * этой активити, а {@link #end()} закрывает сессию окончательно.
 */
public final class WaylandSession {
    private static final String TAG = "WaylandSession";

    // Коды evdev-кнопок мыши (те же, что раньше приходили из XServer.InputSink).
    public static final int BUTTON_LEFT = 0x110;
    public static final int BUTTON_RIGHT = 0x111;
    public static final int BUTTON_MIDDLE = 0x112;
    public static final int BUTTON_SCROLL_UP = 0x113;
    public static final int BUTTON_SCROLL_DOWN = 0x114;

    public interface Host {
        /** UI-поток: программа захватила (true) или отпустила указатель. */
        void onPointerLockChanged(boolean locked);

        /** UI-поток, один раз за сессию: первый кадр клиента на экране. */
        void onFirstFrame();

        /** UI-поток: кадр не дошёл до экрана в срок первого кадра. */
        default void onFirstFrameTimeout() {}

        /**
         * UI-поток: захват указателя отпущен, указатель снова в точке (x,y) в пикселях сцены.
         * Хост при желании может здесь вернуть курсор/захват окна обратно.
         */
        default void onPointerUnlockedAt(int x, int y) {}
    }

    /** Настройки композитора на сессию; сохраняются до поднятия поверхности. */
    public static final class Config {
        public String driverPath;
        public String libraryName;
        public boolean hideShell;
        public float refreshHz;
        public int outputWidth;
        public int outputHeight;
        public int fpsLimit;
        public boolean zeroCopy;
        public boolean ubwc = true;
        public boolean noRenderNode;
        public int scaleMode = WaylandCompositor.SCALE_FIT;
        public File logDir;
    }

    private static volatile boolean sessionActive;

    /** Жива ли сессия композитора в этом процессе (фоновая сессия может переподключиться). */
    public static boolean hasActiveSession() {
        return sessionActive;
    }

    public static boolean awaitReady(int timeoutMs) {
        return WaylandCompositor.nativeAwaitReady(timeoutMs);
    }

    private final Activity activity;
    private final Host host;
    private final Handler main = new Handler(Looper.getMainLooper());

    private WaylandTextInput.SurfaceInputView surfaceView;
    /** Пространство координат nativeSendPointer по всему выходу. */
    private static final int INPUT_SPACE_WIDTH = 1920;
    private static final int INPUT_SPACE_HEIGHT = 1080;
    private static final long FIRST_FRAME_TIMEOUT_MS = 60_000;
    private ImageView cursorView;
    private WaylandClipboardSync clipboard;
    private WaylandTextInput textInput;
    private volatile boolean attached;
    private volatile boolean surfaceStarted;
    private boolean vsyncRunning;
    private volatile boolean pointerLocked;
    private volatile int scaleMode = WaylandCompositor.SCALE_FIT;
    private int outputWidth = INPUT_SPACE_WIDTH;
    private int outputHeight = INPUT_SPACE_HEIGHT;
    private boolean firstFrameSeen;
    private volatile boolean startupFailed;
    private final Runnable firstFrameTimeout;

    private final Choreographer.FrameCallback vsyncCallback = new Choreographer.FrameCallback() {
        @Override
        public void doFrame(long frameTimeNanos) {
            if (!vsyncRunning) return;
            WaylandCompositor.nativeVsync(frameTimeNanos);
            Choreographer.getInstance().postFrameCallback(this);
        }
    };

    public WaylandSession(Activity activity, Host host) {
        this.activity = activity;
        this.host = host;
        firstFrameTimeout = () -> {
            if (attached && !firstFrameSeen) host.onFirstFrameTimeout();
        };
    }

    public boolean isPointerLocked() {
        return pointerLocked;
    }

    public boolean isStartupFailed() {
        return startupFailed;
    }

    /**
     * Ставит поверхность композитора в {@code root} на позицию {@code index} и стартует
     * (или возобновляет при переподключении фоновой) сессию. UI-поток.
     */
    public void attach(FrameLayout root, int index, Config cfg) {
        attach(root, index, cfg, false);
    }

    /** Полный вариант с явным признаком переподключения фоновой сессии. UI-поток. */
    public void attach(FrameLayout root, int index, Config cfg, boolean reattach) {
        if (attached) return;
        attached = true;
        surfaceStarted = false;
        final boolean fresh = !reattach || !sessionActive;
        sessionActive = true;
        scaleMode = cfg.scaleMode;
        if (cfg.outputWidth > 0) outputWidth = cfg.outputWidth;
        if (cfg.outputHeight > 0) outputHeight = cfg.outputHeight;
        if (fresh) {
            WaylandCompositor.nativeSetLogDir(cfg.logDir != null ? cfg.logDir.getPath() : "");
            WaylandCompositor.nativeSetHideShell(cfg.hideShell);
            WaylandCompositor.nativeSetOutputRefreshRate(cfg.refreshHz);
            WaylandCompositor.nativeSetOutputSize(cfg.outputWidth, cfg.outputHeight);
            WaylandCompositor.nativeSetFpsLimit(cfg.fpsLimit);
            // Каденция, к которой целится сессия, на слое, куда презентует клиент.
            WaylandCompositor.nativeSetLayerFrameRate(cfg.fpsLimit > 0 ? cfg.fpsLimit : cfg.refreshHz);
            WaylandCompositor.nativeSetZeroCopy(cfg.zeroCopy);
            WaylandCompositor.nativeSetUbwc(cfg.ubwc);
            WaylandCompositor.nativeSetNoRenderNode(cfg.noRenderNode);
            WaylandCompositor.nativeSetHdrRequest(WaylandCompositor.HDR_MODE_OFF, "", false, false);
        }
        WaylandCompositor.nativeSetScaleMode(scaleMode, WaylandCompositor.ALIGN_CENTER);
        registerListeners();

        WaylandTextInput.SurfaceInputView view = new WaylandTextInput.SurfaceInputView(activity);
        view.setLayoutParams(new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        surfaceView = view;
        cursorView = new ImageView(activity);
        cursorView.setImageBitmap(makeArrowCursorBitmap());
        cursorView.setLayoutParams(new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT));
        cursorView.setVisibility(View.GONE);

        final File runtimeDir = new File(activity.getFilesDir(), ".wayland-rt");
        if (!runtimeDir.isDirectory() && !runtimeDir.mkdirs()) {
            Log.e(TAG, "wayland: cannot create " + runtimeDir);
        }
        final String driverPath = cfg.driverPath;
        final String libraryName = cfg.libraryName;
        final String nativeLibDir = activity.getApplicationInfo().nativeLibraryDir;
        // Start the native compositor as soon as the SurfaceView has a valid
        // surface. The SurfaceHolder callback alone proved unreliable when
        // the host view is mounted after composition (driver was prepared
        // first): surfaceCreated never arrived and the compositor was never
        // started (no wayland-0 socket, awaitReady timeout). So also poll
        // the holder for a few seconds.
        final Runnable tryStartSurface = new Runnable() {
            private int tries;
            @Override
            public void run() {
                if (!attached || surfaceStarted) return;
                tries++;
                SurfaceHolder holder = view.getHolder();
                boolean valid = holder != null && holder.getSurface().isValid();
                if ((tries == 1 || tries == 5 || tries == 20 || tries == 60) && !valid) {
                    Log.i(TAG, "tryStartSurface#" + tries + ": valid=" + valid
                            + " attachedWindow=" + view.isAttachedToWindow()
                            + " w=" + view.getWidth() + " h=" + view.getHeight()
                            + " vis=" + view.getVisibility() + " parent=" + (view.getParent() != null));
                }
                if (holder == null || !valid) return;
                if (!view.isAttachedToWindow() || view.getWidth() <= 0) return;
                surfaceStarted = true;
                if (fresh) {
                    int result = WaylandCompositor.nativeStartWithSurface(holder.getSurface(),
                            runtimeDir.getPath(), driverPath, libraryName, nativeLibDir);
                    Log.i(TAG, "nativeStartWithSurface -> " + result);
                    if (result < 0) {
                        startupFailed = true;
                        stopVsync();
                        return;
                    }
                } else {
                    WaylandCompositor.nativeSetSurface(holder.getSurface());
                    Log.i(TAG, "compositor surface reattached");
                }
                startVsync();
                main.removeCallbacks(firstFrameTimeout);
                main.postDelayed(firstFrameTimeout, FIRST_FRAME_TIMEOUT_MS);
            }
        };
        view.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override
            public void surfaceCreated(SurfaceHolder holder) {
                main.post(tryStartSurface);
            }

            @Override
            public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
                main.post(tryStartSurface);
            }

            @Override
            public void surfaceDestroyed(SurfaceHolder holder) {
                // Без поверхности рисовать нечего: vsync останавливаем, чтобы не будить
                // UI-поток и поток композитора впустую на экране, которого уже нет.
                stopVsync();
                WaylandCompositor.nativeSetSurface(null);
            }
        });
        root.addView(view, index);
        root.addView(cursorView, index + 1);
        // Make sure the freshly added SurfaceView is laid out (it is added
        // after the container's first layout): request a layout pass from
        // the looper, then poll the surface until it is valid.
        main.post(new Runnable() {
            @Override public void run() {
                root.requestLayout();
                view.requestLayout();
            }
        });
        for (int i = 1; i <= 100 && !surfaceStarted; i++) {
            main.postDelayed(tryStartSurface, i * 100L);
        }
        main.post(tryStartSurface);

        clipboard = new WaylandClipboardSync(activity);
        clipboard.start();
        textInput = new WaylandTextInput(activity, view);
        textInput.start();
        Log.i(TAG, (fresh ? "session started" : "session reattached") + " (scale mode " + scaleMode + ")");
    }

    /**
     * UI-поток. Тач в режиме тачскрина по экранным координатам: 0 = down, 1 = move, 2 = up.
     * Композитор кладёт его на пиксель сцены под пальцем и кликает левой кнопкой.
     */
    public boolean sendTouch(int action, float rawX, float rawY) {
        View sv = surfaceView;
        if (!attached || sv == null || sv.getWidth() <= 0 || sv.getHeight() <= 0) return false;
        int[] origin = new int[2];
        sv.getLocationOnScreen(origin);
        int x = Math.round((rawX - origin[0]) * INPUT_SPACE_WIDTH / sv.getWidth());
        int y = Math.round((rawY - origin[1]) * INPUT_SPACE_HEIGHT / sv.getHeight());
        WaylandCompositor.nativeSendPointer(action,
                Math.max(0, Math.min(INPUT_SPACE_WIDTH - 1, x)), Math.max(0, Math.min(INPUT_SPACE_HEIGHT - 1, y)));
        return true;
    }

    /** Клавиша по evdev-коду; {@code pressed} = нажата. Эквивалент старого XServer-синка. */
    public void sendKey(int evdev, boolean pressed) {
        if (!attached || evdev <= 0) return;
        WaylandCompositor.nativeSendKey(evdev, pressed ? 1 : 0);
    }

    /** Клавиша по evdev-коду с явным состоянием: 1 = нажата, 0 = отпущена. */
    public void sendKey(int evdev, int state) {
        if (!attached || evdev <= 0) return;
        WaylandCompositor.nativeSendKey(evdev, state);
    }

    /** Перемещение указателя в пикселях сцены (также двигает оверлейный курсор). */
    public void sendPointerMove(int x, int y) {
        if (!attached) return;
        WaylandCompositor.nativeSendSceneInput(2, x, y);
        main.post(() -> moveCursorView(x, y));
    }

    /** Кнопка мыши/колеса: BUTTON_LEFT/BUTTON_RIGHT/BUTTON_MIDDLE/BUTTON_SCROLL_*. */
    public void sendPointerButton(int button, boolean pressed) {
        if (!attached) return;
        switch (button) {
            case BUTTON_LEFT: WaylandCompositor.nativeSendSceneInput(3, 0x110, pressed ? 1 : 0); break;
            case BUTTON_RIGHT: WaylandCompositor.nativeSendSceneInput(3, 0x111, pressed ? 1 : 0); break;
            case BUTTON_MIDDLE: WaylandCompositor.nativeSendSceneInput(3, 0x112, pressed ? 1 : 0); break;
            case BUTTON_SCROLL_UP: if (pressed) WaylandCompositor.nativeSendSceneInput(4, -1, 0); break;
            case BUTTON_SCROLL_DOWN: if (pressed) WaylandCompositor.nativeSendSceneInput(4, 1, 0); break;
            default: break;
        }
    }

    /** Относительное движение (путь pointer-lock). */
    public void sendPointerDelta(int dx, int dy) {
        if (!attached) return;
        WaylandCompositor.sendPointerDelta(dx, dy);
    }

    /** Освобождает сторону активити; гость и композитор продолжают работать. */
    public void detach() {
        if (!attached) return;
        attached = false;
        surfaceStarted = false;
        stopVsync();
        main.removeCallbacks(firstFrameTimeout);
        WaylandCompositor.clearListeners();
        // Адаптация: XServer/WinHandler больше нет - хост сам сбрасывает свои режимы
        // (внешний relative mode, маршрутизацию мыши) в своём detach/onPointerLockChanged.
        if (clipboard != null) { clipboard.stop(); clipboard = null; }
        if (textInput != null) { textInput.stop(); textInput = null; }
        WaylandCompositor.nativeSetSurface(null);
        final View sv = surfaceView, cv = cursorView;
        surfaceView = null;
        cursorView = null;
        main.post(() -> {
            if (sv != null && sv.getParent() instanceof FrameLayout) ((FrameLayout) sv.getParent()).removeView(sv);
            if (cv != null && cv.getParent() instanceof FrameLayout) ((FrameLayout) cv.getParent()).removeView(cv);
        });
    }

    /** Сессия завершена: гость остановлен, композитор сбрасывается для следующей. */
    public void end() {
        detach();
        if (sessionActive) {
            sessionActive = false;
            WaylandCompositor.nativeEndSession();
            Log.i(TAG, "session ended");
        }
    }

    public void onResume() {
        if (clipboard != null) clipboard.refresh();
    }

    public void onWindowFocusChanged(boolean hasFocus) {
        if (hasFocus && clipboard != null) clipboard.refresh();
    }

    public void onUserToggledKeyboard() {
        if (textInput != null) textInput.onUserToggledKeyboard();
    }

    public void setFpsLimit(int fps) {
        WaylandCompositor.nativeSetFpsLimit(fps);
    }

    /** Зеркалит выбор letterbox/stretch у хоста, чтобы картинка и маппинг тача совпадали. */
    public void setScaleMode(int mode) {
        scaleMode = mode;
        WaylandCompositor.nativeSetScaleMode(mode, WaylandCompositor.ALIGN_CENTER);
    }

    private void registerListeners() {
        WaylandCompositor.setFirstFrameListener(() -> main.post(() -> {
            if (!attached || firstFrameSeen) return;
            firstFrameSeen = true;
            main.removeCallbacks(firstFrameTimeout);
            host.onFirstFrame();
        }));
        WaylandCompositor.setPointerLockListener((locked, x, y) -> main.post(() -> {
            if (!attached) return;
            pointerLocked = locked;
            // Адаптация: внешнего XServer больше нет - относительный режим и pointer capture
            // целиком на хосте; здесь только курсор и уведомление хоста.
            if (locked) {
                if (cursorView != null) cursorView.setVisibility(View.GONE);
            } else {
                moveCursorView(x, y);
                host.onPointerUnlockedAt(x, y);
            }
            host.onPointerLockChanged(locked);
        }));
        // Clipboard и TextInput регистрируют себя сами в start().
    }

    private void moveCursorView(int x, int y) {
        View sv = surfaceView;
        ImageView cv = cursorView;
        if (!attached || sv == null || cv == null || pointerLocked) return;
        int vw = sv.getWidth(), vh = sv.getHeight();
        if (vw <= 0 || vh <= 0) return;
        int sw = outputWidth, sh = outputHeight;
        float vx, vy;
        if (scaleMode == WaylandCompositor.SCALE_STRETCH) {
            vx = (float) x * vw / sw;
            vy = (float) y * vh / sh;
        } else {
            // Локальный аналог FULLSCREEN_FIT: равномерный масштаб + центрирование.
            float aspect = Math.min((float) vw / sw, (float) vh / sh);
            vx = (vw - sw * aspect) / 2f + x * aspect;
            vy = (vh - sh * aspect) / 2f + y * aspect;
        }
        cv.setX(vx);
        cv.setY(vy);
        if (cv.getVisibility() != View.VISIBLE) cv.setVisibility(View.VISIBLE);
    }

    private void startVsync() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post(this::startVsync);
            return;
        }
        if (vsyncRunning) return;
        vsyncRunning = true;
        Choreographer.getInstance().postFrameCallback(vsyncCallback);
    }

    private void stopVsync() {
        vsyncRunning = false;
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post(() -> Choreographer.getInstance().removeFrameCallback(vsyncCallback));
            return;
        }
        Choreographer.getInstance().removeFrameCallback(vsyncCallback);
    }

    private static Bitmap makeArrowCursorBitmap() {
        int w = 22, h = 34;
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        Path p = new Path();
        p.moveTo(1, 1);
        p.lineTo(1, 26);
        p.lineTo(7, 20);
        p.lineTo(11, 30);
        p.lineTo(15, 28);
        p.lineTo(11, 19);
        p.lineTo(19, 19);
        p.close();
        Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        fill.setStyle(Paint.Style.FILL);
        fill.setColor(Color.WHITE);
        Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(1.5f);
        stroke.setColor(Color.BLACK);
        c.drawPath(p, fill);
        c.drawPath(p, stroke);
        return bmp;
    }
}
