package com.floaty.app;

import android.content.Context;
import android.content.ContextWrapper;

/** Makes the shell process look like com.android.shell so DisplayManager accepts our calls. */
public class FakeContext extends ContextWrapper {
    public FakeContext(Context base) { super(base); }

    @Override public String getPackageName() { return "com.android.shell"; }

    // No @Override on purpose: hidden API, overrides at runtime when present.
    public String getOpPackageName() { return "com.android.shell"; }
}
