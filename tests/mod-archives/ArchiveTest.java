package org.pjdv.android;

import java.io.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;

public final class ArchiveTest {
    private static void require(boolean ok, String hint) {
        if (!ok) throw new AssertionError(hint);
    }

    private static InputStream shortReads(Path file) throws IOException {
        return new FilterInputStream(Files.newInputStream(file)) {
            @Override public int read(byte[] bytes, int off, int len) throws IOException {
                return super.read(bytes, off, Math.min(3, len));
            }
            @Override public int available() { return 0; }
        };
    }

    public static void main(String[] args) throws Exception {
        Path fixtures = Paths.get(args[0]), work = Paths.get(args[1]);
        GameModStore store = new GameModStore(work);
        Path mounts = work.resolve("load").resolve(GameModStore.TITLE);
        int checked = 0;
        for (String file : List.of("Layer4.rar", "Layer5.rar", "Layer.zip", "Compressed4.rar",
                "Compressed5.rar", "Unicode.rar", "Large.rar")) {
            Path path = fixtures.resolve(file);
            System.out.println("Checking " + file);
            require(GameModAnalysis.inspect(path).kind == GameModAnalysis.Kind.SWITCH_LAYER, file);
            for (boolean stream : List.of(true, false)) {
                String name = stream ? store.install("Test.RAR", shortReads(path))
                    : store.installArchive("Test.zip", path.toFile());
                require(name.equals("Test"), file);
                store.enable(name, true);
                Path folder = mounts.resolve("PJDV Mod - Test/romfs");
                if (file.startsWith("Layer")) {
                    require(Files.readString(folder.resolve("rom/scene/sample.bin")).equals("synthetic scene"),file);
                    require(Files.readString(folder.resolve("rom_switch/rom/2d/sample.bin")).equals("synthetic UI"),file);
                } else if (file.equals("Compressed4.rar")) {
                    require(Files.size(folder.resolve("rom_switch/test.htm")) == 20111, file);
                } else if (file.equals("Compressed5.rar")) {
                    byte[] payload = Files.readAllBytes(folder.resolve("rom_switch/test.bin"));
                    require(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload))
                        .equals("588870a2dade35c2650fbb7898c9a9c7f21fce7c281198604e8d0c9737f2c375"), file);
                } else if (file.equals("Unicode.rar")) {
                    require(Files.readString(folder.resolve("rom/歌曲/雫.bin")).equals("utf8"),file);
                } else require(Files.size(folder.resolve("rom/large.bin")) == 1048585, file);
                store.delete(name);
                checked++;
            }
        }
        store.installArchive("Keep.rar",fixtures.resolve("Layer5.rar").toFile());
        store.enable("Keep",true);
        for (String name : List.of("Foreign","Plugin","Code","Collision","Duplicate","Split4",
                "Split5","Encrypted4","Encrypted5","Corrupt4","Corrupt5","Truncated4","Truncated5",
                "Link","Escape","Fake","RawPC")) {
            try {
                store.installArchive(name+".rar", fixtures.resolve(name+".rar").toFile());
                throw new AssertionError("Unexpected install: " + name);
            } catch (IOException expected) {
                if (name.equals("Plugin") || name.equals("RawPC") || name.equals("Foreign")) {
                    String kind = name.equals("Plugin") ? "WINDOWS_ONLY" : name.equals("RawPC") ? "NEEDS_CONVERSION" : "WRONG_TITLE";
                    require(expected instanceof GameModAnalysis.Problem &&
                        ((GameModAnalysis.Problem)expected).kind.name().equals(kind), name);
                }
                checked++;
            }
            try (DirectoryStream<Path> entries = Files.newDirectoryStream(work.resolve("PjdvMods"),".import-*")) {
                require(!entries.iterator().hasNext(), "leaked staging directory");
            }
            require(store.list().size()==1 && store.list().get(0).enabled && store.verifyAll().ok(), name);
        }
        try {
            store.installArchive("KEEP.zip", fixtures.resolve("Layer.zip").toFile());
            throw new AssertionError("ZIP and RAR must share a package identity");
        } catch (GameModAnalysis.Problem expected) {
            require(expected.kind == GameModAnalysis.Kind.CONFLICT, "Package-name conflict");
            checked++;
        }
        try (InputStream interrupted = new FilterInputStream(Files.newInputStream(fixtures.resolve("Large.rar"))) {
            int returned;
            @Override public int read(byte[] b, int off, int count) throws IOException {
                if (returned >= 131072) throw new IOException("provider disconnected");
                int n = super.read(b, off, count);
                if (n > 0) returned += n;
                return n;
            }
        }) {
            store.install("Interrupted.rar", interrupted);
            throw new AssertionError("Interrupted stream installed");
        } catch (IOException expected) {
            require("provider disconnected".equals(expected.getMessage()), expected.toString());
            require(store.list().size() == 1 && store.verifyAll().ok(), "Interrupted stream rollback");
            try (DirectoryStream<Path> entries = Files.newDirectoryStream(work.resolve("PjdvMods"), ".import-*")) {
                require(!entries.iterator().hasNext(), "Interrupted stage was not removed");
            }
            checked++;
        }
        System.out.println("PASS " + checked + " archive checks: file, stream, CRC, UTF-8, rejection and rollback.");
    }
}
