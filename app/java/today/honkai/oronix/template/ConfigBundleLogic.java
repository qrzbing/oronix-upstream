package today.honkai.oronix.template;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.core.GithubMirrorPolicy;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.JsonStream;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.display.ExternalDisplayLogic;
import today.honkai.oronix.display.HudLogic;
import today.honkai.oronix.display.ViewportLayoutLogic;
import today.honkai.oronix.distro.DesktopEntryLogic;
import today.honkai.oronix.input.GraphicsTabletLogic;
import today.honkai.oronix.input.ImePolicyLogic;
import today.honkai.oronix.input.KeyBridgeLogic;
import today.honkai.oronix.input.KeybindingLogic;
import today.honkai.oronix.platform.AudioFocusLogic;
import today.honkai.oronix.core.NixStoreLogic;

/**
 * Pure-JVM portable JSON configuration bundle schema, serializer, streaming parser,
 * strict security risk inspector, TemplateSpec converter, and sync URL normalizer.
 * Zero android.* and zero org.json.* dependencies.
 */
public final class ConfigBundleLogic {
    public static final int SCHEMA_VERSION = 2;
    public static final String FORMAT_ID = "oronix-config";
    public static final String KIND_INSTANCE = "instance";
    public static final String KIND_BACKUP = "backup";
    public static final int MAX_BUNDLE_BYTES = 2 * 1024 * 1024;

    static final int MAX_INSTANCES = 64;
    static final int MAX_PACKAGES = 128;
    static final int MAX_OVERRIDES = 128;
    static final int MAX_CUSTOM_APPS = 64;
    static final int MAX_CUSTOM_MIRRORS = 32;
    static final int MAX_EXTRA_CACHES = 32;
    static final int MAX_CUSTOM_SOURCES = 32;
    private static final int MAX_SYNC_URL_LEN = 2048;

    private static final String THEME_SYSTEM = "system";
    private static final String THEME_LIGHT = "light";
    private static final String THEME_DARK = "dark";
    private static final String TOUCH_DIRECT = "direct";
    private static final String TOUCH_TRACKPAD = "trackpad";

    /* ======================== SCALAR GLOBAL SETTINGS TABLE ======================== */

    static final int SEC_DISPLAY = 0;
    static final int SEC_NETWORK = 1;
    static final int SEC_GPU = 2;
    static final int SECTION_COUNT = 3;

    static final int TYPE_STRING = 0;
    static final int TYPE_BOOL = 1;
    static final int TYPE_INT = 2;
    static final int TYPE_FLOAT = 3;

    static final int FLAG_SENSITIVE           = 1 << 0;
    static final int FLAG_OMIT_EMPTY_RAW      = 1 << 1;
    static final int FLAG_OMIT_EMPTY_NORM     = 1 << 2;
    static final int FLAG_KEEP_PREV_ON_NULL   = 1 << 3;
    static final int FLAG_TRIM_EXPORT         = 1 << 4;

    static final int NORM_NONE = 0;
    /* Dense string normalizer IDs (1..28) for compact tableswitch dispatch. */
    static final int NORM_APP_LANG = 1;
    static final int NORM_THEME = 2;
    static final int NORM_STATUS_BAR_MODE = 3;
    static final int NORM_IME_MODE = 4;
    static final int NORM_BACK_MODE = 5;
    static final int NORM_HUD_POSITION = 6;
    static final int NORM_EXT_DISPLAY_MODE = 7;
    static final int NORM_EXT_RESOLUTION = 8;
    static final int NORM_EXT_DOCK_POS = 9;
    static final int NORM_HW_KBD_MODE = 10;
    static final int NORM_LOCAL_HW_KBD_IME_WIN = 11;
    static final int NORM_FILE_DIALOG_MODE = 12;
    static final int NORM_TOUCH_MODE = 13;
    static final int NORM_KEYBINDINGS = 14;
    static final int NORM_KEYBRIDGE_SCOPE = 15;
    static final int NORM_AUDIO_FOCUS_POLICY = 16;
    static final int NORM_MIC_PRESET = 17;
    static final int NORM_EXT_TABLET_MODE = 18;
    static final int NORM_EXT_TABLET_CURSOR_STYLE = 19;
    static final int NORM_MIRROR = 20;
    static final int NORM_GH_MIRROR_MODE = 21;
    static final int NORM_GH_CUSTOM_MIRROR = 22;
    static final int NORM_USER_AGENT = 23;
    static final int NORM_PROXY = 24;
    static final int NORM_HOST_GPU_MODE = 25;
    static final int NORM_LANG = 26;
    static final int NORM_VK_ICD = 27;
    static final int NORM_BINDS = 28;
    /* Int & float normalizer IDs (29..32). */
    static final int NORM_CUTOUT_MAX_DP = 29;
    static final int NORM_TRACKPAD_SENSITIVITY = 30;
    static final int NORM_MOD_RAIL_Y = 31;
    static final int NORM_EXT_TABLET_AREA_SCALE = 32;

    static final int EXP_PLAIN = 0;
    static final int EXP_FILE_DIALOG = 1;
    static final int EXP_KEYBINDINGS = 2;
    static final int EXP_MIRROR = 3;
    static final int EXP_GH_MIRROR_MODE = 4;
    static final int EXP_BINDS = 5;

    static final int IMP_PLAIN = 0;
    static final int IMP_APP_LANG = 1;
    static final int IMP_THEME = 2;
    static final int IMP_FILE_DIALOG = 3;
    static final int IMP_KEYBINDINGS = 4;
    static final int IMP_AUDIO_FOCUS = 5;
    static final int IMP_MIC_ENABLED = 6;
    static final int IMP_MIC_PRESET = 7;
    static final int IMP_KEEP_CPU_AWAKE = 8;
    static final int IMP_MIRROR = 9;
    static final int IMP_GH_MIRROR_PAIR = 10;
    static final int IMP_ALLOW_DATA_CONTROL = 11;

    static final class ScalarField {
        int index;
        int section;
        final String jsonKey;
        final String prefKey;
        final int type;
        final Object defaultVal;
        final int normId;
        final int flags;
        final int exportHook;
        final int importHook;

        ScalarField(String jsonKey, String prefKey, int type, Object defaultVal,
                    int normId, int flags, int exportHook, int importHook) {
            this.jsonKey = jsonKey;
            this.prefKey = prefKey;
            this.type = type;
            this.defaultVal = defaultVal;
            this.normId = normId;
            this.flags = flags;
            this.exportHook = exportHook;
            this.importHook = importHook;
        }
    }

    static final ScalarField[] SCALAR_FIELDS;
    static final int[] SECTION_START = new int[SECTION_COUNT];
    static final int[] SECTION_END = new int[SECTION_COUNT];
    static final Map<String, ScalarField> SCALAR_BY_KEY;

    private static void addStr(List<ScalarField> out, String jsonKey, String prefKey, String defVal,
                               int normId, int flags, int expHook, int impHook) {
        out.add(new ScalarField(jsonKey, prefKey, TYPE_STRING, defVal, normId, flags, expHook, impHook));
    }

    private static void addStr(List<ScalarField> out, String jsonKey, String prefKey, String defVal, int normId) {
        out.add(new ScalarField(jsonKey, prefKey, TYPE_STRING, defVal, normId, 0, EXP_PLAIN, IMP_PLAIN));
    }

    private static void addBool(List<ScalarField> out, String jsonKey, String prefKey, boolean defVal,
                                int flags, int impHook) {
        out.add(new ScalarField(jsonKey, prefKey, TYPE_BOOL, defVal, NORM_NONE, flags, EXP_PLAIN, impHook));
    }

    private static void addBool(List<ScalarField> out, String jsonKey, String prefKey, boolean defVal) {
        out.add(new ScalarField(jsonKey, prefKey, TYPE_BOOL, defVal, NORM_NONE, 0, EXP_PLAIN, IMP_PLAIN));
    }

    private static void addFlt(List<ScalarField> out, String jsonKey, String prefKey, float defVal, int normId) {
        out.add(new ScalarField(jsonKey, prefKey, TYPE_FLOAT, defVal, normId, 0, EXP_PLAIN, IMP_PLAIN));
    }

