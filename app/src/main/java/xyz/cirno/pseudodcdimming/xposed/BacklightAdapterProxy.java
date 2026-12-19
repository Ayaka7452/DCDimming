package xyz.cirno.pseudodcdimming.xposed;

import java.lang.reflect.Method;

public class BacklightAdapterProxy {
    private final Object adapter;
    private final Method setBacklightMethod;
    private volatile Object[] tailArgs;

    public BacklightAdapterProxy(Object adapter, Method setBacklightMethod) {
        this.adapter = adapter;
        this.setBacklightMethod = setBacklightMethod;
    }

    // Called from the setBacklight hook so vendor-specific trailing arguments
    // (HyperOS galleryHdrBoost, Samsung int/int) can be replayed unchanged.
    public void updateTailArgs(Object[] args) {
        int extra = setBacklightMethod.getParameterTypes().length - 4;
        if (extra <= 0 || args == null || args.length < 4 + extra) return;
        Object[] tail = new Object[extra];
        System.arraycopy(args, 4, tail, 0, extra);
        tailArgs = tail;
    }

    public void setBacklight(float sdrBacklight, float sdrNits, float backlight, float nits) {
        try {
            int n = setBacklightMethod.getParameterTypes().length;
            Object[] args = new Object[n];
            args[0] = sdrBacklight;
            args[1] = sdrNits;
            args[2] = backlight;
            args[3] = nits;
            if (n > 4) {
                Object[] tail = tailArgs;
                Class<?>[] pt = setBacklightMethod.getParameterTypes();
                for (int i = 4; i < n; i++) {
                    if (tail != null && i - 4 < tail.length) {
                        args[i] = tail[i - 4];
                    } else if (pt[i] == int.class) {
                        args[i] = 0;
                    } else if (pt[i] == boolean.class) {
                        args[i] = false;
                    }
                }
            }
            setBacklightMethod.invoke(adapter, args);
        } catch (Exception e) {
            // ignore
        }
    }
}
