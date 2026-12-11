package org.pjdv.android;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.TreeMap;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

/** Titles in MEGA39's UTF-8 pv_db.txt. A title identifies a catalog entry, not an installed chart. */
final class DivaSongCatalog {
    static final class Song {
        final String id;
        String japanese = "";
        String english = "";

        Song(int number) {
            id = String.format(Locale.ROOT, "pv_%03d", number);
        }
    }

    static List<Song> read(InputStream input, BooleanSupplier cancelled) throws IOException {
        TreeMap<Integer, Song> songs = new TreeMap<>();
        char[] buffer = new char[8192];
        StringBuilder line = new StringBuilder(128);
        int total = 0;
        boolean skip = false;
        InputStreamReader reader = new InputStreamReader(input, StandardCharsets.UTF_8.newDecoder());
        int count;
        while ((count = reader.read(buffer)) != -1) {
            if (cancelled.getAsBoolean()) throw new CancellationException();
            total += count;
            if (total > 32 * 1024 * 1024) throw new IOException("Catalog exceeds the indexing limit");
            for (int i = 0; i < count; i++) {
                char ch = buffer[i];
                if (ch == '\n') {
                    if (!skip) accept(line, songs);
                    line.setLength(0);
                    skip = false;
                } else if (!skip) {
                    if (line.length() == 4096) skip = true;
                    else if (ch != '\uFEFF' || total != count || i != 0) line.append(ch);
                }
            }
        }
        if (!skip) accept(line, songs);
        if (songs.isEmpty()) throw new IOException("No PV titles");
        return new ArrayList<>(songs.values());
    }

    private static void accept(StringBuilder line, TreeMap<Integer, Song> songs) throws IOException {
        if (line.indexOf("pv_") != 0) return;
        int dot = line.indexOf(".");
        if (dot < 4 || dot > 9) return;
        int eq = line.indexOf("=", dot + 1);
        if (eq < 0) return;
        String field = line.substring(dot + 1, eq);
        if (!field.equals("song_name") && !field.equals("song_name_en")) return;
        int number = 0;
        for (int i = 3; i < dot; i++) {
            char ch = line.charAt(i);
            if (ch < '0' || ch > '9') return;
            number = number * 10 + ch - '0';
        }
        String title = line.substring(eq + 1).trim();
        if (title.isEmpty()) return;
        Song song = songs.computeIfAbsent(number, Song::new);
        if (songs.size() > 32768) throw new IOException("Too many songs");
        if (field.equals("song_name")) song.japanese = title;
        else song.english = title;
    }
}
