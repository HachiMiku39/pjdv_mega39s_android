package org.pjdv.android.qa;

import android.app.Activity;
import android.app.Application;
import android.app.Instrumentation;
import android.content.pm.ApplicationInfo;
import android.os.Bundle;
import android.os.Process;

import java.io.File;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Locale;

public final class MaterialProbeRunner extends Instrumentation {
    private static native String runPrivateMaterials(String directory);
    private boolean displayModes;
    private boolean guestStart;
    private boolean mountedVolume;
    private boolean embeddedConfig;

    @Override public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        displayModes = arguments != null && "display-modes".equals(arguments.getString("pjdvCheck"));
        embeddedConfig = arguments != null && "eden-config".equals(arguments.getString("pjdvCheck"));
        guestStart = arguments != null && "guest-start".equals(arguments.getString("pjdvCheck"));
        mountedVolume = arguments != null && "mounted-romfs".equals(arguments.getString("pjdvCheck"));
        start();
    }

    @Override public void onStart() {
        Bundle report = new Bundle();
        try {
            String name = Application.getProcessName();
            ApplicationInfo target = getTargetContext().getApplicationInfo();
            if (!name.equals(target.packageName) || Process.myUid() != target.uid) {
                throw new IllegalStateException("The probe must run as the PJDV app");
            }
            if (displayModes) {
                report.putString("stream", "\n" + EdenConfigCheck.verifyDisplayModes());
                finish(Activity.RESULT_OK, report);
                return;
            }
            if (mountedVolume) {
                report.putString("stream", "\nprocess=" + name + "\nuid=" + target.uid + "\n"
                        + RomFsMountCheck.run(getTargetContext()));
                finish(Activity.RESULT_OK, report);
                return;
            }
            if (embeddedConfig) {
                report.putString("stream", "\nprocess=" + name + "\n" + EdenConfigCheck.run(getTargetContext()));
                finish(Activity.RESULT_OK, report);
                return;
            }
            if (guestStart) {
                report.putString("stream", "\nprocess=" + name + "\nuid=" + target.uid + "\n" + GuestStartCheck.run(this));
                finish(Activity.RESULT_OK, report);
                return;
            }
            File cache = new File(getTargetContext().getCacheDir(), "qa-material-pipeline");
            verify(cache, "skin-ps.spv", "6e5c1a706680146b339fd7ee4a8e453e6f9b82475fc9b13205d918f1fde302e3");
            verify(cache, "skin-vs.spv", "f88a61aa2f42944da4ff1bafa197120b5190829101b37a1231eb0f925e96d50b");
            verify(cache, "sprite-ps.spv", "17bc1e6749c0ed5726d07a37f17194291c59ee6b5a4f2edf9466345a22af280f");
            verify(cache, "sprite-vs.spv", "615d02adbc6fb99dc9ec9fd9c6ffdf337cc5b61b6ba161f07d34e8df9903e0bb");
            System.loadLibrary("pjdv_material_probe");
            report.putString("stream", "\nprocess=" + name + "\nuid=" + target.uid + "\n" + runPrivateMaterials(cache.getPath()) + "\n");
            finish(Activity.RESULT_OK, report);
        } catch (Exception | LinkageError failure) {
            report.putString("stream", "\nFAILED " + failure + "\n");
            finish(Activity.RESULT_CANCELED, report);
        }
    }

    private static void verify(File cache, String filename, String expected) throws Exception {
        File input = new File(cache, filename);
        if (!input.isFile() || input.length() < 20 || input.length() > 1024 * 1024) {
            throw new IllegalArgumentException("Missing or invalid diagnostic input " + filename);
        }
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(input.toPath()));
        StringBuilder actual = new StringBuilder();
        for (byte b : digest) actual.append(String.format(Locale.ROOT, "%02x", b));
        if (!expected.contentEquals(actual)) throw new IllegalArgumentException("Digest mismatch for " + filename);
    }
}
