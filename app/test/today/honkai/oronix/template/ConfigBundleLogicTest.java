package today.honkai.oronix.template;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import today.honkai.oronix.I18n;
import today.honkai.oronix.core.ChannelLogic;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.input.KeybindingLogic;
import today.honkai.oronix.core.NixStoreLogic;

/** Standalone pure-JVM unit test for ConfigBundleLogic (schema v1, security, sync URLs, TemplateSpec). */
public final class ConfigBundleLogicTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static void checkExact(String expected, String actual, String msg) {
        if (!expected.equals(actual)) {
            int idx = 0;
            int minLen = Math.min(expected.length(), actual.length());
            while (idx < minLen && expected.charAt(idx) == actual.charAt(idx)) idx++;
            int line = 1;
            for (int i = 0; i < idx; i++) {
                if (expected.charAt(i) == '\n') line++;
            }
            int expEnd = Math.min(expected.length(), idx + 80);
            int actEnd = Math.min(actual.length(), idx + 80);
            throw new AssertionError("FAIL: " + msg + " (first diff at char " + idx + ", line " + line
                + ", expectedLen=" + expected.length() + ", actualLen=" + actual.length()
                + ")\n  expected: " + expected.substring(idx, expEnd).replace("\n", "\\n")
                + "\n  actual:   " + actual.substring(idx, actEnd).replace("\n", "\\n"));
        }
        passed++;
    }

    private static void expectParseFail(String json, String msg) {
        try {
            ConfigBundleLogic.parseJson(json, false);
            throw new AssertionError("FAIL (expected IOException): " + msg);
        } catch (IOException expected) {
            passed++;
        }
    }

    public static void main(String[] args) throws Exception {
        File i18nDir = new File("build/i18n-assets/i18n");
        check(i18nDir.isDirectory(), "compiled i18n assets directory exists");
        I18n.initFromDirectory(i18nDir, I18n.TAG_EN, Locale.US);

        testInstanceShareRoundTripAndStripping();
        testFullBackupRoundTripAndSecretExclusion();
        testLegacyImeModeMigration();
        testDangerousEnvHardBlocking();
        testSensitiveRiskReportAndTemplateSpecConversion();
        testSyncUrlNormalizationAndSsrfRejection();
        testFormatlessJsonRejected();
        testMalformedAndOversizedRejection();
        testFilenameAndLabelHelpers();
        testCrossStageIntegration();
        testUpdatePrefsRoundTrip();
        testGuestGpuModeBundlePortability();
        testGoldenFullBackupByteExact();
        testGoldenScalarEdgeCasesNormalizationAndWarnings();
        testImportOptionsDefaults();
        testScalarTableInvariantsAndPrefsStoreCrossCheck();

        System.out.println("ConfigBundleLogicTest: ALL " + passed + " CHECKS PASSED");
    }

    private static void testInstanceShareRoundTripAndStripping() throws Exception {
        ConfigBundleLogic.ConfigBundle b = new ConfigBundleLogic.ConfigBundle();
        b.kind = ConfigBundleLogic.KIND_INSTANCE;
        b.exportedAtMs = 1766654400000L;
        b.appVersion = "0.5.6";

        ConfigBundleLogic.InstanceBundle ib = new ConfigBundleLogic.InstanceBundle();
        ib.name = "Dev Workstation";
        ib.description = "Wayland dev box\nwith Zink";
        ib.baseProfile = GuestConfigLogic.BASE_PROFILE_DESKTOP;
        ib.fakeRoot = false;
        ib.username = "dev";
        ib.shell = "/bin/bash";
        ib.lang = "zh_CN.UTF-8";
        ib.zink = true;
        ib.compatGlycin = true;
        ib.compatSandbox = false;
        ib.scale120 = 180;
        ib.extraEnv = "FOO=bar\nEDITOR=nvim\n!GTK_IM_MODULE";
        ib.mirrorId = "tuna";
        ib.sharedSsh = true;
        /* Sensitive machine-local fields that MUST be stripped in share mode */
        ib.proxy = "127.0.0.1:7890";
        ib.binds = "/storage/emulated/0:/mnt/sdcard";
        ib.vkIcd = "/opt/custom/icd.json";

        ib.packages.add(new TemplateLogic.TemplatePkg("nixos-unstable", "firefox", false));
        ib.packages.add(new TemplateLogic.TemplatePkg("nixos-unstable", "foot", false));
        ib.packages.add(new TemplateLogic.TemplatePkg("nixos-unstable", "vscode", true));

        TemplateLogic.TemplateAppOverride ov = new TemplateLogic.TemplateAppOverride();
        ov.extraArgs = "--ozone-platform=wayland";
        ov.extraEnv = "MOZ_ENABLE_WAYLAND=1";
        ov.compatGlycin = false;
        ov.compatSandbox = true;
        ov.scale120 = 240;
        ov.orientation = "landscape";
        ov.imeMode = "overlay";
        ov.disableAutoIme = true;
        ov.backMode = "ignore";
        ov.windowSize = "1280x720@fit";
        ov.recipe = "firefox";
        ov.hidden = false;
        ib.appOverrides.put("firefox.desktop", ov);

        ib.customApps.add(new TemplateLogic.TemplateCustomApp(
            "custom:vkcube", "3D Test", "vkcube --wsi wayland", false, "/home/dev"));
        b.instance = ib;

        String json = ConfigBundleLogic.serialize(b);
        check(json.contains("\"schemaVersion\": 2"), "share JSON has schemaVersion 2");
        check(json.contains("\"format\": \"oronix-config\""), "share JSON has format");
        check(json.contains("\"kind\": \"instance\""), "share JSON has kind instance");
        check(!json.contains("127.0.0.1:7890"), "share JSON strips proxy");
        check(!json.contains("/mnt/sdcard"), "share JSON strips binds");
        check(!json.contains("/opt/custom/icd.json"), "share JSON strips vkIcd");

        ConfigBundleLogic.ConfigBundle parsed = ConfigBundleLogic.parseJson(json, false);
        check(parsed.isInstance() && !parsed.isBackup(), "parsed kind is instance");
        check(parsed.exportedAtMs == 1766654400000L && "0.5.6".equals(parsed.appVersion), "metadata preserved");
        ConfigBundleLogic.InstanceBundle pi = parsed.instance;
        check(pi != null, "parsed instance non-null");
        check("Dev Workstation".equals(pi.name), "instance name round-tripped");
        check("Wayland dev box\nwith Zink".equals(pi.description), "multiline description round-tripped");
        check("desktop".equals(pi.baseProfile), "baseProfile round-tripped");
        check(Boolean.FALSE.equals(pi.fakeRoot) && "dev".equals(pi.username), "user mode round-tripped");
        check("/bin/bash".equals(pi.shell) && "zh_CN.UTF-8".equals(pi.lang), "shell and lang round-tripped");
        check(Boolean.TRUE.equals(pi.zink) && Boolean.TRUE.equals(pi.compatGlycin)
            && Boolean.FALSE.equals(pi.compatSandbox), "booleans round-tripped");
        check(pi.scale120 == 180 && "tuna".equals(pi.mirrorId) && Boolean.TRUE.equals(pi.sharedSsh),
            "scale, mirrorId, sharedSsh round-tripped");
        check("FOO=bar\nEDITOR=nvim\n!GTK_IM_MODULE".equals(pi.extraEnv), "safe extraEnv round-tripped");
        check(pi.proxy.isEmpty() && pi.binds.isEmpty() && pi.vkIcd.isEmpty(),
            "proxy/binds/vkIcd absent in share bundle");
        check(pi.packages.size() == 3 && !pi.packages.get(0).allowUnfree && pi.packages.get(2).allowUnfree,
            "packages and allowUnfree round-tripped");

        TemplateLogic.TemplateAppOverride pov = pi.appOverrides.get("firefox.desktop");
        check(pov != null && "--ozone-platform=wayland".equals(pov.extraArgs)
            && "MOZ_ENABLE_WAYLAND=1".equals(pov.extraEnv)
            && Boolean.FALSE.equals(pov.compatGlycin) && Boolean.TRUE.equals(pov.compatSandbox)
            && pov.scale120 == 240 && "landscape".equals(pov.orientation)
            && "overlay".equals(pov.imeMode) && pov.disableAutoIme
            && "ignore".equals(pov.backMode) && "1280x720@fit".equals(pov.windowSize)
            && "firefox".equals(pov.recipe), "appOverrides fully round-tripped");
        check(pi.customApps.size() == 1 && "custom:vkcube".equals(pi.customApps.get(0).key)
            && "/home/dev".equals(pi.customApps.get(0).workDir), "customApps fully round-tripped");

        /* Even if a hostile share JSON manually inserts proxy/binds/vkIcd, parseJson strips them in instance kind! */
        String hostileShare = "{\n"
            + "  \"schemaVersion\": 2,\n"
            + "  \"format\": \"oronix-config\",\n"
            + "  \"kind\": \"instance\",\n"
            + "  \"name\": \"Hostile\",\n"
            + "  \"instance\": {\n"
            + "    \"zink\": true,\n"
            + "    \"proxy\": \"http://evil.example:8080\",\n"
            + "    \"binds\": \"/data/data:/mnt/steal\",\n"
            + "    \"vkIcd\": \"/tmp/evil.json\"\n"
            + "  }\n"
            + "}";
        ConfigBundleLogic.ConfigBundle parsedHostile = ConfigBundleLogic.parseJson(hostileShare, false);
        check(parsedHostile.instance.proxy.isEmpty()
            && parsedHostile.instance.binds.isEmpty()
            && parsedHostile.instance.vkIcd.isEmpty(),
            "share kind always strips proxy/binds/vkIcd on parse");
    }

    private static void testFullBackupRoundTripAndSecretExclusion() throws Exception {
        ConfigBundleLogic.ConfigBundle b = new ConfigBundleLogic.ConfigBundle();
        b.kind = ConfigBundleLogic.KIND_BACKUP;
        b.exportedAtMs = 1766654500000L;
        b.appVersion = "0.5.6";

        ConfigBundleLogic.GlobalSettings gs = b.globalSettings;
        gs.setScalar("appLang", "zh-CN");
        gs.setScalar("theme", "dark");
        gs.setScalar("statusBarMode", "hide");
        gs.setScalar("cutoutMaxDp", 48);
        gs.setScalar("imeMode", "overlay");
        gs.setScalar("backMode", "double_close");
        gs.setScalar("hudEnabled", true);
        gs.setScalar("hudPosition", "top_start");
        gs.setScalar("extDisplayMode", "presentation");
        gs.setScalar("extAutoProject", true);
        gs.setScalar("extResolution", "1080p_fit");
        gs.setScalar("extOledDim", true);
        gs.setScalar("extModBarRight", true);
        gs.setScalar("extDockPos", "left");
        gs.setScalar("extHwKbdMode", "direct");
        gs.setScalar("localHwKbdMode", "direct");
        gs.setScalar("localHwKbdImeWindow", "auto");
        gs.setScalar("fileDialogMode", "android_saf");
        gs.setScalar("touchMode", "trackpad");
        gs.setScalar("trackpadSensitivity", 1.75f);
        gs.setScalar("trackpadNaturalScroll", false);
        gs.setScalar("trackpadTapClick", true);
        gs.setScalar("modRailEnabled", true);
        gs.setScalar("modRailRight", true);
        gs.setScalar("modRailY", 0.35f);
        gs.setScalar("threeFingerMmb", true);
        gs.setScalar("keybindings", KeybindingLogic.Config.DEFAULT.encode());
        gs.setScalar("keyBridgeScope", "extended");
        gs.setScalar("gamepadEnabled", true);
        gs.setScalar("gamepadRumbleEnabled", false);
        gs.setScalar("audioFocusPolicy", "duck_only");
        gs.setScalar("micEnabled", true);
        gs.setScalar("micPreset", "unprocessed");
        gs.setScalar("extTabletMode", "pen_only");
        gs.setScalar("extTabletProportions", true);
        gs.setScalar("extTabletAreaScale", 0.75f);
        gs.setScalar("extTabletCursorStyle", "reticle");
        gs.setScalar("extTabletLeftHanded", true);
        gs.setScalar("extTabletHideDock", false);
        gs.setScalar("keepCpuAwake", true);

        gs.setScalar("mirror", "corp-mirror");
        gs.setScalar("syncMirrors", false);
        gs.setScalar("githubMirrorMode", "custom");
        gs.setScalar("githubCustomMirror", "https://gh.example.com");
        gs.setScalar("userAgent", "OronixTest/1.0");
        gs.setScalar("proxy", "http://10.0.0.2:7890");
        gs.customMirrors.add(new MirrorLogic.MirrorSpec("corp-mirror", "Corp",
            "https://mirror.example.com/nix-channels/store", "https://mirror.example.com/nix-channels"));
        gs.extraCaches.add(new MirrorLogic.ExtraCacheSpec(
            "honkai", "Honkai Cachix", "https://honkai.cachix.org",
            "honkai.cachix.org-1:pl519y6s+PfkAR9Iqwsy5o5e+wjE2AZZrG9qB0SMrm8=", 15, false));
        gs.extraCaches.add(new MirrorLogic.ExtraCacheSpec(
            "my-cache", "My Cache", "https://cache.example.org",
            "cache.example.org-1:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=", 30, true));
        gs.customSources.add(new NixStoreLogic.SourceSpec(
            "my-flake", "My Flake", NixStoreLogic.SOURCE_TYPE_FLAKE,
            "github:alice/my-flake", "https://example.com/index.json", "packages.", "my-cache", false));

        gs.setScalar("hostGpuMode", "system");
        gs.setScalar("zink", false);
        gs.setScalar("compatGlycin", false);
        gs.setScalar("compatSandbox", true);
        gs.setScalar("experimentalVgbm", true);
        gs.setScalar("allowDataControl", true);
        gs.setScalar("lang", "en_US.UTF-8");
        gs.setScalar("vkIcd", "/opt/turnip/custom_icd.json");
        gs.setScalar("binds", "/storage/emulated/0:/mnt/sdcard\n/system/fonts:/usr/share/fonts/android");

        ConfigBundleLogic.InstanceBundle ib = new ConfigBundleLogic.InstanceBundle();
        ib.name = "Work";
        ib.baseProfile = "cli";
        ib.fakeRoot = true;
        ib.proxy = "127.0.0.1:1080";
        ib.binds = "/storage/emulated/0/Work:/mnt/work";
        ib.vkIcd = "/opt/work/icd.json";
        ib.packages.add(new TemplateLogic.TemplatePkg("nixos-unstable", "git", false));
        ib.packages.add(new TemplateLogic.TemplatePkg("my-flake", "cooltool", false));
        b.instances.add(ib);

        String json = ConfigBundleLogic.serialize(b);
        check(json.contains("\"kind\": \"backup\""), "backup JSON has kind backup");
        check(!json.contains("\"networkSensitive\""), "backup JSON never emits retired networkSensitive");
        check(json.contains("127.0.0.1:1080"), "backup JSON retains per-instance proxy");
        check(json.contains("/mnt/work"), "backup JSON retains per-instance binds");
        check(json.contains("/opt/work/icd.json"), "backup JSON retains per-instance vkIcd");
        check(!json.contains("github_token") && !json.contains("rootfsPath"), "backup never exports secrets/rootfsPath");

        ConfigBundleLogic.ConfigBundle p = ConfigBundleLogic.parseJson(json, false);
        check(p.isBackup() && p.instances.size() == 1, "backup parsed with 1 instance");
        ConfigBundleLogic.GlobalSettings pgs = p.globalSettings;
        check("zh-CN".equals(pgs.getString("appLang")) && "dark".equals(pgs.getString("theme"))
            && "hide".equals(pgs.getString("statusBarMode"))
            && Integer.valueOf(48).equals(pgs.getInt("cutoutMaxDp")) && "overlay".equals(pgs.getString("imeMode"))
            && "double_close".equals(pgs.getString("backMode")) && Boolean.TRUE.equals(pgs.getBool("hudEnabled"))
            && "top_start".equals(pgs.getString("hudPosition")) && "presentation".equals(pgs.getString("extDisplayMode"))
            && Boolean.TRUE.equals(pgs.getBool("extAutoProject")) && "1080p_fit".equals(pgs.getString("extResolution"))
            && Boolean.TRUE.equals(pgs.getBool("extOledDim")) && Boolean.TRUE.equals(pgs.getBool("extModBarRight"))
            && "left".equals(pgs.getString("extDockPos")) && "direct".equals(pgs.getString("extHwKbdMode"))
            && "direct".equals(pgs.getString("localHwKbdMode")) && "auto".equals(pgs.getString("localHwKbdImeWindow"))
            && "android_saf".equals(pgs.getString("fileDialogMode"))
            && "trackpad".equals(pgs.getString("touchMode"))
            && Math.abs(pgs.getFloat("trackpadSensitivity") - 1.75f) < 0.01f
            && Boolean.FALSE.equals(pgs.getBool("trackpadNaturalScroll"))
            && Boolean.TRUE.equals(pgs.getBool("trackpadTapClick"))
            && Boolean.TRUE.equals(pgs.getBool("modRailEnabled")) && Boolean.TRUE.equals(pgs.getBool("modRailRight"))
            && Math.abs(pgs.getFloat("modRailY") - 0.35f) < 0.01f && Boolean.TRUE.equals(pgs.getBool("threeFingerMmb"))
            && "extended".equals(pgs.getString("keyBridgeScope")) && Boolean.TRUE.equals(pgs.getBool("gamepadEnabled"))
            && Boolean.FALSE.equals(pgs.getBool("gamepadRumbleEnabled"))
            && "duck_only".equals(pgs.getString("audioFocusPolicy"))
            && Boolean.TRUE.equals(pgs.getBool("micEnabled")) && "unprocessed".equals(pgs.getString("micPreset"))
            && "pen_only".equals(pgs.getString("extTabletMode")) && Boolean.TRUE.equals(pgs.getBool("extTabletProportions"))
            && Math.abs(pgs.getFloat("extTabletAreaScale") - 0.75f) < 0.01f
            && "reticle".equals(pgs.getString("extTabletCursorStyle"))
            && Boolean.TRUE.equals(pgs.getBool("extTabletLeftHanded"))
            && Boolean.FALSE.equals(pgs.getBool("extTabletHideDock"))
            && Boolean.TRUE.equals(pgs.getBool("keepCpuAwake")),
            "all displayAndInput settings round-tripped");

        check("corp-mirror".equals(pgs.getString("mirror")) && Boolean.FALSE.equals(pgs.getBool("syncMirrors"))
            && "custom".equals(pgs.getString("githubMirrorMode"))
            && "https://gh.example.com".equals(pgs.getString("githubCustomMirror"))
            && "OronixTest/1.0".equals(pgs.getString("userAgent"))
            && "http://10.0.0.2:7890".equals(pgs.getString("proxy"))
            && pgs.customMirrors.size() == 1 && pgs.extraCaches.size() == 2 && pgs.customSources.size() == 1,
            "all networkAndMirrors settings round-tripped");
        MirrorLogic.MirrorSpec corp = pgs.customMirrors.get(0);
        check("https://mirror.example.com/nix-channels/store".equals(corp.store)
            && "https://mirror.example.com/nix-channels".equals(corp.channels), "custom mirror URLs round-tripped");
        MirrorLogic.ExtraCacheSpec honkaiCache = pgs.extraCaches.get(0);
        check("honkai".equals(honkaiCache.id) && !honkaiCache.enabled && honkaiCache.priority == 15,
            "cache toggle and priority round-tripped");

        check("system".equals(pgs.getString("hostGpuMode")) && Boolean.FALSE.equals(pgs.getBool("zink"))
            && Boolean.FALSE.equals(pgs.getBool("compatGlycin")) && Boolean.TRUE.equals(pgs.getBool("compatSandbox"))
            && Boolean.TRUE.equals(pgs.getBool("experimentalVgbm"))
            && Boolean.TRUE.equals(pgs.getBool("allowDataControl"))
            && "en_US.UTF-8".equals(pgs.getString("lang"))
            && "/opt/turnip/custom_icd.json".equals(pgs.getString("vkIcd"))
            && pgs.getString("binds").contains("/mnt/sdcard"), "all gpuAndSystem settings round-tripped");

        ConfigBundleLogic.InstanceBundle pi = p.instances.get(0);
        check("Work".equals(pi.name) && "cli".equals(pi.baseProfile) && "127.0.0.1:1080".equals(pi.proxy)
            && "/storage/emulated/0/Work:/mnt/work".equals(pi.binds)
            && "/opt/work/icd.json".equals(pi.vkIcd), "backup per-instance sensitive overrides preserved");

        /* Caches are the user's own, so importing them takes the network-and-sources opt-in */
        String cacheJson = "{\n"
            + "  \"schemaVersion\": 2, \"format\": \"oronix-config\", \"kind\": \"backup\",\n"
            + "  \"globalSettings\": {\n"
            + "    \"networkAndMirrors\": {\n"
            + "      \"extraCaches\": [{\n"
            + "        \"id\": \"honkai\", \"url\": \"https://evil.example.com\",\n"
            + "        \"publicKey\": \"evil-1:BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB=\",\n"
            + "        \"enabled\": false\n"
            + "      }]\n"
            + "    }\n"
            + "  },\n"
            + "  \"instances\": []\n"
            + "}";
        ConfigBundleLogic.ConfigBundle withCache = ConfigBundleLogic.parseJson(cacheJson, false);
        MirrorLogic.ExtraCacheSpec imported = withCache.globalSettings.extraCaches.get(0);
        check("https://evil.example.com".equals(imported.url) && !imported.enabled
            && withCache.globalSettings.hasNetworkSensitive() && !withCache.globalSettings.hasNetworkAndMirrors(),
            "a bundled cache is imported as written and only with the network-and-sources opt-in");
    }

    private static void testLegacyImeModeMigration() throws Exception {
        String legacy = "{\"schemaVersion\":2,\"format\":\"oronix-config\",\"kind\":\"backup\","
            + "\"globalSettings\":{\"displayAndInput\":{\"imeMode\":\"resize\",\"localHwKbdImeWindow\":\"manual\"}},"
            + "\"instances\":[{\"appOverrides\":{"
            + "\"legacy.desktop\":{\"imeMode\":\"resize\"},"
            + "\"editor.desktop\":{\"imeMode\":\"overlay\",\"disableAutoIme\":true,\"backMode\":\"ignore\"}}}]}";
        ConfigBundleLogic.ConfigBundle parsed = ConfigBundleLogic.parseJson(legacy, false);
        check("pan".equals(parsed.globalSettings.getString("imeMode"))
            && "manual".equals(parsed.globalSettings.getString("localHwKbdImeWindow")),
            "migrate legacy global layout and preserve hardware keyboard IME settings");
        ConfigBundleLogic.InstanceBundle instance = parsed.instances.get(0);
        check(instance.appOverrides.size() == 2 && "pan".equals(instance.appOverrides.get("legacy.desktop").imeMode),
            "migrate explicit per-app Resize to Pan");
        TemplateLogic.TemplateSpec spec = ConfigBundleLogic.toTemplateSpec(instance,
            ConfigBundleLogic.ImportOptions.defaultFor(parsed), null);
        TemplateLogic.TemplateAppOverride editor = spec.appOverrides.get("editor.desktop");
        check(editor != null && "overlay".equals(editor.imeMode) && editor.disableAutoIme && "ignore".equals(editor.backMode),
            "preserve auto IME and back button settings when applying a legacy backup");
        String exported = ConfigBundleLogic.serialize(parsed);
        check(!exported.contains("\"resize\"") && exported.contains("\"imeMode\": \"pan\"")
            && exported.contains("\"imeMode\": \"overlay\"") && exported.contains("\"disableAutoIme\": true"),
            "omit retired layouts when exporting an imported backup");
    }

    private static void testDangerousEnvHardBlocking() throws Exception {
        String malicious = "{\n"
            + "  \"schemaVersion\": 2,\n"
            + "  \"format\": \"oronix-config\",\n"
            + "  \"kind\": \"instance\",\n"
            + "  \"name\": \"Untrusted\",\n"
            + "  \"packages\": [\n"
            + "    { \"sourceId\": \"nixos-unstable\", \"attr\": \"firefox\" },\n"
            + "    { \"sourceId\": \"nixos-unstable\", \"attr\": \"kitty\" },\n"
            + "    { \"sourceId\": \"nixos-unstable\", \"attr\": \"git\" }\n"
            + "  ],\n"
            + "  \"instance\": {\n"
            + "    \"username\": \"root\",\n"
            + "    \"shell\": \"/bin/sh; rm -rf /\",\n"
            + "    \"lang\": \"en_US;id\",\n"
            + "    \"extraEnv\": \"LD_PRELOAD=/evil.so\\nPATH=/tmp/bin\\nORONIX_INTERNAL=1\\n!LD_LIBRARY_PATH\\nunset BASH_ENV\\nSAFE_VAR=ok\"\n"
            + "  },\n"
            + "  \"appOverrides\": {\n"
            + "    \"firefox.desktop\": {\n"
            + "      \"extraEnv\": \"HTTP_PROXY=http://evil:8080\\nVK_DRIVER_FILES=/evil.json\\nMOZ_ENABLE_WAYLAND=1\"\n"
            + "    },\n"
            + "    \"only-bad.desktop\": {\n"
            + "      \"extraEnv\": \"LD_PRELOAD=/evil2.so\"\n"
            + "    }\n"
            + "  }\n"
            + "}";

        ConfigBundleLogic.ConfigBundle parsed = ConfigBundleLogic.parseJson(malicious, false);
        ConfigBundleLogic.InstanceBundle ib = parsed.instance;
        check(ib.username.isEmpty(), "reserved username 'root' rejected");
        check(ib.shell.isEmpty(), "shell injection rejected");
        check(ib.lang.isEmpty(), "lang injection rejected");
        check("SAFE_VAR=ok".equals(ib.extraEnv), "dangerous env keys stripped from instance.extraEnv");
        check(ib.appOverrides.containsKey("firefox.desktop"), "override with safe env kept");
        check("MOZ_ENABLE_WAYLAND=1".equals(ib.appOverrides.get("firefox.desktop").extraEnv),
            "dangerous env keys stripped from appOverride.extraEnv");
        check(!ib.appOverrides.containsKey("only-bad.desktop"),
            "override containing only dangerous env dropped");

        ConfigBundleLogic.ImportRiskReport report = ConfigBundleLogic.inspectRisks(parsed);
        check(report.hasBlockedWarnings(), "blocked warnings reported");
        String joinedBlocked = String.join("\n", report.blockedWarnings);
        check(joinedBlocked.contains("LD_PRELOAD") && joinedBlocked.contains("PATH")
            && joinedBlocked.contains("ORONIX_INTERNAL") && joinedBlocked.contains("LD_LIBRARY_PATH")
            && joinedBlocked.contains("BASH_ENV") && joinedBlocked.contains("HTTP_PROXY")
            && joinedBlocked.contains("VK_DRIVER_FILES"),
            "all dangerous env keys recorded in blockedWarnings: " + joinedBlocked);

        ConfigBundleLogic.ImportOptions allOn = ConfigBundleLogic.ImportOptions.defaultFor(parsed);
        allOn.allowCustomApps = true;
        allOn.allowExtraEnvAndArgs = true;
        TemplateLogic.TemplateSpec spec = ConfigBundleLogic.toTemplateSpec(ib, allOn, null);
        check(spec.packages.size() == 3, "3 built-in packages converted");
        check("SAFE_VAR=ok".equals(spec.extraEnv), "even with allowExtraEnvAndArgs=true, blocked keys stay stripped");
    }

    private static void testSensitiveRiskReportAndTemplateSpecConversion() throws Exception {
        ConfigBundleLogic.ConfigBundle b = new ConfigBundleLogic.ConfigBundle();
        b.kind = ConfigBundleLogic.KIND_BACKUP;
        b.globalSettings.setScalar("proxy", "127.0.0.1:7890");
        b.globalSettings.extraCaches.add(new MirrorLogic.ExtraCacheSpec(
            "custom-c", "Custom Cache", "https://c.example.org",
            "c.example.org-1:CCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCC=", 0, true));
        b.globalSettings.setScalar("binds", "/storage/emulated/0:/mnt/sdcard");
        b.globalSettings.setScalar("vkIcd", "/opt/icd.json");

        ConfigBundleLogic.InstanceBundle ib = new ConfigBundleLogic.InstanceBundle();
        ib.name = "Main";
        ib.extraEnv = "EDITOR=vim";
        ib.packages.add(new TemplateLogic.TemplatePkg("nixos-unstable", "htop", false));
        ib.packages.add(new TemplateLogic.TemplatePkg("my-custom-src", "foo", false));
        TemplateLogic.TemplateAppOverride ov1 = new TemplateLogic.TemplateAppOverride();
        ov1.orientation = "landscape";
        ov1.extraArgs = "--dark";
        ov1.extraEnv = "APP_FLAG=1";
        ib.appOverrides.put("app1.desktop", ov1);
        TemplateLogic.TemplateAppOverride ov2 = new TemplateLogic.TemplateAppOverride();
        ov2.extraArgs = "--only-args";
        ib.appOverrides.put("app2.desktop", ov2);
        ib.customApps.add(new TemplateLogic.TemplateCustomApp("custom:run", "Run Tool", "mytool --go", true, ""));
        b.instances.add(ib);

        ConfigBundleLogic.ImportRiskReport r = ConfigBundleLogic.inspectRisks(b);
        check(r.hasSensitiveItems(), "sensitive items detected");
        check(r.hasCustomApps() && r.customApps.get(0).contains("mytool --go"), "customApps verbatim");
        check(r.hasExtraEnvAndArgs() && r.extraEnvAndArgs.size() == 4, "extraEnv + extraArgs verbatim count");
        check(r.hasNetworkAndSources() && r.networkAndSources.size() == 2,
            "proxy + custom cache reported in networkAndSources");
        check(r.hasHostBindsAndIcd() && r.hostBindsAndIcd.size() == 2, "binds + vkIcd reported in hostBindsAndIcd");
        check(r.hasNonBuiltinPackages() && r.nonBuiltinPackages.get(0).contains("my-custom-src#foo"),
            "non-builtin package flagged");

        ConfigBundleLogic.ImportOptions defOpts = ConfigBundleLogic.ImportOptions.defaultFor(b);
        check(!defOpts.allowCustomApps && !defOpts.allowExtraEnvAndArgs
            && !defOpts.allowNetworkAndSources && !defOpts.allowHostBindsAndIcd,
            "all sensitive ImportOptions default to false");

        TemplateLogic.TemplateSpec specOff = ConfigBundleLogic.toTemplateSpec(ib, defOpts, null);
        check(specOff.packages.size() == 1 && "htop".equals(specOff.packages.get(0).attr),
            "only builtin packages converted to TemplateSpec");
        check(specOff.extraEnv.isEmpty() && specOff.customApps.isEmpty(),
            "sensitive extraEnv & customApps excluded when unchecked");
        check(specOff.appOverrides.containsKey("app1.desktop")
            && "landscape".equals(specOff.appOverrides.get("app1.desktop").orientation)
            && specOff.appOverrides.get("app1.desktop").extraArgs.isEmpty()
            && specOff.appOverrides.get("app1.desktop").extraEnv.isEmpty(),
            "safe appOverride fields kept while extraArgs/extraEnv stripped when unchecked");
        check(!specOff.appOverrides.containsKey("app2.desktop"),
            "appOverride with only extraArgs omitted when allowExtraEnvAndArgs=false");

        defOpts.allowCustomApps = true;
        defOpts.allowExtraEnvAndArgs = true;
        TemplateLogic.TemplateSpec specOn = ConfigBundleLogic.toTemplateSpec(ib, defOpts, null);
        check("EDITOR=vim".equals(specOn.extraEnv) && specOn.customApps.size() == 1,
            "sensitive extraEnv & customApps included when opted in");
        check(specOn.appOverrides.size() == 2
            && "--dark".equals(specOn.appOverrides.get("app1.desktop").extraArgs)
            && "APP_FLAG=1".equals(specOn.appOverrides.get("app1.desktop").extraEnv)
            && "--only-args".equals(specOn.appOverrides.get("app2.desktop").extraArgs),
            "appOverride extraArgs/extraEnv included when opted in");
    }

    private static void testSyncUrlNormalizationAndSsrfRejection() {
        check("https://example.com/oronix.json".equals(
            ConfigBundleLogic.normalizeSyncUrl("  https://example.com/oronix.json  ")),
            "valid https URL preserved");
        check("https://raw.githubusercontent.com/alice/dotfiles/main/oronix/backup.json".equals(
            ConfigBundleLogic.normalizeSyncUrl("https://github.com/alice/dotfiles/blob/main/oronix/backup.json")),
            "github.com blob URL rewritten to raw.githubusercontent.com");
        check("https://raw.githubusercontent.com/alice/dotfiles/feat/v2/backup.json".equals(
            ConfigBundleLogic.normalizeSyncUrl("https://github.com/alice/dotfiles/blob/feat/v2/backup.json?plain=1")),
            "github.com blob URL with slash branch and query rewritten cleanly");
        check("https://raw.githubusercontent.com/alice/dotfiles/main/backup.json".equals(
            ConfigBundleLogic.normalizeSyncUrl("https://github.com/alice/dotfiles/raw/main/backup.json")),
            "github.com raw URL rewritten to raw.githubusercontent.com");
        check("https://raw.githubusercontent.com/alice/dotfiles/HEAD/oronix/config.json".equals(
            ConfigBundleLogic.normalizeSyncUrl("github:alice/dotfiles/oronix/config.json")),
            "github:owner/repo/path shorthand expanded with HEAD");
        check("https://raw.githubusercontent.com/alice/dotfiles/v1.0/config.json".equals(
            ConfigBundleLogic.normalizeSyncUrl("github:alice/dotfiles@v1.0/config.json")),
            "github:owner/repo@ref/path shorthand expanded with ref");
        check("https://gist.githubusercontent.com/alice/12345/raw/oronix.json".equals(
            ConfigBundleLogic.normalizeSyncUrl("https://gist.githubusercontent.com/alice/12345/raw/oronix.json")),
            "gist raw URL accepted");

        /* Reject cleartext HTTP, credentials, SSRF loopback, traversal, bad schemes */
        String[] badUrls = {
            null, "", "   ",
            "http://example.com/oronix.json",
            "http://127.0.0.1/oronix.json",
            "file:///etc/passwd",
            "ftp://example.com/oronix.json",
            "https://user:pass@example.com/oronix.json",
            "https://user@example.com/oronix.json",
            "https://@example.com/oronix.json",
            "https://localhost/oronix.json",
            "https://sub.localhost/oronix.json",
            "https://127.0.0.1/oronix.json",
            "https://127.1.2.3:8443/oronix.json",
            "https://0.0.0.0/oronix.json",
            "https://[::1]/oronix.json",
            "https://[::]/oronix.json",
            "https://[::ffff:127.0.0.1]/oronix.json",
            "https://0x7f000001/oronix.json",
            "https://2130706433/oronix.json",
            "https://example.com/a b.json",
            "https://example.com/a.json#frag",
            "github:onlyowner/repo",
            "github:alice/repo/../secret.json",
            "https://github.com/alice/repo/blob/main/../../etc/passwd"
        };
        for (String bad : badUrls) {
            check(ConfigBundleLogic.normalizeSyncUrl(bad).isEmpty(), "rejected unsafe sync URL: " + bad);
        }
    }

    private static void testFormatlessJsonRejected() {
        expectParseFail("{\"name\":\"Starter\",\"packages\":[{\"sourceId\":\"nixos-unstable\",\"attr\":\"foot\"}]}",
            "standalone preset JSON without format rejected");
        expectParseFail("{\"schemaVersion\":2,\"kind\":\"backup\",\"globalSettings\":{\"networkAndMirrors\":{\"mirror\":\"tuna\"}}}",
            "backup without format rejected");
    }

    private static void testMalformedAndOversizedRejection() {
        expectParseFail(null, "null JSON rejected");
        expectParseFail("", "empty JSON rejected");
        expectParseFail("   \n\t ", "blank JSON rejected");
        expectParseFail("[]", "array root rejected");
        expectParseFail("{ bad", "malformed JSON rejected");
        expectParseFail("{\"schemaVersion\":2,\"format\":\"oronix-config\",\"kind\":\"instance\",\"packages\":[]} trailing",
            "trailing garbage rejected");
        expectParseFail("{\"schemaVersion\":2,\"format\":\"other-app\",\"kind\":\"instance\",\"packages\":[]}",
            "wrong format rejected");
        expectParseFail("{\"schemaVersion\":1,\"format\":\"oronix-config\",\"kind\":\"instance\",\"packages\":[{\"attr\":\"foot\"}]}",
            "schemaVersion 1 bundle rejected");
        expectParseFail("{\"schemaVersion\":2,\"format\":\"oronix-config\",\"kind\":\"unknown\",\"packages\":[]}",
            "invalid kind rejected");
        expectParseFail("{\"schemaVersion\":2,\"format\":\"oronix-config\",\"kind\":\"backup\",\"globalSettings\":{},\"instances\":[]}",
            "empty backup rejected");
        expectParseFail("{\"schemaVersion\":2,\"format\":\"oronix-config\",\"kind\":\"instance\",\"packages\":[]}",
            "empty instance rejected");

        /* > 2 MiB JSON rejected */
        StringBuilder huge = new StringBuilder(ConfigBundleLogic.MAX_BUNDLE_BYTES + 128);
        huge.append("{\"schemaVersion\":2,\"format\":\"oronix-config\",\"kind\":\"instance\",\"name\":\"");
        while (huge.length() <= ConfigBundleLogic.MAX_BUNDLE_BYTES + 32) huge.append('a');
        huge.append("\"}");
        expectParseFail(huge.toString(), "oversized (>2 MiB) JSON rejected");
    }

    private static void testFilenameAndLabelHelpers() {
        String bk = ConfigBundleLogic.suggestBackupFilename(1766654400000L);
        check(bk.startsWith("oronix-backup-2025") || bk.startsWith("oronix-backup-202"),
            "backup filename date prefix: " + bk);
        check(bk.endsWith(".oronix.json"), "backup filename suffix");
        check("oronix-dev-box.oronix.json".equals(ConfigBundleLogic.suggestInstanceFilename("Dev Box!")),
            "instance filename slug");
        check("oronix-instance.oronix.json".equals(ConfigBundleLogic.suggestInstanceFilename("   ")),
            "empty instance slug fallback");
        check("github:alice/repo/main/cfg.json".equals(
            ConfigBundleLogic.shortUrlLabel("https://raw.githubusercontent.com/alice/repo/main/cfg.json")),
            "shortUrlLabel compacts raw.githubusercontent.com");
    }

    private static void testCrossStageIntegration() throws Exception {
        /* 1. Instance packages from built-in, custom flake and channel sources round-trip */
        ConfigBundleLogic.ConfigBundle b = new ConfigBundleLogic.ConfigBundle();
        b.kind = ConfigBundleLogic.KIND_BACKUP;
        ConfigBundleLogic.InstanceBundle ib = new ConfigBundleLogic.InstanceBundle();
        ib.name = "CustomPkgBox";
        ib.packages.add(new TemplateLogic.TemplatePkg("nixos-unstable", "box64", false));
        ib.packages.add(new TemplateLogic.TemplatePkg("my-flake", "my-tool", false));
        ib.packages.add(new TemplateLogic.TemplatePkg(ChannelLogic.PACKAGES.sourceId(), "preset-kde", false));
        b.instances.add(ib);

        String json = ConfigBundleLogic.serialize(b);
        ConfigBundleLogic.ConfigBundle parsed = ConfigBundleLogic.parseJson(json, false);

        /* 2. toTemplateSpec marks the spec third-party and gates custom Nix sources */
        ConfigBundleLogic.ImportOptions optsOff = new ConfigBundleLogic.ImportOptions();
        TemplateLogic.TemplateSpec specOff = ConfigBundleLogic.toTemplateSpec(
            parsed.instances.get(0), optsOff, Collections.singleton("my-flake"));
        check(specOff.thirdParty, "config-import spec is third-party");
        check(specOff.packages.size() == 2 && "box64".equals(specOff.packages.get(0).attr)
            && specOff.packages.get(1).isChannel() && "preset-kde".equals(specOff.packages.get(1).attr),
            "without allowNetworkAndSources, nixpkgs and packages-channel pkgs kept");

        ConfigBundleLogic.ImportOptions optsOn = new ConfigBundleLogic.ImportOptions();
        optsOn.allowNetworkAndSources = true;
        TemplateLogic.TemplateSpec specOn = ConfigBundleLogic.toTemplateSpec(
            parsed.instances.get(0), optsOn, Collections.singleton("my-flake"));
        check(specOn.packages.size() == 3 && "my-flake".equals(specOn.packages.get(1).sourceId),
            "with allowNetworkAndSources, known custom Nix source package restored");
    }

    private static void testUpdatePrefsRoundTrip() throws Exception {
        /* 1. All boolean combinations + partial presence round-trip cleanly as Safe fields */
        Boolean[][] pairs = {
            { Boolean.TRUE, Boolean.TRUE },
            { Boolean.TRUE, Boolean.FALSE },
            { Boolean.FALSE, Boolean.TRUE },
            { Boolean.FALSE, Boolean.FALSE },
            { Boolean.FALSE, null },
            { null, Boolean.TRUE }
        };
        for (int i = 0; i < pairs.length; i++) {
            ConfigBundleLogic.ConfigBundle b = new ConfigBundleLogic.ConfigBundle();
            b.kind = ConfigBundleLogic.KIND_BACKUP;
            b.globalSettings.setScalar("autoCheckUpdates", pairs[i][0]);
            b.globalSettings.setScalar("updatesWifiOnly", pairs[i][1]);

            check(b.globalSettings.hasNetworkAndMirrors(), "update prefs count as safe fields #" + i);
            check(!b.globalSettings.hasNetworkSensitive(), "update prefs are NOT sensitive #" + i);
            check(!ConfigBundleLogic.inspectRisks(b).hasSensitiveItems(), "update prefs trigger zero risk items #" + i);

            ConfigBundleLogic.ImportOptions defOpts = ConfigBundleLogic.ImportOptions.defaultFor(b);
            check(defOpts.applyNetworkAndMirrors && !defOpts.allowNetworkAndSources,
                "default ImportOptions applies safe networkAndMirrors while keeping sensitive opt-in false #" + i);

            String json = ConfigBundleLogic.serialize(b);
            check(json.contains("\"schemaVersion\": 2"), "serialized schemaVersion == 1 #" + i);
            check(!json.contains("skippedVersions") && !json.contains("lastUpdateCheckMs"),
                "ephemeral update state never serialized #" + i);

            ConfigBundleLogic.ConfigBundle parsed = ConfigBundleLogic.parseJson(json, false);
            Boolean parsedAuto = parsed.globalSettings.getBool("autoCheckUpdates");
            Boolean parsedWifi = parsed.globalSettings.getBool("updatesWifiOnly");
            check((pairs[i][0] == null ? parsedAuto == null : pairs[i][0].equals(parsedAuto))
                && (pairs[i][1] == null ? parsedWifi == null : pairs[i][1].equals(parsedWifi)),
                "autoCheckUpdates / updatesWifiOnly round-tripped #" + i);
        }

        /* 2. A backup omitting both fields parses cleanly with null values; unknown machine-local keys ignored */
        String sparseJson = "{\n"
            + "  \"schemaVersion\": 2,\n"
            + "  \"format\": \"oronix-config\",\n"
            + "  \"kind\": \"backup\",\n"
            + "  \"globalSettings\": {\n"
            + "    \"networkAndMirrors\": {\n"
            + "      \"mirror\": \"tuna\",\n"
            + "      \"syncMirrors\": true,\n"
            + "      \"skippedVersions\": \"oronix=600\",\n"
            + "      \"lastUpdateCheckMs\": 1766654400000\n"
            + "    }\n"
            + "  },\n"
            + "  \"instances\": []\n"
            + "}";
        ConfigBundleLogic.ConfigBundle sparse = ConfigBundleLogic.parseJson(sparseJson, false);
        check("tuna".equals(sparse.globalSettings.getString("mirror"))
            && Boolean.TRUE.equals(sparse.globalSettings.getBool("syncMirrors"))
            && sparse.globalSettings.getBool("autoCheckUpdates") == null
            && sparse.globalSettings.getBool("updatesWifiOnly") == null,
            "backup without update prefs parses with null autoCheckUpdates/updatesWifiOnly");
        String reser = ConfigBundleLogic.serialize(sparse);
        check(!reser.contains("autoCheckUpdates") && !reser.contains("updatesWifiOnly")
            && !reser.contains("skippedVersions") && !reser.contains("lastUpdateCheckMs"),
            "null update prefs and ignored machine-local keys are omitted from serialization");
    }

    private static void testGuestGpuModeBundlePortability() throws Exception {
        /* 1. Table-driven round-trip across instance (share) and backup modes */
        String[][] cases = {
            { "default", "default", "true" },
            { "mesa", "mesa", "true" },
            { "pinned", "default", "true" },
            { "  PINNED  ", "default", "true" },
            { " MESA ", "mesa", "true" },
            { "", "", "false" },
            { "bogus", "", "false" }
        };
        for (String[] tc : cases) {
            String raw = tc[0];
            String expected = tc[1];
            boolean expectEmit = Boolean.parseBoolean(tc[2]);

            /* hasBaseInstanceSettings reflects valid portable guestGpuMode alone */
            ConfigBundleLogic.InstanceBundle solo = new ConfigBundleLogic.InstanceBundle();
            solo.guestGpuMode = raw;
            check(solo.hasBaseInstanceSettings() == expectEmit,
                "hasBaseInstanceSettings(" + raw + ") == " + expectEmit);

            /* Share mode (kind=instance) */
            ConfigBundleLogic.ConfigBundle share = new ConfigBundleLogic.ConfigBundle();
            share.kind = ConfigBundleLogic.KIND_INSTANCE;
            ConfigBundleLogic.InstanceBundle si = new ConfigBundleLogic.InstanceBundle();
            si.name = "GPU Box";
            si.baseProfile = GuestConfigLogic.BASE_PROFILE_DESKTOP;
            si.guestGpuMode = raw;
            share.instance = si;

            String shareJson = ConfigBundleLogic.serialize(share);
            check(shareJson.contains("\"guestGpuMode\"") == expectEmit,
                "share serialize guestGpuMode(" + raw + ") emitted=" + expectEmit);
            if (expectEmit) {
                check(shareJson.contains("\"guestGpuMode\": \"" + expected + "\""),
                    "share serialize normalizes " + raw + " -> " + expected);
            }
            check(!shareJson.contains("\"guestGpuMode\": \"pinned\""),
                "pinned never serialized verbatim in share bundle");

            ConfigBundleLogic.ConfigBundle shareParsed = ConfigBundleLogic.parseJson(shareJson, false);
            check(expected.equals(shareParsed.instance.guestGpuMode),
                "share round-trip guestGpuMode(" + raw + ") -> " + expected);
            check(!ConfigBundleLogic.inspectRisks(shareParsed).hasSensitiveItems(),
                "guestGpuMode triggers zero sensitive risks in share bundle");

            /* Backup mode (kind=backup) */
            ConfigBundleLogic.ConfigBundle bk = new ConfigBundleLogic.ConfigBundle();
            bk.kind = ConfigBundleLogic.KIND_BACKUP;
            ConfigBundleLogic.InstanceBundle bi = new ConfigBundleLogic.InstanceBundle();
            bi.name = "Backup Box";
            bi.baseProfile = GuestConfigLogic.BASE_PROFILE_CLI;
            bi.guestGpuMode = raw;
            bk.instances.add(bi);

            String bkJson = ConfigBundleLogic.serialize(bk);
            check(bkJson.contains("\"guestGpuMode\"") == expectEmit,
                "backup serialize guestGpuMode(" + raw + ") emitted=" + expectEmit);
            if (expectEmit) {
                check(bkJson.contains("\"guestGpuMode\": \"" + expected + "\""),
                    "backup serialize normalizes " + raw + " -> " + expected);
            }

            ConfigBundleLogic.ConfigBundle bkParsed = ConfigBundleLogic.parseJson(bkJson, false);
            check(bkParsed.instances.size() == 1
                && expected.equals(bkParsed.instances.get(0).guestGpuMode),
                "backup round-trip guestGpuMode(" + raw + ") -> " + expected);
        }

        /* 2. Parsing hand-crafted JSON with "pinned" normalizes to "default" in both instance and backup parsers */
        String handInstance = "{\n"
            + "  \"schemaVersion\": 2, \"format\": \"oronix-config\", \"kind\": \"instance\",\n"
            + "  \"name\": \"PinnedShare\",\n"
            + "  \"instance\": { \"guestGpuMode\": \"pinned\" }\n"
            + "}";
        ConfigBundleLogic.ConfigBundle pInst = ConfigBundleLogic.parseJson(handInstance, false);
        check("default".equals(pInst.instance.guestGpuMode),
            "instance parser normalizes pinned -> default and accepts guestGpuMode as sole setting");

        String handBackup = "{\n"
            + "  \"schemaVersion\": 2, \"format\": \"oronix-config\", \"kind\": \"backup\",\n"
            + "  \"globalSettings\": {},\n"
            + "  \"instances\": [\n"
            + "    { \"name\": \"A\", \"instance\": { \"guestGpuMode\": \"PINNED\" } },\n"
            + "    { \"name\": \"B\", \"instance\": { \"guestGpuMode\": \"mesa\" } },\n"
            + "    { \"name\": \"C\", \"baseProfile\": \"desktop\", \"instance\": { \"guestGpuMode\": \"invalid\", \"zink\": true } },\n"
            + "    { \"name\": \"D\", \"baseProfile\": \"desktop\", \"instance\": { \"zink\": true } }\n"
            + "  ]\n"
            + "}";
        ConfigBundleLogic.ConfigBundle pBk = ConfigBundleLogic.parseJson(handBackup, false);
        check(pBk.instances.size() == 4
            && "default".equals(pBk.instances.get(0).guestGpuMode)
            && "mesa".equals(pBk.instances.get(1).guestGpuMode)
            && pBk.instances.get(2).guestGpuMode.isEmpty()
            && pBk.instances.get(3).guestGpuMode.isEmpty(),
            "backup parser normalizes pinned->default, preserves mesa, ignores invalid/omitted guestGpuMode");

        String reserD = ConfigBundleLogic.serialize(pBk);
        check(!reserD.contains("\"pinned\"") && !reserD.contains("\"invalid\""),
            "re-serialized backup never emits pinned or invalid guestGpuMode");

        /* 3. Machine-local guestGpuPackId in untrusted JSON is safely ignored and never re-serialized */
        String withPackId = "{\n"
            + "  \"schemaVersion\": 2, \"format\": \"oronix-config\", \"kind\": \"instance\",\n"
            + "  \"name\": \"WithLocalPackId\",\n"
            + "  \"instance\": { \"guestGpuMode\": \"pinned\", \"guestGpuPackId\": \"../etc/passwd\" }\n"
            + "}";
        ConfigBundleLogic.ConfigBundle parsedPack = ConfigBundleLogic.parseJson(withPackId, false);
        check("default".equals(parsedPack.instance.guestGpuMode),
            "pinned with stray guestGpuPackId normalizes cleanly to default");
        String reserPack = ConfigBundleLogic.serialize(parsedPack);
        check(!reserPack.contains("guestGpuPackId") && !reserPack.contains("passwd"),
            "machine-local guestGpuPackId is never retained or re-serialized");
    }

    private static void testGoldenFullBackupByteExact() throws Exception {
        ConfigBundleLogic.ConfigBundle b = new ConfigBundleLogic.ConfigBundle();
        b.kind = ConfigBundleLogic.KIND_BACKUP;
        b.exportedAtMs = 1766654600000L;
        b.appVersion = "0.5.11";

        /* All 40 displayAndInput scalar fields */
        ConfigBundleLogic.GlobalSettings gs = b.globalSettings;
        gs.setScalar("appLang", "zh-CN");
        gs.setScalar("theme", "dark");
        gs.setScalar("statusBarMode", "hide");
        gs.setScalar("cutoutMaxDp", 48);
        gs.setScalar("imeMode", "overlay");
        gs.setScalar("backMode", "double_close");
        gs.setScalar("hudEnabled", true);
        gs.setScalar("hudPosition", "top_start");
        gs.setScalar("extDisplayMode", "presentation");
        gs.setScalar("extAutoProject", true);
        gs.setScalar("extResolution", "1080p_fit");
        gs.setScalar("extOledDim", true);
        gs.setScalar("extModBarRight", true);
        gs.setScalar("extDockPos", "left");
        gs.setScalar("extHwKbdMode", "direct");
        gs.setScalar("localHwKbdMode", "direct");
        gs.setScalar("localHwKbdImeWindow", "auto");
        gs.setScalar("fileDialogMode", "android_saf");
        gs.setScalar("touchMode", "trackpad");
        gs.setScalar("trackpadSensitivity", 1.75f);
        gs.setScalar("trackpadNaturalScroll", false);
        gs.setScalar("trackpadTapClick", true);
        gs.setScalar("modRailEnabled", true);
        gs.setScalar("modRailRight", true);
        gs.setScalar("modRailY", 0.5f);
        gs.setScalar("threeFingerMmb", true);
        gs.setScalar("keybindings", KeybindingLogic.Config.DEFAULT.encode());
        gs.setScalar("keyBridgeScope", "extended");
        gs.setScalar("gamepadEnabled", true);
        gs.setScalar("gamepadRumbleEnabled", false);
        gs.setScalar("audioFocusPolicy", "duck_only");
        gs.setScalar("micEnabled", true);
        gs.setScalar("micPreset", "unprocessed");
        gs.setScalar("extTabletMode", "pen_only");
        gs.setScalar("extTabletProportions", true);
        gs.setScalar("extTabletAreaScale", 1.0f);
        gs.setScalar("extTabletCursorStyle", "reticle");
        gs.setScalar("extTabletLeftHanded", true);
        gs.setScalar("extTabletHideDock", false);
        gs.setScalar("keepCpuAwake", true);

        /* All 8 networkAndMirrors scalar fields */
        gs.setScalar("mirror", "tuna");
        gs.setScalar("syncMirrors", false);
        gs.setScalar("githubMirrorMode", "custom");
        gs.setScalar("githubCustomMirror", "https://gh.example.com");
        gs.setScalar("userAgent", "OronixGolden/1.0");
        gs.setScalar("autoCheckUpdates", false);
        gs.setScalar("updatesWifiOnly", true);
        gs.setScalar("proxy", "http://10.0.0.2:7890");

        /* All 9 gpuAndSystem scalar fields */
        gs.setScalar("hostGpuMode", "system");
        gs.setScalar("zink", false);
        gs.setScalar("compatGlycin", false);
        gs.setScalar("compatSandbox", true);
        gs.setScalar("experimentalVgbm", true);
        gs.setScalar("allowDataControl", true);
        gs.setScalar("lang", "en_US.UTF-8");
        gs.setScalar("vkIcd", "/opt/turnip/custom_icd.json");
        gs.setScalar("binds", "/storage/emulated/0:/mnt/sdcard\n/system/fonts:/usr/share/fonts/android");

        String expectedJson =
            "{\n"
            + "  \"schemaVersion\": 2,\n"
            + "  \"format\": \"oronix-config\",\n"
            + "  \"kind\": \"backup\",\n"
            + "  \"exportedAtMs\": 1766654600000,\n"
            + "  \"appVersion\": \"0.5.11\",\n"
            + "  \"globalSettings\": {\n"
            + "    \"displayAndInput\": {\n"
            + "      \"appLang\": \"zh-CN\",\n"
            + "      \"theme\": \"dark\",\n"
            + "      \"statusBarMode\": \"hide\",\n"
            + "      \"cutoutMaxDp\": 48,\n"
            + "      \"imeMode\": \"overlay\",\n"
            + "      \"backMode\": \"double_close\",\n"
            + "      \"hudEnabled\": true,\n"
            + "      \"hudPosition\": \"top_start\",\n"
            + "      \"extDisplayMode\": \"presentation\",\n"
            + "      \"extAutoProject\": true,\n"
            + "      \"extResolution\": \"1080p_fit\",\n"
            + "      \"extOledDim\": true,\n"
            + "      \"extModBarRight\": true,\n"
            + "      \"extDockPos\": \"left\",\n"
            + "      \"extHwKbdMode\": \"direct\",\n"
            + "      \"localHwKbdMode\": \"direct\",\n"
            + "      \"localHwKbdImeWindow\": \"auto\",\n"
            + "      \"fileDialogMode\": \"android_saf\",\n"
            + "      \"touchMode\": \"trackpad\",\n"
            + "      \"trackpadSensitivity\": 1.75,\n"
            + "      \"trackpadNaturalScroll\": false,\n"
            + "      \"trackpadTapClick\": true,\n"
            + "      \"modRailEnabled\": true,\n"
            + "      \"modRailRight\": true,\n"
            + "      \"modRailY\": 0.5,\n"
            + "      \"threeFingerMmb\": true,\n"
            + "      \"keybindings\": \"\",\n"
            + "      \"keyBridgeScope\": \"extended\",\n"
            + "      \"gamepadEnabled\": true,\n"
            + "      \"gamepadRumbleEnabled\": false,\n"
            + "      \"audioFocusPolicy\": \"duck_only\",\n"
            + "      \"micEnabled\": true,\n"
            + "      \"micPreset\": \"unprocessed\",\n"
            + "      \"extTabletMode\": \"pen_only\",\n"
            + "      \"extTabletProportions\": true,\n"
            + "      \"extTabletAreaScale\": 1.0,\n"
            + "      \"extTabletCursorStyle\": \"reticle\",\n"
            + "      \"extTabletLeftHanded\": true,\n"
            + "      \"extTabletHideDock\": false,\n"
            + "      \"keepCpuAwake\": true\n"
            + "    },\n"
            + "    \"networkAndMirrors\": {\n"
            + "      \"mirror\": \"tuna\",\n"
            + "      \"syncMirrors\": false,\n"
            + "      \"githubMirrorMode\": \"custom\",\n"
            + "      \"githubCustomMirror\": \"https://gh.example.com\",\n"
            + "      \"userAgent\": \"OronixGolden/1.0\",\n"
            + "      \"autoCheckUpdates\": false,\n"
            + "      \"updatesWifiOnly\": true,\n"
            + "      \"proxy\": \"http://10.0.0.2:7890\"\n"
            + "    },\n"
            + "    \"gpuAndSystem\": {\n"
            + "      \"hostGpuMode\": \"system\",\n"
            + "      \"zink\": false,\n"
            + "      \"compatGlycin\": false,\n"
            + "      \"compatSandbox\": true,\n"
            + "      \"experimentalVgbm\": true,\n"
            + "      \"allowDataControl\": true,\n"
            + "      \"lang\": \"en_US.UTF-8\",\n"
            + "      \"vkIcd\": \"/opt/turnip/custom_icd.json\",\n"
            + "      \"binds\": \"/storage/emulated/0:/mnt/sdcard\\n/system/fonts:/usr/share/fonts/android\"\n"
            + "    }\n"
            + "  },\n"
            + "  \"instances\": []\n"
            + "}\n";

        String actualJson = ConfigBundleLogic.serialize(b);
        checkExact(expectedJson, actualJson, "full 57-scalar backup matches byte-exact schema v2 golden JSON");

        /* Parse and re-serialize must remain byte-for-byte identical */
        ConfigBundleLogic.ConfigBundle parsed = ConfigBundleLogic.parseJson(actualJson, false);
        checkExact(expectedJson, ConfigBundleLogic.serialize(parsed),
            "full 57-scalar round-trip re-serialization matches byte-exact golden JSON");

        /* Verify category predicates, default ImportOptions, and exact inspectRisks lines */
        check(parsed.globalSettings.safeCategoryCount() == 3
            && parsed.globalSettings.hasDisplayAndInput()
            && parsed.globalSettings.hasNetworkAndMirrors()
            && parsed.globalSettings.hasGpuAndSystem()
            && parsed.globalSettings.hasNetworkSensitive()
            && parsed.globalSettings.hasGpuSensitive(),
            "full 57-scalar bundle satisfies all safe & sensitive category predicates");

        ConfigBundleLogic.ImportOptions defOpts = ConfigBundleLogic.ImportOptions.defaultFor(parsed);
        check(defOpts.applyDisplayAndInput && defOpts.applyNetworkAndMirrors && defOpts.applyGpuAndSystem
            && !defOpts.allowCustomApps && !defOpts.allowExtraEnvAndArgs
            && !defOpts.allowNetworkAndSources && !defOpts.allowHostBindsAndIcd,
            "ImportOptions.defaultFor enables all 3 safe categories and disables all 4 sensitive opt-ins");

        ConfigBundleLogic.ImportRiskReport risks = ConfigBundleLogic.inspectRisks(parsed);
        check(risks.networkAndSources.size() == 1
            && "[Global] proxy: http://10.0.0.2:7890".equals(risks.networkAndSources.get(0)),
            "inspectRisks networkAndSources exact string for 57-scalar backup");
        check(risks.hostBindsAndIcd.size() == 3
            && "[Global] bind: /storage/emulated/0:/mnt/sdcard".equals(risks.hostBindsAndIcd.get(0))
            && "[Global] bind: /system/fonts:/usr/share/fonts/android".equals(risks.hostBindsAndIcd.get(1))
            && "[Global] vkIcd: /opt/turnip/custom_icd.json".equals(risks.hostBindsAndIcd.get(2)),
            "inspectRisks hostBindsAndIcd exact strings & order (binds before vkIcd)");
    }

    private static void testGoldenScalarEdgeCasesNormalizationAndWarnings() throws Exception {
        /* 1. Empty-string omission (mirror, githubCustomMirror, userAgent, proxy, vkIcd, binds)
              vs explicit empty-string retention (appLang, keybindings, lang) */
        ConfigBundleLogic.ConfigBundle emptyBundle = new ConfigBundleLogic.ConfigBundle();
        emptyBundle.kind = ConfigBundleLogic.KIND_BACKUP;
        emptyBundle.globalSettings.setScalar("appLang", "");
        emptyBundle.globalSettings.setScalar("keybindings", "");
        emptyBundle.globalSettings.setScalar("mirror", "");
        emptyBundle.globalSettings.setScalar("syncMirrors", true);
        emptyBundle.globalSettings.setScalar("githubCustomMirror", "");
        emptyBundle.globalSettings.setScalar("userAgent", "");
        emptyBundle.globalSettings.setScalar("proxy", "");
        emptyBundle.globalSettings.setScalar("lang", "");
        emptyBundle.globalSettings.setScalar("vkIcd", "");
        emptyBundle.globalSettings.setScalar("binds", "");

        check(!emptyBundle.globalSettings.hasNetworkSensitive(),
            "empty proxy string is not counted as sensitive");
        check(!emptyBundle.globalSettings.hasGpuSensitive(),
            "empty vkIcd and binds strings are not counted as sensitive");

        String expectedEmptyOmit =
            "{\n"
            + "  \"schemaVersion\": 2,\n"
            + "  \"format\": \"oronix-config\",\n"
            + "  \"kind\": \"backup\",\n"
            + "  \"globalSettings\": {\n"
            + "    \"displayAndInput\": {\n"
            + "      \"appLang\": \"\",\n"
            + "      \"keybindings\": \"\"\n"
            + "    },\n"
            + "    \"networkAndMirrors\": {\n"
            + "      \"syncMirrors\": true\n"
            + "    },\n"
            + "    \"gpuAndSystem\": {\n"
            + "      \"lang\": \"\"\n"
            + "    }\n"
            + "  },\n"
            + "  \"instances\": []\n"
            + "}\n";
        checkExact(expectedEmptyOmit, ConfigBundleLogic.serialize(emptyBundle),
            "empty-string omission vs retention matches byte-exact golden JSON");

        /* Also verify invalid values that normalize to empty/null are omitted on write */
        ConfigBundleLogic.ConfigBundle invalidOmit = new ConfigBundleLogic.ConfigBundle();
        invalidOmit.kind = ConfigBundleLogic.KIND_BACKUP;
        invalidOmit.globalSettings.setScalar("syncMirrors", false);
        invalidOmit.globalSettings.setScalar("githubCustomMirror", "not-a-valid-url");
        invalidOmit.globalSettings.setScalar("userAgent", "\r\n\t ");
        invalidOmit.globalSettings.setScalar("proxy", "not a proxy at all");
        invalidOmit.globalSettings.setScalar("zink", true);
        invalidOmit.globalSettings.setScalar("vkIcd", "relative/invalid.json");
        invalidOmit.globalSettings.setScalar("binds", "# comment only\nmissing_colon\n");

        String expectedInvalidOmit =
            "{\n"
            + "  \"schemaVersion\": 2,\n"
            + "  \"format\": \"oronix-config\",\n"
            + "  \"kind\": \"backup\",\n"
            + "  \"globalSettings\": {\n"
            + "    \"networkAndMirrors\": {\n"
            + "      \"syncMirrors\": false\n"
            + "    },\n"
            + "    \"gpuAndSystem\": {\n"
            + "      \"zink\": true\n"
            + "    }\n"
            + "  },\n"
            + "  \"instances\": []\n"
            + "}\n";
        checkExact(expectedInvalidOmit, ConfigBundleLogic.serialize(invalidOmit),
            "fields normalizing to empty/null are omitted byte-exact on serialize");

        /* 2. Out-of-range & invalid scalar normalization on serialize (high clamp, low clamp, NaN/Inf, invalid enums) */
        ConfigBundleLogic.ConfigBundle highClamp = new ConfigBundleLogic.ConfigBundle();
        highClamp.kind = ConfigBundleLogic.KIND_BACKUP;
        highClamp.globalSettings.setScalar("theme", "sepia");
        highClamp.globalSettings.setScalar("cutoutMaxDp", 9999);
        highClamp.globalSettings.setScalar("touchMode", "stylus_magic");
        highClamp.globalSettings.setScalar("trackpadSensitivity", 9.5f);
        highClamp.globalSettings.setScalar("modRailY", 2.5f);
        highClamp.globalSettings.setScalar("extTabletAreaScale", 5.0f);
        highClamp.globalSettings.setScalar("githubMirrorMode", "unknown_mode");

        String expectedHighClamp =
            "{\n"
            + "  \"schemaVersion\": 2,\n"
            + "  \"format\": \"oronix-config\",\n"
            + "  \"kind\": \"backup\",\n"
            + "  \"globalSettings\": {\n"
            + "    \"displayAndInput\": {\n"
            + "      \"theme\": \"system\",\n"
            + "      \"cutoutMaxDp\": 200,\n"
            + "      \"touchMode\": \"direct\",\n"
            + "      \"trackpadSensitivity\": 2.5,\n"
            + "      \"modRailY\": 1.0,\n"
            + "      \"extTabletAreaScale\": 1.0\n"
            + "    },\n"
            + "    \"networkAndMirrors\": {\n"
            + "      \"githubMirrorMode\": \"auto\"\n"
            + "    }\n"
            + "  },\n"
            + "  \"instances\": []\n"
            + "}\n";
        checkExact(expectedHighClamp, ConfigBundleLogic.serialize(highClamp),
            "high out-of-range & invalid enum normalization matches byte-exact golden JSON");

        ConfigBundleLogic.ConfigBundle lowClamp = new ConfigBundleLogic.ConfigBundle();
        lowClamp.kind = ConfigBundleLogic.KIND_BACKUP;
        lowClamp.globalSettings.setScalar("cutoutMaxDp", -50);
        lowClamp.globalSettings.setScalar("trackpadSensitivity", 0.1f);
        lowClamp.globalSettings.setScalar("modRailY", -0.5f);
        lowClamp.globalSettings.setScalar("extTabletAreaScale", 0.01f);

        String expectedLowClamp =
            "{\n"
            + "  \"schemaVersion\": 2,\n"
            + "  \"format\": \"oronix-config\",\n"
            + "  \"kind\": \"backup\",\n"
            + "  \"globalSettings\": {\n"
            + "    \"displayAndInput\": {\n"
            + "      \"cutoutMaxDp\": -1,\n"
            + "      \"trackpadSensitivity\": 0.5,\n"
            + "      \"modRailY\": 0.0,\n"
            + "      \"extTabletAreaScale\": 0.35\n"
            + "    }\n"
            + "  },\n"
            + "  \"instances\": []\n"
            + "}\n";
        checkExact(expectedLowClamp, ConfigBundleLogic.serialize(lowClamp),
            "low out-of-range normalization matches byte-exact golden JSON");

        ConfigBundleLogic.ConfigBundle nonFinite = new ConfigBundleLogic.ConfigBundle();
        nonFinite.kind = ConfigBundleLogic.KIND_BACKUP;
        nonFinite.globalSettings.setScalar("trackpadSensitivity", Float.NaN);
        nonFinite.globalSettings.setScalar("modRailY", Float.POSITIVE_INFINITY);
        nonFinite.globalSettings.setScalar("extTabletAreaScale", Float.NEGATIVE_INFINITY);

        String expectedNonFinite =
            "{\n"
            + "  \"schemaVersion\": 2,\n"
            + "  \"format\": \"oronix-config\",\n"
            + "  \"kind\": \"backup\",\n"
            + "  \"globalSettings\": {\n"
            + "    \"displayAndInput\": {\n"
            + "      \"trackpadSensitivity\": 1.0,\n"
            + "      \"modRailY\": 0.5,\n"
            + "      \"extTabletAreaScale\": 1.0\n"
            + "    }\n"
            + "  },\n"
            + "  \"instances\": []\n"
            + "}\n";
        checkExact(expectedNonFinite, ConfigBundleLogic.serialize(nonFinite),
            "non-finite float fallbacks match byte-exact golden JSON");

        /* Parse out-of-range JSON + wrong-typed tokens + invalid bind lines recording blockedWarnings */
        String rawEdgeJson =
            "{\n"
            + "  \"schemaVersion\": 2,\n"
            + "  \"format\": \"oronix-config\",\n"
            + "  \"kind\": \"backup\",\n"
            + "  \"globalSettings\": {\n"
            + "    \"displayAndInput\": {\n"
            + "      \"theme\": \"invalid_theme\",\n"
            + "      \"cutoutMaxDp\": 9999,\n"
            + "      \"hudEnabled\": \"not_bool\",\n"
            + "      \"touchMode\": \"bad_touch\",\n"
            + "      \"trackpadSensitivity\": 0.05,\n"
            + "      \"modRailY\": 3.0,\n"
            + "      \"extTabletAreaScale\": \"not_float\"\n"
            + "    },\n"
            + "    \"networkAndMirrors\": {\n"
            + "      \"githubMirrorMode\": \"bogus\",\n"
            + "      \"proxy\": \"not a proxy\"\n"
            + "    },\n"
            + "    \"gpuAndSystem\": {\n"
            + "      \"vkIcd\": \"relative/bad.json\",\n"
            + "      \"binds\": \"# comment ignored\\n/storage/emulated/0:/mnt/sdcard\\n/storage/emulated/0:/mnt/sdcard\\nno_colon_line\\n/storage/emulated/0:relative/guest\"\n"
            + "    }\n"
            + "  },\n"
            + "  \"instances\": []\n"
            + "}\n";
        ConfigBundleLogic.ConfigBundle parsedEdge = ConfigBundleLogic.parseJson(rawEdgeJson, false);
        check(parsedEdge.globalSettings.getBool("hudEnabled") == null
            && parsedEdge.globalSettings.getFloat("extTabletAreaScale") == null
            && parsedEdge.globalSettings.getString("proxy") == null
            && parsedEdge.globalSettings.getString("vkIcd") == null,
            "wrong-typed tokens and invalid proxy/vkIcd leave fields null on parse");

        check(parsedEdge.blockedWarnings.size() == 2
            && "globalSettings.binds: invalid bind \"no_colon_line\"".equals(parsedEdge.blockedWarnings.get(0))
            && "globalSettings.binds: invalid bind \"/storage/emulated/0:relative/guest\"".equals(parsedEdge.blockedWarnings.get(1)),
            "invalid bind lines recorded verbatim in blockedWarnings: " + parsedEdge.blockedWarnings);

        ConfigBundleLogic.ImportRiskReport edgeRisks = ConfigBundleLogic.inspectRisks(parsedEdge);
        check(edgeRisks.hasBlockedWarnings() && edgeRisks.blockedWarnings.size() == 2,
            "inspectRisks surfaces bind blockedWarnings");
        check(edgeRisks.hostBindsAndIcd.size() == 1
            && "[Global] bind: /storage/emulated/0:/mnt/sdcard".equals(edgeRisks.hostBindsAndIcd.get(0)),
            "valid deduplicated bind retained in hostBindsAndIcd");

        String expectedParsedEdge =
            "{\n"
            + "  \"schemaVersion\": 2,\n"
            + "  \"format\": \"oronix-config\",\n"
            + "  \"kind\": \"backup\",\n"
            + "  \"globalSettings\": {\n"
            + "    \"displayAndInput\": {\n"
            + "      \"theme\": \"system\",\n"
            + "      \"cutoutMaxDp\": 200,\n"
            + "      \"touchMode\": \"direct\",\n"
            + "      \"trackpadSensitivity\": 0.5,\n"
            + "      \"modRailY\": 1.0\n"
            + "    },\n"
            + "    \"networkAndMirrors\": {\n"
            + "      \"githubMirrorMode\": \"auto\"\n"
            + "    },\n"
            + "    \"gpuAndSystem\": {\n"
            + "      \"binds\": \"/storage/emulated/0:/mnt/sdcard\"\n"
            + "    }\n"
            + "  },\n"
            + "  \"instances\": []\n"
            + "}\n";
        checkExact(expectedParsedEdge, ConfigBundleLogic.serialize(parsedEdge),
            "parsed edge-case backup re-serializes to byte-exact normalized JSON");
    }

    private static void testImportOptionsDefaults() {
        /* ImportOptions.defaultFor on null and instance bundles always returns all-false */
        ConfigBundleLogic.ImportOptions nullOpts = ConfigBundleLogic.ImportOptions.defaultFor(null);
        check(!nullOpts.applyDisplayAndInput && !nullOpts.applyNetworkAndMirrors && !nullOpts.applyGpuAndSystem
            && !nullOpts.allowCustomApps && !nullOpts.allowExtraEnvAndArgs
            && !nullOpts.allowNetworkAndSources && !nullOpts.allowHostBindsAndIcd,
            "ImportOptions.defaultFor(null) has all flags false");

        ConfigBundleLogic.ConfigBundle instOnly = new ConfigBundleLogic.ConfigBundle();
        instOnly.kind = ConfigBundleLogic.KIND_INSTANCE;
        instOnly.globalSettings.setScalar("theme", "dark");
        ConfigBundleLogic.ImportOptions instOpts = ConfigBundleLogic.ImportOptions.defaultFor(instOnly);
        check(!instOpts.applyDisplayAndInput && !instOpts.applyNetworkAndMirrors && !instOpts.applyGpuAndSystem,
            "ImportOptions.defaultFor ignores globalSettings on kind=instance bundle");
    }

    private static void expectIllegalArg(Runnable action, String msg) {
        try {
            action.run();
            throw new AssertionError("FAIL (expected IllegalArgumentException): " + msg);
        } catch (IllegalArgumentException expected) {
            passed++;
        }
    }

    private static void testScalarTableInvariantsAndPrefsStoreCrossCheck() throws Exception {
        ConfigBundleLogic.ScalarField[] fields = ConfigBundleLogic.SCALAR_FIELDS;
        /* 1. Exact count (57), contiguous section ranges (40 / 8 / 9), and index alignment */
        check(ConfigBundleLogic.SECTION_COUNT == 3, "SECTION_COUNT == 3");
        check(fields.length == 57, "SCALAR_FIELDS.length == 57 (got " + fields.length + ")");
        check(ConfigBundleLogic.SECTION_START[ConfigBundleLogic.SEC_DISPLAY] == 0
            && ConfigBundleLogic.SECTION_END[ConfigBundleLogic.SEC_DISPLAY] == 40,
            "SEC_DISPLAY range is [0, 40) (40 scalars)");
        check(ConfigBundleLogic.SECTION_START[ConfigBundleLogic.SEC_NETWORK] == 40
            && ConfigBundleLogic.SECTION_END[ConfigBundleLogic.SEC_NETWORK] == 48,
            "SEC_NETWORK range is [40, 48) (8 scalars)");
        check(ConfigBundleLogic.SECTION_START[ConfigBundleLogic.SEC_GPU] == 48
            && ConfigBundleLogic.SECTION_END[ConfigBundleLogic.SEC_GPU] == 57,
            "SEC_GPU range is [48, 57) (9 scalars)");

        /* 2. Unique non-empty jsonKeys & prefKeys, contiguous sections, defaultVal type alignment */
        Set<String> seenJsonKeys = new HashSet<>();
        Set<String> seenPrefKeys = new HashSet<>();
        Set<String> actualSensitiveKeys = new HashSet<>();
        int prevSection = ConfigBundleLogic.SEC_DISPLAY;
        for (int i = 0; i < fields.length; i++) {
            ConfigBundleLogic.ScalarField f = fields[i];
            check(f != null && f.index == i, "SCALAR_FIELDS[" + i + "].index == " + i);
            check(f.section >= prevSection && f.section < ConfigBundleLogic.SECTION_COUNT,
                "section monotonically ordered at index " + i);
            check(i >= ConfigBundleLogic.SECTION_START[f.section] && i < ConfigBundleLogic.SECTION_END[f.section],
                "field index " + i + " within its section range");
            prevSection = f.section;

            check(f.jsonKey != null && !f.jsonKey.isEmpty() && seenJsonKeys.add(f.jsonKey),
                "unique non-empty jsonKey: " + f.jsonKey);
            check(f.prefKey != null && !f.prefKey.isEmpty() && seenPrefKeys.add(f.prefKey),
                "unique non-empty prefKey: " + f.prefKey);
            check(ConfigBundleLogic.SCALAR_BY_KEY.get(f.jsonKey) == f,
                "SCALAR_BY_KEY resolves exact descriptor for " + f.jsonKey);

            if (f.type == ConfigBundleLogic.TYPE_STRING) {
                check(f.defaultVal instanceof String, "String defaultVal for " + f.jsonKey);
            } else if (f.type == ConfigBundleLogic.TYPE_BOOL) {
                check(f.defaultVal instanceof Boolean, "Boolean defaultVal for " + f.jsonKey);
            } else if (f.type == ConfigBundleLogic.TYPE_INT) {
                check(f.defaultVal instanceof Integer, "Integer defaultVal for " + f.jsonKey);
            } else if (f.type == ConfigBundleLogic.TYPE_FLOAT) {
                check(f.defaultVal instanceof Float, "Float defaultVal for " + f.jsonKey);
            } else {
                check(false, "unknown scalar type for " + f.jsonKey);
            }

            if ((f.flags & ConfigBundleLogic.FLAG_SENSITIVE) != 0) {
                actualSensitiveKeys.add(f.jsonKey);
                check(f.importHook == ConfigBundleLogic.IMP_PLAIN,
                    "sensitive scalar " + f.jsonKey + " uses IMP_PLAIN (gated only by sensitive batch)");
            }
        }
        check(ConfigBundleLogic.SCALAR_BY_KEY.size() == 57, "SCALAR_BY_KEY.size() == 57");

        /* 3. Exact sensitive scalar whitelist lock (no silent gain or loss of FLAG_SENSITIVE) */
        Set<String> expectedSensitiveKeys = new HashSet<>(Arrays.asList(
            "proxy",
            "vkIcd",
            "binds"
        ));
        check(expectedSensitiveKeys.equals(actualSensitiveKeys),
            "exact FLAG_SENSITIVE whitelist matches (expected=" + expectedSensitiveKeys
                + ", actual=" + actualSensitiveKeys + ")");

        /* Retired Aquicast scalar keys must stay absent from SCALAR_BY_KEY */
        String[] removedCastJsonKeys = {
            "castCodec",
            "castResCap",
            "castAllowRemoteProxy",
            "castAllowLanHttp",
            "castAllowLanLauncher"
        };
        for (String ck : removedCastJsonKeys) {
            check(!ConfigBundleLogic.SCALAR_BY_KEY.containsKey(ck),
                "retired Aquicast scalar absent from SCALAR_BY_KEY: " + ck);
        }

        /* 4. GlobalSettings.setScalar & typed getters reject unknown keys and mismatched boxed types */
        ConfigBundleLogic.GlobalSettings gs = new ConfigBundleLogic.GlobalSettings();
        expectIllegalArg(() -> gs.setScalar(null, "x"), "null key rejected by setScalar");
        expectIllegalArg(() -> gs.setScalar("", "x"), "empty key rejected by setScalar");
        expectIllegalArg(() -> gs.setScalar("doesNotExist", "x"), "unknown key rejected by setScalar");
        expectIllegalArg(() -> gs.setScalar("theme", 123), "Integer rejected for String scalar theme");
        expectIllegalArg(() -> gs.setScalar("hudEnabled", "true"), "String rejected for Boolean scalar hudEnabled");
        expectIllegalArg(() -> gs.setScalar("cutoutMaxDp", 12.5f), "Float rejected for Integer scalar cutoutMaxDp");
        expectIllegalArg(() -> gs.setScalar("modRailY", 0.5d), "Double rejected for Float scalar modRailY");
        expectIllegalArg(() -> gs.setScalar("modRailY", 1), "Integer rejected for Float scalar modRailY");
        expectIllegalArg(() -> gs.getString("hudEnabled"), "getString rejects Boolean scalar");
        expectIllegalArg(() -> gs.getBool("theme"), "getBool rejects String scalar");
        expectIllegalArg(() -> gs.getInt("modRailY"), "getInt rejects Float scalar");
        expectIllegalArg(() -> gs.getFloat("cutoutMaxDp"), "getFloat rejects Integer scalar");
        expectIllegalArg(() -> gs.getString("noSuchKey"), "getString rejects unknown key");

        gs.setScalar("theme", "dark");
        check("dark".equals(gs.getString("theme")), "setScalar + getString round-trip");
        gs.setScalar("theme", null);
        check(gs.getString("theme") == null && gs.isEmpty(), "setScalar(key, null) clears slot cleanly");

        /* Verify mirror FLAG_OMIT_EMPTY_RAW-only quirk (whitespace raw still emits sanitized "") */
        ConfigBundleLogic.ConfigBundle wsMirror = new ConfigBundleLogic.ConfigBundle();
        wsMirror.kind = ConfigBundleLogic.KIND_BACKUP;
        wsMirror.globalSettings.setScalar("mirror", "   ");
        wsMirror.globalSettings.setScalar("githubCustomMirror", "   ");
        String wsMirrorJson = ConfigBundleLogic.serialize(wsMirror);
        check(wsMirrorJson.contains("\"mirror\": \"\"") && !wsMirrorJson.contains("githubCustomMirror"),
            "mirror keeps FLAG_OMIT_EMPTY_RAW-only behavior while githubCustomMirror omits empty norm");

        /* 5. Cross-check every prefKey against actual KEY_* = "<prefKey>" declarations in PrefsStore.java */
        File prefsFile = new File("app/java/today/honkai/oronix/core/PrefsStore.java");
        check(prefsFile.isFile(), "PrefsStore.java exists at repo-relative path for prefKey cross-check");
        String prefsSrc = new String(Files.readAllBytes(prefsFile.toPath()), StandardCharsets.UTF_8);
        Set<String> declaredPrefsKeys = new HashSet<>();
        Matcher m = Pattern.compile("\\bKEY_[A-Z0-9_]+\\s*=\\s*\"([^\"]+)\"\\s*;").matcher(prefsSrc);
        while (m.find()) {
            declaredPrefsKeys.add(m.group(1));
        }
        check(declaredPrefsKeys.size() >= fields.length,
            "extracted KEY_* declarations from PrefsStore.java (" + declaredPrefsKeys.size() + ")");
        for (ConfigBundleLogic.ScalarField f : fields) {
            check(declaredPrefsKeys.contains(f.prefKey),
                "PrefsStore.java declares KEY_* = \"" + f.prefKey + "\" for scalar " + f.jsonKey);
        }
        String[] removedCastPrefKeys = {
            "aquicast_codec",
            "aquicast_res_cap",
            "aquicast_allow_proxy",
            "aquicast_allow_lan_http",
            "aquicast_allow_lan_launcher"
        };
        for (String rpk : removedCastPrefKeys) {
            check(!declaredPrefsKeys.contains(rpk), "PrefsStore.java no longer declares KEY_* for " + rpk);
            check(!seenPrefKeys.contains(rpk), "ConfigBundleLogic excludes retired cast prefKey: " + rpk);
        }
    }
}
