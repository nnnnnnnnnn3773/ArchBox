package com.archbox.desktop.turnip

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES20

/** One-shot EGL probe for the GPU renderer string (e.g. "Adreno (TM) 735"). Off the main thread. */
object GpuProbe {

    fun renderer(): String {
        var dpy = EGL14.EGL_NO_DISPLAY
        var ctx = EGL14.EGL_NO_CONTEXT
        var surf = EGL14.EGL_NO_SURFACE
        try {
            dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (dpy == EGL14.EGL_NO_DISPLAY) return ""
            val ver = IntArray(2)
            if (!EGL14.eglInitialize(dpy, ver, 0, ver, 1)) return ""
            val cfgAttribs = intArrayOf(
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_NONE,
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val num = IntArray(1)
            if (!EGL14.eglChooseConfig(dpy, cfgAttribs, 0, configs, 0, 1, num, 0) || num[0] == 0) return ""
            val cfg = configs[0] ?: return ""
            val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
            ctx = EGL14.eglCreateContext(dpy, cfg, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
            if (ctx == EGL14.EGL_NO_CONTEXT) return ""
            val surfAttribs = intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE)
            surf = EGL14.eglCreatePbufferSurface(dpy, cfg, surfAttribs, 0)
            if (surf == EGL14.EGL_NO_SURFACE) return ""
            if (!EGL14.eglMakeCurrent(dpy, surf, surf, ctx)) return ""
            return GLES20.glGetString(GLES20.GL_RENDERER) ?: ""
        } catch (t: Throwable) {
            return ""
        } finally {
            try {
                EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (surf != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, surf)
                if (ctx != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(dpy, ctx)
                if (dpy != EGL14.EGL_NO_DISPLAY) EGL14.eglTerminate(dpy)
            } catch (_: Throwable) {
            }
        }
    }
}
