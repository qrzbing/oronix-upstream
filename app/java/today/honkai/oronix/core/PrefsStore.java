package today.honkai.oronix.core;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Environment;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;

/** Shared preference keys and domain-independent access to Oronix settings. */
public final class PrefsStore {
    static final String PREFS = "oronix_prefs";
    private static final String SECRET_PREFS = "oronix_secrets";
    private static final String KEY_GITHUB_TOKEN = "github_token";

    /* --- General / Theme / Language / Storage & Reliability Hints --- */
    static final String KEY_BINDS = "binds";
    static final String KEY_LANG = "lang";
    static final String KEY_APP_LANG = "app_lang";
    static final String KEY_THEME = "theme";
    static final String KEY_TURNIP_HINT_DISMISSED = "turnip_hint_dismissed";
    static final String KEY_STORAGE_HINT_DISMISSED = "storage_hint_dismissed";
    static final String KEY_BATTERY_HINT_DISMISSED = "battery_hint_dismissed";
    static final String KEY_KEEP_CPU_AWAKE = "keep_cpu_awake";

    public static final String THEME_SYSTEM = "system";
    public static final String THEME_LIGHT = "light";
    public static final String THEME_DARK = "dark";
    public static final String DEFAULT_FONTS_BIND = "/system/fonts:/usr/share/fonts/android";

    /* --- Mirror / Network / Proxy / GitHub Mirror --- */
    static final String KEY_MIRROR = "mirror";
    static final String KEY_PROXY = "proxy";
    static final String KEY_CUSTOM_MIRRORS = "custom_mirrors";
    static final String KEY_EXTRA_CACHES = "nix_extra_caches";
    static final String KEY_SYNC_MIRRORS = "sync_mirrors";
    static final String KEY_USER_AGENT = "user_agent";
    static final String KEY_GITHUB_MIRROR = "github_mirror";
    static final String KEY_GITHUB_MIRROR_MODE = "github_mirror_mode";

    /* --- Display / Viewport / HUD / External Display --- */
    public static final String KEY_STATUS_BAR_MODE = "wayland_status_bar";
    public static final String KEY_CUTOUT_MAX_DP = "wayland_cutout_max_dp";
    public static final String KEY_IME_MODE = "wayland_ime_mode";
    public static final String KEY_BACK_MODE = "wayland_back_mode";
    static final String KEY_HUD_ENABLED = "wayland_hud_enabled";
    public static final String KEY_HUD_POSITION = "wayland_hud_position";

    public static final String KEY_EXT_DISPLAY_MODE = "ext_display_mode";
    static final String KEY_EXT_AUTO_PROJECT = "ext_display_auto_project";
    public static final String KEY_EXT_RESOLUTION = "ext_display_resolution";
    static final String KEY_EXT_OLED_DIM = "ext_display_oled_dim";
    static final String KEY_EXT_MOD_BAR_RIGHT = "ext_display_mod_bar_right";
    public static final String KEY_EXT_DOCK_POS = "ext_display_dock_pos";
    public static final String KEY_EXT_HW_KBD_MODE = "ext_display_hw_kbd_mode";
    public static final String KEY_LOCAL_HW_KBD_MODE = "wayland_local_hw_kbd_mode";
    public static final String KEY_LOCAL_HW_KBD_IME_WINDOW = "wayland_local_hw_kbd_ime_window";
    public static final String KEY_IME_DEBUG_HUD = "wayland_ime_debug_hud";
    public static final String KEY_FILE_DIALOG_MODE = "file_dialog_mode";
    public static final String KEY_EXT_FILE_DIALOG = "ext_display_file_dialog";

    /* --- Input / Trackpad / Modifier Rail / Tablet / Gamepad --- */
    public static final String TOUCH_MODE_DIRECT = "direct";
    public static final String TOUCH_MODE_TRACKPAD = "trackpad";
    static final String KEY_TOUCH_MODE = "wayland_touch_mode";
    static final String KEY_TRACKPAD_SENSITIVITY = "wayland_trackpad_sensitivity";
    static final String KEY_TRACKPAD_NATURAL_SCROLL = "wayland_trackpad_natural_scroll";
    static final String KEY_TRACKPAD_TAP_CLICK = "wayland_trackpad_tap_click";
    static final String KEY_MOD_RAIL_ENABLED = "wayland_mod_rail_enabled";
    static final String KEY_MOD_RAIL_RIGHT = "wayland_mod_rail_right";
    static final String KEY_MOD_RAIL_Y = "wayland_mod_rail_y";
    static final String KEY_THREE_FINGER_MMB = "wayland_three_finger_mmb";
    public static final String KEY_KEYBINDINGS = "wayland_keybindings";
    public static final String KEY_KEYBRIDGE_SCOPE = "keybridge_scope";
    static final String KEY_USB_BRIDGE_ENABLED = "usb_bridge_enabled";
    static final String KEY_USB_PER_INSTANCE_MIGRATED = "usb_per_instance_migrated";
    static final String KEY_USB_STORAGE_MOUNT = "usb_storage_mount";
    static final String KEY_USB_SDL_HID_LIBUSB = "usb_sdl_hid_libusb";
    static final String KEY_API_BRIDGE_ENABLED = "api_bridge_enabled";
    static final String KEY_API_TERMUX_COMPAT = "api_termux_compat";
    static final String KEY_GAMEPAD_ENABLED = "gamepad_enabled";
    static final String KEY_GAMEPAD_RUMBLE_ENABLED = "gamepad_rumble_enabled";
    public static final String KEY_AUDIO_FOCUS_POLICY = "audio_focus_policy";
    static final String KEY_MIC_ENABLED = "audio_mic_enabled";
    public static final String KEY_MIC_PRESET = "audio_mic_preset";
    public static final String KEY_EXT_TABLET_MODE = "ext_tablet_mode";
    public static final String KEY_EXT_TABLET_PROPORTIONS = "ext_tablet_proportions";
    public static final String KEY_EXT_TABLET_AREA_SCALE = "ext_tablet_area_scale";
    public static final String KEY_EXT_TABLET_CURSOR_STYLE = "ext_tablet_cursor_style";
    public static final String KEY_EXT_TABLET_LEFT_HANDED = "ext_tablet_left_handed";
    public static final String KEY_EXT_TABLET_HIDE_DOCK = "ext_tablet_hide_dock";
    static final String KEY_EXT_STYLUS_SEEN = "ext_stylus_seen";