    static {
        int omitBoth = FLAG_OMIT_EMPTY_RAW | FLAG_OMIT_EMPTY_NORM;
        List<ScalarField> o = new ArrayList<>(64);

        /* SEC_DISPLAY (40) */
        SECTION_START[SEC_DISPLAY] = o.size();
        addStr(o, "appLang", "app_lang", "", NORM_APP_LANG, 0, EXP_PLAIN, IMP_APP_LANG);
        addStr(o, "theme", "theme", THEME_SYSTEM, NORM_THEME, 0, EXP_PLAIN, IMP_THEME);
        addStr(o, "statusBarMode", "wayland_status_bar", ViewportLayoutLogic.STATUS_BAR_LANDSCAPE, NORM_STATUS_BAR_MODE);
        o.add(new ScalarField("cutoutMaxDp", "wayland_cutout_max_dp", TYPE_INT, 0, NORM_CUTOUT_MAX_DP, 0, EXP_PLAIN, IMP_PLAIN));
        addStr(o, "imeMode", "wayland_ime_mode", ImePolicyLogic.IME_MODE_PAN, NORM_IME_MODE);
        addStr(o, "backMode", "wayland_back_mode", ViewportLayoutLogic.BACK_MODE_ESC, NORM_BACK_MODE);
        addBool(o, "hudEnabled", "wayland_hud_enabled", false);
        addStr(o, "hudPosition", "wayland_hud_position", HudLogic.POS_TOP_END, NORM_HUD_POSITION);
        addStr(o, "extDisplayMode", "ext_display_mode", ExternalDisplayLogic.EXT_MODE_AUTO, NORM_EXT_DISPLAY_MODE);
        addBool(o, "extAutoProject", "ext_display_auto_project", false);
        addStr(o, "extResolution", "ext_display_resolution", ExternalDisplayLogic.MODE_AUTO, NORM_EXT_RESOLUTION);
        addBool(o, "extOledDim", "ext_display_oled_dim", false);
        addBool(o, "extModBarRight", "ext_display_mod_bar_right", false);
        addStr(o, "extDockPos", "ext_display_dock_pos", ExternalDisplayLogic.DOCK_POS_BOTTOM, NORM_EXT_DOCK_POS);
        addStr(o, "extHwKbdMode", "ext_display_hw_kbd_mode", ExternalDisplayLogic.HW_KBD_DIRECT, NORM_HW_KBD_MODE);
        addStr(o, "localHwKbdMode", "wayland_local_hw_kbd_mode", ExternalDisplayLogic.HW_KBD_ANDROID_IME, NORM_HW_KBD_MODE);
        addStr(o, "localHwKbdImeWindow", "wayland_local_hw_kbd_ime_window", ImePolicyLogic.DEFAULT_HW_KBD_IME_WIN, NORM_LOCAL_HW_KBD_IME_WIN);
        addStr(o, "fileDialogMode", "file_dialog_mode", ExternalDisplayLogic.DEFAULT_FILE_DIALOG_MODE, NORM_FILE_DIALOG_MODE, 0, EXP_FILE_DIALOG, IMP_FILE_DIALOG);
        addStr(o, "touchMode", "wayland_touch_mode", TOUCH_DIRECT, NORM_TOUCH_MODE);
        addFlt(o, "trackpadSensitivity", "wayland_trackpad_sensitivity", 1.0f, NORM_TRACKPAD_SENSITIVITY);
        addBool(o, "trackpadNaturalScroll", "wayland_trackpad_natural_scroll", true);
        addBool(o, "trackpadTapClick", "wayland_trackpad_tap_click", true);
        addBool(o, "modRailEnabled", "wayland_mod_rail_enabled", false);
        addBool(o, "modRailRight", "wayland_mod_rail_right", false);
        addFlt(o, "modRailY", "wayland_mod_rail_y", 0.5f, NORM_MOD_RAIL_Y);
        addBool(o, "threeFingerMmb", "wayland_three_finger_mmb", false);
        addStr(o, "keybindings", "wayland_keybindings", "", NORM_KEYBINDINGS, 0, EXP_KEYBINDINGS, IMP_KEYBINDINGS);
        addStr(o, "keyBridgeScope", "keybridge_scope", KeyBridgeLogic.DEFAULT_SCOPE, NORM_KEYBRIDGE_SCOPE);
        addBool(o, "gamepadEnabled", "gamepad_enabled", true);
        addBool(o, "gamepadRumbleEnabled", "gamepad_rumble_enabled", true);
        addStr(o, "audioFocusPolicy", "audio_focus_policy", AudioFocusLogic.POLICY_STANDARD, NORM_AUDIO_FOCUS_POLICY, 0, EXP_PLAIN, IMP_AUDIO_FOCUS);
        addBool(o, "micEnabled", "audio_mic_enabled", false, 0, IMP_MIC_ENABLED);
        addStr(o, "micPreset", "audio_mic_preset", AudioFocusLogic.MIC_PRESET_VOICE_COMM, NORM_MIC_PRESET, 0, EXP_PLAIN, IMP_MIC_PRESET);
        addStr(o, "extTabletMode", "ext_tablet_mode", GraphicsTabletLogic.DEFAULT_MODE, NORM_EXT_TABLET_MODE);
        addBool(o, "extTabletProportions", "ext_tablet_proportions", GraphicsTabletLogic.DEFAULT_FORCE_PROPORTIONS);
        addFlt(o, "extTabletAreaScale", "ext_tablet_area_scale", GraphicsTabletLogic.DEFAULT_AREA_SCALE, NORM_EXT_TABLET_AREA_SCALE);
        addStr(o, "extTabletCursorStyle", "ext_tablet_cursor_style", GraphicsTabletLogic.DEFAULT_CURSOR_STYLE, NORM_EXT_TABLET_CURSOR_STYLE);
        addBool(o, "extTabletLeftHanded", "ext_tablet_left_handed", GraphicsTabletLogic.DEFAULT_LEFT_HANDED);
        addBool(o, "extTabletHideDock", "ext_tablet_hide_dock", GraphicsTabletLogic.DEFAULT_HIDE_DOCK_IN_PEN_ONLY);
        addBool(o, "keepCpuAwake", "keep_cpu_awake", false, 0, IMP_KEEP_CPU_AWAKE);
        SECTION_END[SEC_DISPLAY] = o.size();

        /* SEC_NETWORK (8) */
        SECTION_START[SEC_NETWORK] = o.size();
        addStr(o, "mirror", "mirror", "", NORM_MIRROR, FLAG_OMIT_EMPTY_RAW, EXP_MIRROR, IMP_MIRROR);
        addBool(o, "syncMirrors", "sync_mirrors", true);
        addStr(o, "githubMirrorMode", "github_mirror_mode", GithubMirrorPolicy.GH_MIRROR_MODE_AUTO, NORM_GH_MIRROR_MODE, 0, EXP_GH_MIRROR_MODE, IMP_GH_MIRROR_PAIR);
        addStr(o, "githubCustomMirror", "github_mirror", "", NORM_GH_CUSTOM_MIRROR, omitBoth, EXP_PLAIN, IMP_GH_MIRROR_PAIR);
        addStr(o, "userAgent", "user_agent", "", NORM_USER_AGENT, omitBoth, EXP_PLAIN, IMP_PLAIN);
        addBool(o, "autoCheckUpdates", "auto_check_updates", true);
        addBool(o, "updatesWifiOnly", "updates_wifi_only", true);
        addStr(o, "proxy", "proxy", "", NORM_PROXY,
            FLAG_SENSITIVE | omitBoth | FLAG_KEEP_PREV_ON_NULL | FLAG_TRIM_EXPORT, EXP_PLAIN, IMP_PLAIN);
        SECTION_END[SEC_NETWORK] = o.size();

        /* SEC_GPU (9) */
        SECTION_START[SEC_GPU] = o.size();
        addStr(o, "hostGpuMode", "host_gpu_mode", GuestConfigLogic.HOST_GPU_MODE_AUTO, NORM_HOST_GPU_MODE);
        addBool(o, "zink", "zink", true);
        addBool(o, "compatGlycin", "compat_glycin", true);
        addBool(o, "compatSandbox", "compat_sandbox", true);
        addBool(o, "experimentalVgbm", "experimental_vgbm", false);
        addBool(o, "allowDataControl", "allow_data_control", false, 0, IMP_ALLOW_DATA_CONTROL);
        addStr(o, "lang", "lang", "", NORM_LANG);
        addStr(o, "vkIcd", "vk_icd", "", NORM_VK_ICD,
            FLAG_SENSITIVE | omitBoth | FLAG_KEEP_PREV_ON_NULL | FLAG_TRIM_EXPORT, EXP_PLAIN, IMP_PLAIN);
        addStr(o, "binds", "binds", "", NORM_BINDS, FLAG_SENSITIVE | omitBoth, EXP_BINDS, IMP_PLAIN);
        SECTION_END[SEC_GPU] = o.size();

        SCALAR_FIELDS = o.toArray(new ScalarField[0]);
        Map<String, ScalarField> byKey = new HashMap<>(SCALAR_FIELDS.length * 2);
        for (int sec = 0; sec < SECTION_COUNT; sec++) {
            for (int i = SECTION_START[sec]; i < SECTION_END[sec]; i++) {
                ScalarField f = SCALAR_FIELDS[i];
                f.index = i;
                f.section = sec;
                byKey.put(f.jsonKey, f);
            }
        }
        SCALAR_BY_KEY = byKey;
    }

    static String normalizeString(int normId, String raw, List<String> blocked) {
        switch (normId) {
            case NORM_APP_LANG: return I18n.normalizeConfiguredTag(raw);
            case NORM_THEME: return normalizeTheme(raw);
            case NORM_STATUS_BAR_MODE: return ViewportLayoutLogic.normalizeStatusBarMode(raw);
            case NORM_IME_MODE: return ImePolicyLogic.normalizeImeMode(raw);
            case NORM_BACK_MODE: return ViewportLayoutLogic.normalizeBackMode(raw);
            case NORM_HUD_POSITION: return HudLogic.normalizePosition(raw);
            case NORM_EXT_DISPLAY_MODE: return ExternalDisplayLogic.normalizeExtDisplayMode(raw);
            case NORM_EXT_RESOLUTION: return ExternalDisplayLogic.normalizeResMode(raw);
            case NORM_EXT_DOCK_POS: return ExternalDisplayLogic.normalizeDockPos(raw);
            case NORM_HW_KBD_MODE: return ExternalDisplayLogic.normalizeHwKbdMode(raw);
            case NORM_LOCAL_HW_KBD_IME_WIN: return ImePolicyLogic.normalizeHwKbdImeWindowMode(raw);
            case NORM_FILE_DIALOG_MODE: return ExternalDisplayLogic.normalizeFileDialogMode(raw);
            case NORM_TOUCH_MODE: return normalizeTouchMode(raw);
            case NORM_KEYBINDINGS: return KeybindingLogic.Config.decode(raw).encode();
            case NORM_KEYBRIDGE_SCOPE: return KeyBridgeLogic.normalizeScope(raw);
            case NORM_AUDIO_FOCUS_POLICY: return AudioFocusLogic.normalizePolicy(raw);
            case NORM_MIC_PRESET: return AudioFocusLogic.normalizeMicPreset(raw);
            case NORM_EXT_TABLET_MODE: return GraphicsTabletLogic.normalizeMode(raw);
            case NORM_EXT_TABLET_CURSOR_STYLE: return GraphicsTabletLogic.normalizeCursorStyle(raw);
            case NORM_MIRROR: return TemplateLogic.sanitizeSingleLine(raw, 64);
            case NORM_GH_MIRROR_MODE: return normalizeGithubMirrorMode(raw);
            case NORM_GH_CUSTOM_MIRROR: return MirrorLogic.normalizeUrl(raw);
            case NORM_USER_AGENT: return MirrorLogic.sanitizeHeaderValue(raw);
            case NORM_PROXY: return GuestConfigLogic.normalizeProxySpec(raw);
            case NORM_HOST_GPU_MODE: return GuestConfigLogic.normalizeHostGpuMode(raw);
            case NORM_LANG: return GuestConfigLogic.sanitizeLang(raw);
            case NORM_VK_ICD: return GuestConfigLogic.normalizeVkIcdSpec(raw);
            case NORM_BINDS: return sanitizeBindLines(raw, blocked != null ? "globalSettings.binds" : null, blocked);
            default: return raw;
        }
    }

    static int normalizeInt(int normId, int v) {
        return normId == NORM_CUTOUT_MAX_DP ? ViewportLayoutLogic.normalizeCutoutMaxDp(v) : v;
    }

    static float normalizeFloat(int normId, float v) {
        switch (normId) {
            case NORM_TRACKPAD_SENSITIVITY: return clampTrackpadSensitivity(v);
            case NORM_MOD_RAIL_Y: return clampUnit(v, 0.5f);
            case NORM_EXT_TABLET_AREA_SCALE: return GraphicsTabletLogic.clampAreaScale(v);
            default: return v;
        }
    }

    private static ScalarField requireScalarField(String jsonKey) {
        ScalarField f = jsonKey != null ? SCALAR_BY_KEY.get(jsonKey) : null;
        if (f == null) throw new IllegalArgumentException("Unknown global scalar: " + jsonKey);
        return f;
    }

    private static boolean matchesScalarType(int type, Object value) {
        switch (type) {
            case TYPE_STRING: return value instanceof String;
            case TYPE_BOOL: return value instanceof Boolean;
            case TYPE_INT: return value instanceof Integer;
            case TYPE_FLOAT: return value instanceof Float;
            default: return false;
        }
    }

    private static boolean isSensitiveValueActive(ScalarField f, Object val) {
        if (val == null) return false;
        return f.type != TYPE_STRING || !((String) val).isEmpty();
    }

    private static final DateTimeFormatter FILE_DATE_FMT =
        DateTimeFormatter.ofPattern("yyyyMMdd", Locale.US).withZone(ZoneOffset.UTC);

    private ConfigBundleLogic() {}

    /* ======================== DATA MODELS ======================== */

