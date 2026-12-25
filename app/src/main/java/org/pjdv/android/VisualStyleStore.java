package org.pjdv.android;

import java.io.*;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.concurrent.atomic.AtomicBoolean;

/** The launcher, game and isolated AutoPlay process share only these app-private files. */
final class VisualStyleStore {
    static final int ORIGINAL = 0, FUTURE = 1, HD = 2;
    static final int SIZE = 68_715_936;
    private static final String EXPECTED =
        "818eeab2597aadd2b5e6c89e6ff35786019559f0118833176529fb389f311dae";
    private final File directory, selection;
    final File archive;

    VisualStyleStore(File privateRoot) {
        directory = new File(privateRoot, "visual-style-v1");
        selection = new File(directory, "selected");
        archive = new File(directory, "stgpv266.farc");
    }

    // The native layer independently revalidates the exact open file before use.
    boolean installed() { return archive.isFile() && archive.length() == SIZE; }

    int read() {
        try (InputStream in = new FileInputStream(selection)) {
            int mode = in.read();
            if (in.read() != -1) return ORIGINAL;
            return mode == FUTURE || mode == HD ? mode : ORIGINAL;
        } catch (IOException ignored) { return ORIGINAL; }
    }

    private static final AtomicBoolean writer = new AtomicBoolean();
    static final class Busy extends IOException {}
    static final class InvalidStage extends IOException {}
    interface StageSource { InputStream open() throws IOException; }

    private static void checkCancelled() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
    }

    private File temporary() throws IOException {
        return File.createTempFile("style-", ".part", directory);
    }

    private static void commit(File tmp, File target) throws IOException {
        Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE,
                   StandardCopyOption.REPLACE_EXISTING);
    }

    void select(int mode) throws IOException { update(mode, null); }
    void installAndSelect(StageSource source) throws IOException { update(HD, source); }

    // Keep another launcher or game process from racing an import. Never wait on a
    // provider or another process while holding up input in a running game.
    private void update(int mode, StageSource source) throws IOException {
        if (!writer.compareAndSet(false, true)) throw new Busy();
        try {
            if (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory())
                throw new IOException("Cannot create style directory");
            try (RandomAccessFile lock = new RandomAccessFile(new File(directory, ".writer"), "rw");
                 FileLock lease = lock.getChannel().tryLock()) {
                if (lease == null) throw new Busy();
                // The writer lock makes these old partial files safe to reclaim after a kill.
                File[] pending = directory.listFiles((dir, name) ->
                    name.startsWith("style-") && name.endsWith(".part"));
                if (pending != null) for (File part : pending) if (part.isFile()) part.delete();
                if (mode < ORIGINAL || mode > HD || (mode == HD && source == null && !installed()))
                    throw new IOException("Unavailable visual style");
                checkCancelled();
                write(mode, source);
            }
        } finally { writer.set(false); }
    }

    private void write(int mode, StageSource source) throws IOException {
        File choice = temporary();
        File stage = null;
        try {
            try (FileOutputStream out = new FileOutputStream(choice)) {
                out.write(mode);
            }
            if (source != null) {
                stage = temporary();
                // Some providers report a failed download only on close.
                try (InputStream input = source.open()) {
                    if (input == null) throw new IOException("Stage unavailable");
                    copyVerified(input, stage);
                }
            }
            checkCancelled();
            // All accepted stage files are byte-identical. Publish the preference last.
            if (stage != null) commit(stage, archive);
            commit(choice, selection);
        } finally {
            if (stage != null && stage.exists()) stage.delete();
            if (choice.exists()) choice.delete();
        }
    }

    private static void copyVerified(InputStream input, File tmp) throws IOException {
        MessageDigest hash;
        try { hash = MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException ex) { throw new IOException(ex); }
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            byte[] buffer = new byte[256 * 1024];
            int remaining = SIZE;
            while (remaining > 0) {
                checkCancelled();
                int n = input.read(buffer, 0, Math.min(remaining, buffer.length));
                if (n <= 0) throw new InvalidStage();
                hash.update(buffer, 0, n);
                out.write(buffer, 0, n);
                remaining -= n;
            }
            if (input.read() != -1) throw new InvalidStage();
            byte[] digest = hash.digest();
            for (int i = 0; i < digest.length; ++i)
                if ((digest[i] & 255) != Integer.parseInt(EXPECTED.substring(i*2, i*2+2), 16))
                    throw new InvalidStage();
            out.getFD().sync();
        }
    }
}
