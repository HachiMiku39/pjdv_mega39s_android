import org.pjdv.android.GameModStore;
import java.io.*;
import java.nio.file.*;
import java.util.zip.*;

public class GameModRegression {
    private static InputStream zip(String... paths) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream out = new ZipOutputStream(bytes)) {
            for (String path : paths) {
                out.putNextEntry(new ZipEntry(path));
                out.write(new byte[]{1, 2, 3});
                out.closeEntry();
            }
        }
        return new ByteArrayInputStream(bytes.toByteArray());
    }
    interface Action { void run() throws Exception; }
    private static void reject(Action action) throws Exception {
        try { action.run(); } catch (IOException expected) { return; }
        throw new AssertionError("Expected rejection");
    }
    public static void main(String[] args) throws Exception {
        Path root = Paths.get(args[0]);
        GameModStore store = new GameModStore(root);
        store.install("Song.zip", zip("Song/romfs/rom_switch/song.ogg"));
        store.install("Model.zip", zip("romfs/rom_switch/model.bin"));
        store.enable("Song", true);
        store.enable("Model", true);
        if (new GameModStore(root).list().stream().filter(i -> i.enabled).count() != 2) throw new AssertionError();
        Path mounts = root.resolve("load").resolve(GameModStore.TITLE);
        if (!Files.isRegularFile(mounts.resolve("PJDV Mod - Song/romfs/rom_switch/song.ogg"))) throw new AssertionError();
        store.install("Overlap", zip("romfs/rom_switch/song.ogg"));
        reject(() -> store.enable("Overlap", true));
        reject(() -> store.install("song.zip", zip("romfs/new")));
        reject(() -> store.install("Traversal", zip("romfs/../../outside")));
        reject(() -> store.install("Dll", zip("romfs/good", "loader.dll")));
        reject(() -> store.install("RawPC", zip("config.toml", "rom/file")));
        reject(() -> store.install("Other title", zip("atmosphere/contents/010000000000ABCD/romfs/data")));
        reject(() -> store.install("Multiple", zip("A/romfs/a", "B/romfs/b")));
        if (store.list().size() != 3 || Files.exists(root.resolve("outside"))) throw new AssertionError();
        store.enable("Song", false);
        store.enable("Overlap", true);
        if (Files.exists(mounts.resolve("PJDV Mod - Song"))) throw new AssertionError();
        if (args.length > 1) {
            try (InputStream input = Files.newInputStream(Paths.get(args[1]))) { store.install("Electric Angel", input); }
            store.enable("Electric Angel", true);
            try (java.util.stream.Stream<Path> files = Files.walk(mounts.resolve("PJDV Mod - Electric Angel/romfs"))) {
                if (files.filter(Files::isRegularFile).count() != 48) throw new AssertionError("Missing real mod files");
            }
        }
        System.out.println("LayeredFS import, combination, conflict, rejection, rollback and disable passed.");
    }
}