    public static final class InstanceBundle {
        public String name = "";
        public String description = "";
        public String baseProfile = "";
        public Boolean fakeRoot;
        public String username = "";
        public String shell = "";
        public String lang = "";
        public Boolean zink;
        public String guestGpuMode = "";
        public Boolean compatGlycin;
        public Boolean compatSandbox;
        public int scale120;
        public String extraEnv = "";
        public String mirrorId = "";
        public Boolean sharedSsh;

        /* Backup-only sensitive fields (always stripped in share mode). */
        public String proxy = "";
        public String binds = "";
        public String vkIcd = "";

        public final List<TemplateLogic.TemplatePkg> packages = new ArrayList<>();
        public final Map<String, TemplateLogic.TemplateAppOverride> appOverrides = new LinkedHashMap<>();
        public final List<TemplateLogic.TemplateCustomApp> customApps = new ArrayList<>();

        public String effectiveDisplayName() {
            if (name != null && !name.trim().isEmpty()) return name.trim();
            return "Nix";
        }

        public String effectiveBaseProfile() {
            return GuestConfigLogic.normalizeBaseProfile(baseProfile);
        }

        public boolean hasBaseInstanceSettings() {
            return (baseProfile != null && !baseProfile.isEmpty())
                || fakeRoot != null
                || (username != null && !username.isEmpty())
                || (shell != null && !shell.isEmpty())
                || (lang != null && !lang.isEmpty())
                || zink != null
                || !GuestConfigLogic.normalizeBundleGuestGpuMode(guestGpuMode).isEmpty()
                || compatGlycin != null || compatSandbox != null
                || scale120 > 0
                || (extraEnv != null && !extraEnv.trim().isEmpty())
                || (mirrorId != null && !mirrorId.isEmpty())
                || sharedSsh != null
                || (proxy != null && !proxy.isEmpty())
                || (binds != null && !binds.isEmpty())
                || (vkIcd != null && !vkIcd.isEmpty());
        }

        public boolean hasAnythingToImport() {
            return hasBaseInstanceSettings()
                || !packages.isEmpty()
                || !appOverrides.isEmpty()
                || !customApps.isEmpty();
        }
    }

    public static final class GlobalSettings {
        final Object[] values = new Object[SCALAR_FIELDS.length];
        public final List<MirrorLogic.MirrorSpec> customMirrors = new ArrayList<>();
        public final List<MirrorLogic.ExtraCacheSpec> extraCaches = new ArrayList<>();
        public final List<NixStoreLogic.SourceSpec> customSources = new ArrayList<>();

        public void setScalar(String jsonKey, Object value) {
            ScalarField f = requireScalarField(jsonKey);
            if (value != null && !matchesScalarType(f.type, value)) {
                throw new IllegalArgumentException(
                    "Type mismatch for global scalar \"" + jsonKey + "\": got " + value.getClass().getSimpleName());
            }
            values[f.index] = value;
        }

        private Object getScalar(String jsonKey, int expectedType) {
            ScalarField f = requireScalarField(jsonKey);
            if (f.type != expectedType) {
                throw new IllegalArgumentException("Type mismatch for global scalar \"" + jsonKey + "\"");
            }
            return values[f.index];
        }

        public String getString(String jsonKey) { return (String) getScalar(jsonKey, TYPE_STRING); }
        public Boolean getBool(String jsonKey) { return (Boolean) getScalar(jsonKey, TYPE_BOOL); }
        public Integer getInt(String jsonKey) { return (Integer) getScalar(jsonKey, TYPE_INT); }
        public Float getFloat(String jsonKey) { return (Float) getScalar(jsonKey, TYPE_FLOAT); }

        Object getAt(int idx) { return values[idx]; }
        void setAt(int idx, Object value) { values[idx] = value; }

        private boolean hasAnyInRange(int start, int end) {
            for (int i = start; i < end; i++) {
                if (values[i] != null) return true;
            }
            return false;
        }

        private boolean hasSafeScalarInRange(int start, int end) {
            for (int i = start; i < end; i++) {
                if ((SCALAR_FIELDS[i].flags & FLAG_SENSITIVE) == 0 && values[i] != null) return true;
            }
            return false;
        }

        private boolean hasSensitiveScalarInRange(int start, int end) {
            for (int i = start; i < end; i++) {
                ScalarField f = SCALAR_FIELDS[i];
                if ((f.flags & FLAG_SENSITIVE) != 0 && isSensitiveValueActive(f, values[i])) return true;
            }
            return false;
        }

        public boolean hasDisplayAndInput() {
            return hasAnyInRange(SECTION_START[SEC_DISPLAY], SECTION_END[SEC_DISPLAY]);
        }

        public boolean hasNetworkAndMirrors() {
            return hasSafeScalarInRange(SECTION_START[SEC_NETWORK], SECTION_END[SEC_NETWORK]);
        }

        public boolean hasNetworkSensitive() {
            if (hasSensitiveScalarInRange(SECTION_START[SEC_NETWORK], SECTION_END[SEC_NETWORK])) {
                return true;
            }
            return !customMirrors.isEmpty() || !customSources.isEmpty() || !extraCaches.isEmpty();
        }

        boolean hasNetworkSectionData() {
            return hasNetworkAndMirrors() || hasNetworkSensitive();
        }

        public boolean hasGpuAndSystem() {
            return hasSafeScalarInRange(SECTION_START[SEC_GPU], SECTION_END[SEC_GPU]);
        }

        public boolean hasGpuSensitive() {
            return hasSensitiveScalarInRange(SECTION_START[SEC_GPU], SECTION_END[SEC_GPU]);
        }

        boolean hasGpuSectionData() {
            return hasGpuAndSystem() || hasGpuSensitive();
        }

        public int safeCategoryCount() {
            int n = 0;
            if (hasDisplayAndInput()) n++;
            if (hasNetworkAndMirrors()) n++;
            if (hasGpuAndSystem()) n++;
            return n;
        }

        public boolean isEmpty() {
            return !hasDisplayAndInput() && !hasNetworkSectionData() && !hasGpuSectionData();
        }
    }

    public static final class ConfigBundle {
        public int schemaVersion = SCHEMA_VERSION;
        public String format = FORMAT_ID;
        public String kind = KIND_INSTANCE;
        public long exportedAtMs;
        public String appVersion = "";
        public final GlobalSettings globalSettings = new GlobalSettings();
        public InstanceBundle instance;
        public final List<InstanceBundle> instances = new ArrayList<>();
        public final List<String> blockedWarnings = new ArrayList<>();

        public boolean isBackup() { return KIND_BACKUP.equals(kind); }
        public boolean isInstance() { return KIND_INSTANCE.equals(kind); }

        public List<InstanceBundle> allInstances() {
            if (isInstance()) {
                return instance != null ? Collections.singletonList(instance) : Collections.emptyList();
            }
            return Collections.unmodifiableList(instances);
        }

        public int totalPackageCount() {
            int n = 0;
            for (InstanceBundle ib : allInstances()) {
                if (ib != null) n += ib.packages.size();
            }
            return n;
        }
    }

    public static final class ImportRiskReport {
        public final List<String> blockedWarnings;
        public final List<String> customApps;
        public final List<String> extraEnvAndArgs;
        public final List<String> networkAndSources;
        public final List<String> hostBindsAndIcd;
        public final List<String> nonBuiltinPackages;

        ImportRiskReport(List<String> blockedWarnings, List<String> customApps,
                         List<String> extraEnvAndArgs, List<String> networkAndSources,
                         List<String> hostBindsAndIcd, List<String> nonBuiltinPackages) {
            this.blockedWarnings = Collections.unmodifiableList(blockedWarnings);
            this.customApps = Collections.unmodifiableList(customApps);
            this.extraEnvAndArgs = Collections.unmodifiableList(extraEnvAndArgs);
            this.networkAndSources = Collections.unmodifiableList(networkAndSources);
            this.hostBindsAndIcd = Collections.unmodifiableList(hostBindsAndIcd);
            this.nonBuiltinPackages = Collections.unmodifiableList(nonBuiltinPackages);
        }

        public boolean hasBlockedWarnings() { return !blockedWarnings.isEmpty(); }
        public boolean hasCustomApps() { return !customApps.isEmpty(); }
        public boolean hasExtraEnvAndArgs() { return !extraEnvAndArgs.isEmpty(); }
        public boolean hasNetworkAndSources() { return !networkAndSources.isEmpty(); }
        public boolean hasHostBindsAndIcd() { return !hostBindsAndIcd.isEmpty(); }
        public boolean hasNonBuiltinPackages() { return !nonBuiltinPackages.isEmpty(); }

        public boolean hasSensitiveItems() {
            return hasCustomApps() || hasExtraEnvAndArgs() || hasNetworkAndSources() || hasHostBindsAndIcd();
        }
    }

    public static final class ImportOptions {
        public boolean applyDisplayAndInput;
        public boolean applyNetworkAndMirrors;
        public boolean applyGpuAndSystem;

        /* Opt-in sensitive controls — ALWAYS default false (never silently applied). */
        public boolean allowCustomApps;
        public boolean allowExtraEnvAndArgs;
        public boolean allowNetworkAndSources;
        public boolean allowHostBindsAndIcd;

        public static ImportOptions defaultFor(ConfigBundle bundle) {
            ImportOptions o = new ImportOptions();
            if (bundle != null && bundle.isBackup()) {
                o.applyDisplayAndInput = bundle.globalSettings.hasDisplayAndInput();
                o.applyNetworkAndMirrors = bundle.globalSettings.hasNetworkAndMirrors();
                o.applyGpuAndSystem = bundle.globalSettings.hasGpuAndSystem();
            }
            return o;
        }
    }

    /* ======================== FILENAME HELPERS ======================== */

    public static String suggestBackupFilename(long epochMs) {
        long ms = epochMs > 0L ? epochMs : System.currentTimeMillis();
        return "oronix-backup-" + FILE_DATE_FMT.format(Instant.ofEpochMilli(ms)) + ".oronix.json";
    }

    public static String suggestInstanceFilename(String safeIdOrName) {
        String id = safeSlug(safeIdOrName);
        if (id.isEmpty()) id = "instance";
        return "oronix-" + id + ".oronix.json";
    }

