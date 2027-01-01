package today.honkai.oronix.template;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import today.honkai.oronix.I18n;
import today.honkai.oronix.I18nAndroid;
import today.honkai.oronix.LinuxService;
import today.honkai.oronix.R;
import today.honkai.oronix.S;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.HttpClient;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.core.VerifiedFetch;
import today.honkai.oronix.display.DisplayPrefs;
import today.honkai.oronix.distro.AppCatalog;
import today.honkai.oronix.distro.FlakeAssetSync;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceProvisioner;
import today.honkai.oronix.distro.InstanceStore;
import today.honkai.oronix.gpu.GpuDriverStore;
import today.honkai.oronix.input.InputPrefs;
import today.honkai.oronix.input.KeybindingLogic;
import today.honkai.oronix.platform.RuntimeAbiProbe;
import today.honkai.oronix.portal.PortalBridge;
import today.honkai.oronix.core.NixStoreLogic;
import today.honkai.oronix.distro.NixStoreRepo;
import today.honkai.oronix.core.StorePrefs;
import today.honkai.oronix.ui.AsyncActionRunner;
import today.honkai.oronix.widget.SelectionDialog;
import today.honkai.oronix.widget.UiKit;

/**
 * Android orchestration for portable JSON config bundle export, import (SAF file & HTTPS/GitHub URL),
 * remembered sync pull/push, transparent security preview UI, and safe application onto global settings
 * and Nix instances via {@link TemplateApplyHelper}.
 */
public final class ConfigTransferHelper {
    private ConfigTransferHelper() {}

    /* ======================== SAF INTENTS ======================== */

    public static Intent createExportDocumentIntent(String suggestedFilename) {
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("application/json");
        i.putExtra(Intent.EXTRA_TITLE, suggestedFilename);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
            | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        return i;
    }

