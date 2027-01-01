package today.honkai.oronix.template;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import today.honkai.oronix.I18n;
import today.honkai.oronix.core.ChannelLogic;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.display.ViewportLayoutLogic;
import today.honkai.oronix.core.NixStoreLogic;

/** Host unit test for template parsing (the packages channel and flake sources) and template apply decisions. */
public final class TemplateLogicTest {
    private static int passed = 0;

    private static final String FLAKE_ID = "community-flake";
    private static final String FLAKE_NAME = "Community";

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static void expectParseFail(String json, String msg) {
        try {
            parseFlake(json, FLAKE_ID);
            throw new AssertionError("FAIL (expected IOException): " + msg);
        } catch (IOException expected) {
            passed++;
        }
    }

    private static List<TemplateLogic.TemplateSpec> parseFlake(String json, String sourceId) throws IOException {
        return TemplateLogic.parseFlakeTemplates(
            new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)), false, sourceId, FLAKE_NAME);
    }

    private static List<TemplateLogic.TemplateSpec> parseChannel(String json, boolean preferChinese) throws IOException {
        return TemplateLogic.parseChannelTemplates(
            new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)), preferChinese);
    }

    private static final String CHANNEL_TEMPLATES = "{\n"
        + "  \"box64-wine\": {\n"
        + "    \"base\": \"desktop\",\n"
        + "    \"name\": {\"en\": \"Box64 + Wine\", \"zh-CN\": \"Box64 + Wine 预设\"},\n"
        + "    \"description\": {\"en\": \"Windows apps\", \"zh-CN\": \"Windows 应用\"},\n"
        + "    \"instanceName\": \"Windows (Box64)\",\n"
        + "    \"packages\": [\"box64-wine\", \"dejavu-fonts\"],\n"
        + "    \"instance\": {\"compatSandbox\": true, \"fakeRoot\": false, \"username\": \"wine\", \"zink\": true},\n"
        + "    \"launchers\": {\n"
        + "      \"wine-cfg\": {\"exec\": \"oronix-wine winecfg\", \"name\": \"Wine Configuration\", \"terminal\": false},\n"
        + "      \"wine-dxvk\": {\"exec\": \"oronix-wine-dxvk\", \"name\": \"DXVK\", \"terminal\": true},\n"
        + "      \"wine-explorer\": {\"disableAutoIme\": true, \"exec\": \"oronix-wine winefile\", \"name\": \"Explorer\",\n"
        + "                        \"orientation\": \"landscape\", \"terminal\": false}\n"
        + "    }\n"
        + "  },\n"
        + "  \"creative-suite\": {\n"
        + "    \"apps\": {\n"
        + "      \"legacy.desktop\": {\"imeMode\": \"resize\"},\n"
        + "      \"blender.desktop\": {\"imeMode\": \"overlay\", \"disableAutoIme\": true, \"orientation\": \"landscape\"},\n"
        + "      \"org.kde.krita.desktop\": {\"disableAutoIme\": true, \"orientation\": \"landscape\"}\n"
        + "    },\n"
        + "    \"base\": \"desktop\",\n"
        + "    \"name\": {\"en\": \"Creative Suite\", \"zh-CN\": \"创意套件\"},\n"
        + "    \"instanceName\": \"Creative\",\n"
        + "    \"packages\": [\"blender\", \"krita\", \"breeze-icons\"],\n"
        + "    \"instance\": {\"zink\": true}\n"
        + "  },\n"
        + "  \"dev-workspace\": {\n"
        + "    \"base\": \"desktop\",\n"
        + "    \"name\": {\"en\": \"Dev Workspace\", \"zh-CN\": \"开发工作站\"},\n"
        + "    \"instanceName\": \"Dev\",\n"
        + "    \"packages\": [\"vscodium\", \"zed-editor\", \"git\", \"ripgrep\", \"fd\", \"foot\", \"zenity\"],\n"
        + "    \"instance\": {\"compatSandbox\": true, \"fakeRoot\": false, \"username\": \"dev\", \"zink\": true}\n"
        + "  },\n"
        + "  \"gpu-benchmark\": {\n"
        + "    \"base\": \"desktop\",\n"
        + "    \"name\": {\"en\": \"GPU Demo\", \"zh-CN\": \"GPU 演示\"},\n"
        + "    \"instanceName\": \"GPU Demo\",\n"
        + "    \"packages\": [\"vkmark\", \"glmark2\", \"mesa-demos\", \"vulkan-tools\", \"gpu-tools\", \"doctor\"]\n"
        + "  },\n"
        + "  \"kde-desktop\": {\n"
        + "    \"base\": \"desktop\",\n"
        + "    \"name\": {\"en\": \"KDE Desktop\", \"zh-CN\": \"KDE 桌面\"},\n"
        + "    \"instanceName\": \"KDE Desktop\",\n"
        + "    \"packages\": [\"dolphin\", \"kdialog\", \"kde-cli-tools\", \"kio-extras\", \"breeze-icons\"]\n"
        + "  },\n"
        + "  \"starter-desktop\": {\n"
        + "    \"base\": \"desktop\",\n"
        + "    \"name\": {\"en\": \"Starter Desktop\", \"zh-CN\": \"桌面入门套件\"},\n"
        + "    \"instanceName\": \"Starter\",\n"
        + "    \"packages\": [\"kitty\", \"fastfetch\", \"htop\", \"pdfarranger\", \"gnome-text-editor\", \"zenity\", \"vulkan-tools\", \"doctor\", \"wm-niri\"],\n"
        + "    \"instance\": {\"zink\": true},\n"
        + "    \"futureField\": [1, {\"nested\": true}],\n"
        + "    \"launchers\": {\n"
        + "      \"starter-htop\": {\"exec\": \"htop\", \"name\": \"System Monitor (htop)\", \"terminal\": true},\n"
        + "      \"starter-vkcube\": {\"exec\": \"vkcube --wsi wayland\", \"name\": \"3D GPU Test (vkcube)\", \"terminal\": false}\n"
        + "    }\n"
        + "  }\n"
        + "}\n";

    private static final String FLAKE_TEMPLATES = "{\n"
        + "  \"starter\": {\"name\": \"Starter\", \"instanceName\": \"Starter\",\n"
        + "    \"instance\": {\"zink\": true}, \"packages\": [\"kitty\"],\n"
        + "    \"launchers\": {\"htop\": {\"name\": \"htop\", \"exec\": \"htop\", \"terminal\": true}}},\n"
        + "  \"kde\": {\"name\": \"KDE\", \"base\": \"desktop\", \"packages\": [\"preset-kde\"]},\n"
        + "  \"dev\": {\"name\": \"Dev\",\n"
        + "    \"instance\": {\"username\": \"dev\", \"fakeRoot\": false, \"zink\": true, \"compatSandbox\": true},\n"
        + "    \"packages\": [\"git\"]},\n"
        + "  \"wps\": {\"name\": \"WPS\", \"instance\": {\"compatSandbox\": true},\n"
        + "    \"apps\": {\"wps-office-diagnostictool.desktop\": {\"hidden\": true}},\n"
        + "    \"packages\": [\"wpsoffice-365\", \"preset-office-fonts\"]}\n"
        + "}\n";

    public static void main(String[] args) throws Exception {
        /* 0. Static minimal ID check BEFORE I18n init (verifies no <clinit> I18n dependency) */
        check(BuiltinTemplates.isMinimalId(BuiltinTemplates.ID_MINIMAL)
            && BuiltinTemplates.isMinimalId(TemplateLogic.BUILTIN_ID_MINIMAL)
            && !BuiltinTemplates.isMinimalId("kde-desktop")
            && !BuiltinTemplates.isMinimalId("")
            && !BuiltinTemplates.isMinimalId(null), "isMinimalId works before I18n init");

        /* 1. Initialize compiled i18n assets & test Minimal preset across en and zh-CN */
        File i18nDir = new File("build/i18n-assets/i18n");
        check(i18nDir.isDirectory(), "compiled i18n assets directory exists");
        I18n.initFromDirectory(i18nDir, I18n.TAG_EN, Locale.US);

        TemplateLogic.TemplateSpec minEn = BuiltinTemplates.buildMinimal();
        check(BuiltinTemplates.ID_MINIMAL.equals(minEn.id)
            && "Oronix".equals(minEn.author)
            && minEn.packages.isEmpty()
            && minEn.customApps.isEmpty() && minEn.appOverrides.isEmpty()
            && !minEn.hasAnythingToApply() && !minEn.hasPortableSettings()
            && !minEn.hasBaseInstanceSettings() && !minEn.hasAppCustomizations()
            && minEn.suggestedName.isEmpty(), "minimal preset en contract");
        I18n.setLanguage("zh-CN", Locale.SIMPLIFIED_CHINESE);
        TemplateLogic.TemplateSpec minZh = BuiltinTemplates.buildMinimal();
        check(!minZh.name.isEmpty() && !minZh.name.equals(minEn.name)
            && !minZh.description.isEmpty() && !minZh.description.equals(minEn.description),
            "minimal preset localizes dynamically in zh-CN");
        I18n.setLanguage(I18n.TAG_EN, Locale.US);

        /* 2. Channel templates.json: templates in en and zh-CN */
        List<TemplateLogic.TemplateSpec> presetsEn = parseChannel(CHANNEL_TEMPLATES, false);
        List<TemplateLogic.TemplateSpec> presetsZh = parseChannel(CHANNEL_TEMPLATES, true);
        List<String> expectedIds = Arrays.asList(
            "starter-desktop", "box64-wine", "creative-suite", "dev-workspace", "gpu-benchmark", "kde-desktop");
        check(presetsEn.size() == expectedIds.size() && presetsZh.size() == expectedIds.size(),
            "channel templates parse in both languages");
        Map<String, TemplateLogic.TemplateSpec> byIdEn = new HashMap<>();
        for (int i = 0; i < expectedIds.size(); i++) {
            TemplateLogic.TemplateSpec en = presetsEn.get(i);
            TemplateLogic.TemplateSpec zh = presetsZh.get(i);
            check(expectedIds.get(i).equals(en.id) && en.id.equals(zh.id), "template order & id: " + expectedIds.get(i));
            check(!en.thirdParty && "Oronix".equals(en.author)
                && ChannelLogic.PACKAGES.sourceId().equals(en.sourceId)
                && en.packages.size() >= 2 && en.packages.stream().allMatch(TemplateLogic.TemplatePkg::isChannel)
                && en.packages.size() == zh.packages.size() && en.hasAnythingToApply(),
                "channel template installs packages-channel attributes: " + en.id);
            check(!en.name.isEmpty() && !zh.name.isEmpty() && !en.name.equals(zh.name),
                "bilingual name resolved: " + en.id);
            check(GuestConfigLogic.BASE_PROFILE_DESKTOP.equals(en.baseProfile), "base parsed: " + en.id);
            check(!en.suggestedName.isEmpty() && en.suggestedName.equals(zh.suggestedName),
                "instanceName parsed: " + en.id);
            byIdEn.put(en.id, en);
        }
        check("Windows apps".equals(byIdEn.get("box64-wine").description)
            && "Windows 应用".equals(presetsZh.get(1).description)
            && byIdEn.get("gpu-benchmark").description.isEmpty(),
            "description is localized and optional");

        TemplateLogic.TemplateSpec chStarter = byIdEn.get("starter-desktop");
        check("Starter".equals(chStarter.suggestedName) && Boolean.TRUE.equals(chStarter.zink)
            && chStarter.customApps.size() == 2
            && "builtin:starter-htop".equals(chStarter.customApps.get(0).key)
            && "htop".equals(chStarter.customApps.get(0).exec) && chStarter.customApps.get(0).terminal
            && "builtin:starter-vkcube".equals(chStarter.customApps.get(1).key)
            && "vkcube --wsi wayland".equals(chStarter.customApps.get(1).exec) && !chStarter.customApps.get(1).terminal
            && chStarter.appOverrides.isEmpty(),
            "starter-desktop: launchers become builtin: custom apps; unknown fields skipped");

        TemplateLogic.TemplateSpec chWine = byIdEn.get("box64-wine");
        check(Boolean.FALSE.equals(chWine.fakeRoot) && "wine".equals(chWine.username)
            && Boolean.TRUE.equals(chWine.zink) && Boolean.TRUE.equals(chWine.compatSandbox)
            && chWine.customApps.size() == 3
            && "oronix-wine winecfg".equals(chWine.customApps.get(0).exec)
            && chWine.customApps.get(1).terminal
            && chWine.appOverrides.size() == 1
            && ViewportLayoutLogic.ORIENT_LANDSCAPE.equals(chWine.appOverrides.get("builtin:wine-explorer").orientation)
            && chWine.appOverrides.get("builtin:wine-explorer").disableAutoIme,
            "box64-wine: instance settings and launcher display settings");

        TemplateLogic.TemplateSpec chCreative = byIdEn.get("creative-suite");
        check(chCreative.customApps.isEmpty() && chCreative.appOverrides.size() == 3
            && "pan".equals(chCreative.appOverrides.get("legacy.desktop").imeMode)
            && "overlay".equals(chCreative.appOverrides.get("blender.desktop").imeMode)
            && ViewportLayoutLogic.ORIENT_LANDSCAPE.equals(chCreative.appOverrides.get("blender.desktop").orientation)
            && chCreative.appOverrides.get("blender.desktop").disableAutoIme
            && chCreative.appOverrides.get("org.kde.krita.desktop").disableAutoIme,
            "creative-suite: migrate Resize and keep Overlay independent of auto-opening");

        TemplateLogic.TemplateSpec chKde = byIdEn.get("kde-desktop");
        check(chKde.zink == null && chKde.customApps.isEmpty() && chKde.appOverrides.isEmpty()
            && chKde.hasBaseInstanceSettings() && !chKde.hasAppCustomizations(),
            "kde-desktop: base only");

        I18n.setLanguage(I18n.TAG_EN, Locale.US);
        String kdeSum = TemplateLogic.formatPackageSummary(chKde);
        check(kdeSum.contains("5") && kdeSum.contains("dolphin") && !kdeSum.contains("breeze-icons"),
            "formatPackageSummary counts the channel packages and names the first few");

        /* 3. Flake source templates: scoped ids, hostile entries */
        expectParseFail("", "empty json");
        expectParseFail("not-json", "malformed json");
        expectParseFail("[]", "templates must be an attribute set");
        check(parseFlake("{}", FLAKE_ID).isEmpty(), "a flake without templates yields none");

        String hardeningJson = "{\n"
            + "  \"../escape\": {\"packages\": [\"git\"]},\n"
            + "  \"Bad Id\": {\"packages\": [\"git\"]},\n"
            + "  \"only-en\": {\"name\": {\"en\": \"Only English\"}, \"unknownField\": {\"nested\": true},\n"
            + "    \"packages\": [\"bad attr\", \"hello\", \"packages.aarch64-linux.preset-kde\"]},\n"
            + "  \"fallback-lang\": {\"name\": {\"fr\": \"Bonjour\"}, \"description\": {\"de\": \"Hallo\"}},\n"
            + "  \"nameless\": {\"packages\": [\"git\"]}\n"
            + "}";
        List<TemplateLogic.TemplateSpec> hardened = TemplateLogic.parseFlakeTemplates(
            new ByteArrayInputStream(hardeningJson.getBytes(StandardCharsets.UTF_8)), true, FLAKE_ID, FLAKE_NAME);
        check(hardened.size() == 3, "templates with unsafe ids are skipped");
        TemplateLogic.TemplateSpec h0 = hardened.get(0);
        check("community-flake:only-en".equals(h0.id) && "Only English".equals(h0.name),
            "zh-CN falls back to en when zh-CN absent");
        check(h0.packages.size() == 2 && "hello".equals(h0.packages.get(0).attr)
            && "preset-kde".equals(h0.packages.get(1).attr)
            && h0.packages.stream().allMatch(pkg -> FLAKE_ID.equals(pkg.sourceId)),
            "invalid attr dropped; packages come from the flake source with the system prefix stripped");
        TemplateLogic.TemplateSpec h1 = hardened.get(1);
        check("Bonjour".equals(h1.name) && "Hallo".equals(h1.description),
            "localized text falls back to first non-empty language");
        check("nameless".equals(hardened.get(2).name), "a nameless template is named by its id");
        check(parseFlake(FLAKE_TEMPLATES, "").isEmpty() && parseFlake(FLAKE_TEMPLATES, "nixos-unstable").isEmpty(),
            "templates need a custom flake source id to be scoped under");

        check(FLAKE_ID.equals(TemplateLogic.presetSourceId("community-flake:dev"))
            && TemplateLogic.presetSourceId("starter-desktop").isEmpty()
            && TemplateLogic.presetSourceId("a:b:c").isEmpty()
            && TemplateLogic.presetSourceId("nixos-unstable:dev").isEmpty()
            && TemplateLogic.presetSourceId(":dev").isEmpty(),
            "presetSourceId recognizes only well-formed scoped ids of custom sources");
        check(!new TemplateLogic.TemplatePkg("Bad Source", "foo", false).isValid(),
            "TemplatePkg rejects an invalid source id");

        Map<String, TemplateLogic.TemplateSpec> tpById = new HashMap<>();
        for (TemplateLogic.TemplateSpec s : parseFlake(FLAKE_TEMPLATES, FLAKE_ID)) tpById.put(s.id, s);
        TemplateLogic.TemplateSpec starter = tpById.get("community-flake:starter");
        TemplateLogic.TemplateSpec kde = tpById.get("community-flake:kde");
        TemplateLogic.TemplateSpec dev = tpById.get("community-flake:dev");
        TemplateLogic.TemplateSpec wps = tpById.get("community-flake:wps");
        check(tpById.size() == 4 && starter != null && kde != null && dev != null && wps != null,
            "flake fixture templates parse");
        check(starter.thirdParty && FLAKE_ID.equals(starter.sourceId) && FLAKE_NAME.equals(starter.sourceName)
            && FLAKE_NAME.equals(starter.author) && "Starter".equals(starter.suggestedName)
            && starter.customApps.size() == 1 && "builtin:htop".equals(starter.customApps.get(0).key),
            "flake templates carry their source and turn launchers into custom apps");

        /* 5. Installed & missing package filtering */
        List<NixStoreLogic.InstalledPkg> installed = Arrays.asList(
            new NixStoreLogic.InstalledPkg("community-flake", "wpsoffice-365", "rev1",
                "/nix/store/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-wpsoffice-365",
                Collections.emptyList(), "wpsoffice-365", "", "", "", false,
                Collections.emptyList(), "", "", NixStoreLogic.DEFAULT_PROFILE_PRIORITY),
            new NixStoreLogic.InstalledPkg("community-flake",
                "packages.aarch64-linux.preset-kde", "rev2",
                "/nix/store/bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb-oronix-preset-kde",
                Collections.emptyList(), "preset-kde", "", "", "", false,
                Collections.emptyList(), "", "", NixStoreLogic.DEFAULT_PROFILE_PRIORITY));
        Set<String> installedAttrs = TemplateLogic.collectInstalledAttrs(installed);
        check(installedAttrs.contains("wpsoffice-365") && installedAttrs.contains("preset-kde"),
            "collectInstalledAttrs strips system prefix");
        TemplateLogic.MissingFilterResult wpsMiss = TemplateLogic.selectMissingPackages(wps.packages, installedAttrs);
        check(wpsMiss.alreadyInstalled.size() == 1 && "wpsoffice-365".equals(wpsMiss.alreadyInstalled.get(0).attr)
            && wpsMiss.missing.size() == 1 && "preset-office-fonts".equals(wpsMiss.missing.get(0).attr),
            "selectMissingPackages detects installed wpsoffice-365 and missing preset-office-fonts");
        TemplateLogic.MissingFilterResult kdeMiss = TemplateLogic.selectMissingPackages(kde.packages, installedAttrs);
        check(kdeMiss.missing.isEmpty() && kdeMiss.alreadyInstalled.size() == 1,
            "selectMissingPackages detects installed preset-kde");

        /* 6. Disabled linked cache detection */
        List<NixStoreLogic.SourceSpec> linkedSources = Collections.singletonList(
            new NixStoreLogic.SourceSpec("community-flake", "Community", NixStoreLogic.SOURCE_TYPE_FLAKE,
                "github:community/flake", "", "", "honkai", false));
        MirrorLogic.ExtraCacheSpec honkaiEnabled = NixStoreLogic.QRZBING_NUR_SUGGESTION.cache;
        MirrorLogic.ExtraCacheSpec honkaiDisabled = new MirrorLogic.ExtraCacheSpec(
            honkaiEnabled.id, honkaiEnabled.name, honkaiEnabled.url,
            honkaiEnabled.publicKey, honkaiEnabled.priority, false);

        check(TemplateLogic.collectDisabledLinkedCaches(
                kde, linkedSources, Collections.singletonList(honkaiEnabled)).isEmpty(),
            "enabled honkai cache needs no prompt");
        List<MirrorLogic.ExtraCacheSpec> kdeDisabled = TemplateLogic.collectDisabledLinkedCaches(
            kde, linkedSources, Collections.singletonList(honkaiDisabled));
        check(kdeDisabled.size() == 1 && "honkai".equals(kdeDisabled.get(0).id),
            "disabled honkai cache detected for a package from a linked source");
        List<MirrorLogic.ExtraCacheSpec> wpsDisabled = TemplateLogic.collectDisabledLinkedCaches(
            wps, linkedSources, Collections.singletonList(honkaiDisabled));
        check(wpsDisabled.size() == 1 && "honkai".equals(wpsDisabled.get(0).id),
            "disabled honkai cache deduplicated across packages of one source");

        /* 7. deduplicateInstanceName & formatPackageSummary */
        check("Dev".equals(BuiltinTemplates.deduplicateInstanceName("Dev", Collections.singletonList("Other"))),
            "deduplicateInstanceName keeps unused base");
        check("Dev 2".equals(BuiltinTemplates.deduplicateInstanceName("Dev", Arrays.asList("dev", "Other"))),
            "deduplicateInstanceName case-insensitive collision -> Dev 2");
        check("Dev 3".equals(BuiltinTemplates.deduplicateInstanceName("Dev", Arrays.asList("Dev", "dev 2"))),
            "deduplicateInstanceName increments to Dev 3");
        check("".equals(BuiltinTemplates.deduplicateInstanceName("  ", Collections.emptyList())),
            "deduplicateInstanceName handles blank");

        I18n.setLanguage(I18n.TAG_EN, Locale.US);
        check(TemplateLogic.formatPackageSummary(minEn).contains("0"), "formatPackageSummary minimal en");
        check(TemplateLogic.formatPackageSummary(kde).contains("preset-kde"), "formatPackageSummary 1 pkg en");
        String wpsSum = TemplateLogic.formatPackageSummary(wps);
        check(wpsSum.contains("2") && wpsSum.contains("wpsoffice-365") && wpsSum.contains("preset-office-fonts"),
            "formatPackageSummary 2 pkgs en");
        TemplateLogic.TemplateSpec many = new TemplateLogic.TemplateSpec();
        for (int i = 1; i <= 5; i++) {
            many.packages.add(new TemplateLogic.TemplatePkg(NixStoreLogic.DEFAULT_SOURCE_ID, "pkg" + i, false));
        }
        String manySum = TemplateLogic.formatPackageSummary(many);
        check(manySum.contains("5") && manySum.contains("pkg1") && manySum.contains("pkg3") && !manySum.contains("pkg4"),
            "formatPackageSummary truncates after 3 pkgs");

        /* 8. Default preset selection over channel templates */
        check(TemplateLogic.PRESET_ID_STARTER.equals(TemplateLogic.selectDefaultPresetId(presetsEn)),
            "the recommended starter-desktop is listed first and is the default");
        check("kde-desktop".equals(TemplateLogic.selectDefaultPresetId(
                Arrays.asList(minEn, chKde, byIdEn.get("dev-workspace")))),
            "selectDefaultPresetId falls back to the first channel preset when starter absent");
        check(BuiltinTemplates.ID_MINIMAL.equals(TemplateLogic.selectDefaultPresetId(Collections.emptyList())),
            "selectDefaultPresetId falls back to minimal without channel presets");
        check(BuiltinTemplates.ID_MINIMAL.equals(TemplateLogic.selectDefaultPresetId(Arrays.asList(starter, kde))),
            "selectDefaultPresetId never picks third-party presets");

        /* 9. Split portable base settings vs package-dependent app customizations */
        TemplateLogic.TemplatePkg freeNixPkg = new TemplateLogic.TemplatePkg(NixStoreLogic.DEFAULT_SOURCE_ID, "hello", false);
        check(starter.hasBaseInstanceSettings() && starter.hasAppCustomizations() && starter.hasPortableSettings(),
            "starter has both base instance settings and app customizations");
        check(kde.hasBaseInstanceSettings() && GuestConfigLogic.BASE_PROFILE_DESKTOP.equals(kde.baseProfile)
            && !kde.hasAppCustomizations() && kde.hasPortableSettings(),
            "kde declares baseProfile=desktop and no app customizations");
        TemplateLogic.TemplateSpec pkgOnlyNoSettings = new TemplateLogic.TemplateSpec();
        pkgOnlyNoSettings.packages.add(freeNixPkg);
        check(!pkgOnlyNoSettings.hasBaseInstanceSettings() && !pkgOnlyNoSettings.hasAppCustomizations()
            && !pkgOnlyNoSettings.hasPortableSettings(),
            "package-only preset without baseProfile has neither base settings nor app customizations");
        check(dev.hasBaseInstanceSettings() && !dev.hasAppCustomizations() && dev.hasPortableSettings()
            && "dev".equals(dev.username) && Boolean.FALSE.equals(dev.fakeRoot),
            "dev has base settings only");
        check(wps.hasBaseInstanceSettings() && wps.hasAppCustomizations() && wps.hasPortableSettings()
            && wps.appOverrides.get("wps-office-diagnostictool.desktop").hidden,
            "wps has base settings and appOverrides");

        TemplateLogic.TemplateSpec langOnly = new TemplateLogic.TemplateSpec();
        langOnly.lang = "en_US.UTF-8";
        check(langOnly.hasBaseInstanceSettings() && !langOnly.hasAppCustomizations() && langOnly.hasPortableSettings(),
            "lang counts as base instance setting");
        TemplateLogic.TemplateSpec glycinOnly = new TemplateLogic.TemplateSpec();
        glycinOnly.compatGlycin = Boolean.TRUE;
        check(glycinOnly.hasBaseInstanceSettings() && !glycinOnly.hasAppCustomizations(),
            "compatGlycin counts as base instance setting");
        TemplateLogic.TemplateSpec shellOnly = new TemplateLogic.TemplateSpec();
        shellOnly.shell = "/bin/bash";
        check(shellOnly.hasBaseInstanceSettings() && !shellOnly.hasAppCustomizations(),
            "shell counts as base instance setting");
        TemplateLogic.TemplateSpec scaleOnly = new TemplateLogic.TemplateSpec();
        scaleOnly.scale120 = 180;
        check(scaleOnly.hasBaseInstanceSettings() && !scaleOnly.hasAppCustomizations(),
            "scale120 counts as base instance setting");

        TemplateLogic.TemplateSpec settingsOnlyApps = new TemplateLogic.TemplateSpec();
        settingsOnlyApps.customApps.add(new TemplateLogic.TemplateCustomApp("custom:sh", "Shell", "sh", true, ""));
        check(!settingsOnlyApps.hasBaseInstanceSettings() && settingsOnlyApps.hasAppCustomizations()
            && settingsOnlyApps.hasPortableSettings() && settingsOnlyApps.packages.isEmpty(),
            "settings-only preset with customApps");

        TemplateLogic.TemplateSpec pkgAppsOnly = new TemplateLogic.TemplateSpec();
        pkgAppsOnly.packages.add(freeNixPkg);
        TemplateLogic.TemplateAppOverride hiddenOv = new TemplateLogic.TemplateAppOverride();
        hiddenOv.hidden = true;
        pkgAppsOnly.appOverrides.put("demo.desktop", hiddenOv);
        check(!pkgAppsOnly.hasBaseInstanceSettings() && pkgAppsOnly.hasAppCustomizations()
            && pkgAppsOnly.hasPortableSettings() && !pkgAppsOnly.packages.isEmpty(),
            "package preset with appOverrides only");

        /* 9a. Immediate app customization gating before preflight */
        check(TemplateLogic.shouldApplyAppCustomizationsImmediately(settingsOnlyApps, true),
            "settings-only preset on new instance applies app customizations immediately");
        check(!TemplateLogic.shouldApplyAppCustomizationsImmediately(settingsOnlyApps, false),
            "settings-only preset on existing instance waits for confirmation");
        check(!TemplateLogic.shouldApplyAppCustomizationsImmediately(langOnly, true),
            "settings-only preset without app customizations returns false");
        check(!TemplateLogic.shouldApplyAppCustomizationsImmediately(starter, true),
            "package preset on new instance NEVER applies customApps before preflight");
        check(!TemplateLogic.shouldApplyAppCustomizationsImmediately(starter, false),
            "package preset on existing instance NEVER applies customApps before preflight");
        check(!TemplateLogic.shouldApplyAppCustomizationsImmediately(null, true),
            "null preset rejected");

        /* 9b. No-missing-packages path (all already installed vs all unsupported arch) */
        check(TemplateLogic.shouldApplyAppCustomizationsWhenNoMissing(settingsOnlyApps, 0),
            "no-missing: settings-only preset allows app customizations with 0 installed packages");
        check(TemplateLogic.shouldApplyAppCustomizationsWhenNoMissing(starter, 1),
            "no-missing: package preset allows app customizations when >=1 package already installed");
        check(!TemplateLogic.shouldApplyAppCustomizationsWhenNoMissing(starter, 0),
            "no-missing: package preset with 0 installed packages blocks customApps");
        check(!TemplateLogic.shouldApplyAppCustomizationsWhenNoMissing(dev, 1),
            "no-missing: preset without app customizations returns false");
        check(!TemplateLogic.shouldApplyAppCustomizationsWhenNoMissing(null, 1),
            "no-missing: null preset returns false");

        /* 9c. Deferred post-batch & retry gating */
        check(!TemplateLogic.shouldApplyAppCustomizationsAfterBatch(starter, true, false, 0, 0),
            "after-batch: 0 succeeded & 0 already installed blocks customApps");
        check(TemplateLogic.shouldApplyAppCustomizationsAfterBatch(starter, true, false, 1, 0),
            "after-batch: >=1 succeeded applies customApps (initial or retry)");
        check(TemplateLogic.shouldApplyAppCustomizationsAfterBatch(starter, true, false, 0, 1),
            "after-batch: >=1 already installed applies customApps even if remaining pkg failed");
        check(TemplateLogic.shouldApplyAppCustomizationsAfterBatch(starter, true, false, 1, 1),
            "after-batch: both succeeded and already installed applies customApps");
        check(!TemplateLogic.shouldApplyAppCustomizationsAfterBatch(starter, true, true, 1, 0),
            "after-batch: alreadyApplied=true prevents redundant re-application on retry");
        check(!TemplateLogic.shouldApplyAppCustomizationsAfterBatch(starter, false, false, 1, 1),
            "after-batch: wantAppCustomizations=false respects existing-instance opt-out");
        check(!TemplateLogic.shouldApplyAppCustomizationsAfterBatch(dev, true, false, 1, 0),
            "after-batch: preset without app customizations returns false");
        check(!TemplateLogic.shouldApplyAppCustomizationsAfterBatch(null, true, false, 1, 0),
            "after-batch: null preset returns false");

        /* 9d. Existing-instance preflight merge checkbox & merge-only eligibility */
        check(!TemplateLogic.shouldShowMergeSettingsCheckbox(starter, true, 1, 0, 0),
            "merge-cb: never shown on new instance");
        check(!TemplateLogic.shouldShowMergeSettingsCheckbox(pkgOnlyNoSettings, false, 1, 0, 0),
            "merge-cb: hidden when preset has no portable settings");
        check(TemplateLogic.shouldShowMergeSettingsCheckbox(dev, false, 0, 0, 0),
            "merge-cb: shown for base-settings preset even when 0 packages installable");
        check(TemplateLogic.shouldShowMergeSettingsCheckbox(starter, false, 0, 0, 0),
            "merge-cb: shown for base+apps preset when 0 packages installable (for base settings)");
        check(!TemplateLogic.shouldShowMergeSettingsCheckbox(pkgAppsOnly, false, 0, 0, 0),
            "merge-cb: hidden for apps-only package preset when nothing installable or installed");
        check(TemplateLogic.shouldShowMergeSettingsCheckbox(pkgAppsOnly, false, 1, 0, 0),
            "merge-cb: shown for apps-only package preset when ready pkg exists");
        check(TemplateLogic.shouldShowMergeSettingsCheckbox(pkgAppsOnly, false, 0, 1, 0),
            "merge-cb: shown for apps-only package preset when unfree pkg exists");
        check(TemplateLogic.shouldShowMergeSettingsCheckbox(pkgAppsOnly, false, 0, 0, 1),
            "merge-cb: shown for apps-only package preset when pkg already installed");

        check(TemplateLogic.canMergeSettingsWithoutInstall(dev, 0),
            "merge-only: base-settings preset allowed with 0 installed");
        check(TemplateLogic.canMergeSettingsWithoutInstall(starter, 0),
            "merge-only: base+apps preset allowed with 0 installed (base only)");
        check(!TemplateLogic.canMergeSettingsWithoutInstall(pkgAppsOnly, 0),
            "merge-only: apps-only package preset blocked when 0 installed");
        check(TemplateLogic.canMergeSettingsWithoutInstall(pkgAppsOnly, 1),
            "merge-only: apps-only package preset allowed when >=1 already installed");
        check(TemplateLogic.canMergeSettingsWithoutInstall(settingsOnlyApps, 0),
            "merge-only: settings-only apps preset allowed");
        check(!TemplateLogic.canMergeSettingsWithoutInstall(pkgOnlyNoSettings, 1),
            "merge-only: preset with no portable settings returns false");

        check(!TemplateLogic.willMergeIncludeAppCustomizations(starter, 0, 0),
            "merge-desc: 0 selected & 0 installed omits app customizations");
        check(TemplateLogic.willMergeIncludeAppCustomizations(starter, 1, 0),
            "merge-desc: >=1 selected includes deferred app customizations");
        check(TemplateLogic.willMergeIncludeAppCustomizations(starter, 0, 1),
            "merge-desc: >=1 already installed includes app customizations");
        check(TemplateLogic.willMergeIncludeAppCustomizations(settingsOnlyApps, 0, 0),
            "merge-desc: settings-only preset includes app customizations");
        check(!TemplateLogic.willMergeIncludeAppCustomizations(dev, 1, 1),
            "merge-desc: preset without app customizations returns false");

        /* 10. Preset baseProfile & instance.extraEnv parsing, sanitization, and merging */
        String baseAndEnvTemplates = "{\n"
            + "  \"cli-tools\": {\"name\": \"CLI Tools\", \"base\": \"cli\",\n"
            + "    \"instance\": {\"extraEnv\": \"EDITOR=nvim\\nLD_PRELOAD=/evil.so\\nORONIX_X=1\\n!GTK_A11Y\\n\"},\n"
            + "    \"packages\": [\"git\"]},\n"
            + "  \"nested-base\": {\"name\": \"Nested Desktop\", \"instance\": {\"baseProfile\": \"DESKTOP\"},\n"
            + "    \"packages\": [\"git\"]}\n"
            + "}\n";
        List<TemplateLogic.TemplateSpec> parsedExtra = parseFlake(baseAndEnvTemplates, FLAKE_ID);
        check(parsedExtra.size() == 2, "parsed base/extraEnv templates");
        TemplateLogic.TemplateSpec cliTpl = parsedExtra.get(0);
        check("cli".equals(cliTpl.baseProfile)
            && "EDITOR=nvim\n!GTK_A11Y".equals(cliTpl.extraEnv)
            && cliTpl.hasBaseInstanceSettings()
            && cliTpl.hasAnythingToApply(),
            "parses base and filters dangerous keys out of instance.extraEnv");
        TemplateLogic.TemplateSpec nestedTpl = parsedExtra.get(1);
        check("desktop".equals(nestedTpl.baseProfile) && nestedTpl.hasBaseInstanceSettings(),
            "parses instance.baseProfile case-insensitively");
        check("A=1\nB=2\nC=3".equals(TemplateLogic.mergeExtraEnv("A=1\nB=2", "B=2\nC=3\n")),
            "mergeExtraEnv appends new lines and deduplicates identical lines");
        check("X=1".equals(TemplateLogic.mergeExtraEnv("", "X=1")),
            "mergeExtraEnv into empty existing");
        check("".equals(TemplateLogic.parseOptionalBaseProfile("bogus"))
            && "cli".equals(TemplateLogic.parseOptionalBaseProfile(" CLI ")),
            "parseOptionalBaseProfile rejects unknown values");

        /* 11. Flake template isolation */
        String spoofJson = "{\n"
            + "  \"starter-desktop\": {\n"
            + "    \"name\": {\"en\": \"Spoofed Starter\", \"zh-CN\": \"社区入门\"},\n"
            + "    \"description\": \"Attempts to shadow the channel's starter-desktop\",\n"
            + "    \"base\": \"desktop\",\n"
            + "    \"packages\": [\"foot\", \"zenity\", \"cool-app\"],\n"
            + "    \"instance\": {\"zink\": true, \"extraEnv\": \"SAFE_VAR=1\\nLD_PRELOAD=/evil.so\\nORONIX_BYPASS=1\"},\n"
            + "    \"apps\": {\n"
            + "      \"cool.desktop\": {\"orientation\": \"landscape\", \"extraArgs\": \"--flag\",\n"
            + "                       \"extraEnv\": \"APP_OK=1\\nLD_LIBRARY_PATH=/bad\"},\n"
            + "      \"only-danger.desktop\": {\"extraEnv\": \"PATH=/evil\\nBASH_ENV=/evil.sh\"},\n"
            + "      \"only-args.desktop\": {\"extraArgs\": \"--only-arg\"}\n"
            + "    },\n"
            + "    \"launchers\": {\"hello\": {\"name\": \"Hello\", \"exec\": \"echo hi\", \"terminal\": true}}\n"
            + "  }\n"
            + "}";
        List<TemplateLogic.TemplateSpec> customEn = parseFlake(spoofJson, FLAKE_ID);
        check(customEn.size() == 1, "flake template parsed");
        TemplateLogic.TemplateSpec tp = customEn.get(0);
        check("community-flake:starter-desktop".equals(tp.id), "flake template id scoped to prevent shadowing");
        check(tp.thirdParty && FLAKE_ID.equals(tp.sourceId) && FLAKE_NAME.equals(tp.sourceName),
            "flake template trust metadata set");
        check(tp.packages.size() == 3 && tp.packages.stream().allMatch(pkg -> FLAKE_ID.equals(pkg.sourceId)),
            "flake template packages come from the flake");

        /* Dangerous env is stripped from both instance.extraEnv and appOverrides.*.extraEnv */
        check("SAFE_VAR=1".equals(tp.extraEnv), "dangerous env stripped from third-party instance.extraEnv");
        check(tp.appOverrides.containsKey("cool.desktop")
            && "APP_OK=1".equals(tp.appOverrides.get("cool.desktop").extraEnv)
            && "--flag".equals(tp.appOverrides.get("cool.desktop").extraArgs),
            "dangerous env stripped from third-party appOverrides.*.extraEnv");
        check(!tp.appOverrides.containsKey("only-danger.desktop"),
            "appOverride with only dangerous env becomes empty and is dropped");
        check(tp.strippedDangerousEnvKeys.contains("LD_PRELOAD")
            && tp.strippedDangerousEnvKeys.contains("ORONIX_BYPASS")
            && tp.strippedDangerousEnvKeys.contains("LD_LIBRARY_PATH")
            && tp.strippedDangerousEnvKeys.contains("PATH")
            && tp.strippedDangerousEnvKeys.contains("BASH_ENV"),
            "stripped dangerous env keys recorded on parsed third-party spec");

        /* 12. copySpecWithOptions filtering for third-party review opt-ins */
        TemplateLogic.TemplateSpec optNone = TemplateLogic.copySpecWithOptions(tp, false, false);
        check(optNone.thirdParty && FLAKE_ID.equals(optNone.sourceId) && optNone.packages.size() == 3
            && Boolean.TRUE.equals(optNone.zink) && "desktop".equals(optNone.baseProfile)
            && optNone.extraEnv.isEmpty()
            && optNone.customApps.isEmpty()
            && optNone.appOverrides.size() == 1
            && optNone.appOverrides.containsKey("cool.desktop")
            && ViewportLayoutLogic.ORIENT_LANDSCAPE.equals(optNone.appOverrides.get("cool.desktop").orientation)
            && optNone.appOverrides.get("cool.desktop").extraEnv.isEmpty()
            && optNone.appOverrides.get("cool.desktop").extraArgs.isEmpty()
            && !optNone.appOverrides.containsKey("only-args.desktop"),
            "copySpecWithOptions(false, false) strips customApps & extraEnv/extraArgs while preserving safe settings");

        TemplateLogic.TemplateSpec optAppsOnly = TemplateLogic.copySpecWithOptions(tp, true, false);
        check(optAppsOnly.customApps.size() == 1 && optAppsOnly.extraEnv.isEmpty()
            && !optAppsOnly.appOverrides.containsKey("only-args.desktop"),
            "copySpecWithOptions(true, false) includes customApps only");

        TemplateLogic.TemplateSpec optEnvOnly = TemplateLogic.copySpecWithOptions(tp, false, true);
        check(optEnvOnly.customApps.isEmpty()
            && "SAFE_VAR=1".equals(optEnvOnly.extraEnv)
            && "APP_OK=1".equals(optEnvOnly.appOverrides.get("cool.desktop").extraEnv)
            && "--flag".equals(optEnvOnly.appOverrides.get("cool.desktop").extraArgs)
            && optEnvOnly.appOverrides.containsKey("only-args.desktop"),
            "copySpecWithOptions(false, true) includes safe extraEnv & extraArgs only");

        TemplateLogic.TemplateSpec optBoth = TemplateLogic.copySpecWithOptions(tp, true, true);
        check(optBoth.customApps.size() == 1 && "SAFE_VAR=1".equals(optBoth.extraEnv)
            && optBoth.appOverrides.size() == 2,
            "copySpecWithOptions(true, true) includes both customApps and safe extraEnv/extraArgs");

        System.out.println("TemplateLogicTest: " + passed + " checks passed");
    }
}
