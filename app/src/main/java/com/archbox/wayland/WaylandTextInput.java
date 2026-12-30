package com.archbox.wayland;

import android.app.Activity;
import android.content.Context;
import android.content.res.Configuration;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.Log;
import android.view.KeyEvent;
import android.view.SurfaceView;
import android.view.View;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;

/**
 * Мягкая клавиатура для Wayland-гостя (zwp_text_input_v3). Клавиши по-прежнему идут путём
 * wl_keyboard; здесь добавляется {@link InputConnection} на SurfaceView композитора, пока
 * программа принимает IME-текст, чтобы закоммиченный и компонующийся текст уходил гостю
 * именно текстом. Клавиатура показывается, только если программа также сообщила прямоугольник
 * каретки и нет аппаратной клавиатуры, и скрывается снова, когда текстовый ввод заканчивается,
 * если пользователь не открыл её своим тумблером.
 *
 * Адаптация: пакет переименован в com.archbox.wayland, логика оригинала не менялась.
 */
public final class WaylandTextInput implements WaylandCompositor.TextInputListener {
    private static final String TAG = "WaylandTextInput";

    /** SurfaceView композитора, способный хостить InputConnection мягкой клавиатуры. */
    public static final class SurfaceInputView extends SurfaceView {
        private WaylandTextInput owner;

        public SurfaceInputView(Context context) { super(context); }

        @Override public boolean onCheckIsTextEditor() { return owner != null && owner.textMode(); }

        @Override
        public InputConnection onCreateInputConnection(EditorInfo outAttrs) {
            if (owner == null || !owner.textMode()) return null; // key-event mode
            outAttrs.inputType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
            outAttrs.imeOptions = EditorInfo.IME_ACTION_NONE | EditorInfo.IME_FLAG_NO_FULLSCREEN
                    | EditorInfo.IME_FLAG_NO_EXTRACT_UI;
            outAttrs.initialSelStart = 0;
            outAttrs.initialSelEnd = 0;
            return owner.new GuestInputConnection(this);
        }
    }

    private final Activity activity;
    private final SurfaceInputView view;
    private final InputMethodManager imm;
    private final Handler main = new Handler(Looper.getMainLooper());
    private boolean textActive;        // программа принимает IME-текст
    private boolean caretKnown;        // она сообщила прямоугольник каретки
    private boolean autoShown;         // клавиатуру открыли мы сами
    private boolean userForced;        // клавиатуру открыл тумблер приложения
    private View focusBefore;          // у кого был фокус до захвата его для IME

    public WaylandTextInput(Activity activity, SurfaceInputView view) {
        this.activity = activity;
        this.view = view;
        this.imm = (InputMethodManager) activity.getSystemService(Context.INPUT_METHOD_SERVICE);
        view.owner = this;
        // Не фокусируемо, пока не нужен IME: зафокусированный SurfaceView забрал бы
        // движение джойстика/D-pad у остальных вьюх приложения (фреймворк роутит motion по фокусу).
        view.setFocusable(false);
        view.setFocusableInTouchMode(false);
    }

    /** Текстовый IME-режим: только когда программа и включила ввод, и поставила каретку. Без
     *  каретки клавиатура остаётся в key-режиме, чтобы приложение получало события клавиш,
     *  а не IME-строки. */
    boolean textMode() { return textActive && caretKnown; }

    public void start() { WaylandCompositor.setTextInputListener(this); }

    public void stop() { WaylandCompositor.setTextInputListener(null); }

    /** Пользователь нажал тумблер клавиатуры приложения: зеркалим состояние, автоскрытие отменяем. */
    public void onUserToggledKeyboard() {
        userForced = !userForced;
        autoShown = false;
        if (userForced && textMode() && !view.hasFocus()) takeFocus();
        else if (!userForced && !autoShown) giveFocusBack();
    }

    private boolean hardwareKeyboardPresent() {
        Configuration c = activity.getResources().getConfiguration();
        return c.keyboard == Configuration.KEYBOARD_QWERTY
                && c.hardKeyboardHidden == Configuration.HARDKEYBOARDHIDDEN_NO;
    }

    private void takeFocus() {
        View cur = activity.getCurrentFocus();
        if (cur != view) focusBefore = cur;
        view.setFocusable(true);
        view.setFocusableInTouchMode(true);
        view.requestFocus();
    }

    private void giveFocusBack() {
        view.setFocusable(false);
        view.setFocusableInTouchMode(false);
        if (focusBefore != null && focusBefore.isAttachedToWindow()) focusBefore.requestFocus();
        focusBefore = null;
    }

    @Override
    public void onTextInput(boolean enabled, String program, int x, int y, int w, int h) {
        main.post(() -> {
            boolean wasTextMode = textMode();
            textActive = enabled;
            caretKnown = enabled && w > 0 && h > 0;
            if (textMode() && !wasTextMode) {
                if (!autoShown && !userForced && !hardwareKeyboardPresent()) {
                    takeFocus();
                    if (imm != null && imm.showSoftInput(view, 0)) autoShown = true;
                    Log.i(TAG, "keyboard shown for " + program);
                } else if (userForced) {
                    takeFocus();                       /* клавиатура пользователя переключается в текст */
                }
                if (imm != null) imm.restartInput(view);
            } else if (!textMode() && wasTextMode) {
                if (autoShown) {
                    if (imm != null) imm.hideSoftInputFromWindow(view.getWindowToken(), 0);
                    autoShown = false;
                    Log.i(TAG, "keyboard hidden");
                }
                giveFocusBack();                       /* обратно в key-режим тому, у кого был фокус */
                if (imm != null) imm.restartInput(view);
            }
        });
    }

    /** Напечатанное IME уходит гостю текстом; посланные им клавиши идут путём wl_keyboard. */
    final class GuestInputConnection extends BaseInputConnection {
        private String composing;

        GuestInputConnection(View target) { super(target, true); }

        @Override
        public boolean commitText(CharSequence text, int newCursorPosition) {
            composing = null;
            WaylandCompositor.textInputCommit(text == null ? "" : text.toString());
            return true;
        }

        @Override
        public boolean setComposingText(CharSequence text, int newCursorPosition) {
            composing = text == null ? "" : text.toString();
            WaylandCompositor.textInputPreedit(composing, -1);
            return true;
        }

        @Override
        public boolean setComposingRegion(int start, int end) { return true; }

        @Override
        public boolean finishComposingText() {
            if (composing != null && !composing.isEmpty()) WaylandCompositor.textInputCommit(composing);
            else if (composing != null) WaylandCompositor.textInputPreedit("", 0);
            composing = null;
            return true;
        }

        @Override
        public boolean deleteSurroundingText(int beforeLength, int afterLength) {
            composing = null;
            WaylandCompositor.textInputDelete(beforeLength, afterLength);
            return true;
        }

        @Override
        public boolean deleteSurroundingTextInCodePoints(int beforeLength, int afterLength) {
            return deleteSurroundingText(beforeLength, afterLength);
        }

        @Override
        public boolean sendKeyEvent(KeyEvent event) {
            return activity.dispatchKeyEvent(event);
        }

        @Override
        public boolean performEditorAction(int actionCode) {
            long t = System.currentTimeMillis();
            activity.dispatchKeyEvent(new KeyEvent(t, t, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 0));
            activity.dispatchKeyEvent(new KeyEvent(t, t, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER, 0));
            return true;
        }

        @Override
        public CharSequence getTextBeforeCursor(int n, int flags) { return ""; }

        @Override
        public CharSequence getTextAfterCursor(int n, int flags) { return ""; }

        @Override
        public CharSequence getSelectedText(int flags) { return null; }
    }
}
