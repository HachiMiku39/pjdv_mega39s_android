package org.pjdv.android;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;

/** Layout keys 0..15 are Switch button bits; 16 and 17 are the two analog sticks. */
final class VirtualPadProfile {
    static final int COUNT = 18;
    static final int FIRST_STICK = 16;
    static final float MIN_SCALE = .5f, MAX_SCALE = 2f;
    private static final int FORMAT = 0x50414401;
    final float[] x = new float[COUNT], y = new float[COUNT], scale = new float[COUNT];

    VirtualPadProfile() { reset(); }

    void reset() {
        Arrays.fill(x, -1f);
        Arrays.fill(y, -1f);
        Arrays.fill(scale, 1f);
    }

    byte[] encode() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeInt(FORMAT);
            for (int i=0; i<COUNT; i++) {
                out.writeFloat(x[i]); out.writeFloat(y[i]); out.writeFloat(scale[i]);
            }
        }
        return bytes.toByteArray();
    }

    static VirtualPadProfile decode(byte[] bytes) throws IOException {
        VirtualPadProfile result = new VirtualPadProfile();
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            if (bytes.length != 4+12*COUNT || in.readInt() != FORMAT) throw new IOException("Unknown layout format");
            for (int i=0; i<COUNT; i++) {
                float x = in.readFloat(), y = in.readFloat(), scale = in.readFloat();
                boolean automatic = x == -1f && y == -1f;
                if ((!automatic && !(x >= 0f && x <= 1f && y >= 0f && y <= 1f)) ||
                    !(scale >= MIN_SCALE && scale <= MAX_SCALE)) throw new IOException("Invalid layout");
                result.x[i] = x; result.y[i] = y; result.scale[i] = scale;
            }
        }
        return result;
    }

    static VirtualPadProfile load(File directory) {
        File source = new File(directory, "virtual-pad-layout.v1");
        if (source.length() != 4+12*COUNT) return new VirtualPadProfile();
        try (DataInputStream input = new DataInputStream(Files.newInputStream(source.toPath()))) {
            byte[] record = new byte[4+12*COUNT];
            input.readFully(record);
            return decode(record);
        } catch (IOException failure) {
            return new VirtualPadProfile();
        }
    }

    void save(File directory) throws IOException {
        File staging = File.createTempFile(".virtual-pad-layout-", ".tmp", directory);
        try {
            Files.write(staging.toPath(), encode());
            Files.move(staging.toPath(), new File(directory, "virtual-pad-layout.v1").toPath(),
                       StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(staging.toPath());
        }
    }
}
