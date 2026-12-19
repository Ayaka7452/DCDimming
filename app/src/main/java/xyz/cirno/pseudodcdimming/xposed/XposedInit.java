package xyz.cirno.pseudodcdimming.xposed;

import android.content.pm.IPackageManager;
import android.os.Binder;
import android.os.Build;
import android.os.IBinder;
import android.os.Parcel;
import android.os.Parcelable;
import android.os.ServiceManager;
import android.util.Log;

import java.lang.reflect.Method;
import java.util.Locale;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;
import xyz.cirno.pseudodcdimming.BacklightRequest;
import xyz.cirno.pseudodcdimming.BuildConfig;
import xyz.cirno.pseudodcdimming.IBacklightOverrideService;
import xyz.cirno.pseudodcdimming.ServiceDiscovery;
import xyz.cirno.pseudodcdimming.ServiceDiscoveryResult;

public class XposedInit implements IXposedHookLoadPackage {
    private static final String TAG = "PseudoDcBacklight.Xposed";
    private static final String ATTACHED_IS_INTERNAL = "xyz.cirno.pseudodcbacklight.isInternal";
    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) throws Throwable {
        if ("android".equals(lpparam.packageName)) {
            handleLoadSystemServer(lpparam);
        }
    }

    private void handleLoadSystemServer(XC_LoadPackage.LoadPackageParam lpparam) {
        final var classLoader = lpparam.classLoader;

        if (Build.VERSION.SDK_INT >= 34) {
            DisplayControlProxy.initialize(classLoader);
        }

        final var overrideService = new BacklightOverrideService(classLoader);

        final var localDisplayDevice = XposedHelpers.findClass("com.android.server.display.LocalDisplayAdapter$LocalDisplayDevice", classLoader);

        final var backlightAdapter = XposedHelpers.findClass("com.android.server.display.LocalDisplayAdapter$BacklightAdapter", classLoader);

        final var localDisplayAdapter = XposedHelpers.findClass( "com.android.server.display.LocalDisplayAdapter", classLoader);

        // setBacklight signature varies by vendor:
        //   AOSP:          (float sdrBacklight, float sdrNits, float backlight, float nits)
        //   HyperOS 2:     (float, float, float, float, boolean galleryHdrBoost)
        //   Samsung OneUI: (float, float, float, float, int, int)
        // Pick any setBacklight whose first 4 params are floats, preferring the one with the
        // most parameters (vendor overloads are added rather than replacing the AOSP signature).
        Method backlightAdapter_setBacklight_hookTarget = null;
        for (Method m : backlightAdapter.getDeclaredMethods()) {
            if (!"setBacklight".equals(m.getName())) continue;
            Class<?>[] pt = m.getParameterTypes();
            if (pt.length < 4
                    || pt[0] != float.class || pt[1] != float.class
                    || pt[2] != float.class || pt[3] != float.class) continue;
            if (backlightAdapter_setBacklight_hookTarget == null
                    || pt.length > backlightAdapter_setBacklight_hookTarget.getParameterTypes().length) {
                backlightAdapter_setBacklight_hookTarget = m;
            }
        }
        if (backlightAdapter_setBacklight_hookTarget == null) {
            Log.e(TAG, "setBacklight not found on BacklightAdapter; aborting hook");
            return;
        }
        Log.i(TAG, "setBacklight hook target: " + backlightAdapter_setBacklight_hookTarget);
        final Method setBacklightTarget = backlightAdapter_setBacklight_hookTarget;

        XposedHelpers.findAndHookConstructor(localDisplayDevice,
            localDisplayAdapter,     // [surrounding this]
            IBinder.class,     // displayToken
            long.class,        // physicalDisplayId
            "android.view.SurfaceControl$StaticDisplayInfo",       // staticDisplayInfo
            "android.view.SurfaceControl$DynamicDisplayInfo",      // dynamicInfo
            "android.view.SurfaceControl$DesiredDisplayModeSpecs", // modeSpecs
            boolean.class,     // isDefaultDisplay
            new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                    if (param.hasThrowable()) {
                        return;
                    }
                    // param.args[3] = StaticDisplayInfo, param.args[6] = isDefaultDisplay
                    if (!isInternalDisplay(param.args[3], (boolean)param.args[6])) return;
                    final var displayDeviceConfig = new DisplayDeviceConfigProxy(XposedHelpers.callMethod(param.thisObject,"getDisplayDeviceConfig"));
                    overrideService.lateInitialize(displayDeviceConfig);
                }
            }
        );
        // Some vendor builds (e.g. Samsung One UI 8) strip the BacklightAdapter
        // constructor via R8, so this hook target may not exist. degrade gracefully.
        try {
            XposedHelpers.findAndHookConstructor(backlightAdapter,
                    IBinder.class,
                    boolean.class,
                    XposedHelpers.findClass("com.android.server.display.LocalDisplayAdapter$SurfaceControlProxy", classLoader),
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                            if (param.hasThrowable()) {
                                return;
                            }
                            final var token = (IBinder)param.args[0];
                            final var staticInfo = SurfaceControlCompat.getStaticDisplayInfo(token);
                            if (staticInfo == null) return;
                            XposedHelpers.setAdditionalInstanceField(
                                    param.thisObject,
                                    ATTACHED_IS_INTERNAL,
                                    staticInfo.isInternal
                            );
                            if (staticInfo.isInternal) {
                                overrideService.backlightAdapter = new BacklightAdapterProxy(param.thisObject, setBacklightTarget);
                            }
                        }
                    });
        } catch (Throwable t) {
            Log.i(TAG, "BacklightAdapter constructor hook unavailable, relying on setBacklight fallback", t);
        }

        XposedBridge.hookMethod(backlightAdapter_setBacklight_hookTarget, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                // void setBacklight(float sdrBacklight, float sdrNits, float backlight, float nits, [vendor args...])
                final var isInternal = XposedHelpers.getAdditionalInstanceField(param.thisObject, ATTACHED_IS_INTERNAL);
                // No constructor hook -> no collected flag. Fall back to treating this adapter as
                // internal. On phones the primary backlight adapter is the built-in display.
                if (isInternal != null && !((boolean)isInternal)) return;

                // Lazy-bind the adapter proxy when the constructor hook was unavailable, so
                // preference changes can still refresh brightness immediately.
                if (overrideService.backlightAdapter == null) {
                    overrideService.backlightAdapter = new BacklightAdapterProxy(param.thisObject, setBacklightTarget);
                }
                overrideService.backlightAdapter.updateTailArgs(param.args);

                final var requestSdrBacklight = (float)param.args[0];
                final var requestSdrNits = (float)param.args[1];
                final var requestBacklight = (float)param.args[2];
                final var requestNits = (float)param.args[3];

                var request = new BacklightRequest(requestSdrBacklight, requestSdrNits, requestBacklight, requestNits);

                var prevOverride = overrideService.getLastBacklightOverrideState();
                var overrideState = overrideService.getOverrideBacklightAndGain(request);

                var overrideBacklight = overrideState.overrideRequest;
                param.args[0] = overrideBacklight.sdrBacklightLevel;
                param.args[1] = overrideBacklight.sdrBacklightNits;
                param.args[2] = overrideBacklight.backlightLevel;
                param.args[3] = overrideBacklight.backlightNits;
                // HyperOS 2: leave galleryHdrBoost argument unchanged
                Log.d(TAG, String.format(Locale.ROOT, "setBacklight(%f->%f, %f->%f, %f->%f, %f->%f)",
                        requestSdrBacklight,
                        overrideBacklight.sdrBacklightLevel,
                        requestSdrNits,
                        overrideBacklight.sdrBacklightNits,
                        requestBacklight,
                        overrideBacklight.backlightLevel,
                        requestNits,
                        overrideBacklight.backlightNits));

                if (overrideBacklight.backlightLevel > prevOverride.overrideRequest.backlightLevel) {
                    // increased hardware brightness:
                    // set gain -> darker
                    // set brightness -> brighter
                    param.getExtra().putFloat("setGainAfterBrightness", -1.0f);
                    overrideService.setTransformGain(overrideState.gain);
                } else {
                    // decreased hardware brightness:
                    // set brightness -> darker
                    // set gain -> brighter
                    // a dark spike is more acceptable than a bright spike
                    param.getExtra().putFloat("setGainAfterBrightness", overrideState.gain);
                }
            }

            @Override
            protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                if (param.hasThrowable()) {
                    return;
                }
                var lateGain = param.getExtra().getFloat("setGainAfterBrightness", -1.0f);
                if (lateGain > 0.0f) {
                    overrideService.setTransformGain(lateGain);
                }
                overrideService.notifyAllListeners();
            }
        });

        final var binderServiceClass = XposedHelpers.findClass("com.android.server.display.DisplayManagerService$BinderService", classLoader);
        XposedHelpers.findAndHookMethod("android.hardware.display.IDisplayManager$Stub", classLoader,
            "onTransact",
            int.class, Parcel.class, Parcel.class, int.class,
            new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                    if (!param.thisObject.getClass().equals(binderServiceClass)) return;

                    final int code = (int)param.args[0];

                    if (code != ServiceDiscovery.TRANSACTION_SERVICE_DISCOVERY) return;

                    final Parcel data = (Parcel)param.args[1];
                    final Parcel reply = (Parcel)param.args[2];
                    final int flags = (int)param.args[3];


                    final var pmb = ServiceManager.getService("package");
                    // PMS not initialized yet, skip hook.
                    if (pmb == null) return;

                    final int uid = Binder.getCallingUid();
                    final var pm = IPackageManager.Stub.asInterface(pmb);
                    final var callingpackage = pm.getNameForUid(uid);

                    if (!BuildConfig.APPLICATION_ID.equals(callingpackage)) return;

                    if (code == ServiceDiscovery.TRANSACTION_SERVICE_DISCOVERY) {
                        if (reply == null) {
                            param.setResult(false);
                            return;
                        }
                        final var response = new ServiceDiscoveryResult();
                        response.version = IBacklightOverrideService.VERSION;
                        response.service = overrideService.binderService.asBinder();
                        response.writeToParcel(reply, Parcelable.PARCELABLE_WRITE_RETURN_VALUE);
                        param.setResult(true);
                    }
                }
            });
    }

    private static boolean isInternalDisplay(Object staticInfo, boolean isDefaultDisplay) {
        if (staticInfo == null) return isDefaultDisplay;
        try {
            return XposedHelpers.getBooleanField(staticInfo, "isInternal");
        } catch (Throwable t) {
            return isDefaultDisplay;
        }
    }
}
