package org.pjdv.android;
import java.nio.file.*;
import java.io.*;
import java.util.Comparator;

public class StoreTest {
    static void reject(VisualStyleStore store, InputStream data) throws Exception {
        int mode = store.read();
        try (data) {
            store.installAndSelect(() -> data);
            throw new AssertionError("Unexpected file accepted");
        } catch (IOException ok) {
            assert store.read() == mode;
        }
    }
    public static void main(String[] args) throws Exception {
        if (args.length == 2 && args[0].equals("--peer")) {
            try {
                new VisualStyleStore(new File(args[1])).select(0);
                throw new AssertionError("Another process acquired the lock");
            } catch (VisualStyleStore.Busy expected) { return; }
        }
        Path root = Files.createTempDirectory(Path.of(args[0]), "style-test-");
        try {
            VisualStyleStore store = new VisualStyleStore(root.toFile());
            assert store.read() == 0;
            store.select(1);
            assert new VisualStyleStore(root.toFile()).read() == 1;
            try { store.select(2); throw new AssertionError(); } catch (IOException expected) {}
            reject(store, new ByteArrayInputStream(new byte[20]));
            reject(store, new InputStream() {
                public int read() throws IOException { throw new IOException("interrupted provider"); }
            });
            assert !store.installed();
            var orphan = store.archive.toPath().resolveSibling("style-orphan.part");
            Files.writeString(orphan, "unfinished");
            try {
                store.installAndSelect(() -> {
                    assert !Files.exists(orphan);
                    try {
                        new VisualStyleStore(root.toFile()).select(0);
                        throw new AssertionError("Second writer accepted");
                    } catch (VisualStyleStore.Busy expected) {}
                    var peer = new ProcessBuilder(System.getProperty("java.home") + "/bin/java", "-ea",
                        "-cp", System.getProperty("java.class.path"), StoreTest.class.getName(),
                        "--peer", root.toString()).inheritIO().start();
                    try { assert peer.waitFor(10, java.util.concurrent.TimeUnit.SECONDS) && peer.exitValue() == 0; }
                    catch (InterruptedException e) { throw new AssertionError(e); }
                    throw new IOException("test rejected provider");
                });
                throw new AssertionError();
            } catch (IOException e) { assert "test rejected provider".equals(e.getMessage()); }
            assert store.read() == 1 && !store.installed();
            if (args.length > 1) {
                Path pc = Path.of(args[1]);
                try {
                    store.installAndSelect(() -> new FilterInputStream(Files.newInputStream(pc)) {
                        @Override public void close() throws IOException {
                            super.close();
                            throw new IOException("close failed");
                        }
                    });
                    throw new AssertionError();
                } catch (IOException e) { assert "close failed".equals(e.getMessage()); }
                assert store.read() == 1 && !store.installed();
                try {
                    store.installAndSelect(() -> new FilterInputStream(Files.newInputStream(pc)) {
                        @Override public int read() throws IOException {
                            int v = super.read();
                            if (v == -1) Thread.currentThread().interrupt();
                            return v;
                        }
                    });
                    throw new AssertionError("Interruption committed");
                } catch (InterruptedIOException expected) {
                    assert Thread.interrupted();
                }
                assert store.read() == 1 && !store.installed();
                store.installAndSelect(() -> Files.newInputStream(pc));
                assert store.installed() && store.read() == 2;
                reject(store, new SequenceInputStream(Files.newInputStream(pc),
                                                     new ByteArrayInputStream(new byte[1])));
                reject(store, new FilterInputStream(Files.newInputStream(pc)) {
                    public int read(byte[] b, int off, int len) throws IOException {
                        int n = super.read(b, off, len);
                        if (n > 0) b[off] ^= 1;
                        return n;
                    }
                });
                assert Files.mismatch(pc, store.archive.toPath()) == -1;
                assert store.read() == 2;
            }
            store.select(0);
            assert store.read() == 0;
            try (var entries = Files.walk(root)) {
                assert entries.noneMatch(path -> path.toString().endsWith(".part"));
            }
            System.out.println("Style storage passed, verified local HD fixture = " + (args.length > 1));
        } finally {
            try (var entries = Files.walk(root)) {
                for (Path path : entries.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }
}
