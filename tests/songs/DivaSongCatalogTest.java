package org.pjdv.android;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CancellationException;

/** Standalone parser regression; the optional argument points to a privately supplied pv_db.txt. */
public class DivaSongCatalogTest {
    private static ByteArrayInputStream input(String value) {
        return new ByteArrayInputStream(value.getBytes(StandardCharsets.UTF_8));
    }

    public static void main(String[] args) throws Exception {
        String data = "\uFEFFpv_104.song_name=仮曲\r\n"
                + "pv_104.song_name_reading=reading\n"
                + "pv_102.song_name=before\n"
                + "pv_102.song_name=after\n"
                + "pv_105.song_name_en=one=two\n"
                + "pv_111.song_name=" + "x".repeat(4100) + "\n"
                + "pv_104.song_name_en=Example title";
        var songs = DivaSongCatalog.read(input(data), () -> false);
        if (songs.size() != 3 || !songs.get(0).japanese.equals("after")
                || !songs.get(1).id.equals("pv_104") || !songs.get(1).japanese.equals("仮曲")
                || !songs.get(1).english.equals("Example title") || !songs.get(2).english.equals("one=two"))
            throw new AssertionError("Incorrect field parsing");
        try {
            DivaSongCatalog.read(input("pv_1.song_name_reading=no title"), () -> false);
            throw new AssertionError("Empty catalog accepted");
        } catch (IOException expected) { }
        try {
            DivaSongCatalog.read(input(data), () -> true);
            throw new AssertionError("Cancellation ignored");
        } catch (CancellationException expected) { }
        System.out.println("Passed catalog cases: BOM/CRLF, bilingual, sparse, duplicate, long line, invalid, cancelled");
        if (args.length == 1) try (var stream = Files.newInputStream(Path.of(args[0]))) {
            var catalog = DivaSongCatalog.read(stream, () -> false);
            System.out.println("Read " + catalog.size() + " distinct title IDs");
            var reference = catalog.stream().filter(song -> song.id.equals("pv_266")).findFirst().orElseThrow();
            System.out.println(reference.id + " " + reference.japanese + " / " + reference.english);
        }
    }
}