    private static String safeSlug(String raw) {
        if (raw == null) return "";
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder();
        char prev = 0;
        for (int i = 0; i < lower.length() && sb.length() < 40; i++) {
            char c = lower.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) {
                sb.append(c);
                prev = c;
            } else if ((c == '-' || c == '_' || c == ' ') && sb.length() > 0 && prev != '-') {
                sb.append('-');
                prev = '-';
            }
        }
        while (sb.length() > 0 && sb.charAt(sb.length() - 1) == '-') sb.setLength(sb.length() - 1);
        return sb.toString();
    }

    /* ======================== SERIALIZER ======================== */

    /**
     * Serializes a {@link ConfigBundle} into pretty-printed RFC 8259 JSON.
     * In {@code kind: "instance"} (share mode), machine-local/sensitive fields ({@code proxy},
     * {@code binds}, {@code vkIcd}) are ALWAYS stripped.
     */
    public static String serialize(ConfigBundle bundle) {
        if (bundle == null) throw new IllegalArgumentException("bundle == null");
        JsonWriter w = new JsonWriter();
        w.beginObj();
        w.fieldInt("schemaVersion", SCHEMA_VERSION);
        w.fieldStr("format", FORMAT_ID);
        String kind = KIND_BACKUP.equals(bundle.kind) ? KIND_BACKUP : KIND_INSTANCE;
        w.fieldStr("kind", kind);
        if (bundle.exportedAtMs > 0L) w.fieldLong("exportedAtMs", bundle.exportedAtMs);
        String ver = TemplateLogic.sanitizeSingleLine(bundle.appVersion, 64);
        if (!ver.isEmpty()) w.fieldStr("appVersion", ver);

        if (KIND_INSTANCE.equals(kind)) {
            InstanceBundle ib = bundle.instance != null ? bundle.instance : new InstanceBundle();
            writeInstanceContent(w, ib, false);
        } else {
            w.key("globalSettings");
            writeGlobalSettings(w, bundle.globalSettings);
            w.key("instances");
            w.beginArr();
            int count = 0;
            for (InstanceBundle ib : bundle.instances) {
                if (ib == null || count >= MAX_INSTANCES) continue;
                w.arrElem();
                w.beginObj();
                writeInstanceContent(w, ib, true);
                w.endObj();
                count++;
            }
            w.endArr();
        }

        w.endObj();
        w.newline();
        return w.toString();
    }

    private static void writeGlobalSettings(JsonWriter w, GlobalSettings gs) {
        w.beginObj();
        if (gs != null) {
            if (gs.hasDisplayAndInput()) {
                w.key("displayAndInput");
                w.beginObj();
                writeScalarRange(w, gs, SECTION_START[SEC_DISPLAY], SECTION_END[SEC_DISPLAY]);
                w.endObj();
            }
            if (gs.hasNetworkSectionData()) {
                w.key("networkAndMirrors");
                writeNetworkAndMirrors(w, gs);
            }
            if (gs.hasGpuSectionData()) {
                w.key("gpuAndSystem");
                w.beginObj();
                writeScalarRange(w, gs, SECTION_START[SEC_GPU], SECTION_END[SEC_GPU]);
                w.endObj();
            }
        }
        w.endObj();
    }

    private static void writeScalarRange(JsonWriter w, GlobalSettings gs, int from, int to) {
        for (int i = from; i < to; i++) {
            Object raw = gs.values[i];
            if (raw == null) continue;
            ScalarField f = SCALAR_FIELDS[i];
            switch (f.type) {
                case TYPE_STRING: {
                    String s = (String) raw;
                    if ((f.flags & FLAG_OMIT_EMPTY_RAW) != 0 && s.isEmpty()) break;
                    String norm = normalizeString(f.normId, s, null);
                    if ((f.flags & FLAG_OMIT_EMPTY_NORM) != 0 && (norm == null || norm.isEmpty())) break;
                    w.fieldStr(f.jsonKey, norm);
                    break;
                }
                case TYPE_BOOL:
                    w.fieldBool(f.jsonKey, (Boolean) raw);
                    break;
                case TYPE_INT:
                    w.fieldInt(f.jsonKey, normalizeInt(f.normId, (Integer) raw));
                    break;
                case TYPE_FLOAT:
                    w.fieldFloat(f.jsonKey, normalizeFloat(f.normId, (Float) raw));
                    break;
                default:
                    break;
            }
        }
    }

    private static void writeNetworkAndMirrors(JsonWriter w, GlobalSettings gs) {
        w.beginObj();
        writeScalarRange(w, gs, SECTION_START[SEC_NETWORK], SECTION_END[SEC_NETWORK]);
        if (!gs.customMirrors.isEmpty()) {
            w.key("customMirrors");
            w.beginArr();
            int cnt = 0;
            for (MirrorLogic.MirrorSpec m : gs.customMirrors) {
                if (!m.isComplete() || MirrorLogic.isBuiltinId(m.id)) continue;
                if (cnt++ >= MAX_CUSTOM_MIRRORS) break;
                w.arrElem();
                w.beginObj();
                w.fieldStr("id", m.id);
                w.fieldStr("name", m.name);
                w.fieldStr("store", m.store);
                w.fieldStr("channels", m.channels);
                w.endObj();
            }
            w.endArr();
        }
        if (!gs.extraCaches.isEmpty()) {
            w.key("extraCaches");
            w.beginArr();
            int cnt = 0;
            for (MirrorLogic.ExtraCacheSpec c : gs.extraCaches) {
                if (c == null || c.id.isEmpty() || c.url.isEmpty()) continue;
                if (cnt++ >= MAX_EXTRA_CACHES) break;
                w.arrElem();
                w.beginObj();
                w.fieldStr("id", c.id);
                if (!c.name.isEmpty()) w.fieldStr("name", c.name);
                w.fieldStr("url", c.url);
                if (!c.publicKey.isEmpty()) w.fieldStr("publicKey", c.publicKey);
                if (c.priority > 0) w.fieldInt("priority", c.priority);
                w.fieldBool("enabled", c.enabled);
                w.endObj();
            }
            w.endArr();
        }
        if (!gs.customSources.isEmpty()) {
            w.key("customSources");
            w.beginArr();
            int cnt = 0;
            for (NixStoreLogic.SourceSpec s : gs.customSources) {
                if (s == null || s.builtin || !NixStoreLogic.isValidSourceId(s.id)
                        || NixStoreLogic.isBuiltinSourceId(s.id) || s.flakeUrl.isEmpty()) continue;
                if (cnt++ >= MAX_CUSTOM_SOURCES) break;
                w.arrElem();
                w.beginObj();
                w.fieldStr("id", s.id);
                w.fieldStr("name", s.name);
                w.fieldStr("flakeUrl", s.flakeUrl);
                if (!s.indexUrl.isEmpty()) w.fieldStr("indexUrl", s.indexUrl);
                if (!s.attrStripPrefix.isEmpty()) w.fieldStr("attrStripPrefix", s.attrStripPrefix);
                if (!s.cacheId.isEmpty()) w.fieldStr("cacheId", s.cacheId);
                w.endObj();
            }
            w.endArr();
        }
        w.endObj();
    }

    private static void writeInstanceContent(JsonWriter w, InstanceBundle ib, boolean includeBackupSensitive) {
        String name = TemplateLogic.sanitizeSingleLine(ib.name, 64);
        String desc = sanitizeShortText(ib.description, 500);
        if (!name.isEmpty()) w.fieldStr("name", name);
        if (!desc.isEmpty()) w.fieldStr("description", desc);
        w.fieldStr("baseProfile", ib.effectiveBaseProfile());

        w.key("packages");
        w.beginArr();
        Set<String> seenPkgs = new HashSet<>();
        int pkgCount = 0;
        for (TemplateLogic.TemplatePkg p : ib.packages) {
            if (p == null || !p.isValid()) continue;
            if (!seenPkgs.add(p.sourceId + "#" + p.attr)) continue;
            if (pkgCount++ >= MAX_PACKAGES) break;
            w.arrElem();
            w.beginObj();
            w.fieldStr("sourceId", p.sourceId);
            w.fieldStr("attr", p.attr);
            if (p.allowUnfree) w.fieldBool("allowUnfree", true);
            w.endObj();
        }
        w.endArr();

        w.key("instance");
        w.beginObj();
        if (!name.isEmpty()) w.fieldStr("name", name);
        if (ib.fakeRoot != null) w.fieldBool("fakeRoot", ib.fakeRoot);
        String user = GuestConfigLogic.sanitizeUsername(ib.username);
        if (!user.isEmpty()) w.fieldStr("username", user);
        String sh = TemplateLogic.sanitizeShell(ib.shell);
        if (!sh.isEmpty()) w.fieldStr("shell", sh);
        String lg = GuestConfigLogic.sanitizeLang(ib.lang);
        if (!lg.isEmpty()) w.fieldStr("lang", lg);
        if (ib.zink != null) w.fieldBool("zink", ib.zink);
        String ggm = GuestConfigLogic.normalizeBundleGuestGpuMode(ib.guestGpuMode);
        if (!ggm.isEmpty()) w.fieldStr("guestGpuMode", ggm);
        if (ib.compatGlycin != null) w.fieldBool("compatGlycin", ib.compatGlycin);
        if (ib.compatSandbox != null) w.fieldBool("compatSandbox", ib.compatSandbox);
        int sc = ViewportLayoutLogic.clampScale120(ib.scale120);
        if (sc > 0) w.fieldInt("scale120", sc);
        String safeEnv = GuestConfigLogic.filterSafeExtraEnv(ib.extraEnv);
        if (!safeEnv.isEmpty()) w.fieldStr("extraEnv", safeEnv);
        String mid = TemplateLogic.sanitizeSingleLine(ib.mirrorId, 64);
        if (!mid.isEmpty()) w.fieldStr("mirrorId", mid);
        if (ib.sharedSsh != null) w.fieldBool("sharedSsh", ib.sharedSsh);
        if (includeBackupSensitive) {
            String px = GuestConfigLogic.normalizeProxySpec(ib.proxy);
            if (px != null && !px.isEmpty()) w.fieldStr("proxy", px);
            String cleanBinds = sanitizeBindLines(ib.binds, null, null);
            if (!cleanBinds.isEmpty()) w.fieldStr("binds", cleanBinds);
            String icd = GuestConfigLogic.normalizeVkIcdSpec(ib.vkIcd);
            if (icd != null && !icd.isEmpty()) w.fieldStr("vkIcd", icd);
        }
        w.endObj();

        w.key("appOverrides");
        w.beginObj();
        int ovCnt = 0;
        for (Map.Entry<String, TemplateLogic.TemplateAppOverride> e : ib.appOverrides.entrySet()) {
            String key = TemplateLogic.sanitizeSingleLine(e.getKey(), 200);
            TemplateLogic.TemplateAppOverride ov = e.getValue();
            if (key.isEmpty() || ov == null || ov.isEmpty()) continue;
            if (ovCnt++ >= MAX_OVERRIDES) break;
            w.key(key);
            w.beginObj();
            String args = TemplateLogic.sanitizeSingleLine(ov.extraArgs, 1024);
            if (!args.isEmpty()) w.fieldStr("extraArgs", args);
            String env = GuestConfigLogic.filterSafeExtraEnv(ov.extraEnv);
            if (!env.isEmpty()) w.fieldStr("extraEnv", env);
            if (ov.compatGlycin != null) w.fieldBool("compatGlycin", ov.compatGlycin);
            if (ov.compatSandbox != null) w.fieldBool("compatSandbox", ov.compatSandbox);
            int ovSc = ViewportLayoutLogic.clampScale120(ov.scale120);
            if (ovSc > 0) w.fieldInt("scale120", ovSc);
            String orient = ViewportLayoutLogic.normalizeOrientation(ov.orientation);
            if (!orient.isEmpty()) w.fieldStr("orientation", orient);
            String ime = ImePolicyLogic.normalizeImeModeOverride(ov.imeMode);
            if (!ime.isEmpty()) w.fieldStr("imeMode", ime);
            if (ov.disableAutoIme) w.fieldBool("disableAutoIme", true);
            String back = ViewportLayoutLogic.normalizeBackModeOverride(ov.backMode);
            if (!back.isEmpty()) w.fieldStr("backMode", back);
            String ws = ViewportLayoutLogic.normalizeWindowSize(ov.windowSize);
            if (!ws.isEmpty()) w.fieldStr("windowSize", ws);
            String rec = DesktopEntryLogic.normalizeRecipeOverride(ov.recipe);
            if (!rec.isEmpty()) w.fieldStr("recipe", rec);
            if (ov.hidden) w.fieldBool("hidden", true);
            w.endObj();
        }
        w.endObj();

        w.key("customApps");
        w.beginArr();
        Set<String> seenCa = new HashSet<>();
        int caCnt = 0;
        for (TemplateLogic.TemplateCustomApp ca : ib.customApps) {
            if (ca == null || !ca.isValid() || !seenCa.add(ca.key)) continue;
            if (caCnt++ >= MAX_CUSTOM_APPS) break;
            w.arrElem();
            w.beginObj();
            w.fieldStr("key", ca.key);
            w.fieldStr("name", ca.name);
            w.fieldStr("exec", ca.exec);
            if (ca.terminal) w.fieldBool("terminal", true);
            if (!ca.workDir.isEmpty()) w.fieldStr("workDir", ca.workDir);
            w.endObj();
        }
        w.endArr();
    }

    /* ======================== STREAMING PARSER ======================== */

    public static ConfigBundle parseJson(String json) throws IOException {
        return parseJson(json, I18n.isChinese());
    }

    /**
     * Parses an {@code "oronix-config"} bundle ({@code kind: "instance"} or {@code "backup"}). Strictly validates size, schema,
     * and every field while hard-blocking dangerous environment variables and untrusted build flags.
     */
    public static ConfigBundle parseJson(String json, boolean preferChinese) throws IOException {
        if (json == null || json.trim().isEmpty()) {
            throw new IOException(I18n.t(S.setsec_backup_err_empty));
        }
        String src = json.startsWith("\uFEFF") ? json.substring(1) : json;
        byte[] bytes = src.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_BUNDLE_BYTES) {
            throw new IOException(I18n.t(S.setsec_backup_err_too_large));
        }

        try {
            return parseRoot(bytes, preferChinese);
        } catch (BundleFormatException e) {
            throw new IOException(e.getMessage(), e);
        } catch (IOException e) {
            throw new IOException(I18n.t(S.setsec_backup_err_invalid_json, e.getMessage()), e);
        }
    }

    private static final class BundleFormatException extends IOException {
        BundleFormatException(String message) { super(message); }
    }

    private static ConfigBundle parseRoot(byte[] bytes, boolean preferChinese) throws IOException {
        JsonStream js = new JsonStream(new ByteArrayInputStream(bytes));
        js.expect('{');

        boolean hasSchema = false;
        int schemaVer = -1;
        String format = "";
        boolean hasKind = false;
        String kind = "";

        ConfigBundle bundle = new ConfigBundle();
        InstanceBundle topInstance = new InstanceBundle();
        String suggestedName = "";

        while (!js.tryConsume('}')) {
            String k = js.readString();
            js.expect(':');
            if ("schemaVersion".equals(k)) {
                hasSchema = true;
                schemaVer = readStrictInt(js);
            } else if ("format".equals(k)) {
                if (js.peekNonWs() == '"') format = js.readString().trim();
                else { js.skipValue(0); format = ""; }
            } else if ("kind".equals(k)) {
                hasKind = true;
                if (js.peekNonWs() == '"') kind = js.readString().trim();
                else { js.skipValue(0); kind = ""; }
            } else if ("exportedAtMs".equals(k)) {
                long ts = js.readLongOrSkip();
                if (ts > 0L) bundle.exportedAtMs = ts;
            } else if ("appVersion".equals(k) && js.peekNonWs() == '"') {
                bundle.appVersion = TemplateLogic.sanitizeSingleLine(js.readString(), 64);
            } else if ("globalSettings".equals(k) && js.peekNonWs() == '{') {
                readGlobalSettings(js, bundle.globalSettings, bundle.blockedWarnings);
            } else if ("instances".equals(k) && js.peekNonWs() == '[') {
                readInstancesArray(js, bundle.instances, bundle.blockedWarnings, preferChinese);
            } else if ("name".equals(k)) {
                String val = TemplateLogic.sanitizeSingleLine(TemplateLogic.readLocalizedText(js, preferChinese), 64);
                if (!val.isEmpty()) topInstance.name = val;
            } else if ("suggestedName".equals(k) && js.peekNonWs() == '"') {
                suggestedName = TemplateLogic.sanitizeSingleLine(js.readString(), 64);
            } else if ("description".equals(k)) {
                topInstance.description = sanitizeShortText(TemplateLogic.readLocalizedText(js, preferChinese), 500);
            } else if ("baseProfile".equals(k) && js.peekNonWs() == '"') {
                String bp = TemplateLogic.parseOptionalBaseProfile(js.readString());
                if (!bp.isEmpty()) topInstance.baseProfile = bp;
            } else if ("guestGpuMode".equals(k) && js.peekNonWs() == '"') {
                String ggm = GuestConfigLogic.normalizeBundleGuestGpuMode(js.readString());
                if (!ggm.isEmpty()) topInstance.guestGpuMode = ggm;
            } else if ("packages".equals(k) && js.peekNonWs() == '[') {
                readPackages(js, topInstance.packages);
            } else if ("instance".equals(k) && js.peekNonWs() == '{') {
                readInstanceFields(js, topInstance, false, bundle.blockedWarnings);
            } else if ("appOverrides".equals(k) && js.peekNonWs() == '{') {
                TemplateLogic.readAppOverrides(js, topInstance.appOverrides, MAX_OVERRIDES, true, 1024,
                    null, topInstance.effectiveDisplayName() + ".appOverrides", bundle.blockedWarnings);
            } else if ("customApps".equals(k) && js.peekNonWs() == '[') {
                TemplateLogic.readCustomApps(js, topInstance.customApps, MAX_CUSTOM_APPS, 1024);
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) { js.expect('}'); break; }
        }
        if (js.peekNonWs() >= 0) {
            throw new IOException("trailing data after JSON object");
        }

        if (!FORMAT_ID.equals(format)) {
            throw new BundleFormatException(I18n.t(S.setsec_backup_err_format));
        }
        if (!hasSchema || schemaVer != SCHEMA_VERSION) {
            throw new BundleFormatException(I18n.t(S.setsec_backup_err_schema, schemaVer));
        }
        if (!hasKind || (!KIND_INSTANCE.equals(kind) && !KIND_BACKUP.equals(kind))) {
            throw new BundleFormatException(I18n.t(S.setsec_backup_err_kind, kind));
        }
        bundle.format = FORMAT_ID;
        bundle.schemaVersion = SCHEMA_VERSION;
        bundle.kind = kind;
        if (KIND_INSTANCE.equals(kind)) {
            if (topInstance.name.isEmpty() && !suggestedName.isEmpty()) topInstance.name = suggestedName;
            /* Share bundles never carry machine-local proxy/binds/vkIcd. */
            topInstance.proxy = "";
            topInstance.binds = "";
            topInstance.vkIcd = "";
            if (!topInstance.hasAnythingToImport()) {
                throw new BundleFormatException(I18n.t(S.setsec_backup_err_nothing));
            }
            bundle.instance = topInstance;
        } else if (bundle.globalSettings.isEmpty() && bundle.instances.isEmpty()) {
            throw new BundleFormatException(I18n.t(S.setsec_backup_err_nothing));
        }
        return bundle;

    }

    private static int readStrictInt(JsonStream js) throws IOException {
        int b = js.peekNonWs();
        if ((b >= '0' && b <= '9') || b == '-') {
            long v = js.readLongOrSkip();
            if (v >= Integer.MIN_VALUE && v <= Integer.MAX_VALUE) return (int) v;
            return -1;
        }
        js.skipValue(0);
        return -1;
    }

    private static Float readNullableFloat(JsonStream js) throws IOException {
        int b = js.peekNonWs();
        if ((b >= '0' && b <= '9') || b == '-') {
            double d = js.readDoubleOrSkip();
            return Double.isFinite(d) ? (float) d : null;
        }
        js.skipValue(0);
        return null;
    }

    private static Integer readNullableInt(JsonStream js) throws IOException {
        int b = js.peekNonWs();
        if ((b >= '0' && b <= '9') || b == '-') {
            long v = js.readLongOrSkip();
            if (v >= Integer.MIN_VALUE && v <= Integer.MAX_VALUE) return (int) v;
            return null;
        }
        js.skipValue(0);
        return null;
    }

    private static void readGlobalSettings(JsonStream js, GlobalSettings gs, List<String> blocked) throws IOException {
        js.expect('{');
        while (!js.tryConsume('}')) {
            String k = js.readString();
            js.expect(':');
            if ("displayAndInput".equals(k) && js.peekNonWs() == '{') {
                readScalarObject(js, gs, SEC_DISPLAY, null);
            } else if ("networkAndMirrors".equals(k) && js.peekNonWs() == '{') {
                readNetworkAndMirrors(js, gs);
            } else if ("gpuAndSystem".equals(k) && js.peekNonWs() == '{') {
                readScalarObject(js, gs, SEC_GPU, blocked);
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) { js.expect('}'); break; }
        }
    }

    private static void readScalarObject(JsonStream js, GlobalSettings gs, int section,
                                         List<String> blocked) throws IOException {
        js.expect('{');
        while (!js.tryConsume('}')) {
            String k = js.readString();
            js.expect(':');
            ScalarField f = SCALAR_BY_KEY.get(k);
            if (f != null && f.section == section) {
                readScalarValue(js, gs, f, blocked);
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) { js.expect('}'); break; }
        }
    }

    private static void readScalarValue(JsonStream js, GlobalSettings gs, ScalarField f,
                                        List<String> blocked) throws IOException {
        switch (f.type) {
            case TYPE_STRING:
                if (js.peekNonWs() == '"') {
                    String norm = normalizeString(f.normId, js.readString(), blocked);
                    if (norm != null || (f.flags & FLAG_KEEP_PREV_ON_NULL) == 0) {
                        gs.values[f.index] = norm;
                    }
                } else {
                    js.skipValue(0);
                }
                break;
            case TYPE_BOOL:
                gs.values[f.index] = TemplateLogic.readNullableBool(js);
                break;
            case TYPE_INT: {
                Integer v = readNullableInt(js);
                if (v != null) gs.values[f.index] = normalizeInt(f.normId, v);
                break;
            }
            case TYPE_FLOAT: {
                Float v = readNullableFloat(js);
                if (v != null) gs.values[f.index] = normalizeFloat(f.normId, v);
                break;
            }
            default:
                js.skipValue(0);
                break;
        }
    }

    private static void readNetworkAndMirrors(JsonStream js, GlobalSettings gs) throws IOException {
        js.expect('{');
        while (!js.tryConsume('}')) {
            String k = js.readString();
            js.expect(':');
            if ("customMirrors".equals(k) && js.peekNonWs() == '[') {
                readCustomMirrors(js, gs.customMirrors);
            } else if ("extraCaches".equals(k) && js.peekNonWs() == '[') {
                readExtraCaches(js, gs.extraCaches);
            } else if ("customSources".equals(k) && js.peekNonWs() == '[') {
                readCustomSources(js, gs.customSources);
            } else {
                ScalarField f = SCALAR_BY_KEY.get(k);
                if (f != null && f.section == SEC_NETWORK) {
                    readScalarValue(js, gs, f, null);
                } else {
                    js.skipValue(0);
                }
            }
            if (!js.tryConsume(',')) { js.expect('}'); break; }
        }
    }

    private static void readCustomMirrors(JsonStream js, List<MirrorLogic.MirrorSpec> out) throws IOException {
        js.expect('[');
        Set<String> seen = new HashSet<>();
        while (!js.tryConsume(']')) {
            if (js.peekNonWs() == '{' && out.size() < MAX_CUSTOM_MIRRORS) {
                js.expect('{');
                String id = "", name = "", store = "", channels = "";
                while (!js.tryConsume('}')) {
                    String k = js.readString();
                    js.expect(':');
                    if ("id".equals(k) && js.peekNonWs() == '"') id = TemplateLogic.sanitizeSingleLine(js.readString(), 64);
                    else if ("name".equals(k) && js.peekNonWs() == '"') name = TemplateLogic.sanitizeSingleLine(js.readString(), 128);
                    else if ("store".equals(k) && js.peekNonWs() == '"') store = js.readString();
                    else if ("channels".equals(k) && js.peekNonWs() == '"') channels = js.readString();
                    else js.skipValue(0);
                    if (!js.tryConsume(',')) { js.expect('}'); break; }
                }
                MirrorLogic.MirrorSpec m = new MirrorLogic.MirrorSpec(id, name, store, channels);
                if (m.isComplete() && !MirrorLogic.isBuiltinId(m.id) && seen.add(m.id)) {
                    out.add(m);
                }
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) { js.expect(']'); break; }
        }
    }

    private static void readExtraCaches(JsonStream js, List<MirrorLogic.ExtraCacheSpec> out) throws IOException {
        js.expect('[');
        Set<String> seen = new HashSet<>();
        while (!js.tryConsume(']')) {
            if (js.peekNonWs() == '{' && out.size() < MAX_EXTRA_CACHES) {
                js.expect('{');
                String id = "", name = "", url = "", publicKey = "";
                int priority = 0;
                boolean enabled = true;
                while (!js.tryConsume('}')) {
                    String k = js.readString();
                    js.expect(':');
                    if ("id".equals(k) && js.peekNonWs() == '"') id = TemplateLogic.sanitizeSingleLine(js.readString(), 64);
                    else if ("name".equals(k) && js.peekNonWs() == '"') name = TemplateLogic.sanitizeSingleLine(js.readString(), 128);
                    else if ("url".equals(k) && js.peekNonWs() == '"') url = js.readString();
                    else if ("publicKey".equals(k) && js.peekNonWs() == '"') publicKey = js.readString();
                    else if ("priority".equals(k)) priority = (int) js.readLongOrSkip();
                    else if ("enabled".equals(k)) enabled = js.readBooleanOrSkip();
                    else js.skipValue(0);
                    if (!js.tryConsume(',')) { js.expect('}'); break; }
                }
                String cleanKey = MirrorLogic.isValidPublicKey(publicKey) ? publicKey.trim() : "";
                MirrorLogic.ExtraCacheSpec c = new MirrorLogic.ExtraCacheSpec(id, name, url, cleanKey, priority, enabled);
                if (!c.id.isEmpty() && !c.url.isEmpty() && seen.add(c.id)) out.add(c);
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) { js.expect(']'); break; }
        }
    }

    private static void readCustomSources(JsonStream js, List<NixStoreLogic.SourceSpec> out) throws IOException {
        js.expect('[');
        Set<String> seen = new HashSet<>();
        while (!js.tryConsume(']')) {
            if (js.peekNonWs() == '{' && out.size() < MAX_CUSTOM_SOURCES) {
                js.expect('{');
                String id = "", name = "", flakeUrl = "", indexUrl = "", strip = "", cacheId = "";
                while (!js.tryConsume('}')) {
                    String k = js.readString();
                    js.expect(':');
                    if ("id".equals(k) && js.peekNonWs() == '"') id = js.readString().trim();
                    else if ("name".equals(k) && js.peekNonWs() == '"') name = TemplateLogic.sanitizeSingleLine(js.readString(), 128);
                    else if ("flakeUrl".equals(k) && js.peekNonWs() == '"') flakeUrl = js.readString();
                    else if ("indexUrl".equals(k) && js.peekNonWs() == '"') indexUrl = js.readString();
                    else if ("attrStripPrefix".equals(k) && js.peekNonWs() == '"') strip = TemplateLogic.sanitizeSingleLine(js.readString(), 128);
                    else if ("cacheId".equals(k) && js.peekNonWs() == '"') cacheId = TemplateLogic.sanitizeSingleLine(js.readString(), 64);
                    else js.skipValue(0);
                    if (!js.tryConsume(',')) { js.expect('}'); break; }
                }
                if (NixStoreLogic.isValidSourceId(id) && !NixStoreLogic.isBuiltinSourceId(id) && seen.add(id)) {
                    NixStoreLogic.SourceSpec sp = new NixStoreLogic.SourceSpec(
                        id, name, NixStoreLogic.SOURCE_TYPE_FLAKE, flakeUrl, indexUrl, strip, cacheId, false);
                    if (!sp.flakeUrl.isEmpty()) out.add(sp);
                }
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) { js.expect(']'); break; }
        }
    }

    private static void readInstancesArray(JsonStream js, List<InstanceBundle> out,
                                           List<String> blocked, boolean preferChinese) throws IOException {
        js.expect('[');
        while (!js.tryConsume(']')) {
            if (js.peekNonWs() == '{' && out.size() < MAX_INSTANCES) {
                InstanceBundle ib = readInstanceBundleObj(js, true, blocked, preferChinese);
                if (ib != null && ib.hasAnythingToImport()) out.add(ib);
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) { js.expect(']'); break; }
        }
    }

    private static InstanceBundle readInstanceBundleObj(JsonStream js, boolean allowSensitiveInstFields,
                                                        List<String> blocked, boolean preferChinese) throws IOException {
        js.expect('{');
        InstanceBundle ib = new InstanceBundle();
        while (!js.tryConsume('}')) {
            String k = js.readString();
            js.expect(':');
            if ("name".equals(k)) {
                String val = TemplateLogic.sanitizeSingleLine(TemplateLogic.readLocalizedText(js, preferChinese), 64);
                if (!val.isEmpty()) ib.name = val;
            } else if ("description".equals(k)) {
                ib.description = sanitizeShortText(TemplateLogic.readLocalizedText(js, preferChinese), 500);
            } else if ("baseProfile".equals(k) && js.peekNonWs() == '"') {
                String bp = TemplateLogic.parseOptionalBaseProfile(js.readString());
                if (!bp.isEmpty()) ib.baseProfile = bp;
            } else if ("guestGpuMode".equals(k) && js.peekNonWs() == '"') {
                String ggm = GuestConfigLogic.normalizeBundleGuestGpuMode(js.readString());
                if (!ggm.isEmpty()) ib.guestGpuMode = ggm;
            } else if ("packages".equals(k) && js.peekNonWs() == '[') {
                readPackages(js, ib.packages);
            } else if ("instance".equals(k) && js.peekNonWs() == '{') {
                readInstanceFields(js, ib, allowSensitiveInstFields, blocked);
            } else if ("appOverrides".equals(k) && js.peekNonWs() == '{') {
                TemplateLogic.readAppOverrides(js, ib.appOverrides, MAX_OVERRIDES, true, 1024,
                    null, ib.effectiveDisplayName() + ".appOverrides", blocked);
            } else if ("customApps".equals(k) && js.peekNonWs() == '[') {
                TemplateLogic.readCustomApps(js, ib.customApps, MAX_CUSTOM_APPS, 1024);
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) { js.expect('}'); break; }
        }
        return ib;
    }

    private static void readInstanceFields(JsonStream js, InstanceBundle ib,
                                           boolean allowSensitiveInstFields, List<String> blocked) throws IOException {
        js.expect('{');
        while (!js.tryConsume('}')) {
            String k = js.readString();
            js.expect(':');
            if ("name".equals(k) && js.peekNonWs() == '"') {
                String nm = TemplateLogic.sanitizeSingleLine(js.readString(), 64);
                if (!nm.isEmpty()) ib.name = nm;
            } else if ("baseProfile".equals(k) && js.peekNonWs() == '"') {
                String bp = TemplateLogic.parseOptionalBaseProfile(js.readString());
                if (!bp.isEmpty()) ib.baseProfile = bp;
            } else if ("fakeRoot".equals(k)) {
                ib.fakeRoot = TemplateLogic.readNullableBool(js);
            } else if ("username".equals(k) && js.peekNonWs() == '"') {
                ib.username = GuestConfigLogic.sanitizeUsername(js.readString());
            } else if ("shell".equals(k) && js.peekNonWs() == '"') {
                ib.shell = TemplateLogic.sanitizeShell(js.readString());
            } else if ("lang".equals(k) && js.peekNonWs() == '"') {
                ib.lang = GuestConfigLogic.sanitizeLang(js.readString());
            } else if ("zink".equals(k)) {
                ib.zink = TemplateLogic.readNullableBool(js);
            } else if ("guestGpuMode".equals(k) && js.peekNonWs() == '"') {
                String ggm = GuestConfigLogic.normalizeBundleGuestGpuMode(js.readString());
                if (!ggm.isEmpty()) ib.guestGpuMode = ggm;
            } else if ("compatGlycin".equals(k)) {
                ib.compatGlycin = TemplateLogic.readNullableBool(js);
            } else if ("compatSandbox".equals(k)) {
                ib.compatSandbox = TemplateLogic.readNullableBool(js);
            } else if ("scale120".equals(k)) {
                ib.scale120 = ViewportLayoutLogic.clampScale120((int) js.readLongOrSkip());
            } else if ("extraEnv".equals(k) && js.peekNonWs() == '"') {
                ib.extraEnv = filterAndRecordEnv(js.readString(), ib.effectiveDisplayName() + ".extraEnv", blocked);
            } else if ("mirrorId".equals(k) && js.peekNonWs() == '"') {
                ib.mirrorId = TemplateLogic.sanitizeSingleLine(js.readString(), 64);
            } else if ("sharedSsh".equals(k)) {
                ib.sharedSsh = TemplateLogic.readNullableBool(js);
            } else if ("proxy".equals(k) && js.peekNonWs() == '"') {
                String raw = js.readString();
                if (allowSensitiveInstFields) {
                    String px = GuestConfigLogic.normalizeProxySpec(raw);
                    if (px != null) ib.proxy = px;
                }
            } else if ("binds".equals(k) && js.peekNonWs() == '"') {
                String raw = js.readString();
                if (allowSensitiveInstFields) {
                    ib.binds = sanitizeBindLines(raw, ib.effectiveDisplayName() + ".binds", blocked);
                }
            } else if ("vkIcd".equals(k) && js.peekNonWs() == '"') {
                String raw = js.readString();
                if (allowSensitiveInstFields) {
                    String icd = GuestConfigLogic.normalizeVkIcdSpec(raw);
                    if (icd != null) ib.vkIcd = icd;
                }
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) { js.expect('}'); break; }
        }
    }

    private static void readPackages(JsonStream js, List<TemplateLogic.TemplatePkg> out) throws IOException {
        js.expect('[');
        Set<String> seen = new HashSet<>();
        while (!js.tryConsume(']')) {
            if (js.peekNonWs() == '{' && out.size() < MAX_PACKAGES) {
                js.expect('{');
                String sid = NixStoreLogic.DEFAULT_SOURCE_ID;
                String attr = "";
                boolean unfree = false;
                while (!js.tryConsume('}')) {
                    String k = js.readString();
                    js.expect(':');
                    if ("sourceId".equals(k)) {
                        if (js.peekNonWs() == '"') sid = js.readString().trim();
                        else { js.skipValue(0); sid = ""; }
                    } else if ("attr".equals(k) && js.peekNonWs() == '"') {
                        attr = js.readString();
                    } else if ("allowUnfree".equals(k)) {
                        unfree = js.readBooleanOrSkip();
                    } else {
                        js.skipValue(0);
                    }
                    if (!js.tryConsume(',')) { js.expect('}'); break; }
                }
                TemplateLogic.TemplatePkg pkg = new TemplateLogic.TemplatePkg(sid, attr, unfree);
                if (pkg.isValid() && seen.add(pkg.sourceId + "#" + pkg.attr)) {
                    out.add(pkg);
                }
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) { js.expect(']'); break; }
        }
    }

    /* ======================== SECURITY INSPECTION ======================== */

    public static ImportRiskReport inspectRisks(ConfigBundle bundle) {
        List<String> blocked = new ArrayList<>();
        List<String> customApps = new ArrayList<>();
        List<String> envAndArgs = new ArrayList<>();
        List<String> netAndSources = new ArrayList<>();
        List<String> bindsAndIcd = new ArrayList<>();
        List<String> nonBuiltinPkgs = new ArrayList<>();

        if (bundle == null) {
            return new ImportRiskReport(blocked, customApps, envAndArgs, netAndSources, bindsAndIcd, nonBuiltinPkgs);
        }
        blocked.addAll(bundle.blockedWarnings);

        if (bundle.isBackup()) {
            GlobalSettings gs = bundle.globalSettings;
            String proxy = gs.getString("proxy");
            if (proxy != null && !proxy.isEmpty()) {
                netAndSources.add("[Global] proxy: " + proxy);
            }
            for (MirrorLogic.MirrorSpec m : gs.customMirrors) {
                netAndSources.add("[Global] mirror " + m.name + " (" + m.id + "): " + m.store + " " + m.channels);
            }
            for (MirrorLogic.ExtraCacheSpec c : gs.extraCaches) {
                if (c == null) continue;
                String keyPart = !c.publicKey.isEmpty() ? (" [" + c.publicKey + "]") : "";
                netAndSources.add("[Global] cache " + c.displayName() + ": " + c.url + keyPart);
            }
            for (NixStoreLogic.SourceSpec s : gs.customSources) {
                if (s == null || s.builtin) continue;
                netAndSources.add("[Global] source " + s.name + " (" + s.id + "): " + s.flakeUrl);
            }

            String binds = gs.getString("binds");
            if (binds != null && !binds.isEmpty()) {
                for (GuestConfigLogic.BindEntry b : GuestConfigLogic.parseBindEntries(binds)) {
                    bindsAndIcd.add("[Global] bind: " + b.spec());
                }
            }
            String vkIcd = gs.getString("vkIcd");
            if (vkIcd != null && !vkIcd.isEmpty()) {
                bindsAndIcd.add("[Global] vkIcd: " + vkIcd);
            }
        }

        for (InstanceBundle ib : bundle.allInstances()) {
            if (ib == null) continue;
            String label = "[" + ib.effectiveDisplayName() + "]";

            for (TemplateLogic.TemplateCustomApp ca : ib.customApps) {
                if (ca == null || !ca.isValid()) continue;
                String wd = !ca.workDir.isEmpty() ? (" (cwd=" + ca.workDir + ")") : "";
                customApps.add(label + " " + ca.name + ": " + ca.exec + wd);
            }

            String safeInstEnv = GuestConfigLogic.filterSafeExtraEnv(ib.extraEnv);
            if (!safeInstEnv.isEmpty()) {
                for (String line : safeInstEnv.split("\\r?\\n")) {
                    String t = line.trim();
                    if (!t.isEmpty()) envAndArgs.add(label + " extraEnv: " + t);
                }
            }
            for (Map.Entry<String, TemplateLogic.TemplateAppOverride> e : ib.appOverrides.entrySet()) {
                String appKey = e.getKey();
                TemplateLogic.TemplateAppOverride ov = e.getValue();
                if (ov == null) continue;
                if (ov.extraArgs != null && !ov.extraArgs.trim().isEmpty()) {
                    envAndArgs.add(label + " " + appKey + " extraArgs: " + ov.extraArgs.trim());
                }
                String safeAppEnv = GuestConfigLogic.filterSafeExtraEnv(ov.extraEnv);
                if (!safeAppEnv.isEmpty()) {
                    for (String line : safeAppEnv.split("\\r?\\n")) {
                        String t = line.trim();
                        if (!t.isEmpty()) envAndArgs.add(label + " " + appKey + " extraEnv: " + t);
                    }
                }
            }

            if (ib.proxy != null && !ib.proxy.isEmpty()) {
                netAndSources.add(label + " proxy: " + ib.proxy);
            }
            if (ib.binds != null && !ib.binds.isEmpty()) {
                for (GuestConfigLogic.BindEntry b : GuestConfigLogic.parseBindEntries(ib.binds)) {
                    bindsAndIcd.add(label + " bind: " + b.spec());
                }
            }
            if (ib.vkIcd != null && !ib.vkIcd.isEmpty()) {
                bindsAndIcd.add(label + " vkIcd: " + ib.vkIcd);
            }

            for (TemplateLogic.TemplatePkg pkg : ib.packages) {
                if (pkg != null && pkg.isValid() && !pkg.isBuiltinSource()) {
                    nonBuiltinPkgs.add(label + " " + pkg.sourceId + "#" + pkg.attr);
                }
            }
        }

        return new ImportRiskReport(blocked, customApps, envAndArgs, netAndSources, bindsAndIcd, nonBuiltinPkgs);
    }

    /* ======================== CONVERSION TO TemplateSpec ======================== */

    /**
     * Converts an {@link InstanceBundle} into a {@link TemplateLogic.TemplateSpec} ready for
     * {@link TemplateApplyHelper#applyWithResult}, respecting the user's {@link ImportOptions}.
     * Always re-applies {@link GuestConfigLogic#filterSafeExtraEnv}.
     */
    public static TemplateLogic.TemplateSpec toTemplateSpec(InstanceBundle ib, ImportOptions opts,
                                                            Set<String> knownCustomSourceIds) {
        TemplateLogic.TemplateSpec spec = new TemplateLogic.TemplateSpec();
        spec.thirdParty = true;
        if (ib == null) return spec;

        boolean allowCustomApps = opts != null && opts.allowCustomApps;
        boolean allowEnvAndArgs = opts != null && opts.allowExtraEnvAndArgs;
        boolean allowCustomSources = opts != null && opts.allowNetworkAndSources
            && knownCustomSourceIds != null && !knownCustomSourceIds.isEmpty();

        spec.id = "config-import";
        spec.name = ib.effectiveDisplayName();
        spec.description = ib.description != null ? ib.description : "";
        spec.suggestedName = ib.name != null ? ib.name : "";
        spec.baseProfile = TemplateLogic.parseOptionalBaseProfile(ib.baseProfile);
        spec.fakeRoot = ib.fakeRoot;
        spec.username = GuestConfigLogic.sanitizeUsername(ib.username);
        spec.shell = TemplateLogic.sanitizeShell(ib.shell);
        spec.lang = GuestConfigLogic.sanitizeLang(ib.lang);
        spec.zink = ib.zink;
        spec.compatGlycin = ib.compatGlycin;
        spec.compatSandbox = ib.compatSandbox;
        spec.scale120 = ViewportLayoutLogic.clampScale120(ib.scale120);
        spec.extraEnv = allowEnvAndArgs ? GuestConfigLogic.filterSafeExtraEnv(ib.extraEnv) : "";

        Set<String> seenPkgs = new HashSet<>();
        for (TemplateLogic.TemplatePkg p : ib.packages) {
            if (p == null || !p.isValid()) continue;
            boolean isBuiltin = p.isBuiltinSource();
            boolean allowCustom = !isBuiltin && allowCustomSources && knownCustomSourceIds.contains(p.sourceId);
            if (!isBuiltin && !allowCustom) continue;
            if (!seenPkgs.add(p.sourceId + "#" + p.attr)) continue;
            spec.packages.add(p);
        }

        for (Map.Entry<String, TemplateLogic.TemplateAppOverride> e : ib.appOverrides.entrySet()) {
            String key = TemplateLogic.sanitizeSingleLine(e.getKey(), 200);
            TemplateLogic.TemplateAppOverride src = e.getValue();
            if (key.isEmpty() || src == null) continue;
            TemplateLogic.TemplateAppOverride dst = src.copyFiltered(allowEnvAndArgs, true);
            if (!dst.isEmpty()) spec.appOverrides.put(key, dst);
        }

        if (allowCustomApps) {
            Set<String> seenApps = new HashSet<>();
            for (TemplateLogic.TemplateCustomApp ca : ib.customApps) {
                if (ca != null && ca.isValid() && seenApps.add(ca.key)) {
                    spec.customApps.add(ca);
                }
            }
        }

        return spec;
    }

    /* ======================== SYNC URL VALIDATION ======================== */

    /**
     * Normalizes and validates a remote config/sync URL:
     * - Accepts {@code https://...} URLs, GitHub blob/raw URLs (auto-rewriting
     *   {@code github.com/<owner>/<repo>/blob/<ref>/<path>} to
     *   {@code https://raw.githubusercontent.com/<owner>/<repo>/<ref>/<path>}),
     *   and shorthand {@code github:<owner>/<repo>[@<ref>]/<path>}.
     * - Rejects cleartext {@code http://}, non-HTTPS schemes, embedded credentials ({@code user:pass@}),
     *   whitespace/control chars, path traversal, and loopback/unspecified hosts (SSRF protection
     *   aligned with {@link MirrorLogic#validateHttpRedirect}).
     * Returns the normalized {@code https://...} URL, or {@code ""} if rejected.
     */
    public static String normalizeSyncUrl(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.isEmpty() || s.length() > MAX_SYNC_URL_LEN) return "";
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c <= 0x20 || c >= 0x7f || c == '\\' || c == '"' || c == '\'' || c == '#') return "";
        }

        String candidate;
        if (s.regionMatches(true, 0, "github:", 0, 7)) {
            candidate = expandGithubShorthand(s.substring(7));
            if (candidate.isEmpty()) return "";
        } else if (s.regionMatches(true, 0, "https://", 0, 8)) {
            candidate = "https://" + s.substring(8);
        } else {
            /* Reject cleartext http:// and any other scheme. */
            return "";
        }

        /* Reject any userinfo (including bare "@" in authority). */
        int authStart = 8; /* after "https://" */
        int authEnd = candidate.length();
        for (int i = authStart; i < candidate.length(); i++) {
            char c = candidate.charAt(i);
            if (c == '/' || c == '?' || c == '#') { authEnd = i; break; }
            if (c == '@') return "";
        }
        if (authEnd <= authStart) return "";

        URL u;
        try {
            u = new URL(candidate);
        } catch (MalformedURLException e) {
            return "";
        }
        if (!"https".equalsIgnoreCase(u.getProtocol())) return "";
        if (u.getUserInfo() != null && !u.getUserInfo().isEmpty()) return "";
        int port = u.getPort();
        if (port != -1 && (port < 1 || port > 65535)) return "";
        String host = u.getHost();
        if (host == null || host.trim().isEmpty()) return "";
        if (MirrorLogic.isLoopbackOrUnspecifiedHost(host)) return "";

        /* Auto-convert github.com/<owner>/<repo>/(blob|raw)/<ref>/<path> -> raw.githubusercontent.com */
        String hostLower = host.toLowerCase(Locale.ROOT);
        if (("github.com".equals(hostLower) || "www.github.com".equals(hostLower))
                && (port == -1 || port == 443)) {
            String rewritten = maybeRewriteGithubBlobUrl(u.getPath());
            if (rewritten != null) {
                if (rewritten.isEmpty()) return "";
                candidate = rewritten;
            }
        }

        /* Final defense-in-depth gate through MirrorLogic.validateHttpRedirect. */
        if (MirrorLogic.validateHttpRedirect("https://example.invalid/", "https://example.invalid/", candidate) != null) {
            return "";
        }
        return candidate;
    }

    private static String expandGithubShorthand(String spec) {
        if (spec == null || spec.isEmpty() || spec.startsWith("/")) return "";
        int q = spec.indexOf('?');
        if (q >= 0) return "";
        String[] segs = spec.split("/", -1);
        if (segs.length < 3) return "";
        String owner = segs[0];
        String repoPart = segs[1];
        String repo;
        String ref = "HEAD";
        int at = repoPart.indexOf('@');
        if (at >= 0) {
            repo = repoPart.substring(0, at);
            ref = repoPart.substring(at + 1);
        } else {
            repo = repoPart;
        }
        if (!isSafeGithubIdent(owner) || !isSafeGithubIdent(repo) || !isSafePathSegment(ref)) return "";
        StringBuilder path = new StringBuilder();
        for (int i = 2; i < segs.length; i++) {
            if (!isSafePathSegment(segs[i])) return "";
            if (path.length() > 0) path.append('/');
            path.append(segs[i]);
        }
        return "https://raw.githubusercontent.com/" + owner + "/" + repo + "/" + ref + "/" + path;
    }

    /** Returns rewritten URL if path is a GitHub blob/raw URL, "" if invalid traversal, or null if not a blob/raw URL. */
    private static String maybeRewriteGithubBlobUrl(String rawPath) {
        if (rawPath == null || !rawPath.startsWith("/")) return null;
        String trimmed = rawPath.substring(1);
        String[] segs = trimmed.split("/", -1);
        if (segs.length < 5) return null;
        if (!"blob".equals(segs[2]) && !"raw".equals(segs[2])) return null;
        String owner = segs[0];
        String repo = segs[1];
        if (!isSafeGithubIdent(owner) || !isSafeGithubIdent(repo)) return "";
        StringBuilder tail = new StringBuilder();
        for (int i = 3; i < segs.length; i++) {
            if (!isSafePathSegment(segs[i])) return "";
            if (tail.length() > 0) tail.append('/');
            tail.append(segs[i]);
        }
        return "https://raw.githubusercontent.com/" + owner + "/" + repo + "/" + tail;
    }

    private static boolean isSafeGithubIdent(String s) {
        if (s == null || s.isEmpty() || s.length() > 100 || ".".equals(s) || "..".equals(s)) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                || (c >= '0' && c <= '9') || c == '-' || c == '_' || c == '.';
            if (!ok) return false;
        }
        return true;
    }

    private static boolean isSafePathSegment(String s) {
        if (s == null || s.isEmpty() || ".".equals(s) || "..".equals(s)) return false;
        if (s.contains("..")) return false;
        return true;
    }

    /** Formats a short human-readable display label for a saved sync URL. */
    public static String shortUrlLabel(String normalizedUrl) {
        if (normalizedUrl == null || normalizedUrl.isEmpty()) return "";
        String s = normalizedUrl;
        if (s.startsWith("https://")) s = s.substring(8);
        if (s.startsWith("raw.githubusercontent.com/")) {
            s = "github:" + s.substring("raw.githubusercontent.com/".length());
        }
        return s.length() > 56 ? (s.substring(0, 53) + "...") : s;
    }

    /* ======================== SANITIZERS & ENV BLOCKING ======================== */

    static String filterAndRecordEnv(String raw, String contextLabel, List<String> blockedOut) {
        if (raw == null || raw.trim().isEmpty()) return "";
        if (blockedOut != null) {
            for (String line : raw.split("\\r?\\n")) {
                String s = line.trim();
                if (s.isEmpty() || s.startsWith("#")) continue;
                String key = "";
                if (s.startsWith("!")) {
                    key = s.substring(1).trim();
                } else if (s.startsWith("unset ") || s.startsWith("unset\t")) {
                    key = s.substring(5).trim();
                } else {
                    int eq = s.indexOf('=');
                    if (eq > 0) key = s.substring(0, eq).trim();
                }
                if (!key.isEmpty() && GuestConfigLogic.isDangerousEnvKey(key)) {
                    blockedOut.add(contextLabel + ": " + key);
                }
            }
        }
        return GuestConfigLogic.filterSafeExtraEnv(raw);
    }

    public static String sanitizeBindLines(String raw, String contextLabel, List<String> blockedOut) {
        if (raw == null || raw.trim().isEmpty()) return "";
        List<GuestConfigLogic.BindEntry> clean = new ArrayList<>();
        for (String line : raw.split("\\r?\\n")) {
            String s = line.trim();
            if (s.isEmpty() || s.startsWith("#")) continue;
            GuestConfigLogic.BindEntry e = GuestConfigLogic.BindEntry.parse(s);
            if (e == null || GuestConfigLogic.validateBindPairDetailed(e.host, e.guest) != null) {
                if (blockedOut != null && contextLabel != null) {
                    blockedOut.add(contextLabel + ": invalid bind \"" + TemplateLogic.sanitizeSingleLine(s, 80) + "\"");
                }
                continue;
            }
            if (!GuestConfigLogic.containsBind(clean, e.host, e.guest) && clean.size() < GuestConfigLogic.MAX_USER_BINDS) {
                clean.add(e);
            }
        }
        return GuestConfigLogic.formatBindEntries(clean);
    }

    private static String sanitizeShortText(String raw, int maxLen) {
        if (raw == null) return "";
        StringBuilder sb = new StringBuilder();
        String s = raw.trim();
        for (int i = 0; i < s.length() && sb.length() < maxLen; i++) {
            char c = s.charAt(i);
            if (c == '\n' || (c >= 0x20 && c != 0x7f)) sb.append(c);
        }
        return sb.toString().trim();
    }

    private static String normalizeTheme(String raw) {
        if (THEME_LIGHT.equals(raw)) return THEME_LIGHT;
        if (THEME_DARK.equals(raw)) return THEME_DARK;
        return THEME_SYSTEM;
    }

    private static String normalizeTouchMode(String raw) {
        return TOUCH_TRACKPAD.equals(raw) ? TOUCH_TRACKPAD : TOUCH_DIRECT;
    }

    private static String normalizeGithubMirrorMode(String raw) {
        if (GithubMirrorPolicy.GH_MIRROR_MODE_DIRECT.equals(raw)) return GithubMirrorPolicy.GH_MIRROR_MODE_DIRECT;
        if (GithubMirrorPolicy.GH_MIRROR_MODE_CUSTOM.equals(raw)) return GithubMirrorPolicy.GH_MIRROR_MODE_CUSTOM;
        return GithubMirrorPolicy.GH_MIRROR_MODE_AUTO;
    }

    private static float clampTrackpadSensitivity(float v) {
        return Float.isFinite(v) ? Math.max(0.5f, Math.min(2.5f, v)) : 1.0f;
    }

    private static float clampUnit(float v, float fallback) {
        return Float.isFinite(v) ? Math.max(0f, Math.min(1f, v)) : fallback;
    }

    /* ======================== ZERO-DEP PRETTY JSON WRITER ======================== */

    private static final class JsonWriter {
        private final StringBuilder sb = new StringBuilder(1024);
        private final boolean[] needComma = new boolean[32];
        private int depth = 0;

        void beginObj() {
            sb.append('{');
            depth++;
            needComma[depth] = false;
        }

        void endObj() {
            boolean hadItems = needComma[depth];
            depth--;
            if (hadItems) {
                sb.append('\n');
                indent();
            }
            sb.append('}');
        }

        void beginArr() {
            sb.append('[');
            depth++;
            needComma[depth] = false;
        }

        void endArr() {
            boolean hadItems = needComma[depth];
            depth--;
            if (hadItems) {
                sb.append('\n');
                indent();
            }
            sb.append(']');
        }

        void key(String name) {
            if (needComma[depth]) sb.append(',');
            needComma[depth] = true;
            sb.append('\n');
            indent();
            sb.append(JsonStream.quoteJson(name)).append(": ");
        }

        void arrElem() {
            if (needComma[depth]) sb.append(',');
            needComma[depth] = true;
            sb.append('\n');
            indent();
        }

        void fieldStr(String k, String v) {
            key(k);
            sb.append(JsonStream.quoteJson(v));
        }

        void fieldBool(String k, boolean v) {
            key(k);
            sb.append(v ? "true" : "false");
        }

        void fieldInt(String k, int v) {
            key(k);
            sb.append(v);
        }

        void fieldLong(String k, long v) {
            key(k);
            sb.append(v);
        }

        void fieldFloat(String k, float v) {
            key(k);
            if (!Float.isFinite(v)) {
                sb.append('0');
            } else {
                String s = String.format(Locale.US, "%.4f", v);
                int end = s.length();
                while (end > 1 && s.charAt(end - 1) == '0' && s.charAt(end - 2) != '.') end--;
                sb.append(s, 0, end);
            }
        }

        void newline() {
            sb.append('\n');
        }

        private void indent() {
            for (int i = 0; i < depth; i++) sb.append("  ");
        }

        @Override
        public String toString() {
            return sb.toString();
        }
    }
}
