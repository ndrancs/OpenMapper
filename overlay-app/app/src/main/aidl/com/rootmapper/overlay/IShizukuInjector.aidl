package com.rootmapper.overlay;

interface IShizukuInjector {
    void destroy() = 16777114;
    boolean injectTouch(long downTime, long eventTime, int action, int pointerCount, in int[] ids, in float[] xs, in float[] ys) = 1;
    boolean injectKey(int keyCode, int action) = 2;
    String getWindowState() = 3;
}
