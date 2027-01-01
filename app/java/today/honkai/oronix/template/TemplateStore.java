package today.honkai.oronix.template;

import android.content.Context;
import android.util.Log;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import today.honkai.oronix.I18n;
import today.honkai.oronix.core.ChannelLogic;
import today.honkai.oronix.core.NixStoreLogic;
import today.honkai.oronix.display.ViewportLayoutLogic;
import today.honkai.oronix.distro.ChannelStore;
import today.honkai.oronix.distro.DesktopEntryLogic;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.NixStoreRepo;
import today.honkai.oronix.distro.SharedNixStore;
import today.honkai.oronix.input.ImePolicyLogic;

/**
 * Templates from the packages channel's {@code templates.json}, and each flake source's
 * {@code oronixTemplates.<system>} as evaluated when the source was last refreshed.
 */
public final class TemplateStore {
    private static final String TAG = "OronixTemplates";

    private TemplateStore() {}

    public static List<TemplateLogic.TemplateSpec> listChannelPresets(Context ctx) {
        return loadChannelPresets(ctx, I18n.isChinese());
    }

    /** Templates of one flake source, empty when it exports none or has not been refreshed. */
    public static List<TemplateLogic.TemplateSpec> listFlakePresets(Context ctx, NixStoreLogic.SourceSpec source) {
        if (source == null || !source.isFlake()) return Collections.emptyList();
        File f = NixStoreRepo.templatesFile(ctx, source.id);
        if (!f.isFile() || f.length() > TemplateLogic.MAX_TEMPLATES_JSON_BYTES) return Collections.emptyList();
        try (InputStream in = new FileInputStream(f)) {
            return TemplateLogic.parseFlakeTemplates(in, I18n.isChinese(), source.id, source.name);
        } catch (IOException e) {
            Log.w(TAG, "Cannot read templates of " + source.id + ": " + e.getMessage());
            return Collections.emptyList();
        }
    }

    public static List<TemplateLogic.TemplateSpec> listAll(Context ctx) {
        List<TemplateLogic.TemplateSpec> out = new ArrayList<>(loadChannelPresets(ctx, I18n.isChinese()));
        for (NixStoreLogic.SourceSpec src : NixStoreRepo.allSources(ctx)) {
            out.addAll(listFlakePresets(ctx, src));
        }
        out.add(BuiltinTemplates.buildMinimal());
        return out;
    }

    /** The preset a new instance starts from. Third-party templates never become the default. */
    public static String defaultPresetId(Context ctx) {
        return TemplateLogic.selectDefaultPresetId(loadChannelPresets(ctx, I18n.isChinese()));
    }

    public static TemplateLogic.TemplateSpec find(Context ctx, String id) {
        if (id == null || id.isEmpty()) return null;
        if (BuiltinTemplates.isMinimalId(id)) return BuiltinTemplates.buildMinimal();
        String sid = TemplateLogic.presetSourceId(id);
        List<TemplateLogic.TemplateSpec> candidates = sid.isEmpty()
            ? loadChannelPresets(ctx, I18n.isChinese())
            : listFlakePresets(ctx, NixStoreRepo.findSource(ctx, sid));
        for (TemplateLogic.TemplateSpec spec : candidates) {
            if (id.equals(spec.id)) return spec;
        }
        return null;
    }

    private static List<TemplateLogic.TemplateSpec> loadChannelPresets(Context ctx, boolean preferChinese) {
        try {
            ChannelStore.Channel channel = SharedNixStore.channel(ctx, ChannelLogic.PACKAGES).current();
            if (channel == null) return Collections.emptyList();
            try (InputStream in = channel.open(ChannelLogic.TEMPLATES_JSON)) {
                return TemplateLogic.parseChannelTemplates(in, preferChinese);
            }
        } catch (IOException e) {
            Log.w(TAG, "Cannot read templates.json: " + e.getMessage());
            return Collections.emptyList();
        }
    }

    static Instance.AppOverride toInstanceOverride(TemplateLogic.TemplateAppOverride src) {
        Instance.AppOverride dst = new Instance.AppOverride();
        dst.extraArgs = src.extraArgs != null ? src.extraArgs : "";
        dst.extraEnv = src.extraEnv != null ? src.extraEnv : "";
        dst.compatGlycin = src.compatGlycin;
        dst.compatSandbox = src.compatSandbox;
        dst.scale120 = ViewportLayoutLogic.clampScale120(src.scale120);
        dst.orientation = ViewportLayoutLogic.normalizeOrientation(src.orientation);
        dst.imeMode = ImePolicyLogic.normalizeImeModeOverride(src.imeMode);
        dst.disableAutoIme = src.disableAutoIme;
        dst.backMode = ViewportLayoutLogic.normalizeBackModeOverride(src.backMode);
        dst.windowSize = ViewportLayoutLogic.normalizeWindowSize(src.windowSize);
        dst.recipe = DesktopEntryLogic.normalizeRecipeOverride(src.recipe);
        dst.hidden = src.hidden;
        return dst;
    }

    static Instance.CustomApp toInstanceCustomApp(TemplateLogic.TemplateCustomApp src) {
        Instance.CustomApp dst = new Instance.CustomApp();
        dst.key = src.key;
        dst.name = src.name;
        dst.exec = src.exec;
        dst.terminal = src.terminal;
        dst.workDir = src.workDir;
        return dst;
    }
}
