package org.pjdv.android;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

/** Both the player and AutoPlay run in separate Android processes. */
final class VirtualPadPreference {
    private final File directory;
    private final File value;

    VirtualPadPreference(File appFiles) {
        directory = appFiles;
        value = new File(appFiles, "virtual-controls.setting");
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
        File staging = File.createTempFile(".virtual-controls-", ".tmp", directory);
        try {
            Files.write(staging.toPath(), new byte[] {(byte)(enabled ? '1' : '0')});
            Files.move(staging.toPath(), value.toPath(), StandardCopyOption.ATOMIC_MOVE,
                       StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(staging.toPath());
        }
    }
}
