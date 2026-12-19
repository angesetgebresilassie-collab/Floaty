package com.floaty.app;

import android.view.Surface;
import android.view.MotionEvent;

interface IUserService {
    void destroy() = 16777114;
    int createDisplay(in Surface surface, int width, int height, int dpi) = 1;
    void releaseDisplay(int displayId) = 2;
    String launch(int displayId, String component) = 3;
    oneway void injectTouch(int displayId, in MotionEvent event) = 4;
    String diagnose(int displayId, String pkg) = 5;
    String trace() = 6;
    String launchFreeform(String component, String pkg, int left, int top, int right, int bottom) = 7;
    String resizeTask(int taskId, int left, int top, int right, int bottom) = 8;
    void forceStop(String pkg) = 9;
}