    /* --- GPU / Turnip / Compat --- */
    static final String KEY_VK_ICD = "vk_icd";
    static final String KEY_ZINK = "zink";
    private static final String KEY_EXPERIMENTAL_VGBM = "experimental_vgbm";
    static final String KEY_COMPAT_GLYCIN = "compat_glycin";
    static final String KEY_COMPAT_SANDBOX = "compat_sandbox";
    static final String KEY_ALLOW_DATA_CONTROL = "allow_data_control";
    public static final String KEY_HOST_TURNIP_PENDING = "host_turnip_pending_sha";
    public static final String KEY_HOST_TURNIP_BLOCKED = "host_turnip_blocked_sha";
    public static final String KEY_HOST_TURNIP_ERR = "host_turnip_err";
    static final String KEY_HOST_GPU_MODE = "host_gpu_mode";
    public static final String KEY_HOST_SYSVK_PENDING = "host_sysvk_pending";
    public static final String KEY_HOST_SYSVK_BLOCKED_FP = "host_sysvk_blocked_fp";
    public static final String KEY_HOST_SYSVK_BLOCKED_ERR = "host_sysvk_blocked_err";
    public static final String KEY_DIAG_UPLOAD_URL = "diag_upload_url";

    /* --- Update & Component Hub --- */
    static final String KEY_AUTO_CHECK_UPDATES = "auto_check_updates";
    static final String KEY_UPDATES_WIFI_ONLY = "updates_wifi_only";
    static final String KEY_LAST_UPDATE_CHECK_MS = "last_update_check_ms";
    static final String KEY_SKIPPED_UPDATE_VERSIONS = "skipped_update_versions";
    static final String KEY_DISMISSED_HOME_UPDATE_FP = "dismissed_home_update_fp";
    private static final Object SKIP_VERSIONS_LOCK = new Object();

    private PrefsStore() {}

