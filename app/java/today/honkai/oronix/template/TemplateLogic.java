package today.honkai.oronix.template;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.core.ChannelLogic;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.JsonStream;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.display.ViewportLayoutLogic;
import today.honkai.oronix.distro.DesktopEntryLogic;
import today.honkai.oronix.input.ImePolicyLogic;
import today.honkai.oronix.core.NixStoreLogic;

/**
 * Pure-JVM template model, the parser of the {@code templates.nix} format (the packages channel's and a flake
 * source's {@code oronixTemplates.<system>}), and package/cache filtering helpers.
 */
public final class TemplateLogic {
    public static final String BUILTIN_ID_MINIMAL = BuiltinTemplates.ID_MINIMAL;
    public static final String PRESET_ID_STARTER = "starter-desktop";
    static final int MAX_TEMPLATES_JSON_BYTES = 2 * 1024 * 1024;
    static final int MAX_PRESET_OVERRIDES = 64;

    /** Separates a flake source id from its template id; channel template ids never contain it. */
    public static final char PRESET_ID_SEP = ':';
    static final String AUTHOR = "Oronix";
    /** Key prefix of template launchers among an instance's custom apps; launch recipes match on it. */
    public static final String LAUNCHER_KEY_PREFIX = "builtin:";

    private TemplateLogic() {}

    public static final class TemplatePkg {
        public final String sourceId;
        public final String attr;
        public final boolean allowUnfree;

        public TemplatePkg(String sourceId, String attr, boolean allowUnfree) {
            String sid = sourceId != null ? sourceId.trim() : "";
            this.sourceId = isBuiltinSourceId(sid) || NixStoreLogic.isValidSourceId(sid) ? sid : "";
            String rawAttr = attr != null ? attr.trim() : "";
            this.attr = NixStoreLogic.stripSystemAttrPrefix(rawAttr);
            this.allowUnfree = allowUnfree;
        }

        public boolean isValid() {
            return !sourceId.isEmpty() && NixStoreLogic.isValidAttr(attr);
        }

        /** Whether the package comes from the packages channel or a built-in nixpkgs source. */
        public boolean isBuiltinSource() {
            return isBuiltinSourceId(sourceId);
        }

        /** Whether the package is installed by store path from the packages channel. */
        public boolean isChannel() {
            return ChannelLogic.PACKAGES.sourceId().equals(sourceId);
        }

        private static boolean isBuiltinSourceId(String sid) {
            return ChannelLogic.PACKAGES.sourceId().equals(sid) || NixStoreLogic.isBuiltinSourceId(sid);
        }
    }

    public static final class TemplateAppOverride {
        public String extraArgs = "";
        public String extraEnv = "";
        public Boolean compatGlycin;
        public Boolean compatSandbox;
        public int scale120;
        public String orientation = "";
        public String imeMode = "";
        public boolean disableAutoIme;
        public String backMode = "";
        public String windowSize = "";
        public String recipe = "";
        public boolean hidden;

        public boolean isEmpty() {
            return (extraArgs == null || extraArgs.trim().isEmpty())
                && (extraEnv == null || extraEnv.trim().isEmpty())
                && compatGlycin == null && compatSandbox == null
                && scale120 <= 0
                && (orientation == null || orientation.isEmpty())
                && (imeMode == null || imeMode.isEmpty())
                && !disableAutoIme
                && (backMode == null || backMode.isEmpty())
                && (windowSize == null || windowSize.isEmpty())
                && (recipe == null || recipe.isEmpty())
                && !hidden;
        }

        TemplateAppOverride copyFiltered(boolean includeEnvAndArgs, boolean filterSafeEnv) {
            TemplateAppOverride dst = new TemplateAppOverride();
            if (includeEnvAndArgs) {
                dst.extraArgs = filterSafeEnv
                    ? sanitizeSingleLine(extraArgs, 1024)
                    : (extraArgs != null ? extraArgs : "");
                dst.extraEnv = filterSafeEnv
                    ? GuestConfigLogic.filterSafeExtraEnv(extraEnv)
                    : (extraEnv != null ? extraEnv : "");
            }
            dst.compatGlycin = compatGlycin;
            dst.compatSandbox = compatSandbox;
            dst.scale120 = ViewportLayoutLogic.clampScale120(scale120);
            dst.orientation = ViewportLayoutLogic.normalizeOrientation(orientation);
            dst.imeMode = ImePolicyLogic.normalizeImeModeOverride(imeMode);
            dst.disableAutoIme = disableAutoIme;
            dst.backMode = ViewportLayoutLogic.normalizeBackModeOverride(backMode);
            dst.windowSize = ViewportLayoutLogic.normalizeWindowSize(windowSize);
            dst.recipe = DesktopEntryLogic.normalizeRecipeOverride(recipe);
            dst.hidden = hidden;
            return dst;
        }
    }