    public static Intent createOpenDocumentIntent(boolean forSync) {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
            "application/json", "text/plain", "application/octet-stream"
        });
        if (forSync) {
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        } else {
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        }
        return i;
    }

    /* ======================== EXPORT ======================== */

    public static void exportFullBackup(Activity act, UiKit.Palette p, Uri uri) {
        exportFullBackup(act, p, uri, false, null);
    }

    public static void exportFullBackup(Activity act, UiKit.Palette p, Uri uri,
                                        boolean markSynced, Runnable onDone) {
        if (act == null || uri == null) return;
        Context app = act.getApplicationContext();
        AsyncActionRunner.runWithProgress(act, p, I18n.t(S.setsec_backup_exporting_title),
            I18n.t(S.setsec_backup_exporting_msg), false, I18n.t(S.setsec_backup_export_failed),
            (cancel, progress) -> {
                ConfigBundleLogic.ConfigBundle bundle = buildFullBackupBundle(app);
                String json = ConfigBundleLogic.serialize(bundle);
                writeUtf8ToUri(app, uri, json);
                if (markSynced) ConfigSyncStore.markSyncedNow(app);
                return bundle.instances.size();
            },
            instCount -> {
                if (markSynced) {
                    String lbl = ConfigSyncStore.load(app).displayLabel();
                    Toast.makeText(act, I18n.t(S.setsec_backup_push_ok, lbl), Toast.LENGTH_LONG).show();
                } else {
                    Toast.makeText(act, I18n.t(S.setsec_backup_export_full_ok, instCount), Toast.LENGTH_LONG).show();
                }
                if (onDone != null) onDone.run();
            }, null, null);
    }

    public static void exportInstanceShare(Activity act, UiKit.Palette p, Instance inst, Uri uri) {
        exportInstanceShare(act, p, inst, uri, null);
    }

    public static void exportInstanceShare(Activity act, UiKit.Palette p, Instance inst,
                                           Uri uri, Runnable onDone) {
        if (act == null || inst == null || uri == null) return;
        Context app = act.getApplicationContext();
        String instName = inst.name != null && !inst.name.isEmpty() ? inst.name : inst.id;
        AsyncActionRunner.runWithProgress(act, p, I18n.t(S.setsec_backup_exporting_title),
            I18n.t(S.setsec_backup_exporting_msg), false, I18n.t(S.setsec_backup_export_failed),
            (cancel, progress) -> {
                ConfigBundleLogic.ConfigBundle bundle = buildInstanceShareBundle(app, inst);
                String json = ConfigBundleLogic.serialize(bundle);
                writeUtf8ToUri(app, uri, json);
                return null;
            },
            ignored -> {
                Toast.makeText(act, I18n.t(S.setsec_backup_export_inst_ok, instName), Toast.LENGTH_LONG).show();
                if (onDone != null) onDone.run();
            }, null, null);
    }

    private static ConfigBundleLogic.ConfigBundle buildFullBackupBundle(Context app) {
        ConfigBundleLogic.ConfigBundle b = new ConfigBundleLogic.ConfigBundle();
        b.kind = ConfigBundleLogic.KIND_BACKUP;
        b.exportedAtMs = System.currentTimeMillis();
        b.appVersion = resolveAppVersion(app);

        /* 1. Global scalars (excluding secrets and per-device driver crash-on-load records) */
        exportGlobalScalars(app, b.globalSettings);

        /* 2. Structured network/source lists */
        b.globalSettings.customMirrors.addAll(PrefsStore.getCustomMirrors(app));
        b.globalSettings.extraCaches.addAll(PrefsStore.getExtraCaches(app));
        b.globalSettings.customSources.addAll(StorePrefs.getCustomSources(app));

        /* 3. Instances */
        for (Instance inst : InstanceStore.list(app)) {
            if (inst == null) continue;
            b.instances.add(snapshotInstance(app, inst, true));
        }
        return b;
    }

    private static void exportGlobalScalars(Context app, ConfigBundleLogic.GlobalSettings gs) {
        SharedPreferences sp = PrefsStore.prefs(app);
        for (ConfigBundleLogic.ScalarField f : ConfigBundleLogic.SCALAR_FIELDS) {
            switch (f.exportHook) {
                case ConfigBundleLogic.EXP_PLAIN:
                    gs.setAt(f.index, readPlainExportScalar(sp, f));
                    break;
                case ConfigBundleLogic.EXP_FILE_DIALOG:
                    gs.setAt(f.index, DisplayPrefs.getFileDialogMode(app));
                    break;
                case ConfigBundleLogic.EXP_KEYBINDINGS:
                    gs.setAt(f.index, InputPrefs.getKeybindings(app).encode());
                    break;
                case ConfigBundleLogic.EXP_MIRROR:
                    gs.setAt(f.index, PrefsStore.getMirror(app));
                    break;
                case ConfigBundleLogic.EXP_GH_MIRROR_MODE:
                    gs.setAt(f.index, PrefsStore.getGithubMirrorMode(app));
                    break;
                case ConfigBundleLogic.EXP_BINDS:
                    gs.setAt(f.index, PrefsStore.getBindsRaw(app));
                    break;
                default:
                    break;
            }
        }
    }

    private static Object readPlainExportScalar(SharedPreferences sp, ConfigBundleLogic.ScalarField f) {
        switch (f.type) {
            case ConfigBundleLogic.TYPE_STRING: {
                String def = (String) f.defaultVal;
                String raw = sp.getString(f.prefKey, def);
                if (raw == null) raw = def;
                return (f.flags & ConfigBundleLogic.FLAG_TRIM_EXPORT) != 0
                    ? raw.trim()
                    : ConfigBundleLogic.normalizeString(f.normId, raw, null);
            }
            case ConfigBundleLogic.TYPE_BOOL:
                return sp.getBoolean(f.prefKey, (Boolean) f.defaultVal);
            case ConfigBundleLogic.TYPE_INT:
                return ConfigBundleLogic.normalizeInt(f.normId, sp.getInt(f.prefKey, (Integer) f.defaultVal));
            case ConfigBundleLogic.TYPE_FLOAT:
                return ConfigBundleLogic.normalizeFloat(f.normId, sp.getFloat(f.prefKey, (Float) f.defaultVal));
            default:
                return null;
        }
    }

    private static ConfigBundleLogic.ConfigBundle buildInstanceShareBundle(Context app, Instance inst) {
        ConfigBundleLogic.ConfigBundle b = new ConfigBundleLogic.ConfigBundle();
        b.kind = ConfigBundleLogic.KIND_INSTANCE;
        b.exportedAtMs = System.currentTimeMillis();
        b.appVersion = resolveAppVersion(app);
        b.instance = snapshotInstance(app, inst, false);
        return b;
    }

    private static ConfigBundleLogic.InstanceBundle snapshotInstance(Context app, Instance inst,
                                                                     boolean includeBackupSensitive) {
        ConfigBundleLogic.InstanceBundle ib = new ConfigBundleLogic.InstanceBundle();
        ib.name = inst.name != null ? inst.name : "";
        ib.baseProfile = inst.effectiveBaseProfile();
        ib.fakeRoot = inst.fakeRoot;
        ib.username = inst.username != null ? inst.username : "";
        ib.shell = inst.shell != null ? inst.shell : "";
        ib.lang = inst.lang != null ? inst.lang : "";
        ib.zink = inst.zink;
        ib.guestGpuMode = GuestConfigLogic.normalizeBundleGuestGpuMode(inst.effectiveGuestGpuMode());
        ib.compatGlycin = inst.compatGlycin;
        ib.compatSandbox = inst.compatSandbox;
        ib.scale120 = inst.scale120;
        ib.extraEnv = inst.extraEnv != null ? inst.extraEnv : "";
        ib.mirrorId = inst.mirrorId != null ? inst.mirrorId : "";
        ib.sharedSsh = inst.sharedSsh;

        if (includeBackupSensitive) {
            ib.proxy = inst.proxy != null ? inst.proxy : "";
            ib.binds = inst.binds != null ? inst.binds : "";
            ib.vkIcd = inst.vkIcd != null ? inst.vkIcd : "";
        }

        List<NixStoreLogic.InstalledPkg> installed = NixStoreRepo.listInstalled(app, inst);
        for (NixStoreLogic.InstalledPkg pkg : installed) {
            if (pkg == null || !pkg.isManaged()) continue;
            String attr = !pkg.attr.isEmpty() ? pkg.attr : pkg.manifestAttrPath;
            TemplateLogic.TemplatePkg spec = new TemplateLogic.TemplatePkg(pkg.sourceId, attr, pkg.unfree);
            if (spec.isValid()) ib.packages.add(spec);
        }

        for (Map.Entry<String, Instance.AppOverride> e : inst.appOverrides.entrySet()) {
            Instance.AppOverride src = e.getValue();
            if (e.getKey() == null || src == null || src.isEmpty()) continue;
            TemplateLogic.TemplateAppOverride dst = new TemplateLogic.TemplateAppOverride();
            dst.extraArgs = src.extraArgs != null ? src.extraArgs : "";
            dst.extraEnv = src.extraEnv != null ? src.extraEnv : "";
            dst.compatGlycin = src.compatGlycin;
            dst.compatSandbox = src.compatSandbox;
            dst.scale120 = src.scale120;
            dst.orientation = src.orientation != null ? src.orientation : "";
            dst.imeMode = src.imeMode != null ? src.imeMode : "";
            dst.disableAutoIme = src.disableAutoIme;
            dst.backMode = src.backMode != null ? src.backMode : "";
            dst.windowSize = src.windowSize != null ? src.windowSize : "";
            dst.recipe = src.recipe != null ? src.recipe : "";
            dst.hidden = src.hidden;
            if (!dst.isEmpty()) ib.appOverrides.put(e.getKey(), dst);
        }

        for (Instance.CustomApp ca : inst.customApps) {
            if (ca == null) continue;
            TemplateLogic.TemplateCustomApp spec = new TemplateLogic.TemplateCustomApp(
                ca.key, ca.name, ca.exec, ca.terminal, ca.workDir);
            if (spec.isValid()) ib.customApps.add(spec);
        }
        return ib;
    }

    /* ======================== IMPORT (SAF & URL) & SYNC ======================== */

    public static void importFromUri(Activity act, UiKit.Palette p, Uri uri,
                                     Instance targetInstanceOrNull, Runnable onDone) {
        importFromUri(act, p, uri, targetInstanceOrNull, false, onDone);
    }

    public static void importFromUri(Activity act, UiKit.Palette p, Uri uri,
                                     Instance targetInstanceOrNull, boolean markSynced, Runnable onDone) {
        if (act == null || uri == null) return;
        Context app = act.getApplicationContext();
        boolean preferZh = I18n.isChinese();
        AsyncActionRunner.runWithProgress(act, p, I18n.t(S.setsec_backup_reading_title),
            I18n.t(S.setsec_backup_reading_file), true, I18n.t(S.setsec_backup_import_failed),
            (cancel, progress) -> {
                String json = readUtf8FromUri(app, uri, cancel);
                return ConfigBundleLogic.parseJson(json, preferZh);
            },
            bundle -> showImportPreviewDialog(act, p, bundle, ConfigBundleLogic.inspectRisks(bundle),
                targetInstanceOrNull, markSynced, onDone),
            null, null);
    }

    public static void importFromUrl(Activity act, UiKit.Palette p, String rawUrl,
                                     Instance targetInstanceOrNull, Runnable onDone) {
        importFromUrl(act, p, rawUrl, targetInstanceOrNull, false, onDone);
    }

    public static void importFromUrl(Activity act, UiKit.Palette p, String rawUrl,
                                     Instance targetInstanceOrNull, boolean markSynced, Runnable onDone) {
        if (act == null) return;
        String normUrl = ConfigBundleLogic.normalizeSyncUrl(rawUrl);
        if (normUrl.isEmpty()) {
            Toast.makeText(act, I18n.t(S.setsec_backup_url_err_invalid), Toast.LENGTH_LONG).show();
            return;
        }
        Context app = act.getApplicationContext();
        boolean preferZh = I18n.isChinese();
        AsyncActionRunner.runWithProgress(act, p, I18n.t(S.setsec_backup_reading_title),
            I18n.t(S.setsec_backup_fetching_url), true, I18n.t(S.setsec_backup_import_failed),
            (cancel, progress) -> {
                String json = downloadConfigWithMirrors(app, normUrl, cancel);
                return ConfigBundleLogic.parseJson(json, preferZh);
            },
            bundle -> showImportPreviewDialog(act, p, bundle, ConfigBundleLogic.inspectRisks(bundle),
                targetInstanceOrNull, markSynced, onDone),
            null, null);
    }

    public static void showUrlInputDialog(Activity act, UiKit.Palette p, boolean saveAsSyncTarget,
                                          String initialUrl, Instance targetInstanceOrNull, Runnable onDone) {
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        LinearLayout body = new LinearLayout(act);
        body.setOrientation(LinearLayout.VERTICAL);

        UiKit.InputField field = UiKit.inputField(act, p,
            I18n.t(S.setsec_backup_url_label),
            I18n.t(S.setsec_backup_url_hint),
            initialUrl != null ? initialUrl : "", false);
        field.setMonospace();
        body.addView(field.root, UiKit.lpMatchWrap(act, 0, 0));

        TextView tip = UiKit.text(act, I18n.t(S.setsec_backup_url_tip), 12f, p.textSecondary, UiKit.SANS);
        tip.setLineSpacing(UiKit.dp(act, 2), 1f);
        tip.setPadding(UiKit.dp(act, 2), UiKit.dp(act, 8), UiKit.dp(act, 2), 0);
        body.addView(tip);

        UiKit.StyledDialog sd = UiKit.styledDialog(act, p,
            I18n.t(saveAsSyncTarget ? S.setsec_backup_sync_url_dialog_title : S.setsec_backup_url_dialog_title), body);
        sd.addSecondaryAction(p, I18n.t(S.common_cancel), sd::dismiss);
        sd.addPrimaryAction(p,
            I18n.t(saveAsSyncTarget ? S.setsec_backup_url_save_btn : S.setsec_backup_url_fetch_btn),
            () -> {
                String raw = field.getTrimmed();
                String norm = ConfigBundleLogic.normalizeSyncUrl(raw);
                if (norm.isEmpty()) {
                    field.setError(I18n.t(S.setsec_backup_url_err_invalid));
                    return;
                }
                sd.dismiss();
                if (saveAsSyncTarget) {
                    ConfigSyncStore.saveUrlTarget(act, norm);
                    Toast.makeText(act,
                        I18n.t(S.setsec_backup_sync_saved_toast, ConfigBundleLogic.shortUrlLabel(norm)),
                        Toast.LENGTH_SHORT).show();
                    if (onDone != null) onDone.run();
                } else {
                    importFromUrl(act, p, norm, targetInstanceOrNull, false, onDone);
                }
            });
        sd.show();
    }

    public static void pullFromSyncTarget(Activity act, UiKit.Palette p, Runnable onDone) {
        if (act == null) return;
        ConfigSyncStore.SyncTarget t = ConfigSyncStore.load(act);
        if (!t.isConfigured()) return;
        if (t.isSaf()) {
            Uri uri = Uri.parse(t.uriOrUrl);
            if (!ConfigSyncStore.hasSafPermission(act, uri, false)) {
                Toast.makeText(act, I18n.t(S.setsec_backup_sync_saf_perm_lost), Toast.LENGTH_LONG).show();
                return;
            }
            importFromUri(act, p, uri, null, true, onDone);
        } else if (t.isUrl()) {
            importFromUrl(act, p, t.uriOrUrl, null, true, onDone);
        }
    }

    public static void pushToSyncTarget(Activity act, UiKit.Palette p, Runnable onDone) {
        if (act == null) return;
        ConfigSyncStore.SyncTarget t = ConfigSyncStore.load(act);
        if (!t.isSaf()) return;
        Uri uri = Uri.parse(t.uriOrUrl);
        if (!ConfigSyncStore.hasSafPermission(act, uri, true)) {
            Toast.makeText(act, I18n.t(S.setsec_backup_sync_saf_perm_lost), Toast.LENGTH_LONG).show();
            return;
        }
        exportFullBackup(act, p, uri, true, onDone);
    }

    /* ======================== TRANSPARENT IMPORT PREVIEW DIALOG ======================== */

    private static void showImportPreviewDialog(Activity act, UiKit.Palette p,
                                                ConfigBundleLogic.ConfigBundle bundle,
                                                ConfigBundleLogic.ImportRiskReport report,
                                                Instance targetInstanceOrNull,
                                                boolean markSynced, Runnable onDone) {
        if (act == null || act.isFinishing() || act.isDestroyed()) return;

        Context app = act.getApplicationContext();
        List<Instance> existingInstances = InstanceStore.list(app);
        List<String> existingNames = new ArrayList<>(existingInstances.size());
        for (Instance inst : existingInstances) {
            if (inst != null && inst.name != null) existingNames.add(inst.name);
        }

        ConfigBundleLogic.ImportOptions opts = ConfigBundleLogic.ImportOptions.defaultFor(bundle);
        LinearLayout body = new LinearLayout(act);
        body.setOrientation(LinearLayout.VERTICAL);

        /* 1. Bundle kind badge + summary + scope notice */
        String kindLabel = I18n.t(bundle.isBackup() ? S.setsec_backup_kind_backup : S.setsec_backup_kind_instance);
        String badgeText = !bundle.appVersion.isEmpty()
            ? I18n.t(S.setsec_backup_preview_meta, kindLabel, bundle.appVersion)
            : kindLabel;
        body.addView(UiKit.pill(act, badgeText, p.accentSoft, p.accentText, 0, 24, 11.5f, 999f),
            UiKit.lpWrap(act, 0, 0, 0, 8));

        String summary;
        if (bundle.isBackup()) {
            summary = I18n.t(S.setsec_backup_preview_summary_backup,
                bundle.globalSettings.safeCategoryCount(),
                bundle.instances.size(),
                bundle.totalPackageCount());
        } else {
            ConfigBundleLogic.InstanceBundle ib = bundle.instance;
            String bpLabel = GuestConfigLogic.BASE_PROFILE_CLI.equals(ib.effectiveBaseProfile())
                ? I18n.t(S.inst_base_cli_short) : I18n.t(S.inst_base_desktop_short);
            summary = I18n.t(S.setsec_backup_preview_summary_inst,
                ib.effectiveDisplayName(), bpLabel, ib.packages.size(),
                ib.appOverrides.size(), ib.customApps.size());
        }
        TextView sumTv = UiKit.text(act, summary, 13.5f, p.textPrimary, UiKit.SANS_MED);
        sumTv.setLineSpacing(UiKit.dp(act, 2), 1f);
        body.addView(sumTv);

        TextView scopeTv = UiKit.text(act, I18n.t(S.setsec_backup_preview_scope_note), 12f, p.textSecondary, UiKit.SANS);
        scopeTv.setLineSpacing(UiKit.dp(act, 2), 1f);
        scopeTv.setPadding(0, UiKit.dp(act, 4), 0, 0);
        body.addView(scopeTv);

        /* 2. Hard-blocked warnings (dangerous env keys) */
        if (report.hasBlockedWarnings()) {
            LinearLayout blkBox = new LinearLayout(act);
            blkBox.setOrientation(LinearLayout.VERTICAL);
            blkBox.setBackground(UiKit.roundRect(act, p.dangerSoft, 14f));
            blkBox.setPadding(UiKit.dp(act, 12), UiKit.dp(act, 10), UiKit.dp(act, 12), UiKit.dp(act, 10));
            blkBox.addView(UiKit.text(act, I18n.t(S.setsec_backup_blocked_title), 13f, p.danger, UiKit.SANS_BOLD));
            TextView sub = UiKit.text(act, I18n.t(S.setsec_backup_blocked_sub), 12f, p.textSecondary, UiKit.SANS);
            sub.setPadding(0, UiKit.dp(act, 3), 0, UiKit.dp(act, 5));
            blkBox.addView(sub);
            blkBox.addView(verbatimListView(act, p, report.blockedWarnings, p.danger));
            body.addView(blkBox, UiKit.lpMatchWrap(act, 10, 0));
        }

        if (report.hasNonBuiltinPackages()) {
            LinearLayout nbBox = new LinearLayout(act);
            nbBox.setOrientation(LinearLayout.VERTICAL);
            nbBox.setBackground(UiKit.roundRect(act, p.surfaceMuted, 12f));
            nbBox.setPadding(UiKit.dp(act, 12), UiKit.dp(act, 8), UiKit.dp(act, 12), UiKit.dp(act, 8));
            nbBox.addView(UiKit.text(act, I18n.t(S.setsec_backup_nonbuiltin_pkg_note), 12f, p.textSecondary, UiKit.SANS));
            nbBox.addView(verbatimListView(act, p, report.nonBuiltinPackages, p.textPrimary),
                UiKit.lpMatchWrap(act, 4, 0));
            body.addView(nbBox, UiKit.lpMatchWrap(act, 10, 0));
        }

        /* 3. Category / Instance selection */
        final boolean[] instSelected = new boolean[bundle.instances.size()];
        for (int i = 0; i < instSelected.length; i++) instSelected[i] = true;

        final boolean[] mergeIntoExisting = { false };
        final Instance[] chosenMergeTarget = { targetInstanceOrNull != null
            ? targetInstanceOrNull
            : (!existingInstances.isEmpty() ? existingInstances.get(0) : null) };
        if (bundle.isInstance() && targetInstanceOrNull != null) {
            mergeIntoExisting[0] = true;
        }

        if (bundle.isBackup()) {
            if (bundle.globalSettings.safeCategoryCount() > 0) {
                body.addView(UiKit.sectionHeader(act, p, I18n.t(S.setsec_backup_sec_categories)));
                LinearLayout catCard = UiKit.groupedCard(act, p);
                catCard.setBackground(UiKit.roundRectStroke(act, p.bg, p.stroke, 1f, 14f));
                int rows = 0;
                if (bundle.globalSettings.hasDisplayAndInput()) {
                    rows = addCheckRow(act, p, catCard, rows,
                        I18n.t(S.setsec_backup_cat_display), I18n.t(S.setsec_backup_cat_display_sub),
                        opts.applyDisplayAndInput, v -> opts.applyDisplayAndInput = v);
                }
                if (bundle.globalSettings.hasNetworkAndMirrors()) {
                    rows = addCheckRow(act, p, catCard, rows,
                        I18n.t(S.setsec_backup_cat_network), I18n.t(S.setsec_backup_cat_network_sub),
                        opts.applyNetworkAndMirrors, v -> opts.applyNetworkAndMirrors = v);
                }
                if (bundle.globalSettings.hasGpuAndSystem()) {
                    addCheckRow(act, p, catCard, rows,
                        I18n.t(S.setsec_backup_cat_gpu), I18n.t(S.setsec_backup_cat_gpu_sub),
                        opts.applyGpuAndSystem, v -> opts.applyGpuAndSystem = v);
                }
                body.addView(catCard, UiKit.lpMatchWrap(act, 0, 0));
            }

            if (!bundle.instances.isEmpty()) {
                body.addView(UiKit.sectionHeader(act, p, I18n.t(S.setsec_backup_sec_instances)));
                LinearLayout instCard = UiKit.groupedCard(act, p);
                instCard.setBackground(UiKit.roundRectStroke(act, p.bg, p.stroke, 1f, 14f));
                List<String> plannedNames = new ArrayList<>(existingNames);
                int rows = 0;
                for (int i = 0; i < bundle.instances.size(); i++) {
                    final int idx = i;
                    ConfigBundleLogic.InstanceBundle ib = bundle.instances.get(i);
                    String dedup = BuiltinTemplates.deduplicateInstanceName(ib.effectiveDisplayName(), plannedNames);
                    plannedNames.add(dedup);
                    String bpLabel = GuestConfigLogic.BASE_PROFILE_CLI.equals(ib.effectiveBaseProfile())
                        ? I18n.t(S.inst_base_cli_short) : I18n.t(S.inst_base_desktop_short);
                    String sub = I18n.t(S.setsec_backup_inst_item_sub, bpLabel, ib.packages.size(), dedup);
                    rows = addCheckRow(act, p, instCard, rows, ib.effectiveDisplayName(), sub,
                        instSelected[idx], v -> instSelected[idx] = v);
                }
                body.addView(instCard, UiKit.lpMatchWrap(act, 0, 0));
            }
        } else if (bundle.instance != null) {
            body.addView(UiKit.sectionHeader(act, p, I18n.t(S.setsec_backup_target_sec)));
            String dedupNew = BuiltinTemplates.deduplicateInstanceName(bundle.instance.effectiveDisplayName(), existingNames);
            LinearLayout targetCard = UiKit.groupedCard(act, p);
            targetCard.setBackground(UiKit.roundRectStroke(act, p.bg, p.stroke, 1f, 14f));

            Runnable[] renderTargetChoices = new Runnable[1];
            renderTargetChoices[0] = () -> {
                targetCard.removeAllViews();
                targetCard.addView(buildRadioRow(act, p,
                    I18n.t(S.setsec_backup_target_create_new, dedupNew),
                    I18n.t(S.setsec_backup_target_create_new_sub),
                    !mergeIntoExisting[0], () -> {
                        mergeIntoExisting[0] = false;
                        renderTargetChoices[0].run();
                    }));
                if (chosenMergeTarget[0] != null) {
                    targetCard.addView(UiKit.hairline(act, p, 14));
                    targetCard.addView(buildRadioRow(act, p,
                        I18n.t(S.setsec_backup_target_merge, chosenMergeTarget[0].name),
                        I18n.t(S.setsec_backup_target_merge_sub),
                        mergeIntoExisting[0], () -> {
                            mergeIntoExisting[0] = true;
                            renderTargetChoices[0].run();
                        }));
                    if (existingInstances.size() > 1) {
                        targetCard.addView(UiKit.hairline(act, p, 14));
                        targetCard.addView(UiKit.settingsRow(act, p,
                            I18n.t(S.setsec_backup_target_pick_inst),
                            chosenMergeTarget[0].name + " (" + chosenMergeTarget[0].id + ")",
                            UiKit.chevron(act, p), v -> {
                                SelectionDialog.Builder sb = SelectionDialog.builder(act, p,
                                    I18n.t(S.setsec_backup_target_pick_inst))
                                    .selectedKey(chosenMergeTarget[0].id);
                                for (Instance inst : existingInstances) {
                                    sb.addOption(inst.id, inst.name, inst.id);
                                }
                                sb.onSelectIndex(selIdx -> {
                                    chosenMergeTarget[0] = existingInstances.get(selIdx);
                                    mergeIntoExisting[0] = true;
                                    renderTargetChoices[0].run();
                                }).show();
                            }));
                    }
                }
            };
            renderTargetChoices[0].run();
            body.addView(targetCard, UiKit.lpMatchWrap(act, 0, 0));
        }

        /* 4. Sensitive Items Card (expanded verbatim, explicit opt-in checkboxes defaulting UNCHECKED) */
        if (report.hasSensitiveItems()) {
            LinearLayout sensCard = new LinearLayout(act);
            sensCard.setOrientation(LinearLayout.VERTICAL);
            sensCard.setBackground(UiKit.roundRectStroke(act, p.bg, p.danger, 1f, 14f));
            sensCard.setPadding(UiKit.dp(act, 12), UiKit.dp(act, 12), UiKit.dp(act, 12), UiKit.dp(act, 12));

            sensCard.addView(UiKit.text(act, I18n.t(S.setsec_backup_sensitive_title), 13.5f, p.danger, UiKit.SANS_BOLD));
            TextView sensSub = UiKit.text(act, I18n.t(S.setsec_backup_sensitive_sub), 12f, p.textSecondary, UiKit.SANS);
            sensSub.setPadding(0, UiKit.dp(act, 2), 0, UiKit.dp(act, 6));
            sensCard.addView(sensSub);

            if (report.hasCustomApps()) {
                addSensitiveGroup(act, p, sensCard,
                    I18n.t(S.setsec_backup_sens_custom_apps, report.customApps.size()),
                    report.customApps, opts.allowCustomApps, v -> opts.allowCustomApps = v);
            }
            if (report.hasExtraEnvAndArgs()) {
                addSensitiveGroup(act, p, sensCard,
                    I18n.t(S.setsec_backup_sens_env_args, report.extraEnvAndArgs.size()),
                    report.extraEnvAndArgs, opts.allowExtraEnvAndArgs, v -> opts.allowExtraEnvAndArgs = v);
            }
            if (report.hasNetworkAndSources()) {
                addSensitiveGroup(act, p, sensCard,
                    I18n.t(S.setsec_backup_sens_net_sources, report.networkAndSources.size()),
                    report.networkAndSources, opts.allowNetworkAndSources, v -> opts.allowNetworkAndSources = v);
            }
            if (report.hasHostBindsAndIcd()) {
                addSensitiveGroup(act, p, sensCard,
                    I18n.t(S.setsec_backup_sens_binds_icd, report.hostBindsAndIcd.size()),
                    report.hostBindsAndIcd, opts.allowHostBindsAndIcd, v -> opts.allowHostBindsAndIcd = v);
            }
            body.addView(sensCard, UiKit.lpMatchWrap(act, 14, 0));
        }

        ScrollView sv = UiKit.cappedScrollView(act, 0.65f);
        sv.addView(body);

        UiKit.StyledDialog sd = UiKit.styledDialog(act, p, I18n.t(S.setsec_backup_preview_title), sv);
        sd.dialog.setCancelable(false);
        sd.addSecondaryAction(p, I18n.t(S.common_cancel), sd::dismiss);
        sd.addPrimaryAction(p, I18n.t(S.setsec_backup_btn_import), () -> {
            List<ConfigBundleLogic.InstanceBundle> chosenInstances = new ArrayList<>();
            if (bundle.isBackup()) {
                for (int i = 0; i < bundle.instances.size(); i++) {
                    if (instSelected[i]) chosenInstances.add(bundle.instances.get(i));
                }
                boolean anyGlobal = opts.applyDisplayAndInput || opts.applyNetworkAndMirrors || opts.applyGpuAndSystem
                    || (opts.allowNetworkAndSources && bundle.globalSettings.hasNetworkSensitive())
                    || (opts.allowHostBindsAndIcd && bundle.globalSettings.hasGpuSensitive());
                if (!anyGlobal && chosenInstances.isEmpty()) {
                    Toast.makeText(act, I18n.t(S.setsec_backup_nothing_selected), Toast.LENGTH_SHORT).show();
                    return;
                }
                sd.dismiss();
                executeBackupImport(act, p, bundle, opts, chosenInstances, markSynced, onDone);
            } else if (bundle.instance != null) {
                sd.dismiss();
                Instance mergeTarget = mergeIntoExisting[0] ? chosenMergeTarget[0] : null;
                executeSingleInstanceImport(act, p, bundle.instance, opts, mergeTarget, markSynced, onDone);
            }
        });
        sd.show();
    }

    private static int addCheckRow(Activity act, UiKit.Palette p, LinearLayout card, int rowCount,
                                   String title, String sub, boolean initial,
                                   java.util.function.Consumer<Boolean> onChange) {
        if (rowCount > 0) card.addView(UiKit.hairline(act, p, 14));
        CheckBox cb = new CheckBox(act);
        cb.setChecked(initial);
        cb.setOnCheckedChangeListener((b, checked) -> onChange.accept(checked));
        LinearLayout row = UiKit.settingsRow(act, p, title, sub, cb, v -> cb.toggle());
        row.setMinimumHeight(UiKit.dp(act, 48));
        row.setPadding(UiKit.dp(act, 14), UiKit.dp(act, 10), UiKit.dp(act, 10), UiKit.dp(act, 10));
        card.addView(row);
        return rowCount + 1;
    }

    private static View buildRadioRow(Activity act, UiKit.Palette p, String title, String sub,
                                      boolean selected, Runnable onClick) {
        LinearLayout row = new LinearLayout(act);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(UiKit.dp(act, 48));
        row.setPadding(UiKit.dp(act, 14), UiKit.dp(act, 10), UiKit.dp(act, 14), UiKit.dp(act, 10));
        row.setBackground(selected
            ? UiKit.rippleRound(act, p.accentSoft, p.accentPressed, 0)
            : UiKit.rippleRound(act, Color.TRANSPARENT, p.surfacePressed, 0));
        row.setClickable(true);
        row.setFocusable(true);
        row.setOnClickListener(v -> onClick.run());

        LinearLayout texts = new LinearLayout(act);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.addView(UiKit.text(act, title, 14f, p.textPrimary, UiKit.SANS_MED));
        if (sub != null && !sub.isEmpty()) {
            TextView st = UiKit.text(act, sub, 12f, p.textSecondary, UiKit.SANS);
            st.setPadding(0, UiKit.dp(act, 2), 0, 0);
            texts.addView(st);
        }
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.setMarginEnd(UiKit.dp(act, 10));
        row.addView(texts, tlp);
        if (selected) {
            ImageView chk = new ImageView(act);
            chk.setImageResource(R.drawable.ic_check);
            chk.setImageTintList(ColorStateList.valueOf(p.accent));
            row.addView(chk, new LinearLayout.LayoutParams(UiKit.dp(act, 20), UiKit.dp(act, 20)));
        }
        return row;
    }

    private static void addSensitiveGroup(Activity act, UiKit.Palette p, LinearLayout parent,
                                          String label, List<String> items, boolean initial,
                                          java.util.function.Consumer<Boolean> onChange) {
        CheckBox cb = new CheckBox(act);
        cb.setText(label);
        cb.setTextColor(p.textPrimary);
        cb.setTextSize(13f);
        cb.setTypeface(UiKit.SANS_MED);
        cb.setChecked(initial);
        cb.setOnCheckedChangeListener((b, checked) -> onChange.accept(checked));
        parent.addView(cb, UiKit.lpMatchWrap(act, 6, 0));

        LinearLayout codeBox = new LinearLayout(act);
        codeBox.setOrientation(LinearLayout.VERTICAL);
        codeBox.setBackground(UiKit.roundRect(act, p.surfaceMuted, 10f));
        codeBox.setPadding(UiKit.dp(act, 10), UiKit.dp(act, 8), UiKit.dp(act, 10), UiKit.dp(act, 8));
        codeBox.addView(verbatimListView(act, p, items, p.textPrimary));
        parent.addView(codeBox, UiKit.lpMatchWrap(act, 4, 4));
    }

    private static TextView verbatimListView(Activity act, UiKit.Palette p, List<String> lines, int color) {
        StringBuilder sb = new StringBuilder();
        int cap = Math.min(lines.size(), 40);
        for (int i = 0; i < cap; i++) {
            if (i > 0) sb.append('\n');
            sb.append("• ").append(lines.get(i));
        }
        if (lines.size() > cap) {
            sb.append("\n… (+").append(lines.size() - cap).append(")");
        }
        TextView tv = UiKit.text(act, sb.toString(), 11.5f, color, Typeface.MONOSPACE);
        tv.setLineSpacing(UiKit.dp(act, 2), 1f);
        return tv;
    }

    /* ======================== APPLY GLOBAL & INSTANCE CONFIG ======================== */

    private static void executeBackupImport(Activity act, UiKit.Palette p,
                                            ConfigBundleLogic.ConfigBundle bundle,
                                            ConfigBundleLogic.ImportOptions opts,
                                            List<ConfigBundleLogic.InstanceBundle> chosenInstances,
                                            boolean markSynced, Runnable onDone) {
        Context app = act.getApplicationContext();
        int globalCatsApplied = applyGlobalSettings(app, bundle.globalSettings, opts);

        if (chosenInstances.isEmpty()) {
            if (markSynced) ConfigSyncStore.markSyncedNow(app);
            Toast.makeText(act,
                globalCatsApplied > 0
                    ? I18n.t(S.setsec_backup_import_global_done)
                    : I18n.t(S.setsec_backup_import_done),
                Toast.LENGTH_LONG).show();
            if (onDone != null) onDone.run();
            return;
        }

        if (!RuntimeAbiProbe.isSupportedAbi(app)) {
            Toast.makeText(act, RuntimeAbiProbe.unsupportedAbiMessage(app), Toast.LENGTH_LONG).show();
            if (onDone != null) onDone.run();
            return;
        }

        final int[] createdCount = { 0 };
        restoreNextInstance(act, p, chosenInstances, 0, opts, createdCount, () -> {
            if (markSynced) ConfigSyncStore.markSyncedNow(app);
            Toast.makeText(act,
                I18n.t(S.setsec_backup_import_done_detail, globalCatsApplied, createdCount[0]),
                Toast.LENGTH_LONG).show();
            if (onDone != null) onDone.run();
        });
    }

    private static void restoreNextInstance(Activity act, UiKit.Palette p,
                                            List<ConfigBundleLogic.InstanceBundle> list, int idx,
                                            ConfigBundleLogic.ImportOptions opts,
                                            int[] createdCount, Runnable allDone) {
        if (idx >= list.size() || act.isFinishing() || act.isDestroyed()) {
            allDone.run();
            return;
        }
        ConfigBundleLogic.InstanceBundle ib = list.get(idx);
        createAndApplyInstance(act, p, ib, opts, idx + 1, list.size(), success -> {
            if (success) createdCount[0]++;
            restoreNextInstance(act, p, list, idx + 1, opts, createdCount, allDone);
        });
    }

    private static void executeSingleInstanceImport(Activity act, UiKit.Palette p,
                                                    ConfigBundleLogic.InstanceBundle ib,
                                                    ConfigBundleLogic.ImportOptions opts,
                                                    Instance mergeTargetOrNull,
                                                    boolean markSynced, Runnable onDone) {
        Context app = act.getApplicationContext();
        if (mergeTargetOrNull != null) {
            boolean directChanged = applyDirectInstanceOverrides(app, mergeTargetOrNull, ib, opts);
            TemplateLogic.TemplateSpec spec = ConfigBundleLogic.toTemplateSpec(
                ib, opts, knownCustomPackageSourceIds(app));
            Runnable finish = () -> {
                if (markSynced) ConfigSyncStore.markSyncedNow(app);
                AppCatalog.invalidate(mergeTargetOrNull.id);
                if (onDone != null) onDone.run();
            };
            if (spec.hasAnythingToApply()) {
                TemplateApplyHelper.applyPreReviewed(act, p, mergeTargetOrNull, spec, false, applied -> {
                    if (applied || directChanged) {
                        Toast.makeText(act, I18n.t(S.setsec_backup_import_done), Toast.LENGTH_SHORT).show();
                    }
                    finish.run();
                });
            } else {
                if (directChanged) {
                    Toast.makeText(act, I18n.t(S.setsec_backup_import_done), Toast.LENGTH_SHORT).show();
                }
                finish.run();
            }
            return;
        }

        if (!RuntimeAbiProbe.isSupportedAbi(app)) {
            Toast.makeText(act, RuntimeAbiProbe.unsupportedAbiMessage(app), Toast.LENGTH_LONG).show();
            return;
        }
        createAndApplyInstance(act, p, ib, opts, 1, 1, success -> {
            if (success && markSynced) ConfigSyncStore.markSyncedNow(app);
            if (success) {
                Toast.makeText(act, I18n.t(S.setsec_backup_import_done), Toast.LENGTH_SHORT).show();
            }
            if (onDone != null) onDone.run();
        });
    }

    private static void createAndApplyInstance(Activity act, UiKit.Palette p,
                                               ConfigBundleLogic.InstanceBundle ib,
                                               ConfigBundleLogic.ImportOptions opts,
                                               int stepIdx, int totalSteps,
                                               java.util.function.Consumer<Boolean> onResult) {
        Context app = act.getApplicationContext();
        List<Instance> existing = InstanceStore.list(app);
        List<String> names = new ArrayList<>(existing.size());
        for (Instance e : existing) {
            if (e != null && e.name != null) names.add(e.name);
        }
        String finalName = BuiltinTemplates.deduplicateInstanceName(ib.effectiveDisplayName(), names);
        String user;
        if (Boolean.TRUE.equals(ib.fakeRoot)) {
            user = "";
        } else {
            String cleanUser = GuestConfigLogic.sanitizeUsername(ib.username);
            user = !cleanUser.isEmpty() ? cleanUser : GuestConfigLogic.DEFAULT_USERNAME;
        }
        boolean sharedSsh = Boolean.TRUE.equals(ib.sharedSsh);
        String baseProfile = ib.effectiveBaseProfile();

        AsyncActionRunner.runWithProgress(act, p, I18n.t(S.setsec_backup_applying_title),
            I18n.t(S.setsec_backup_creating_inst, finalName, stepIdx, totalSteps),
            false, I18n.t(S.setsec_backup_import_failed),
            (cancel, progress) -> InstanceProvisioner.createInstance(app, finalName, user, sharedSsh, baseProfile, progress),
            created -> {
                applyDirectInstanceOverrides(app, created, ib, opts);
                TemplateLogic.TemplateSpec spec = ConfigBundleLogic.toTemplateSpec(
                    ib, opts, knownCustomPackageSourceIds(app));
                if (spec.hasAnythingToApply()) {
                    TemplateApplyHelper.applyPreReviewed(act, p, created, spec, true, applied -> {
                        AppCatalog.invalidate(created.id);
                        onResult.accept(true);
                    });
                } else {
                    AppCatalog.invalidate(created.id);
                    onResult.accept(true);
                }
            },
            () -> onResult.accept(false),
            err -> {
                AsyncActionRunner.showError(act, p, I18n.t(S.setsec_backup_import_failed), err);
                onResult.accept(false);
            });
    }

    /** Applies instance fields outside TemplateSpec (guestGpuMode, mirrorId, sharedSsh, and opted-in proxy/binds/vkIcd). */
    private static boolean applyDirectInstanceOverrides(Context app, Instance inst,
                                                        ConfigBundleLogic.InstanceBundle ib,
                                                        ConfigBundleLogic.ImportOptions opts) {
        boolean changed = false;
        String bundleGpuMode = GuestConfigLogic.normalizeBundleGuestGpuMode(ib.guestGpuMode);
        if (!bundleGpuMode.isEmpty()) {
            String targetGpuMode = GuestConfigLogic.normalizeGuestGpuMode(bundleGpuMode, inst.effectiveBaseProfile());
            if (!targetGpuMode.equals(inst.guestGpuMode)) {
                inst.guestGpuMode = targetGpuMode;
                GpuDriverStore.dropPinnedGuest(app, inst);
                changed = true;
            }
        }
        if (ib.mirrorId != null && !ib.mirrorId.isEmpty()) {
            if (MirrorLogic.MIRROR_MANUAL.equals(ib.mirrorId)
                    || MirrorLogic.isBuiltinId(ib.mirrorId)
                    || hasCustomMirrorId(app, ib.mirrorId)) {
                inst.mirrorId = ib.mirrorId;
                changed = true;
            }
        }
        if (ib.sharedSsh != null && inst.sharedSsh != ib.sharedSsh) {
            inst.sharedSsh = ib.sharedSsh;
            changed = true;
        }
        if (opts != null && opts.allowNetworkAndSources && ib.proxy != null && !ib.proxy.isEmpty()) {
            String px = GuestConfigLogic.normalizeProxySpec(ib.proxy);
            if (px != null && !px.isEmpty()) {
                inst.proxy = px;
                changed = true;
            }
        }
        if (opts != null && opts.allowHostBindsAndIcd) {
            if (ib.binds != null && !ib.binds.isEmpty()) {
                String cleanBinds = ConfigBundleLogic.sanitizeBindLines(ib.binds, null, null);
                if (!cleanBinds.isEmpty()) {
                    inst.binds = cleanBinds;
                    changed = true;
                }
            }
            if (ib.vkIcd != null && !ib.vkIcd.isEmpty()) {
                String icd = GuestConfigLogic.normalizeVkIcdSpec(ib.vkIcd);
                if (icd != null && !icd.isEmpty()) {
                    inst.vkIcd = icd;
                    changed = true;
                }
            }
        }
        if (changed) {
            InstanceStore.save(app, inst);
            FlakeAssetSync.syncRuntimeConfigAsync(app, inst);
        }
        return changed;
    }

    private static int applyGlobalSettings(Context app, ConfigBundleLogic.GlobalSettings gs,
                                           ConfigBundleLogic.ImportOptions opts) {
        if (gs == null || opts == null) return 0;
        boolean doDisplay = opts.applyDisplayAndInput && gs.hasDisplayAndInput();
        boolean doNetSens = opts.allowNetworkAndSources && gs.hasNetworkSensitive();
        boolean doNetSafe = opts.applyNetworkAndMirrors && gs.hasNetworkAndMirrors();
        boolean doGpuSafe = opts.applyGpuAndSystem && gs.hasGpuAndSystem();
        boolean doGpuSens = opts.allowHostBindsAndIcd && gs.hasGpuSensitive();
        if (!doDisplay && !doNetSens && !doNetSafe && !doGpuSafe && !doGpuSens) return 0;

        /* Batch plain scalar writes into one Editor and flush before invoking side-effect hooks. */
        SharedPreferences.Editor ed = PrefsStore.prefs(app).edit();
        boolean edDirty = false;
        if (doDisplay) edDirty |= stagePlainScalars(ed, gs, ConfigBundleLogic.SEC_DISPLAY, false);
        if (doNetSens) edDirty |= stagePlainScalars(ed, gs, ConfigBundleLogic.SEC_NETWORK, true);
        if (doNetSafe) edDirty |= stagePlainScalars(ed, gs, ConfigBundleLogic.SEC_NETWORK, false);
        if (doGpuSafe) edDirty |= stagePlainScalars(ed, gs, ConfigBundleLogic.SEC_GPU, false);
        if (doGpuSens) edDirty |= stagePlainScalars(ed, gs, ConfigBundleLogic.SEC_GPU, true);
        if (edDirty) ed.apply();

        int appliedCats = 0;
        boolean needSyncAll = false;

        /* 1. Display & Input */
        if (doDisplay) {
            runSpecialImportHooks(app, gs, ConfigBundleLogic.SEC_DISPLAY);
            if (gs.getString("imeMode") != null) WaylandServer.refreshDisplaySettings();
            appliedCats++;
        }

        /* 2. Network & Mirrors — Sensitive FIRST (customMirrors must merge before safe mirror check) */
        if (doNetSens) {
            if (!gs.customMirrors.isEmpty()) mergeCustomMirrors(app, gs.customMirrors);
            mergeExtraCaches(app, gs.extraCaches);
            if (!gs.customSources.isEmpty()) mergeCustomSources(app, gs.customSources);
        }
        /* 3. Network & Mirrors — Safe SECOND */
        if (doNetSafe) {
            runSpecialImportHooks(app, gs, ConfigBundleLogic.SEC_NETWORK);
        }
        if (doNetSens || doNetSafe) {
            needSyncAll = true;
            appliedCats++;
        }

        /* 4. GPU & System (Safe hooks + Sensitive plain scalars already flushed above) */
        if (doGpuSafe) runSpecialImportHooks(app, gs, ConfigBundleLogic.SEC_GPU);
        if (doGpuSafe || doGpuSens) {
            needSyncAll = true;
            appliedCats++;
        }

        if (needSyncAll) FlakeAssetSync.syncAllInstalledAsync(app);
        return appliedCats;
    }

    private static boolean stagePlainScalars(SharedPreferences.Editor ed,
                                             ConfigBundleLogic.GlobalSettings gs,
                                             int section, boolean sensitive) {
        boolean dirty = false;
        int start = ConfigBundleLogic.SECTION_START[section];
        int end = ConfigBundleLogic.SECTION_END[section];
        for (int i = start; i < end; i++) {
            ConfigBundleLogic.ScalarField f = ConfigBundleLogic.SCALAR_FIELDS[i];
            if (f.importHook != ConfigBundleLogic.IMP_PLAIN
                    || ((f.flags & ConfigBundleLogic.FLAG_SENSITIVE) != 0) != sensitive) continue;
            Object val = gs.getAt(i);
            if (val == null) continue;
            switch (f.type) {
                case ConfigBundleLogic.TYPE_STRING: {
                    String s = (String) val;
                    if (sensitive) {
                        if (s.isEmpty()) continue;
                        ed.putString(f.prefKey, (f.flags & ConfigBundleLogic.FLAG_TRIM_EXPORT) != 0 ? s.trim() : s);
                    } else {
                        ed.putString(f.prefKey, ConfigBundleLogic.normalizeString(f.normId, s, null));
                    }
                    dirty = true;
                    break;
                }
                case ConfigBundleLogic.TYPE_BOOL:
                    ed.putBoolean(f.prefKey, (Boolean) val);
                    dirty = true;
                    break;
                case ConfigBundleLogic.TYPE_INT:
                    ed.putInt(f.prefKey, ConfigBundleLogic.normalizeInt(f.normId, (Integer) val));
                    dirty = true;
                    break;
                case ConfigBundleLogic.TYPE_FLOAT:
                    ed.putFloat(f.prefKey, ConfigBundleLogic.normalizeFloat(f.normId, (Float) val));
                    dirty = true;
                    break;
                default:
                    break;
            }
        }
        return dirty;
    }

    private static void runSpecialImportHooks(Context app, ConfigBundleLogic.GlobalSettings gs, int section) {
        boolean ghMirrorDone = false;
        int start = ConfigBundleLogic.SECTION_START[section];
        int end = ConfigBundleLogic.SECTION_END[section];
        for (int i = start; i < end; i++) {
            ConfigBundleLogic.ScalarField f = ConfigBundleLogic.SCALAR_FIELDS[i];
            if (f.importHook == ConfigBundleLogic.IMP_PLAIN
                    || (f.flags & ConfigBundleLogic.FLAG_SENSITIVE) != 0) continue;
            Object val = gs.getAt(i);
            if (val == null) continue;
            switch (f.importHook) {
                case ConfigBundleLogic.IMP_APP_LANG:
                    I18nAndroid.setAppLang(app, (String) val);
                    break;
                case ConfigBundleLogic.IMP_THEME:
                    PrefsStore.setTheme(app, (String) val);
                    PortalBridge.notifyThemeChanged(app, null);
                    break;
                case ConfigBundleLogic.IMP_FILE_DIALOG:
                    DisplayPrefs.setFileDialogMode(app, (String) val);
                    break;
                case ConfigBundleLogic.IMP_KEYBINDINGS:
                    InputPrefs.setKeybindings(app, KeybindingLogic.Config.decode((String) val));
                    break;
                case ConfigBundleLogic.IMP_AUDIO_FOCUS:
                    LinuxService.setAudioFocusPolicy(app, (String) val);
                    break;
                case ConfigBundleLogic.IMP_MIC_ENABLED:
                    LinuxService.setMicEnabled(app, (Boolean) val);
                    break;
                case ConfigBundleLogic.IMP_MIC_PRESET:
                    LinuxService.setMicPreset(app, (String) val);
                    break;
                case ConfigBundleLogic.IMP_KEEP_CPU_AWAKE:
                    LinuxService.setKeepCpuAwakeEnabled(app, (Boolean) val);
                    break;
                case ConfigBundleLogic.IMP_MIRROR: {
                    String mid = (String) val;
                    if (!mid.isEmpty() && (MirrorLogic.isBuiltinId(mid) || hasCustomMirrorId(app, mid))) {
                        PrefsStore.setMirror(app, mid);
                    }
                    break;
                }
                case ConfigBundleLogic.IMP_GH_MIRROR_PAIR:
                    if (!ghMirrorDone) {
                        ghMirrorDone = true;
                        String gmMode = gs.getString("githubMirrorMode");
                        String gmCustom = gs.getString("githubCustomMirror");
                        String mode = gmMode != null ? gmMode : PrefsStore.getGithubMirrorMode(app);
                        String custom = gmCustom != null ? gmCustom : PrefsStore.getGithubCustomMirror(app);
                        PrefsStore.setGithubMirrorConfig(app, mode, custom);
                    }
                    break;
                case ConfigBundleLogic.IMP_ALLOW_DATA_CONTROL: {
                    boolean allow = (Boolean) val;
                    PrefsStore.setAllowDataControl(app, allow);
                    WaylandServer.setAllowDataControl(allow);
                    break;
                }
                default:
                    break;
            }
        }
    }

    private static boolean hasCustomMirrorId(Context app, String id) {
        for (MirrorLogic.MirrorSpec m : PrefsStore.getCustomMirrors(app)) {
            if (m != null && id.equals(m.id)) return true;
        }
        return false;
    }

    private static void mergeCustomMirrors(Context app, List<MirrorLogic.MirrorSpec> incoming) {
        Map<String, MirrorLogic.MirrorSpec> byId = new LinkedHashMap<>();
        for (MirrorLogic.MirrorSpec m : PrefsStore.getCustomMirrors(app)) {
            if (m != null && !m.id.isEmpty()) byId.put(m.id, m);
        }
        for (MirrorLogic.MirrorSpec m : incoming) {
            if (m.isComplete() && !MirrorLogic.isBuiltinId(m.id)) {
                byId.put(m.id, m);
            }
        }
        PrefsStore.saveCustomMirrors(app, new ArrayList<>(byId.values()));
    }

    private static void mergeExtraCaches(Context app, List<MirrorLogic.ExtraCacheSpec> incoming) {
        if (incoming.isEmpty()) return;
        Map<String, MirrorLogic.ExtraCacheSpec> byId = new LinkedHashMap<>();
        for (MirrorLogic.ExtraCacheSpec c : PrefsStore.getExtraCaches(app)) byId.put(c.id, c);
        for (MirrorLogic.ExtraCacheSpec c : incoming) byId.put(c.id, c);
        PrefsStore.saveExtraCaches(app, new ArrayList<>(byId.values()));
    }

    private static void mergeCustomSources(Context app, List<NixStoreLogic.SourceSpec> incoming) {
        Map<String, NixStoreLogic.SourceSpec> byId = new LinkedHashMap<>();
        for (NixStoreLogic.SourceSpec s : StorePrefs.getCustomSources(app)) {
            if (s != null && !s.id.isEmpty()) byId.put(s.id, s);
        }
        for (NixStoreLogic.SourceSpec s : incoming) {
            if (s != null && !s.builtin && NixStoreLogic.isValidSourceId(s.id)
                    && !NixStoreLogic.isBuiltinSourceId(s.id) && !s.flakeUrl.isEmpty()) {
                byId.put(s.id, s);
            }
        }
        StorePrefs.saveCustomSources(app, new ArrayList<>(byId.values()));
    }

    private static java.util.Set<String> knownCustomPackageSourceIds(Context app) {
        java.util.Set<String> out = new java.util.HashSet<>();
        for (NixStoreLogic.SourceSpec s : StorePrefs.getCustomSources(app)) {
            if (s != null && !s.builtin && !s.id.isEmpty()) out.add(s.id);
        }
        return out;
    }

    /* ======================== IO & NETWORK HELPERS ======================== */

    private static void writeUtf8ToUri(Context app, Uri uri, String content) throws IOException {
        ContentResolver cr = app.getContentResolver();
        OutputStream os = null;
        try {
            os = cr.openOutputStream(uri, "wt");
        } catch (Throwable ignored) {}
        if (os == null) os = cr.openOutputStream(uri, "w");
        if (os == null) os = cr.openOutputStream(uri);
        if (os == null) throw new IOException("Unable to open destination file for writing");
        try (OutputStream out = os) {
            out.write(content.getBytes(StandardCharsets.UTF_8));
            out.flush();
        }
    }

    private static String readUtf8FromUri(Context app, Uri uri, HttpClient.CancelToken cancel) throws IOException {
        try (InputStream raw = app.getContentResolver().openInputStream(uri)) {
            if (raw == null) throw new IOException("Unable to open selected file");
            return PosixFs.readCappedUtf8(new BufferedInputStream(raw, 16384),
                ConfigBundleLogic.MAX_BUNDLE_BYTES, cancel, I18n.t(S.setsec_backup_err_too_large));
        }
    }

    private static String downloadConfigWithMirrors(Context app, String normUrl,
                                                    HttpClient.CancelToken cancel) throws IOException {
        return VerifiedFetch.fetchConditionalBytesWithMirrors(
            app,
            normUrl,
            new VerifiedFetch.MirrorOptions()
                .emptyCandidatesMessage(I18n.t(S.setsec_backup_url_err_invalid))
                .allFailedMessage("Download failed"),
            new VerifiedFetch.FetchOptions(ConfigBundleLogic.MAX_BUNDLE_BYTES)
                .tooLargeMessage(I18n.t(S.setsec_backup_err_too_large)),
            cancel).utf8();
    }

    private static String resolveAppVersion(Context ctx) {
        try {
            PackageManager pm = ctx.getPackageManager();
            PackageInfo pi = Build.VERSION.SDK_INT >= 33
                ? pm.getPackageInfo(ctx.getPackageName(), PackageManager.PackageInfoFlags.of(0))
                : getPackageInfoLegacy(pm, ctx.getPackageName());
            if (pi != null && pi.versionName != null && !pi.versionName.isEmpty()) return pi.versionName;
        } catch (Throwable ignored) {}
        return "";
    }

    @SuppressWarnings("deprecation")
    private static PackageInfo getPackageInfoLegacy(PackageManager pm, String pkg)
            throws PackageManager.NameNotFoundException {
        return pm.getPackageInfo(pkg, 0);
    }
}
