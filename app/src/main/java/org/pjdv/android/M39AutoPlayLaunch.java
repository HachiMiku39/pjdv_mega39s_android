package org.pjdv.android;

import android.content.Context;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import java.io.*;
import java.nio.file.Path;
import java.nio.file.Files;
import java.nio.file.LinkOption;

public final class M39AutoPlayLaunch {
    private M39AutoPlayLaunch() {}
    /** -1 if rejected, 0 before a real game module loads, 1 after the private core applied the verified IPS. */
    public static native int coreEvidence();
    /** Call on an IO thread in a fresh :eden_test process before native initialization. */
    public static EdenDiagnosticRun prepareForActivity(Context context,File edenRoot,Uri selectedXci) throws IOException {
        return prepareForActivity(context,edenRoot,selectedXci,true);
    }
    static EdenDiagnosticRun prepareForActivity(Context context,File edenRoot,Uri selectedXci,
                                               boolean usePlayerProfile) throws IOException {
        Path files=context.getFilesDir().toPath();
        if(selectedXci==null || !"content".equals(selectedXci.getScheme())) throw new IOException("XCI unavailable");
        Path candidate=edenRoot.toPath().toAbsolutePath().normalize();
        // /data/user/0 and /data/data may refer to the same platform-owned parent.
        // Never accept a symlink in the child that the application itself controls.
        if(candidate.getParent()==null || !candidate.getFileName().toString().equals("eden") ||
           !Files.isSameFile(candidate.getParent(),files) || !Files.isDirectory(candidate,LinkOption.NOFOLLOW_LINKS) ||
           !Files.isSameFile(candidate,files.resolve("eden"))) throw new IOException("Private game root unavailable");
        ParcelFileDescriptor fd=context.getContentResolver().openFileDescriptor(selectedXci,"r");
        if(fd==null) throw new IOException("Selected XCI unavailable");
        try(ParcelFileDescriptor.AutoCloseInputStream source=new ParcelFileDescriptor.AutoCloseInputStream(fd)) {
            return EdenDiagnosticRun.prepare(edenRoot,source.getChannel(),null,usePlayerProfile);
        }
    }
}
