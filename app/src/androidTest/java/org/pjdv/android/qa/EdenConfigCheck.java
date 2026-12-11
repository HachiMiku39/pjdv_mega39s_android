package org.pjdv.android.qa;

import android.content.Context;
import java.io.*;
import java.nio.file.*;
import java.util.stream.Stream;
import org.pjdv.android.GameModStore;
import org.pjdv.android.GameDisplayBackend;
import org.pjdv.android.GameRenderMode;
import org.pjdv.android.EdenEffectiveFonts;
import org.pjdv.android.EdenDiagnosticRun;
import org.pjdv.android.EdenGameActivity;
import org.pjdv.android.EdenFontArchive;
import org.pjdv.android.M39AutoPlayLaunch;
import android.net.Uri;
import org.yuzu.yuzu_emu.NativeLibrary;
import org.yuzu.yuzu_emu.utils.NativeConfig;

/** Loads the packaged core and configures it without starting a game or opening player saves. */
final class EdenConfigCheck {
    static String verifyDisplayModes() throws IOException {
        System.loadLibrary("yuzu-android");
        StringBuilder accepted = new StringBuilder();
        long initial = GameDisplayBackend.presentCount();
        for (GameRenderMode mode : GameRenderMode.values()) {
            if (!GameDisplayBackend.configure(mode.getHeight(), mode.getFps())) {
                throw new IOException("Display policy rejected " + mode.name());
            }
            accepted.append(mode.name()).append(' ');
        }
        if (GameDisplayBackend.configure(1440, 60) || GameDisplayBackend.configure(720, 120)
                || GameDisplayBackend.presentCount() != initial) {
            throw new IOException("Unexpected Vulkan configuration or presentation");
        }
        return "Native display policies accepted: " + accepted + "\nUnlisted modes rejected. No frames submitted.\n";
    }

    static String run(Context context) throws Exception {
        Path cache = context.getCacheDir().toPath();
        Path probe = Files.createDirectories(cache.resolve("embedded-config-test"));
        System.loadLibrary("yuzu-android");
        NativeLibrary.INSTANCE.setAppDirectory(probe.toString());
        NativeConfig config = NativeConfig.INSTANCE;
        config.initializeGlobalConfig();
        config.setInt("backend", 1);
        for (int value : new int[]{3, 5}) {
            config.setInt("resolution_setup", value);
            if (config.getInt("resolution_setup", false) != value || config.getInt("backend", false) != 1)
                throw new AssertionError("Vulkan configuration readback mismatch");
        }
        String result = "Embedded core loaded; Vulkan=1, resolution_setup=3/5 read back.\n";
        Path archive = cache.resolve("Electric-Angel-QA.zip");
        if (Files.isRegularFile(archive)) {
            Path root = context.getFilesDir().toPath().resolve("eden");
            GameModStore store = new GameModStore(root);
            GameModStore.Item found = null;
            for (GameModStore.Item item : store.list()) if (item.name.equals("Electric Angel")) found = item;
            if (found == null) {
                try (InputStream input = Files.newInputStream(archive)) { store.install("Electric Angel", input); }
            }
            if (found == null || !found.enabled) store.enable("Electric Angel", true);
            Path mounted = root.resolve("load").resolve(GameModStore.TITLE).resolve("PJDV Mod - Electric Angel/romfs");
            try (Stream<Path> files = Files.walk(mounted)) {
                if (files.filter(Files::isRegularFile).count() != 48
                        || !Files.isRegularFile(mounted.resolve("rom_switch/rom/sound/song/pv_237.ogg")))
                    throw new IOException("Unexpected Electric Angel overlay");
            }
            Files.delete(archive);
            result += "Active: Electric Angel, 48 LayeredFS files including pv_237.ogg.\n";
        }
        Path ordinary = EdenGameActivity.Companion.root(context).toPath();
        Path pv237 = Paths.get("load", GameModStore.TITLE, "PJDV Mod - Electric Angel","romfs",
                "rom_switch","rom","sound","song","pv_237.ogg");
        boolean electricAngel = Files.isRegularFile(ordinary.resolve(pv237));
        if (electricAngel) result += "Ordinary profile: Electric Angel active.\n";
        if (M39AutoPlayLaunch.coreEvidence() != 0) throw new IOException("Unexpected gameplay evidence");
        Path fontArchive = cache.resolve("scoped-font-qa.zip");
        String locale = "ja";
        if (Files.isRegularFile(fontArchive)) {
            try (Closeable lease = EdenDiagnosticRun.acquireOrdinary(ordinary.toFile());
                 InputStream input = Files.newInputStream(fontArchive)) {
                locale = EdenFontArchive.install(ordinary.toFile(), input);
            }
            Files.delete(fontArchive);
            result += "Scoped font ZIP imported (" + locale + ").\n";
        }
        EdenEffectiveFonts.configure(ordinary.toFile(), locale, true);
        if (EdenEffectiveFonts.isApplied()) throw new IOException("A font cannot be applied before the guest VFS mounts");
        EdenEffectiveFonts.clear();
        String selected = context.getSharedPreferences("game_files", 0).getString("xci", null);
        if (selected != null) {
            Path scratch;
            try (EdenDiagnosticRun session = M39AutoPlayLaunch.prepareForActivity(context, ordinary.toFile(), Uri.parse(selected))) {
                scratch = session.root.toPath();
                if (!Files.isRegularFile(scratch.resolve(".pjdv-autoplay-v1"))
                        || Files.exists(ordinary.resolve(".pjdv-autoplay-v1")))
                    throw new IOException("AutoPlay profile isolation failed");
                if (electricAngel && !Files.isRegularFile(scratch.resolve(pv237)))
                    throw new IOException("Mod missing in test profile");
            }
            if (Files.exists(scratch)) throw new IOException("AutoPlay profile not retired");
            result += "Selected XCI verified, transient AutoPlay profile prepared and retired.\n";
        }
        return result + "Game not started.\n";
    }
}