    public static final class TemplateCustomApp {
        public final String key;
        public final String name;
        public final String exec;
        public final boolean terminal;
        public final String workDir;

        public TemplateCustomApp(String key, String name, String exec, boolean terminal, String workDir) {
            this.key = sanitizeSingleLine(key, 128);
            this.name = sanitizeSingleLine(name, 128);
            this.exec = sanitizeSingleLine(exec, 1024);
            this.terminal = terminal;
            this.workDir = sanitizeWorkDir(workDir);
        }

        public boolean isValid() {
            return !key.isEmpty() && !name.isEmpty() && !exec.isEmpty();
        }
    }

    public static final class TemplateSpec {
        public String id = "";
        public String name = "";
        public String description = "";
        String author = AUTHOR;
        public String suggestedName = "";
        public String sourceId = ChannelLogic.PACKAGES.sourceId();
        public String sourceName = "";
        public boolean thirdParty;
        final List<TemplatePkg> packages = new ArrayList<>();
        final List<String> strippedDangerousEnvKeys = new ArrayList<>();

        /* Optional portable instance settings. */
        public String baseProfile = "";
        public String extraEnv = "";
        public String username = "";
        public Boolean fakeRoot;
        String lang = "";
        Boolean zink;
        Boolean compatGlycin;
        Boolean compatSandbox;
        String shell = "";
        int scale120;
        final Map<String, TemplateAppOverride> appOverrides = new LinkedHashMap<>();
        final List<TemplateCustomApp> customApps = new ArrayList<>();

        public boolean hasBaseInstanceSettings() {
            return (baseProfile != null && !baseProfile.isEmpty())
                || (extraEnv != null && !extraEnv.trim().isEmpty())
                || (lang != null && !lang.isEmpty())
                || zink != null || compatGlycin != null || compatSandbox != null
                || (shell != null && !shell.isEmpty())
                || scale120 > 0;
        }

        public boolean hasAppCustomizations() {
            return !appOverrides.isEmpty() || !customApps.isEmpty();
        }

        public boolean hasPortableSettings() {
            return hasBaseInstanceSettings() || hasAppCustomizations();
        }

        public boolean hasAnythingToApply() {
            return !packages.isEmpty() || hasPortableSettings();
        }
    }

    static final class MissingFilterResult {
        final List<TemplatePkg> missing;
        final List<TemplatePkg> alreadyInstalled;

        MissingFilterResult(List<TemplatePkg> missing, List<TemplatePkg> alreadyInstalled) {
            this.missing = Collections.unmodifiableList(missing);
            this.alreadyInstalled = Collections.unmodifiableList(alreadyInstalled);
        }
    }

    /* ======================== ID & FIELD VALIDATION ======================== */

