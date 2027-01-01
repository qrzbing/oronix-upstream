package today.honkai.oronix.input;

import android.content.Context;
import android.content.SharedPreferences;
import today.honkai.oronix.core.PrefsStore;

/** IME, keybinding, KeyBridge and graphics tablet preferences. */
public final class InputPrefs {
    private static final Object KEYBINDINGS_LOCK = new Object();
    private static volatile KeybindingLogic.Config cachedKeybindings;

    private InputPrefs() {}

    public static String getImeMode(Context ctx) {
        return ImePolicyLogic.normalizeImeMode(
            PrefsStore.prefs(ctx).getString(PrefsStore.KEY_IME_MODE, ImePolicyLogic.IME_MODE_PAN));
    }

    public static void setImeMode(Context ctx, String v) {
        PrefsStore.prefs(ctx).edit().putString(
            PrefsStore.KEY_IME_MODE, ImePolicyLogic.normalizeImeMode(v)).apply();
    }

    public static boolean isImeDebugHudEnabled(Context ctx) {
        return PrefsStore.prefs(ctx).getBoolean(PrefsStore.KEY_IME_DEBUG_HUD, false);
    }

    public static void setImeDebugHudEnabled(Context ctx, boolean enabled) {
        PrefsStore.prefs(ctx).edit().putBoolean(PrefsStore.KEY_IME_DEBUG_HUD, enabled).apply();
    }

    public static String getLocalHwKbdImeWindowMode(Context ctx) {
        return ImePolicyLogic.normalizeHwKbdImeWindowMode(
            PrefsStore.prefs(ctx).getString(PrefsStore.KEY_LOCAL_HW_KBD_IME_WINDOW, ImePolicyLogic.DEFAULT_HW_KBD_IME_WIN));
    }

    public static void setLocalHwKbdImeWindowMode(Context ctx, String mode) {
        PrefsStore.prefs(ctx).edit().putString(
            PrefsStore.KEY_LOCAL_HW_KBD_IME_WINDOW, ImePolicyLogic.normalizeHwKbdImeWindowMode(mode)).apply();
    }

    public static KeybindingLogic.Config getKeybindings(Context ctx) {
        KeybindingLogic.Config cached = cachedKeybindings;
        if (cached != null) return cached;
        if (ctx == null) return KeybindingLogic.Config.DEFAULT;
        synchronized (KEYBINDINGS_LOCK) {
            cached = cachedKeybindings;
            if (cached != null) return cached;
            KeybindingLogic.Config decoded = KeybindingLogic.Config.decode(
                PrefsStore.prefs(ctx).getString(PrefsStore.KEY_KEYBINDINGS, ""));
            cachedKeybindings = decoded;
            return decoded;
        }
    }

    public static void setKeybindings(Context ctx, KeybindingLogic.Config cfg) {
        if (ctx == null) return;
        KeybindingLogic.Config effective = cfg != null ? cfg : KeybindingLogic.Config.DEFAULT;
        synchronized (KEYBINDINGS_LOCK) {
            cachedKeybindings = effective;
            String encoded = effective.encode();
            SharedPreferences.Editor ed = PrefsStore.prefs(ctx).edit();
            if (encoded.isEmpty()) {
                ed.remove(PrefsStore.KEY_KEYBINDINGS);
            } else {
                ed.putString(PrefsStore.KEY_KEYBINDINGS, encoded);
            }
            ed.apply();
        }
    }

    public static void resetKeybindings(Context ctx) {
        setKeybindings(ctx, KeybindingLogic.Config.DEFAULT);
    }

    public static String getKeyBridgeScope(Context ctx) {
        return ctx != null
            ? KeyBridgeLogic.normalizeScope(
                PrefsStore.prefs(ctx).getString(PrefsStore.KEY_KEYBRIDGE_SCOPE, KeyBridgeLogic.DEFAULT_SCOPE))
            : KeyBridgeLogic.DEFAULT_SCOPE;
    }

    public static void setKeyBridgeScope(Context ctx, String scope) {
        if (ctx != null) {
            PrefsStore.prefs(ctx).edit().putString(
                PrefsStore.KEY_KEYBRIDGE_SCOPE, KeyBridgeLogic.normalizeScope(scope)).apply();
        }
    }

    public static String getExtTabletMode(Context ctx) {
        return GraphicsTabletLogic.normalizeMode(
            PrefsStore.prefs(ctx).getString(PrefsStore.KEY_EXT_TABLET_MODE, GraphicsTabletLogic.DEFAULT_MODE));
    }

    public static void setExtTabletMode(Context ctx, String mode) {
        PrefsStore.prefs(ctx).edit().putString(
            PrefsStore.KEY_EXT_TABLET_MODE, GraphicsTabletLogic.normalizeMode(mode)).apply();
    }

    public static boolean isExtTabletForceProportions(Context ctx) {
        return PrefsStore.prefs(ctx).getBoolean(
            PrefsStore.KEY_EXT_TABLET_PROPORTIONS, GraphicsTabletLogic.DEFAULT_FORCE_PROPORTIONS);
    }

    public static void setExtTabletForceProportions(Context ctx, boolean v) {
        PrefsStore.prefs(ctx).edit().putBoolean(PrefsStore.KEY_EXT_TABLET_PROPORTIONS, v).apply();
    }

    public static float getExtTabletAreaScale(Context ctx) {
        return GraphicsTabletLogic.clampAreaScale(
            PrefsStore.prefs(ctx).getFloat(PrefsStore.KEY_EXT_TABLET_AREA_SCALE, GraphicsTabletLogic.DEFAULT_AREA_SCALE));
    }

    public static void setExtTabletAreaScale(Context ctx, float scale) {
        PrefsStore.prefs(ctx).edit().putFloat(
            PrefsStore.KEY_EXT_TABLET_AREA_SCALE, GraphicsTabletLogic.clampAreaScale(scale)).apply();
    }

    public static String getExtTabletCursorStyle(Context ctx) {
        return GraphicsTabletLogic.normalizeCursorStyle(
            PrefsStore.prefs(ctx).getString(PrefsStore.KEY_EXT_TABLET_CURSOR_STYLE, GraphicsTabletLogic.DEFAULT_CURSOR_STYLE));
    }

    public static void setExtTabletCursorStyle(Context ctx, String style) {
        PrefsStore.prefs(ctx).edit().putString(
            PrefsStore.KEY_EXT_TABLET_CURSOR_STYLE, GraphicsTabletLogic.normalizeCursorStyle(style)).apply();
    }

    public static boolean isExtTabletLeftHanded(Context ctx) {
        return PrefsStore.prefs(ctx).getBoolean(
            PrefsStore.KEY_EXT_TABLET_LEFT_HANDED, GraphicsTabletLogic.DEFAULT_LEFT_HANDED);
    }

    public static void setExtTabletLeftHanded(Context ctx, boolean v) {
        PrefsStore.prefs(ctx).edit().putBoolean(PrefsStore.KEY_EXT_TABLET_LEFT_HANDED, v).apply();
    }

    public static boolean isExtTabletHideDockInPenOnly(Context ctx) {
        return PrefsStore.prefs(ctx).getBoolean(
            PrefsStore.KEY_EXT_TABLET_HIDE_DOCK, GraphicsTabletLogic.DEFAULT_HIDE_DOCK_IN_PEN_ONLY);
    }

    public static void setExtTabletHideDockInPenOnly(Context ctx, boolean v) {
        PrefsStore.prefs(ctx).edit().putBoolean(PrefsStore.KEY_EXT_TABLET_HIDE_DOCK, v).apply();
    }
}