    public static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static SharedPreferences secretPrefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(SECRET_PREFS, Context.MODE_PRIVATE);
    }

    /* ======================== GENERAL / THEME / LANG / BINDS ======================== */

    public static String getLang(Context ctx) { return GuestConfigLogic.sanitizeLang(prefs(ctx).getString(KEY_LANG, "")); }
    public static void setLang(Context ctx, String v) { prefs(ctx).edit().putString(KEY_LANG, GuestConfigLogic.sanitizeLang(v)).apply(); }

    public static String getAppLang(Context ctx) { return I18n.normalizeConfiguredTag(prefs(ctx).getString(KEY_APP_LANG, "")); }
    public static void setAppLang(Context ctx, String v) { prefs(ctx).edit().putString(KEY_APP_LANG, I18n.normalizeConfiguredTag(v)).apply(); }

    public static String appLangLabel(Context ctx) {
        String cfg = getAppLang(ctx);
        I18n.LangInfo cur = I18n.findLanguage(I18n.effectiveTag());
        String curName = cur != null ? cur.nativeName : I18n.effectiveTag();
        return cfg.isEmpty() ? I18n.t(S.settings_app_lang_system_summary, curName) : curName;
    }

    public static String getTheme(Context ctx) { return prefs(ctx).getString(KEY_THEME, THEME_SYSTEM); }
    public static void setTheme(Context ctx, String v) { prefs(ctx).edit().putString(KEY_THEME, v).apply(); }

    static String themeLabel(String t) {
        if (THEME_LIGHT.equals(t)) return I18n.t(S.distro_theme_light);
        if (THEME_DARK.equals(t)) return I18n.t(S.distro_theme_dark);
        return I18n.t(S.common_follow_system);
    }

    public static String defaultBinds() {
        return Environment.getExternalStorageDirectory().getAbsolutePath() + ":/mnt/sdcard\n"
            + DEFAULT_FONTS_BIND;
    }

    public static String getBindsRaw(Context ctx) {
        SharedPreferences sp = prefs(ctx);
        return sp.contains(KEY_BINDS) ? sp.getString(KEY_BINDS, "") : defaultBinds();
    }

    public static void setBindsRaw(Context ctx, String v) { prefs(ctx).edit().putString(KEY_BINDS, v != null ? v : "").apply(); }

    public static String[] parseBinds(String raw) {
        if (raw == null || raw.isEmpty()) return new String[0];
        List<String> out = new ArrayList<>();
        for (String line : raw.split("\\r?\\n")) {
            if (line.trim().startsWith("#")) continue;
            GuestConfigLogic.BindEntry e = GuestConfigLogic.BindEntry.parse(line);
            if (e != null) out.add(e.spec());
        }
        return out.toArray(new String[0]);
    }

    public static boolean isTurnipHintDismissed(Context ctx) { return prefs(ctx).getBoolean(KEY_TURNIP_HINT_DISMISSED, false); }
    public static void setTurnipHintDismissed(Context ctx, boolean v) { prefs(ctx).edit().putBoolean(KEY_TURNIP_HINT_DISMISSED, v).apply(); }
    public static boolean isStorageHintDismissed(Context ctx) { return prefs(ctx).getBoolean(KEY_STORAGE_HINT_DISMISSED, false); }
    public static void setStorageHintDismissed(Context ctx, boolean v) { prefs(ctx).edit().putBoolean(KEY_STORAGE_HINT_DISMISSED, v).apply(); }
    public static boolean isBatteryHintDismissed(Context ctx) { return prefs(ctx).getBoolean(KEY_BATTERY_HINT_DISMISSED, false); }
    public static void setBatteryHintDismissed(Context ctx, boolean v) { prefs(ctx).edit().putBoolean(KEY_BATTERY_HINT_DISMISSED, v).apply(); }

    public static boolean isKeepCpuAwakeEnabled(Context ctx) {
        return ctx != null && prefs(ctx).getBoolean(KEY_KEEP_CPU_AWAKE, false);
    }

    public static void setKeepCpuAwakeEnabled(Context ctx, boolean enabled) {
        if (ctx == null) return;
        prefs(ctx).edit().putBoolean(KEY_KEEP_CPU_AWAKE, enabled).apply();
    }

    /* ======================== MIRROR / NETWORK / PROXY ======================== */

    public static String getMirror(Context ctx) {
        String id = prefs(ctx).getString(KEY_MIRROR, null);
        return id != null ? id : MirrorsLogic.active().defaultMirrorId(I18n.effectiveTag());
    }
    public static void setMirror(Context ctx, String v) { prefs(ctx).edit().putString(KEY_MIRROR, v).apply(); }
    /** Returns to the default mirror for the app language. */
    public static void clearMirror(Context ctx) { prefs(ctx).edit().remove(KEY_MIRROR).apply(); }
    public static String getProxy(Context ctx) { return prefs(ctx).getString(KEY_PROXY, "").trim(); }
    public static void setProxy(Context ctx, String v) { prefs(ctx).edit().putString(KEY_PROXY, v != null ? v.trim() : "").apply(); }
    public static boolean isSyncMirrorsEnabled(Context ctx) { return prefs(ctx).getBoolean(KEY_SYNC_MIRRORS, true); }
    public static void setSyncMirrorsEnabled(Context ctx, boolean v) { prefs(ctx).edit().putBoolean(KEY_SYNC_MIRRORS, v).apply(); }

    public static String getCustomUserAgent(Context ctx) {
        return MirrorLogic.sanitizeHeaderValue(prefs(ctx).getString(KEY_USER_AGENT, ""));
    }
    public static void setCustomUserAgent(Context ctx, String v) {
        prefs(ctx).edit().putString(KEY_USER_AGENT, MirrorLogic.sanitizeHeaderValue(v)).apply();
    }
    public static String defaultUserAgent() { return MirrorLogic.DEFAULT_USER_AGENT; }
    public static String effectiveUserAgent(Context ctx) {
        String custom = ctx != null ? getCustomUserAgent(ctx) : "";
        return !custom.isEmpty() ? custom : defaultUserAgent();
    }

    public static String getGithubMirrorMode(Context ctx) {
        SharedPreferences sp = prefs(ctx);
        boolean hasMode = sp.contains(KEY_GITHUB_MIRROR_MODE);
        boolean hasLegacy = sp.contains(KEY_GITHUB_MIRROR);
        if (!hasMode && !hasLegacy) return GithubMirrorPolicy.GH_MIRROR_MODE_AUTO;
        return GithubMirrorPolicy.migrateGithubMirrorMode(
            hasMode,
            sp.getString(KEY_GITHUB_MIRROR_MODE, ""),
            hasLegacy,
            sp.getString(KEY_GITHUB_MIRROR, null));
    }

    public static String getGithubCustomMirror(Context ctx) {
        return MirrorLogic.normalizeUrl(prefs(ctx).getString(KEY_GITHUB_MIRROR, ""));
    }

    private static boolean preferCnGithubByLocaleOrMirror(Context ctx) {
        if (I18n.isChinese()) return true;
        MirrorLogic.MirrorSpec active = activeMirror(ctx);
        return "cn".equals(active.region);
    }

    public static List<GithubMirrorPolicy.CandidateUrl> githubCandidateUrls(Context ctx, String targetUrl, String effectiveProxy) {
        return githubCandidateUrls(ctx, targetUrl, effectiveProxy, false);
    }

    public static List<GithubMirrorPolicy.CandidateUrl> githubCandidateUrls(Context ctx, String targetUrl,
                                                                          String effectiveProxy, boolean bypassCooldown) {
        return GithubMirrorPolicy.buildGithubCandidateUrls(
            targetUrl, getGithubMirrorMode(ctx), getGithubCustomMirror(ctx),
            preferCnGithubByLocaleOrMirror(ctx), effectiveProxy,
            bypassCooldown ? null : GithubMirrorPolicy.SHARED_MIRROR_COOLDOWN,
            System.currentTimeMillis());
    }

    public static String getGithubToken(Context ctx) {
        if (ctx == null) return "";
        return GithubMirrorPolicy.normalizeGithubToken(secretPrefs(ctx).getString(KEY_GITHUB_TOKEN, ""));
    }

    public static boolean hasGithubToken(Context ctx) {
        return !getGithubToken(ctx).isEmpty();
    }

    public static void setGithubToken(Context ctx, String rawToken) {
        if (ctx == null) return;
        String clean = GithubMirrorPolicy.normalizeGithubToken(rawToken);
        SharedPreferences.Editor ed = secretPrefs(ctx).edit();
        if (clean.isEmpty()) ed.remove(KEY_GITHUB_TOKEN);
        else ed.putString(KEY_GITHUB_TOKEN, clean);
        ed.apply();
    }

    public static String githubMirrorSummaryLabel(Context ctx, String effectiveProxy) {
        String mode = getGithubMirrorMode(ctx);
        String base;
        if (GithubMirrorPolicy.GH_MIRROR_MODE_CUSTOM.equals(mode)) base = I18n.t(S.main_net_mirrored);
        else if (GithubMirrorPolicy.GH_MIRROR_MODE_DIRECT.equals(mode)) base = I18n.t(S.main_net_direct);
        else base = GithubMirrorPolicy.shouldPreferCnMirror(mode, preferCnGithubByLocaleOrMirror(ctx), effectiveProxy)
            ? I18n.t(S.main_net_auto_mirror)
            : I18n.t(S.main_net_auto_direct);
        return hasGithubToken(ctx) ? I18n.t(S.main_net_with_token, base) : base;
    }

    public static void setGithubMirrorConfig(Context ctx, String mode, String customUrl) {
        SharedPreferences.Editor ed = prefs(ctx).edit();
        if (GithubMirrorPolicy.GH_MIRROR_MODE_CUSTOM.equals(mode)) {
            String norm = MirrorLogic.normalizeUrl(customUrl);
            if (!norm.isEmpty()) {
                ed.putString(KEY_GITHUB_MIRROR_MODE, GithubMirrorPolicy.GH_MIRROR_MODE_CUSTOM)
                    .putString(KEY_GITHUB_MIRROR, norm);
            } else {
                ed.putString(KEY_GITHUB_MIRROR_MODE, GithubMirrorPolicy.GH_MIRROR_MODE_DIRECT)
                    .putString(KEY_GITHUB_MIRROR, "");
            }
        } else if (GithubMirrorPolicy.GH_MIRROR_MODE_DIRECT.equals(mode)) {
            ed.putString(KEY_GITHUB_MIRROR_MODE, GithubMirrorPolicy.GH_MIRROR_MODE_DIRECT)
                .putString(KEY_GITHUB_MIRROR, "");
        } else {
            ed.putString(KEY_GITHUB_MIRROR_MODE, GithubMirrorPolicy.GH_MIRROR_MODE_AUTO);
        }
        ed.apply();
    }

    public static List<MirrorLogic.MirrorSpec> getCustomMirrors(Context ctx) {
        List<MirrorLogic.MirrorSpec> out = new ArrayList<>();
        String raw = prefs(ctx).getString(KEY_CUSTOM_MIRRORS, "");
        if (raw == null || raw.isEmpty()) return out;
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                MirrorLogic.MirrorSpec m = new MirrorLogic.MirrorSpec(
                    o.optString("id", ""), o.optString("name", ""), o.optString("store", ""), o.optString("channels", ""));
                if (m.isComplete() && !MirrorLogic.isBuiltinId(m.id)) out.add(m);
            }
        } catch (Throwable ignored) {}
        return out;
    }

    public static void saveCustomMirrors(Context ctx, List<MirrorLogic.MirrorSpec> list) {
        JSONArray arr = new JSONArray();
        if (list != null) {
            for (MirrorLogic.MirrorSpec m : list) {
                try {
                    JSONObject o = new JSONObject();
                    o.put("id", m.id);
                    o.put("name", m.name);
                    o.put("store", m.store);
                    o.put("channels", m.channels);
                    arr.put(o);
                } catch (Throwable ignored) {}
            }
        }
        prefs(ctx).edit().putString(KEY_CUSTOM_MIRRORS, arr.toString()).apply();
    }

    public static List<MirrorLogic.ExtraCacheSpec> getExtraCaches(Context ctx) {
        List<MirrorLogic.ExtraCacheSpec> stored = new ArrayList<>();
        String raw = prefs(ctx).getString(KEY_EXTRA_CACHES, "");
        if (raw != null && !raw.isEmpty()) {
            try {
                JSONArray arr = new JSONArray(raw);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    MirrorLogic.ExtraCacheSpec c = new MirrorLogic.ExtraCacheSpec(
                        o.optString("id", ""), o.optString("name", ""), o.optString("url", ""),
                        o.optString("publicKey", ""), o.optInt("priority", 0), o.optBoolean("enabled", true));
                    if (!c.id.isEmpty() && !c.url.isEmpty()) stored.add(c);
                }
            } catch (Throwable ignored) {}
        }
        return stored;
    }

    public static void saveExtraCaches(Context ctx, List<MirrorLogic.ExtraCacheSpec> list) {
        JSONArray arr = new JSONArray();
        if (list != null) {
            for (MirrorLogic.ExtraCacheSpec c : list) {
                try {
                    JSONObject o = new JSONObject();
                    o.put("id", c.id);
                    if (!c.name.isEmpty()) o.put("name", c.name);
                    o.put("url", c.url);
                    if (!c.publicKey.isEmpty()) o.put("publicKey", c.publicKey);
                    if (c.priority > 0) o.put("priority", c.priority);
                    o.put("enabled", c.enabled);
                    arr.put(o);
                } catch (Throwable ignored) {}
            }
        }
        prefs(ctx).edit().putString(KEY_EXTRA_CACHES, arr.toString()).apply();
    }

    public static boolean hasEnabledExtraCache(Context ctx) {
        for (MirrorLogic.ExtraCacheSpec c : getExtraCaches(ctx)) {
            if (c.enabled && !c.url.isEmpty()) return true;
        }
        return false;
    }

    public static MirrorLogic.MirrorSpec activeMirror(Context ctx) {
        return MirrorLogic.find(getCustomMirrors(ctx), getMirror(ctx));
    }

    public static String mirrorLabel(Context ctx) {
        return MirrorLogic.displayName(activeMirror(ctx));
    }

    /* ======================== DISPLAY / HUD / EXT ======================== */

    public static boolean isHudEnabled(Context ctx) { return prefs(ctx).getBoolean(KEY_HUD_ENABLED, false); }
    public static void setHudEnabled(Context ctx, boolean enabled) { prefs(ctx).edit().putBoolean(KEY_HUD_ENABLED, enabled).apply(); }

    public static boolean isExtAutoProjectEnabled(Context ctx) { return prefs(ctx).getBoolean(KEY_EXT_AUTO_PROJECT, false); }
    public static void setExtAutoProjectEnabled(Context ctx, boolean v) { prefs(ctx).edit().putBoolean(KEY_EXT_AUTO_PROJECT, v).apply(); }

    public static boolean isExtOledDimEnabled(Context ctx) { return prefs(ctx).getBoolean(KEY_EXT_OLED_DIM, false); }
    public static void setExtOledDimEnabled(Context ctx, boolean v) { prefs(ctx).edit().putBoolean(KEY_EXT_OLED_DIM, v).apply(); }
    public static boolean isExtModBarRight(Context ctx) { return prefs(ctx).getBoolean(KEY_EXT_MOD_BAR_RIGHT, false); }
    public static void setExtModBarRight(Context ctx, boolean right) { prefs(ctx).edit().putBoolean(KEY_EXT_MOD_BAR_RIGHT, right).apply(); }

    /** Removes retired Aquicast preference keys from SharedPreferences once on cold start. */
    public static void pruneLegacyCastPrefs(Context ctx) {
        if (ctx == null) return;
        SharedPreferences sp = prefs(ctx);
        String[] legacyKeys = {
            "aquicast_codec",
            "aquicast_res_cap",
            "aquicast_allow_proxy",
            "aquicast_allow_lan_http",
            "aquicast_allow_lan_launcher"
        };
        SharedPreferences.Editor ed = null;
        for (String k : legacyKeys) {
            if (sp.contains(k)) {
                if (ed == null) ed = sp.edit();
                ed.remove(k);
            }
        }
        if (ed != null) ed.apply();
    }

    /* ======================== INPUT / TRACKPAD / TABLET / GAMEPAD / AUDIO ======================== */

    static String getTouchMode(Context ctx) {
        String raw = prefs(ctx).getString(KEY_TOUCH_MODE, TOUCH_MODE_DIRECT);
        return TOUCH_MODE_TRACKPAD.equals(raw) ? TOUCH_MODE_TRACKPAD : TOUCH_MODE_DIRECT;
    }
    public static void setTouchMode(Context ctx, String mode) {
        String norm = TOUCH_MODE_TRACKPAD.equals(mode) ? TOUCH_MODE_TRACKPAD : TOUCH_MODE_DIRECT;
        prefs(ctx).edit().putString(KEY_TOUCH_MODE, norm).apply();
    }
    public static boolean isTrackpadMode(Context ctx) { return TOUCH_MODE_TRACKPAD.equals(getTouchMode(ctx)); }
    public static void setTrackpadMode(Context ctx, boolean trackpad) { setTouchMode(ctx, trackpad ? TOUCH_MODE_TRACKPAD : TOUCH_MODE_DIRECT); }
    static float clampTrackpadSensitivity(float v) { return Float.isFinite(v) ? Math.max(0.5f, Math.min(2.5f, v)) : 1.0f; }
    public static float getTrackpadSensitivity(Context ctx) { return clampTrackpadSensitivity(prefs(ctx).getFloat(KEY_TRACKPAD_SENSITIVITY, 1.0f)); }
    public static void setTrackpadSensitivity(Context ctx, float v) { prefs(ctx).edit().putFloat(KEY_TRACKPAD_SENSITIVITY, clampTrackpadSensitivity(v)).apply(); }
    public static boolean isTrackpadNaturalScroll(Context ctx) { return prefs(ctx).getBoolean(KEY_TRACKPAD_NATURAL_SCROLL, true); }
    public static void setTrackpadNaturalScroll(Context ctx, boolean v) { prefs(ctx).edit().putBoolean(KEY_TRACKPAD_NATURAL_SCROLL, v).apply(); }
    public static boolean isTrackpadTapClick(Context ctx) { return prefs(ctx).getBoolean(KEY_TRACKPAD_TAP_CLICK, true); }
    public static void setTrackpadTapClick(Context ctx, boolean v) { prefs(ctx).edit().putBoolean(KEY_TRACKPAD_TAP_CLICK, v).apply(); }

    public static String inputControlsSummary(Context ctx) {
        String mode = isTrackpadMode(ctx)
            ? I18n.t(S.distro_touch_mode_trackpad)
            : I18n.t(S.distro_touch_mode_direct);
        if (isModRailEnabled(ctx)) return mode + " \u00b7 " + I18n.t(S.distro_input_rail_short);
        if (isThreeFingerMmbEnabled(ctx)) return mode + " \u00b7 " + I18n.t(S.distro_input_3f_mmb_short);
        return mode;
    }

    public static boolean isModRailEnabled(Context ctx) { return prefs(ctx).getBoolean(KEY_MOD_RAIL_ENABLED, false); }
    public static void setModRailEnabled(Context ctx, boolean v) { prefs(ctx).edit().putBoolean(KEY_MOD_RAIL_ENABLED, v).apply(); }
    public static boolean isModRailRight(Context ctx) { return prefs(ctx).getBoolean(KEY_MOD_RAIL_RIGHT, false); }
    public static void setModRailRight(Context ctx, boolean v) { prefs(ctx).edit().putBoolean(KEY_MOD_RAIL_RIGHT, v).apply(); }
    public static float getModRailY(Context ctx) {
        float y = prefs(ctx).getFloat(KEY_MOD_RAIL_Y, 0.5f);
        return Float.isFinite(y) ? Math.max(0f, Math.min(1f, y)) : 0.5f;
    }
    public static void setModRailY(Context ctx, float y) {
        float clamped = Float.isFinite(y) ? Math.max(0f, Math.min(1f, y)) : 0.5f;
        prefs(ctx).edit().putFloat(KEY_MOD_RAIL_Y, clamped).apply();
    }
    public static boolean isThreeFingerMmbEnabled(Context ctx) { return prefs(ctx).getBoolean(KEY_THREE_FINGER_MMB, false); }
    public static void setThreeFingerMmbEnabled(Context ctx, boolean v) { prefs(ctx).edit().putBoolean(KEY_THREE_FINGER_MMB, v).apply(); }

    public static boolean isUsbBridgeEnabled(Context ctx) {
        return ctx != null && prefs(ctx).getBoolean(KEY_USB_BRIDGE_ENABLED, false);
    }

    public static void setUsbBridgeEnabled(Context ctx, boolean enabled) {
        if (ctx != null) {
            prefs(ctx).edit().putBoolean(KEY_USB_BRIDGE_ENABLED, enabled).apply();
        }
    }

    public static boolean isUsbPerInstanceMigrated(Context ctx) {
        return ctx != null && prefs(ctx).getBoolean(KEY_USB_PER_INSTANCE_MIGRATED, false);
    }

    public static void setUsbPerInstanceMigrated(Context ctx, boolean migrated) {
        if (ctx != null) {
            prefs(ctx).edit().putBoolean(KEY_USB_PER_INSTANCE_MIGRATED, migrated).apply();
        }
    }

    public static boolean isUsbStorageMountEnabled(Context ctx) {
        return ctx == null || prefs(ctx).getBoolean(KEY_USB_STORAGE_MOUNT, true);
    }

    public static void setUsbStorageMountEnabled(Context ctx, boolean enabled) {
        if (ctx != null) {
            prefs(ctx).edit().putBoolean(KEY_USB_STORAGE_MOUNT, enabled).apply();
        }
    }

    public static boolean isUsbSdlHidLibusbEnabled(Context ctx) {
        return ctx != null && prefs(ctx).getBoolean(KEY_USB_SDL_HID_LIBUSB, false);
    }

    public static void setUsbSdlHidLibusbEnabled(Context ctx, boolean enabled) {
        if (ctx != null) {
            prefs(ctx).edit().putBoolean(KEY_USB_SDL_HID_LIBUSB, enabled).apply();
        }
    }

    public static boolean isApiBridgeEnabled(Context ctx) {
        return ctx != null && prefs(ctx).getBoolean(KEY_API_BRIDGE_ENABLED, false);
    }

    public static void setApiBridgeEnabled(Context ctx, boolean enabled) {
        if (ctx != null) {
            prefs(ctx).edit().putBoolean(KEY_API_BRIDGE_ENABLED, enabled).apply();
        }
    }

    public static boolean isApiTermuxCompatEnabled(Context ctx) {
        return ctx == null || prefs(ctx).getBoolean(KEY_API_TERMUX_COMPAT, true);
    }

    public static void setApiTermuxCompatEnabled(Context ctx, boolean enabled) {
        if (ctx != null) {
            prefs(ctx).edit().putBoolean(KEY_API_TERMUX_COMPAT, enabled).apply();
        }
    }

    public static boolean isGamepadEnabled(Context ctx) { return prefs(ctx).getBoolean(KEY_GAMEPAD_ENABLED, true); }
    public static void setGamepadEnabled(Context ctx, boolean v) { prefs(ctx).edit().putBoolean(KEY_GAMEPAD_ENABLED, v).apply(); }
    public static boolean isGamepadRumbleEnabled(Context ctx) { return prefs(ctx).getBoolean(KEY_GAMEPAD_RUMBLE_ENABLED, true); }
    public static void setGamepadRumbleEnabled(Context ctx, boolean v) { prefs(ctx).edit().putBoolean(KEY_GAMEPAD_RUMBLE_ENABLED, v).apply(); }

    public static boolean isMicEnabled(Context ctx) {
        return ctx != null && prefs(ctx).getBoolean(KEY_MIC_ENABLED, false);
    }

    public static void setMicEnabled(Context ctx, boolean enabled) {
        if (ctx == null) return;
        prefs(ctx).edit().putBoolean(KEY_MIC_ENABLED, enabled).apply();
    }

    public static boolean hasExtStylusBeenSeen(Context ctx) { return prefs(ctx).getBoolean(KEY_EXT_STYLUS_SEEN, false); }
    public static void markExtStylusSeen(Context ctx) {
        if (!hasExtStylusBeenSeen(ctx)) {
            prefs(ctx).edit().putBoolean(KEY_EXT_STYLUS_SEEN, true).apply();
        }
    }

    /* ======================== GPU / TURNIP / COMPAT ======================== */

    public static String getVkIcd(Context ctx) { return prefs(ctx).getString(KEY_VK_ICD, "").trim(); }
    public static void setVkIcd(Context ctx, String v) { prefs(ctx).edit().putString(KEY_VK_ICD, v != null ? v.trim() : "").apply(); }
    public static boolean isZinkEnabled(Context ctx) { return prefs(ctx).getBoolean(KEY_ZINK, true); }
    public static void setZinkEnabled(Context ctx, boolean v) { prefs(ctx).edit().putBoolean(KEY_ZINK, v).apply(); }
    public static boolean isExperimentalVgbmEnabled(Context ctx) { return ctx != null && prefs(ctx).getBoolean(KEY_EXPERIMENTAL_VGBM, false); }
    public static void setExperimentalVgbmEnabled(Context ctx, boolean on) { if (ctx != null) prefs(ctx).edit().putBoolean(KEY_EXPERIMENTAL_VGBM, on).apply(); }
    public static boolean isCompatGlycin(Context ctx) { return prefs(ctx).getBoolean(KEY_COMPAT_GLYCIN, true); }
    public static void setCompatGlycin(Context ctx, boolean v) { prefs(ctx).edit().putBoolean(KEY_COMPAT_GLYCIN, v).apply(); }
    public static boolean isCompatSandbox(Context ctx) { return prefs(ctx).getBoolean(KEY_COMPAT_SANDBOX, true); }
    public static void setCompatSandbox(Context ctx, boolean v) { prefs(ctx).edit().putBoolean(KEY_COMPAT_SANDBOX, v).apply(); }
    public static boolean isAllowDataControl(Context ctx) { return ctx != null && prefs(ctx).getBoolean(KEY_ALLOW_DATA_CONTROL, false); }
    public static void setAllowDataControl(Context ctx, boolean v) { if (ctx != null) prefs(ctx).edit().putBoolean(KEY_ALLOW_DATA_CONTROL, v).apply(); }

    public static String getHostGpuMode(Context ctx) {
        if (ctx == null) return GuestConfigLogic.HOST_GPU_MODE_AUTO;
        return GuestConfigLogic.normalizeHostGpuMode(
            prefs(ctx).getString(KEY_HOST_GPU_MODE, GuestConfigLogic.HOST_GPU_MODE_AUTO));
    }

    public static void setHostGpuMode(Context ctx, String mode) {
        if (ctx == null) return;
        prefs(ctx).edit().putString(KEY_HOST_GPU_MODE, GuestConfigLogic.normalizeHostGpuMode(mode)).apply();
    }

    public static String hostGpuModeLabel(String mode) {
        String norm = GuestConfigLogic.normalizeHostGpuMode(mode);
        if (GuestConfigLogic.HOST_GPU_MODE_SYSTEM.equals(norm)) return I18n.t(S.turnip_host_mode_system);
        if (GuestConfigLogic.HOST_GPU_MODE_CUSTOM.equals(norm)) return I18n.t(S.turnip_host_mode_custom);
        if (GuestConfigLogic.HOST_GPU_MODE_OFF.equals(norm)) return I18n.t(S.turnip_host_mode_off);
        return I18n.t(S.turnip_host_mode_auto);
    }

    public static String hostGpuModeSubtitle(String mode) {
        String norm = GuestConfigLogic.normalizeHostGpuMode(mode);
        if (GuestConfigLogic.HOST_GPU_MODE_SYSTEM.equals(norm)) return I18n.t(S.turnip_host_mode_system_sub);
        if (GuestConfigLogic.HOST_GPU_MODE_CUSTOM.equals(norm)) return I18n.t(S.turnip_host_mode_custom_sub);
        if (GuestConfigLogic.HOST_GPU_MODE_OFF.equals(norm)) return I18n.t(S.turnip_host_mode_off_sub);
        return I18n.t(S.turnip_host_mode_auto_sub);
    }

    /* ======================== UPDATE & COMPONENT HUB ======================== */

    public static boolean isAutoCheckUpdatesEnabled(Context ctx) {
        return ctx == null || prefs(ctx).getBoolean(KEY_AUTO_CHECK_UPDATES, true);
    }

    public static void setAutoCheckUpdatesEnabled(Context ctx, boolean enabled) {
        if (ctx != null) prefs(ctx).edit().putBoolean(KEY_AUTO_CHECK_UPDATES, enabled).apply();
    }

    public static boolean isUpdatesWifiOnly(Context ctx) {
        return ctx == null || prefs(ctx).getBoolean(KEY_UPDATES_WIFI_ONLY, true);
    }

    public static void setUpdatesWifiOnly(Context ctx, boolean wifiOnly) {
        if (ctx != null) prefs(ctx).edit().putBoolean(KEY_UPDATES_WIFI_ONLY, wifiOnly).apply();
    }

    public static long getLastUpdateCheckMs(Context ctx) {
        return ctx != null ? Math.max(0L, prefs(ctx).getLong(KEY_LAST_UPDATE_CHECK_MS, 0L)) : 0L;
    }

    public static void setLastUpdateCheckMs(Context ctx, long epochMs) {
        if (ctx != null) prefs(ctx).edit().putLong(KEY_LAST_UPDATE_CHECK_MS, Math.max(0L, epochMs)).apply();
    }

    public static Map<String, String> getSkippedUpdateVersions(Context ctx) {
        if (ctx == null) return Collections.emptyMap();
        return ComponentHubLogic.parseSkippedVersions(prefs(ctx).getString(KEY_SKIPPED_UPDATE_VERSIONS, ""));
    }

    public static void setSkippedUpdateVersions(Context ctx, Map<String, String> map) {
        if (ctx == null) return;
        String wire = ComponentHubLogic.serializeSkippedVersions(map);
        synchronized (SKIP_VERSIONS_LOCK) {
            SharedPreferences.Editor ed = prefs(ctx).edit();
            if (wire.isEmpty()) ed.remove(KEY_SKIPPED_UPDATE_VERSIONS);
            else ed.putString(KEY_SKIPPED_UPDATE_VERSIONS, wire);
            ed.apply();
        }
    }

    public static void skipUpdateVersion(Context ctx, String id, String verKey) {
        if (ctx == null) return;
        synchronized (SKIP_VERSIONS_LOCK) {
            Map<String, String> next = ComponentHubLogic.withSkipped(getSkippedUpdateVersions(ctx), id, verKey);
            String wire = ComponentHubLogic.serializeSkippedVersions(next);
            SharedPreferences.Editor ed = prefs(ctx).edit();
            if (wire.isEmpty()) ed.remove(KEY_SKIPPED_UPDATE_VERSIONS);
            else ed.putString(KEY_SKIPPED_UPDATE_VERSIONS, wire);
            ed.apply();
        }
    }

    public static void unskipUpdateVersion(Context ctx, String id) {
        if (ctx == null) return;
        synchronized (SKIP_VERSIONS_LOCK) {
            Map<String, String> next = ComponentHubLogic.withoutSkipped(getSkippedUpdateVersions(ctx), id);
            String wire = ComponentHubLogic.serializeSkippedVersions(next);
            SharedPreferences.Editor ed = prefs(ctx).edit();
            if (wire.isEmpty()) ed.remove(KEY_SKIPPED_UPDATE_VERSIONS);
            else ed.putString(KEY_SKIPPED_UPDATE_VERSIONS, wire);
            ed.apply();
        }
    }

    public static String getDismissedHomeUpdateFingerprint(Context ctx) {
        if (ctx == null) return "";
        String raw = prefs(ctx).getString(KEY_DISMISSED_HOME_UPDATE_FP, "");
        return raw != null ? raw.trim() : "";
    }

    public static void setDismissedHomeUpdateFingerprint(Context ctx, String fp) {
        if (ctx == null) return;
        String clean = fp != null ? fp.trim() : "";
        SharedPreferences.Editor ed = prefs(ctx).edit();
        if (clean.isEmpty()) ed.remove(KEY_DISMISSED_HOME_UPDATE_FP);
        else ed.putString(KEY_DISMISSED_HOME_UPDATE_FP, clean);
        ed.apply();
    }
}