    static String safeTemplateId(String raw) {
        if (raw == null) return "";
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder();
        char prev = 0;
        for (int i = 0; i < lower.length() && sb.length() < 64; i++) {
            char c = lower.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) {
                sb.append(c);
                prev = c;
            } else if ((c == '-' || c == '_' || c == ' ' || c == '.') && sb.length() > 0 && prev != '-' && prev != '_') {
                char sep = (c == '_') ? '_' : '-';
                sb.append(sep);
                prev = sep;
            }
        }
        while (sb.length() > 0) {
            char last = sb.charAt(sb.length() - 1);
            if (last == '-' || last == '_') sb.setLength(sb.length() - 1);
            else break;
        }
        return sb.toString();
    }

    static String sanitizeShell(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.isEmpty() || !s.startsWith("/") || s.length() > 128) return "";
        if (s.contains("..") || s.indexOf(':') >= 0) return "";
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c <= 0x20 || c == 0x7f || c == '"' || c == '\'' || c == ';' || c == '|' || c == '&' || c == '$') {
                return "";
            }
        }
        return s;
    }

    static String sanitizeSingleLine(String raw, int maxLen) {
        if (raw == null) return "";
        StringBuilder sb = new StringBuilder();
        String s = raw.trim();
        for (int i = 0; i < s.length() && sb.length() < maxLen; i++) {
            char c = s.charAt(i);
            if (c >= 0x20 && c != 0x7f) sb.append(c);
        }
        return sb.toString().trim();
    }

    static String sanitizeWorkDir(String raw) {
        if (raw == null) return "";
        String s = sanitizeSingleLine(raw, 256);
        return s.startsWith("/") ? s : "";
    }

    /** Parses an optional preset baseProfile field ({@code "desktop"} / {@code "cli"}), or {@code ""} if absent/invalid. */
    public static String parseOptionalBaseProfile(String raw) {
        if (raw == null) return "";
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if (GuestConfigLogic.BASE_PROFILE_DESKTOP.equals(s)) return GuestConfigLogic.BASE_PROFILE_DESKTOP;
        if (GuestConfigLogic.BASE_PROFILE_CLI.equals(s)) return GuestConfigLogic.BASE_PROFILE_CLI;
        return "";
    }

    /** Incrementally merges safe {@code extraEnv} lines into an instance's existing {@code extraEnv} text. */
    public static String mergeExtraEnv(String existing, String incoming) {
        String inc = incoming != null ? incoming.trim() : "";
        String cur = existing != null ? existing : "";
        if (inc.isEmpty()) return cur;
        if (cur.trim().isEmpty()) return inc;
        Set<String> seenLines = new HashSet<>();
        StringBuilder out = new StringBuilder();
        for (String line : cur.split("\\r?\\n")) {
            String t = line.trim();
            if (!t.isEmpty()) seenLines.add(t);
            if (out.length() > 0) out.append('\n');
            out.append(line);
        }
        for (String line : inc.split("\\r?\\n")) {
            String t = line.trim();
            if (t.isEmpty() || seenLines.contains(t)) continue;
            seenLines.add(t);
            if (out.length() > 0) out.append('\n');
            out.append(t);
        }
        return out.toString();
    }

    /** The first channel preset, or {@link BuiltinTemplates#ID_MINIMAL} when there is none. */
    public static String selectDefaultPresetId(List<TemplateSpec> presets) {
        for (TemplateSpec spec : presets) {
            if (!spec.thirdParty && !BuiltinTemplates.isMinimalId(spec.id)) return spec.id;
        }
        return BuiltinTemplates.ID_MINIMAL;
    }

    /**
     * Returns true when a newly created instance may apply package-dependent app customizations
     * immediately before preflight (only for settings-only presets with no packages).
     */
    public static boolean shouldApplyAppCustomizationsImmediately(TemplateSpec template,
                                                                  boolean isNewInstance) {
        return isNewInstance
            && template != null
            && template.packages.isEmpty()
            && template.hasAppCustomizations();
    }

    /**
     * Returns true when package-dependent app customizations ({@code appOverrides} / {@code customApps})
     * may be applied on the "no missing packages" path. Settings-only presets always qualify;
     * package presets require at least one package to already be installed so they never inject broken launchers.
     */
    public static boolean shouldApplyAppCustomizationsWhenNoMissing(TemplateSpec template,
                                                                    int alreadyInstalledCount) {
        if (template == null || !template.hasAppCustomizations()) return false;
        return template.packages.isEmpty() || alreadyInstalledCount > 0;
    }

    /**
     * Returns true when deferred app customizations ({@code appOverrides} / {@code customApps})
     * should be applied after a batch install (or retry) pass completes.
     */
    public static boolean shouldApplyAppCustomizationsAfterBatch(TemplateSpec template,
                                                                 boolean wantAppCustomizations,
                                                                 boolean alreadyApplied,
                                                                 int succeededCount,
                                                                 int alreadyInstalledCount) {
        if (!wantAppCustomizations || alreadyApplied) return false;
        if (template == null || !template.hasAppCustomizations()) return false;
        return succeededCount > 0 || alreadyInstalledCount > 0;
    }

    /**
     * Returns true when the preflight confirmation dialog for an existing instance should show
     * the "Also merge template instance settings" checkbox.
     */
    public static boolean shouldShowMergeSettingsCheckbox(TemplateSpec template,
                                                          boolean isNewInstance,
                                                          int readyCount,
                                                          int unfreeCount,
                                                          int alreadyInstalledCount) {
        if (isNewInstance || template == null) return false;
        if (template.hasBaseInstanceSettings()) return true;
        return template.hasAppCustomizations()
            && (readyCount > 0 || unfreeCount > 0 || alreadyInstalledCount > 0);
    }

    /**
     * Returns true when "Merge Settings Only" can run with 0 packages queued for install:
     * requires either base instance settings or eligible app customizations (at least one
     * preset package already installed).
     */
    public static boolean canMergeSettingsWithoutInstall(TemplateSpec template,
                                                         int alreadyInstalledCount) {
        if (template == null) return false;
        return template.hasBaseInstanceSettings()
            || shouldApplyAppCustomizationsWhenNoMissing(template, alreadyInstalledCount);
    }

    /**
     * Returns true when merging settings in the preflight confirmation dialog will include
     * package-dependent app customizations (either immediately because packages are already
     * installed, or deferred until batch install succeeds because {@code selectedInstallCount > 0}).
     */
    public static boolean willMergeIncludeAppCustomizations(TemplateSpec template,
                                                            int selectedInstallCount,
                                                            int alreadyInstalledCount) {
        if (template == null || !template.hasAppCustomizations()) return false;
        return template.packages.isEmpty() || selectedInstallCount > 0 || alreadyInstalledCount > 0;
    }

    /* ======================== PACKAGE & CACHE FILTERING ======================== */

    static Set<String> collectInstalledAttrs(List<NixStoreLogic.InstalledPkg> installed) {
        Set<String> out = new HashSet<>();
        if (installed == null) return out;
        for (NixStoreLogic.InstalledPkg p : installed) {
            if (p == null) continue;
            if (!p.manifestAttrPath.isEmpty()) out.add(NixStoreLogic.stripSystemAttrPrefix(p.manifestAttrPath));
            if (!p.attr.isEmpty()) out.add(NixStoreLogic.stripSystemAttrPrefix(p.attr));
            if (!p.profileKey.isEmpty() && !p.isManaged() && p.manifestAttrPath.isEmpty()) out.add(p.profileKey);
        }
        return out;
    }

    static MissingFilterResult selectMissingPackages(List<TemplatePkg> desired, Set<String> installedAttrs) {
        List<TemplatePkg> missing = new ArrayList<>();
        List<TemplatePkg> already = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        if (desired != null) {
            for (TemplatePkg p : desired) {
                if (p == null || !p.isValid()) continue;
                String dedupKey = p.sourceId + "#" + p.attr;
                if (!seen.add(dedupKey)) continue;
                if (installedAttrs != null && installedAttrs.contains(p.attr)) already.add(p);
                else missing.add(p);
            }
        }
        return new MissingFilterResult(missing, already);
    }

    /**
     * Finds currently disabled binary caches linked to the sources this preset's packages come from
     * (e.g. {@code qrzbing-nur-packages} -> {@code honkai}).
     */
    static List<MirrorLogic.ExtraCacheSpec> collectDisabledLinkedCaches(TemplateSpec template,
                                                                        List<NixStoreLogic.SourceSpec> curSources,
                                                                        List<MirrorLogic.ExtraCacheSpec> curCaches) {
        List<MirrorLogic.ExtraCacheSpec> out = new ArrayList<>();
        if (template == null || curSources == null || curCaches == null) return out;
        Map<String, NixStoreLogic.SourceSpec> sourceById = new HashMap<>();
        for (NixStoreLogic.SourceSpec s : curSources) {
            if (s != null && !s.id.isEmpty()) sourceById.put(s.id, s);
        }
        Set<String> seenIds = new HashSet<>();
        for (TemplatePkg pkg : template.packages) {
            if (pkg == null || !pkg.isValid()) continue;
            NixStoreLogic.SourceSpec spec = sourceById.get(pkg.sourceId);
            if (spec == null || spec.cacheId.isEmpty()) continue;
            MirrorLogic.ExtraCacheSpec cache = MirrorLogic.findExtraCacheById(curCaches, spec.cacheId);
            if (cache == null || cache.enabled || cache.url.isEmpty() || !MirrorLogic.isValidPublicKey(cache.publicKey)) {
                continue;
            }
            if (seenIds.add(cache.id)) out.add(cache);
        }
        return out;
    }

    /** Formats a concise package summary shared by Presets browser, CreateInstance, and InstanceDetail. */
    public static String formatPackageSummary(TemplateSpec spec) {
        if (spec.packages.isEmpty()) return I18n.t(S.tpl_summary_zero);
        int n = spec.packages.size();
        StringBuilder sb = new StringBuilder();
        int show = Math.min(3, n);
        for (int i = 0; i < show; i++) {
            if (i > 0) sb.append(", ");
            sb.append(spec.packages.get(i).attr);
        }
        String listStr = n > show ? I18n.t(S.tpl_summary_more, sb.toString()) : sb.toString();
        return I18n.p(S.tpl_summary_some_one, S.tpl_summary_some_other, n, n, listStr);
    }

    /**
     * Creates a filtered copy of {@code src}, optionally omitting custom app launchers and/or
     * custom environment variables &amp; CLI arguments (used after third-party preset security review).
     */
    public static TemplateSpec copySpecWithOptions(TemplateSpec src,
                                                   boolean includeCustomApps,
                                                   boolean includeExtraEnvAndArgs) {
        if (src == null) return null;
        TemplateSpec dst = new TemplateSpec();
        dst.id = src.id;
        dst.name = src.name;
        dst.description = src.description;
        dst.author = src.author;
        dst.suggestedName = src.suggestedName;
        dst.sourceId = src.sourceId;
        dst.sourceName = src.sourceName;
        dst.thirdParty = src.thirdParty;
        for (TemplatePkg pkg : src.packages) {
            if (pkg != null && pkg.isValid()) dst.packages.add(pkg);
        }
        dst.strippedDangerousEnvKeys.addAll(src.strippedDangerousEnvKeys);

        dst.baseProfile = src.baseProfile;
        dst.extraEnv = includeExtraEnvAndArgs
            ? GuestConfigLogic.filterSafeExtraEnv(src.extraEnv) : "";
        dst.username = src.username;
        dst.fakeRoot = src.fakeRoot;
        dst.lang = src.lang;
        dst.zink = src.zink;
        dst.compatGlycin = src.compatGlycin;
        dst.compatSandbox = src.compatSandbox;
        dst.shell = src.shell;
        dst.scale120 = src.scale120;

        for (Map.Entry<String, TemplateAppOverride> e : src.appOverrides.entrySet()) {
            String appKey = e.getKey();
            TemplateAppOverride ov = e.getValue();
            if (appKey == null || appKey.isEmpty() || ov == null) continue;
            TemplateAppOverride copy = ov.copyFiltered(includeExtraEnvAndArgs, src.thirdParty);
            if (!copy.isEmpty()) dst.appOverrides.put(appKey, copy);
        }

        if (includeCustomApps) {
            for (TemplateCustomApp ca : src.customApps) {
                if (ca != null && ca.isValid()) dst.customApps.add(ca);
            }
        }
        return dst;
    }

    /* ======================== TEMPLATE IDS ======================== */

    /** Scopes a flake source's template id as {@code <sourceId>:<templateId>}, or {@code ""} when either is invalid. */
    public static String scopePresetId(String sourceId, String templateId) {
        if (!NixStoreLogic.isValidSourceId(sourceId) || NixStoreLogic.isBuiltinSourceId(sourceId)
                || templateId == null) {
            return "";
        }
        String safe = safeTemplateId(templateId);
        if (safe.isEmpty() || !safe.equals(templateId)) return "";
        return sourceId + PRESET_ID_SEP + safe;
    }

    /** The flake source a scoped template id belongs to, or {@code ""} for a channel template id. */
    public static String presetSourceId(String presetId) {
        int sep = presetId != null ? presetId.indexOf(PRESET_ID_SEP) : -1;
        if (sep <= 0) return "";
        String sid = presetId.substring(0, sep);
        return presetId.equals(scopePresetId(sid, presetId.substring(sep + 1))) ? sid : "";
    }

    /* ======================== TEMPLATES PARSER ======================== */

    /**
     * Parses the packages channel's {@code templates.json}: template id → base, localized name and description,
     * instance name, the channel attributes to install, instance settings, app overrides and launchers.
     * The recommended {@link #PRESET_ID_STARTER} comes first, the others keep the channel's order.
     */
    public static List<TemplateSpec> parseChannelTemplates(InputStream in, boolean preferChinese) throws IOException {
        TemplateSpec origin = new TemplateSpec();
        origin.sourceName = AUTHOR;
        List<TemplateSpec> out = parseTemplates(in, preferChinese, origin, ChannelLogic.PACKAGES.sourceId());
        out.sort(Comparator.comparing(spec -> !PRESET_ID_STARTER.equals(spec.id)));
        return out;
    }

    /**
     * Parses a flake source's {@code oronixTemplates.<system>}, written in the channel's format with
     * {@code packages} naming that flake's own packages. Template ids are scoped to the source, they are
     * third-party, and dangerous environment variables are stripped and recorded for review.
     */
    public static List<TemplateSpec> parseFlakeTemplates(InputStream in, boolean preferChinese,
                                                         String sourceId, String sourceName) throws IOException {
        TemplateSpec origin = new TemplateSpec();
        origin.thirdParty = true;
        origin.sourceId = sourceId;
        origin.sourceName = sourceName;
        origin.author = sourceName;
        return parseTemplates(in, preferChinese, origin, sourceId);
    }

    private static List<TemplateSpec> parseTemplates(InputStream in, boolean preferChinese,
                                                     TemplateSpec origin, String pkgSourceId) throws IOException {
        JsonStream js = new JsonStream(in);
        List<TemplateSpec> out = new ArrayList<>();
        js.expect('{');
        while (!js.tryConsume('}')) {
            String rawId = js.readString();
            js.expect(':');
            String id = origin.thirdParty ? scopePresetId(origin.sourceId, rawId) : rawId;
            if (id.isEmpty()) {
                js.skipValue(0);
            } else {
                out.add(readTemplate(js, id, rawId, preferChinese, origin, pkgSourceId));
            }
            if (!js.tryConsume(',')) { js.expect('}'); break; }
        }
        return out;
    }

    private static TemplateSpec readTemplate(JsonStream js, String id, String rawId, boolean preferChinese,
                                             TemplateSpec origin, String pkgSourceId) throws IOException {
        boolean thirdParty = origin.thirdParty;
        TemplateSpec spec = new TemplateSpec();
        spec.id = id;
        spec.thirdParty = thirdParty;
        spec.sourceId = origin.sourceId;
        spec.sourceName = origin.sourceName;
        spec.author = origin.author;
        js.expect('{');
        while (!js.tryConsume('}')) {
            String k = js.readString();
            js.expect(':');
            if ("base".equals(k)) {
                spec.baseProfile = parseOptionalBaseProfile(js.readString());
            } else if ("name".equals(k)) {
                spec.name = sanitizeSingleLine(readLocalizedText(js, preferChinese), 200);
            } else if ("description".equals(k)) {
                spec.description = sanitizeSingleLine(readLocalizedText(js, preferChinese), 1000);
            } else if ("instanceName".equals(k)) {
                spec.suggestedName = sanitizeSingleLine(js.readString(), 64);
            } else if ("packages".equals(k)) {
                js.expect('[');
                while (!js.tryConsume(']')) {
                    TemplatePkg pkg = new TemplatePkg(pkgSourceId, js.readString(), false);
                    if (pkg.isValid()) spec.packages.add(pkg);
                    if (!js.tryConsume(',')) { js.expect(']'); break; }
                }
            } else if ("instance".equals(k)) {
                readInstanceFields(js, spec, thirdParty);
            } else if ("apps".equals(k)) {
                readAppOverrides(js, spec.appOverrides, MAX_PRESET_OVERRIDES, thirdParty, 512,
                    spec.strippedDangerousEnvKeys, null, null);
            } else if ("launchers".equals(k)) {
                readLaunchers(js, spec);
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) { js.expect('}'); break; }
        }
        if (spec.name.isEmpty()) spec.name = rawId;
        return spec;
    }

    /** Launchers become custom apps keyed {@link #LAUNCHER_KEY_PREFIX}{@code <name>}, with their display settings. */
    private static void readLaunchers(JsonStream js, TemplateSpec spec) throws IOException {
        js.expect('{');
        while (!js.tryConsume('}')) {
            String key = LAUNCHER_KEY_PREFIX + js.readString();
            js.expect(':');
            String name = "";
            String exec = "";
            boolean terminal = false;
            TemplateAppOverride ov = new TemplateAppOverride();
            js.expect('{');
            while (!js.tryConsume('}')) {
                String k = js.readString();
                js.expect(':');
                if ("name".equals(k)) name = js.readString();
                else if ("exec".equals(k)) exec = js.readString();
                else if ("terminal".equals(k)) terminal = js.readBooleanOrSkip();
                else if ("orientation".equals(k)) ov.orientation = ViewportLayoutLogic.normalizeOrientation(js.readString());
                else if ("disableAutoIme".equals(k)) ov.disableAutoIme = js.readBooleanOrSkip();
                else js.skipValue(0);
                if (!js.tryConsume(',')) { js.expect('}'); break; }
            }
            spec.customApps.add(new TemplateCustomApp(key, name, exec, terminal, ""));
            if (!ov.isEmpty()) spec.appOverrides.put(key, ov);
            if (!js.tryConsume(',')) { js.expect('}'); break; }
        }
    }

    static String readLocalizedText(JsonStream js, boolean preferChinese) throws IOException {
        int b = js.peekNonWs();
        if (b == '"') return js.readString().trim();
        if (b != '{') {
            js.skipValue(0);
            return "";
        }
        js.expect('{');
        String en = "", zhCn = "", zhAny = "", first = "";
        while (!js.tryConsume('}')) {
            String langKey = js.readString().trim();
            js.expect(':');
            if (js.peekNonWs() == '"') {
                String val = js.readString().trim();
                if (!val.isEmpty()) {
                    if (first.isEmpty()) first = val;
                    if ("en".equalsIgnoreCase(langKey)) en = val;
                    else if ("zh-CN".equalsIgnoreCase(langKey)) zhCn = val;
                    else if (zhAny.isEmpty() && ("zh".equalsIgnoreCase(langKey)
                            || langKey.toLowerCase(Locale.ROOT).startsWith("zh-"))) {
                        zhAny = val;
                    }
                }
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) { js.expect('}'); break; }
        }
        if (preferChinese) {
            if (!zhCn.isEmpty()) return zhCn;
            if (!zhAny.isEmpty()) return zhAny;
        }
        return !en.isEmpty() ? en : first;
    }

    static Boolean readNullableBool(JsonStream js) throws IOException {
        int b = js.peekNonWs();
        if (b == 't' || b == 'f') return js.readBooleanOrSkip();
        js.skipValue(0);
        return null;
    }

    private static void readInstanceFields(JsonStream js, TemplateSpec spec,
                                           boolean thirdParty) throws IOException {
        js.expect('{');
        while (!js.tryConsume('}')) {
            String k = js.readString();
            js.expect(':');
            if ("username".equals(k) && js.peekNonWs() == '"') {
                spec.username = GuestConfigLogic.sanitizeUsername(js.readString());
            } else if ("baseProfile".equals(k) && js.peekNonWs() == '"') {
                String bp = parseOptionalBaseProfile(js.readString());
                if (!bp.isEmpty()) spec.baseProfile = bp;
            } else if ("extraEnv".equals(k) && js.peekNonWs() == '"') {
                String rawEnv = js.readString();
                if (thirdParty) {
                    TemplateRiskLogic.collectDangerousEnvKeys(rawEnv, spec.strippedDangerousEnvKeys);
                }
                spec.extraEnv = GuestConfigLogic.filterSafeExtraEnv(rawEnv);
            } else if ("fakeRoot".equals(k)) {
                spec.fakeRoot = readNullableBool(js);
            } else if ("lang".equals(k) && js.peekNonWs() == '"') {
                spec.lang = GuestConfigLogic.sanitizeLang(js.readString());
            } else if ("zink".equals(k)) {
                spec.zink = readNullableBool(js);
            } else if ("compatGlycin".equals(k)) {
                spec.compatGlycin = readNullableBool(js);
            } else if ("compatSandbox".equals(k)) {
                spec.compatSandbox = readNullableBool(js);
            } else if ("shell".equals(k) && js.peekNonWs() == '"') {
                spec.shell = sanitizeShell(js.readString());
            } else if ("scale120".equals(k)) {
                spec.scale120 = ViewportLayoutLogic.clampScale120((int) js.readLongOrSkip());
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) { js.expect('}'); break; }
        }
    }

    static void readAppOverrides(JsonStream js, Map<String, TemplateAppOverride> out,
                                 int maxOverrides, boolean thirdParty, int maxArgsLen,
                                 List<String> strippedEnvKeys,
                                 String blockedEnvPrefix, List<String> blockedWarnings) throws IOException {
        js.expect('{');
        while (!js.tryConsume('}')) {
            String appKey = sanitizeSingleLine(js.readString(), 200);
            js.expect(':');
            if (!appKey.isEmpty() && out.size() < maxOverrides && js.peekNonWs() == '{') {
                js.expect('{');
                TemplateAppOverride ov = new TemplateAppOverride();
                while (!js.tryConsume('}')) {
                    String fk = js.readString();
                    js.expect(':');
                    if ("extraArgs".equals(fk) && js.peekNonWs() == '"') {
                        String rawArgs = js.readString();
                        ov.extraArgs = thirdParty ? sanitizeSingleLine(rawArgs, maxArgsLen) : rawArgs;
                    } else if ("extraEnv".equals(fk) && js.peekNonWs() == '"') {
                        String rawEnv = js.readString();
                        if (blockedEnvPrefix != null) {
                            ov.extraEnv = ConfigBundleLogic.filterAndRecordEnv(
                                rawEnv, blockedEnvPrefix + "[" + appKey + "]", blockedWarnings);
                        } else if (thirdParty) {
                            TemplateRiskLogic.collectDangerousEnvKeys(rawEnv, strippedEnvKeys);
                            ov.extraEnv = GuestConfigLogic.filterSafeExtraEnv(rawEnv);
                        } else {
                            ov.extraEnv = rawEnv;
                        }
                    } else if ("compatGlycin".equals(fk)) ov.compatGlycin = readNullableBool(js);
                    else if ("compatSandbox".equals(fk)) ov.compatSandbox = readNullableBool(js);
                    else if ("scale120".equals(fk)) ov.scale120 = ViewportLayoutLogic.clampScale120((int) js.readLongOrSkip());
                    else if ("orientation".equals(fk) && js.peekNonWs() == '"') ov.orientation = ViewportLayoutLogic.normalizeOrientation(js.readString());
                    else if ("imeMode".equals(fk) && js.peekNonWs() == '"') ov.imeMode = ImePolicyLogic.normalizeImeModeOverride(js.readString());
                    else if ("disableAutoIme".equals(fk)) ov.disableAutoIme = js.readBooleanOrSkip();
                    else if ("backMode".equals(fk) && js.peekNonWs() == '"') ov.backMode = ViewportLayoutLogic.normalizeBackModeOverride(js.readString());
                    else if ("windowSize".equals(fk) && js.peekNonWs() == '"') ov.windowSize = ViewportLayoutLogic.normalizeWindowSize(js.readString());
                    else if ("recipe".equals(fk) && js.peekNonWs() == '"') ov.recipe = DesktopEntryLogic.normalizeRecipeOverride(js.readString());
                    else if ("hidden".equals(fk)) ov.hidden = js.readBooleanOrSkip();
                    else js.skipValue(0);
                    if (!js.tryConsume(',')) { js.expect('}'); break; }
                }
                if (!ov.isEmpty()) out.put(appKey, ov);
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) { js.expect('}'); break; }
        }
    }

    static void readCustomApps(JsonStream js, List<TemplateCustomApp> out,
                               int maxApps, int maxExecLen) throws IOException {
        js.expect('[');
        Set<String> seen = new HashSet<>();
        while (!js.tryConsume(']')) {
            if (js.peekNonWs() == '{' && out.size() < maxApps) {
                js.expect('{');
                String key = "", name = "", exec = "", workDir = "";
                boolean terminal = false;
                while (!js.tryConsume('}')) {
                    String fk = js.readString();
                    js.expect(':');
                    if ("key".equals(fk) && js.peekNonWs() == '"') key = sanitizeSingleLine(js.readString(), 128);
                    else if ("name".equals(fk) && js.peekNonWs() == '"') name = sanitizeSingleLine(js.readString(), 128);
                    else if ("exec".equals(fk) && js.peekNonWs() == '"') exec = sanitizeSingleLine(js.readString(), maxExecLen);
                    else if ("workDir".equals(fk) && js.peekNonWs() == '"') workDir = js.readString();
                    else if ("terminal".equals(fk)) terminal = js.readBooleanOrSkip();
                    else js.skipValue(0);
                    if (!js.tryConsume(',')) { js.expect('}'); break; }
                }
                TemplateCustomApp ca = new TemplateCustomApp(key, name, exec, terminal, workDir);
                if (ca.isValid() && seen.add(ca.key)) out.add(ca);
            } else {
                js.skipValue(0);
            }
            if (!js.tryConsume(',')) { js.expect(']'); break; }
        }
    }
}
