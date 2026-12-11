package org.pjdv.android;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

/** Shared across UI and game processes so the virtual pad haptics toggle stays in sync. */
final class VirtualPadHapticsPreference {
    private final File directory;
    private final File value;

    VirtualPadHapticsPreference(File appFiles) {
        directory = appFiles;
        value = new File(appFiles, "virtual-haptics.setting");
    }

    boolean read(boolean fallback) {
        try (java.io.InputStream input = Files.newInputStream(value.toPath())) {
            int v = input.read();
            if (input.read() != -1) return fallback;
            if (v == '1') return true;
            if (v == '0') return false;
            return fallback;
        } catch (IOException failure) {
            return fallback;
        }
    }

    void save(boolean enabled) throws IOException {
        File staging = File.createTempFile(".virtual-haptics-", ".tmp", directory);
        try {
            Files.write(staging.toPath(), new byte[] {(byte) (enabled ? '1' : '0')});
            Files.move(staging.toPath(), value.toPath(), StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(staging.toPath());
        }
    }
}
