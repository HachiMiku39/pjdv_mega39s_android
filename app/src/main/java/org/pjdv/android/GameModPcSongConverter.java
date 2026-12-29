package org.pjdv.android;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/**
 * Native in-app converter for raw PC Mega Mix+ movie-only song mods (rom/mod_pv_db.txt).
 * Structural port of Switch-iOS PCSongConverter.swift. Never runs any PC code/DLL/EXE.
 */
final class GameModPcSongConverter {
    interface VideoConverter {
        void convert(Path usm, Path mp4) throws IOException;
    }

    private static final Pattern PV_HEAD = Pattern.compile("^pv_([0-9]+)$");
    private static final String[] DIFFS = {"easy", "normal", "hard", "extreme", "encore"};
    private static final Set<String> BAD_EXTS = new HashSet<>(Arrays.asList(
            "dll", "asi", "exe", "dylib", "so", "nro", "nso", "ips", "pchtxt", "cmd", "bat", "ps1", "sh", "py", "jar", "dex", "apk"));

    private static final Map<Integer, Integer> DSC_LENGTHS = new HashMap<>();
    static {
        DSC_LENGTHS.put(0, 0);
        DSC_LENGTHS.put(1, 1);
        DSC_LENGTHS.put(4, 2);
        DSC_LENGTHS.put(6, 7);
        DSC_LENGTHS.put(14, 1);
        DSC_LENGTHS.put(24, 2);
        DSC_LENGTHS.put(25, 0);
        DSC_LENGTHS.put(32, 0);
        DSC_LENGTHS.put(58, 1);
        DSC_LENGTHS.put(67, 1);
        DSC_LENGTHS.put(68, 1);
    }

    private GameModPcSongConverter() {}

    /** Locate the package root containing rom/mod_pv_db.txt (unwrapping up to 3 wrapper directories). */
    static Path findPackageRoot(Path dir) throws IOException {
        Path cur = dir.toRealPath();
        for (int depth = 0; depth <= 3; depth++) {
            if (Files.isRegularFile(cur.resolve("rom/mod_pv_db.txt"), NOFOLLOW_LINKS)) {
                return cur;
            }
            if (depth == 3) return null;
            List<Path> subdirs = new ArrayList<>();
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(cur)) {
                for (Path child : ds) {
                    String n = child.getFileName().toString();
                    if (n.equals("__MACOSX") || n.equals(".DS_Store") || n.startsWith("._")) continue;
                    if (Files.isDirectory(child, NOFOLLOW_LINKS)) subdirs.add(child);
                }
            }
            if (subdirs.size() != 1) return null;
            cur = subdirs.get(0);
        }
        return null;
    }

    static boolean isPcSongPackage(Path dir) {
        try {
            return findPackageRoot(dir) != null;
        } catch (IOException ignored) {
            return false;
        }
    }

    /**
     * Converts a raw PC movie-only song folder into a clean Switch LayeredFS romfs directory
     * at {@code outRomfs}. Throws a clear IOException on unsupported scripts, executables,
     * encrypted/unsupported videos, or PV ID conflicts against the stock game RomFS.
     */
    static int convert(Path sourceDir, RomFsReader.Lookup base, Path outRomfs, VideoConverter video) throws IOException {
        Path root = findPackageRoot(sourceDir);
        if (root == null) throw new GameModAnalysis.Problem(GameModAnalysis.Kind.UNSUPPORTED, "Missing rom/mod_pv_db.txt");
        GameModStore.log("STEP", "PC song converter: scanning " + root.getFileName());

        // Scan files, reject executables/plugins, collect rom/ assets.
        Map<String, Path> romFiles = new TreeMap<>();
        try (var s = Files.walk(root)) {
            Iterator<Path> it = s.iterator();
            while (it.hasNext()) {
                Path p = it.next();
                if (p.equals(root) || Files.isDirectory(p, NOFOLLOW_LINKS)) continue;
                String rel = root.relativize(p).toString().replace('\\', '/');
                if (rel.contains("__MACOSX/") || rel.startsWith("._") || rel.endsWith(".DS_Store") || rel.contains("/._")) continue;
                if (!Files.isRegularFile(p, NOFOLLOW_LINKS)) throw new IOException("Special file in PC Mod: " + rel);
                String ext = extOf(rel);
                if (BAD_EXTS.contains(ext)) {
                    throw new GameModAnalysis.Problem(GameModAnalysis.Kind.WINDOWS_ONLY,
                            "Unsupported executable/plugin in PC Mod: " + rel);
                }
                if (rel.startsWith("rom/")) {
                    if (rel.startsWith("rom/photo_print/") || rel.endsWith(".bak")
                            || rel.endsWith("未汉化.txt") || rel.equals("rom/lyrics.txt")) {
                        continue;
                    }
                    romFiles.put(rel, p);
                }
            }
        }
        if (!romFiles.containsKey("rom/mod_pv_db.txt") || !romFiles.containsKey("rom/2d/mod_spr_db.bin")) {
            throw new GameModAnalysis.Problem(GameModAnalysis.Kind.UNSUPPORTED,
                    "PC song pack requires rom/mod_pv_db.txt and rom/2d/mod_spr_db.bin");
        }

        // Parse mod_pv_db.txt (ignoring duplicate trailing overrides cleanly like readProps).
        Map<String, String> pv = GameModFormats.readProps(Files.readAllBytes(romFiles.get("rom/mod_pv_db.txt")));
        SortedSet<Integer> ids = new TreeSet<>();
        for (String key : pv.keySet()) {
            int dot = key.indexOf('.');
            String head = dot >= 0 ? key.substring(0, dot) : key;
            Matcher m = PV_HEAD.matcher(head);
            if (!m.matches()) continue;
            int id = Integer.parseInt(m.group(1));
            if (id < 1 || id > M39SongProfiles.MAX_ID) {
                throw new IOException("PV number out of range: " + id);
            }
            ids.add(id);
        }
        if (ids.isEmpty()) throw new IOException("No PV entries found in rom/mod_pv_db.txt");
        if (ids.size() > 128) throw new IOException("Too many songs in one PC pack (" + ids.size() + " > 128)");
        GameModStore.log("INFO", "Found " + ids.size() + " song(s): PV " + ids.first() + ".." + ids.last());

        // Optional paired fontmap merge (keep base glyphs + all chars used in mod_pv_db.txt).
        boolean hasFont = romFiles.containsKey("rom/fontmap.farc")
                && romFiles.containsKey("rom/2d/spr_fnt_36.farc")
                && romFiles.containsKey("rom/2d/spr_fnt_bold36.farc");
        if (hasFont) {
            GameModStore.log("INFO", "Pairing fontmap.farc with game RomFS...");
            List<GameModFarc.Block> srcBlocks = GameModFarc.read(Files.readAllBytes(romFiles.get("rom/fontmap.farc")));
            if (srcBlocks.size() != 1) throw new IOException("Unsupported fontmap.farc entry count");
            Set<Integer> required = new HashSet<>();
            for (Map.Entry<String, String> e : pv.entrySet()) {
                String k = e.getKey();
                if (!k.contains("song_name") && !k.contains("lyric.") && !k.contains("songinfo")) continue;
                String v = e.getValue();
                for (int i = 0; i < v.length(); i++) {
                    char ch = v.charAt(i);
                    if (ch >= 32 && ch != 127) required.add((int) ch);
                }
            }
            int pairedCount = 0;
            for (String fmp : base.listFiles("rom_")) {
                if (!fmp.endsWith("/rom/fontmap.farc")) continue;
                try {
                    List<GameModFarc.Block> baseBlocks = GameModFarc.read(base.read(fmp));
                    if (baseBlocks.size() != 1 || !baseBlocks.get(0).name.equals(srcBlocks.get(0).name)) continue;
                    byte[] merged = GameModFormats.pairedFontMap(baseBlocks.get(0).data, srcBlocks.get(0).data, required);
                    byte[] farc = GameModFarc.encodeFArC(Collections.singletonList(new GameModFarc.Block(baseBlocks.get(0).name, merged)));
                    writeOut(outRomfs, fmp, farc);
                    pairedCount++;
                    GameModStore.log("INFO", "Paired fontmap: " + fmp);
                } catch (IOException fontErr) {
                    GameModStore.log("WARN", "Skipped fontmap pairing for " + fmp + ": " + fontErr.getMessage());
                }
            }
            if (pairedCount > 0) {
                for (String fnt : new String[]{"rom/2d/spr_fnt_36.farc", "rom/2d/spr_fnt_bold36.farc"}) {
                    copyOut(romFiles.get(fnt), outRomfs, "rom_switch/" + fnt);
                }
            } else {
                hasFont = false;
            }
        }

        // Load base sprite DBs to find max set/member IDs and avoid collisions.
        List<String> baseSprDbs = new ArrayList<>();
        Set<Integer> usedSets = new HashSet<>(), usedMembers = new HashSet<>();
        for (String rel : base.listFiles("rom_")) {
            if (!rel.endsWith("/2d/spr_db.bin") || !GameModSprites.registry(rel)) continue;
            baseSprDbs.add(rel);
            for (GameModFormats.SpriteSet row : GameModFormats.readSprites(base.read(rel))) {
                if (row.id >= 0 && row.id < 0x10000000) usedSets.add(row.id);
                for (GameModFormats.Sprite mb : row.members) {
                    if (mb.id >= 0 && mb.id < 0x10000000) usedMembers.add(mb.id);
                }
            }
        }
        int nextSet = usedSets.stream().mapToInt(Integer::intValue).max().orElse(0) + 1;
        int nextMember = usedMembers.stream().mapToInt(Integer::intValue).max().orElse(0) + 1;

        List<GameModFormats.SpriteSet> modSprites = GameModFormats.readSprites(Files.readAllBytes(romFiles.get("rom/2d/mod_spr_db.bin")));
        Map<String, GameModFormats.SpriteSet> modSprByName = new HashMap<>();
        for (GameModFormats.SpriteSet s : modSprites) modSprByName.put(s.name, s);

        List<GameModFormats.SpriteSet> selectedSets = new ArrayList<>();
        Map<Integer, Integer> spriteSetIdMap = new HashMap<>();
        Map<Integer, Object[]> smallCovers = new LinkedHashMap<>(); // id -> {SpritePayload, jacketIdx}
        Set<String> convertedMovies = new HashSet<>();
        Set<String> copiedAudio = new HashSet<>();
        Set<String> copiedSpriteArchives = new HashSet<>();
        int movieSongs = 0, stage3dSongs = 0;

        int songIndex = 0;
        for (int id : ids) {
            songIndex++;
            String idStr = id < 1000 ? String.format(Locale.ROOT, "%03d", id) : String.valueOf(id);
            String prefix = "pv_" + idStr + ".";
            String songName = pv.getOrDefault(prefix + "song_name", "PV " + id);

            boolean inferMovie = pv.get(prefix + "movie_pv_type") == null
                    && "FRONT".equals(pv.get(prefix + "movie_surface"));
            boolean movieOnly = "ONLY".equals(pv.get(prefix + "movie_pv_type")) || inferMovie;
            String declaredMovie = pv.get(prefix + "movie_file_name");
            String mainAudio = pv.get(prefix + "song_file_name");
            if (mainAudio == null || !romFiles.containsKey(mainAudio)) {
                throw new IOException("PV " + id + " missing song_file_name: " + mainAudio);
            }
            if (movieOnly && declaredMovie == null) {
                throw new IOException("PV " + id + " missing movie_file_name");
            }
            GameModStore.log("STEP", "[" + songIndex + "/" + ids.size() + "] PV " + id
                    + (movieOnly ? " [MV]: " : " [3D]: ") + songName);

            // Validate and copy DSC charts.
            int chartCount = 0;
            for (String diff : DIFFS) {
                String stem = prefix + "difficulty." + diff + ".";
                int count = parseIntOrZero(pv.get(stem + "length"));
                if (count < 0 || count > 4) throw new IOException("Invalid difficulty count for PV " + id);
                for (int j = 0; j < count; j++) {
                    String skey = stem + j + ".script_file_name";
                    String spath = pv.get(skey);
                    if (spath == null || !romFiles.containsKey(spath) || !spath.startsWith("rom/script/") || !spath.endsWith(".dsc")) {
                        throw new IOException("Missing or invalid DSC script for PV " + id + ": " + spath);
                    }
                    byte[] rawDsc = Files.readAllBytes(romFiles.get(spath));
                    if (movieOnly) {
                        byte[] checked = validateAndNormalizeMovieChart(rawDsc, inferMovie);
                        writeOut(outRomfs, "rom_switch/" + spath, checked);
                        pv.put(stem + j + ".script_format", "0x14050921");
                    } else {
                        validateStageChartHeader(rawDsc, spath);
                        writeOut(outRomfs, "rom_switch/" + spath, rawDsc);
                    }
                    chartCount++;
                }
            }
            if (chartCount == 0) throw new IOException("PV " + id + " has no active charts");

            // Copy primary & another_song OGG tracks.
            for (Map.Entry<String, String> e : pv.entrySet()) {
                if (e.getKey().startsWith(prefix) && e.getKey().endsWith("song_file_name")) {
                    String audio = e.getValue();
                    if (!audio.startsWith("rom/sound/song/") || !audio.endsWith(".ogg") || !romFiles.containsKey(audio)) {
                        throw new IOException("Missing or unsupported audio: " + audio);
                    }
                    if (copiedAudio.add(audio)) {
                        copyOut(romFiles.get(audio), outRomfs, "rom_switch/" + audio);
                    }
                }
            }

            if (declaredMovie != null && !declaredMovie.isEmpty()) {
                String movieRel = resolveMovieInput(declaredMovie, romFiles.keySet());
                String outMovieRel = stripExt(movieRel) + ".mp4";
                if (convertedMovies.add(outMovieRel)) {
                    Path outMovie = outRomfs.resolve("rom_switch/" + outMovieRel);
                    if (movieRel.endsWith(".usm")) {
                        video.convert(romFiles.get(movieRel), outMovie);
                    } else if (movieRel.endsWith(".mp4")) {
                        copyOut(romFiles.get(movieRel), outRomfs, "rom_switch/" + outMovieRel);
                    } else {
                        throw new IOException("Unsupported movie format: " + movieRel);
                    }
                }
                pv.put(prefix + "movie_file_name", outMovieRel);
            }

            if (movieOnly) {
                movieSongs++;
                if (inferMovie) pv.put(prefix + "movie_pv_type", "ONLY");
                // Apply Switch movie-only performer setup (matches stock PV 430 / Switch-iOS PCSongConverter).
                pv.keySet().removeIf(k -> k.startsWith(prefix + "field.") || k.startsWith(prefix + "motion.")
                        || k.startsWith(prefix + "motion2P.") || k.startsWith(prefix + "performer."));
                pv.put(prefix + "field.01.stage", "STGTST");
                pv.put(prefix + "field.length", "1");
                pv.put(prefix + "motion.00", "CMN_MRA00_13_01");
                pv.put(prefix + "motion2P.00", "CMN_MRA00_13_01");
                pv.put(prefix + "performer.0.chara", "MIK");
                pv.put(prefix + "performer.0.pv_costume", "1");
                pv.put(prefix + "performer.0.type", "VOCAL");
                pv.put(prefix + "performer.num", "1");
                pv.put(prefix + "is_old_pv", "1");
            } else {
                stage3dSongs++;
            }

            // Load and remap song cover sprite set (SPR_SEL_PV*).
            String sprName = "SPR_SEL_PV" + idStr;
            GameModFormats.SpriteSet srcRow = modSprByName.get(sprName);
            if (srcRow == null) throw new IOException("Missing sprite entry " + sprName + " in mod_spr_db.bin");
            GameModFormats.SpriteSet row = srcRow.copy();
            String archRel = "rom/2d/" + stripExt(row.file) + ".farc";
            Path archPath = romFiles.get(archRel);
            if (archPath == null) throw new IOException("Missing song cover archive: " + archRel);
            List<GameModFarc.Block> blks = GameModFarc.read(Files.readAllBytes(archPath));
            if (blks.size() != 1) throw new IOException("Multi-entry cover archive: " + archRel);
            GameModFormats.SpritePayload payload = new GameModFormats.SpritePayload(blks.get(0).data);

            int coverIdx = -1, jacketIdx = -1;
            for (GameModFormats.Sprite mb : row.members) {
                if (mb.texture) continue;
                if (mb.name.endsWith("_SONG_BG" + idStr)) coverIdx = mb.index;
                if (mb.name.endsWith("_SONG_JK" + idStr)) jacketIdx = mb.index;
            }
            if (coverIdx < 0 || coverIdx >= payload.sprites.size()) {
                throw new IOException("Missing SONG_BG" + idStr + " in " + archRel);
            }
            if (jacketIdx < 0 || jacketIdx >= payload.sprites.size()) jacketIdx = coverIdx;
            smallCovers.put(id, new Object[]{payload, jacketIdx});

            int oldSetId = row.id;
            while (usedSets.contains(nextSet)) nextSet++;
            row.id = nextSet++;
            usedSets.add(row.id);
            spriteSetIdMap.put(oldSetId, row.id);
            for (GameModFormats.Sprite mb : row.members) {
                while (usedMembers.contains(nextMember)) nextMember++;
                mb.id = nextMember++;
                usedMembers.add(mb.id);
                if (mb.id >= 65536) throw new IOException("Sprite member ID overflow");
            }
            selectedSets.add(row);
            copiedSpriteArchives.add(archRel);
            copyOut(archPath, outRomfs, "rom_switch/" + archRel);
        }

        // Preserve any extra non-cover sprite sets (e.g. SPR_GAM_PV* used by AET effects).
        for (GameModFormats.SpriteSet srcRow : modSprites) {
            if (srcRow.name.startsWith("SPR_SEL_PV")) continue;
            String archRel = "rom/2d/" + stripExt(srcRow.file) + ".farc";
            Path archPath = romFiles.get(archRel);
            if (archPath == null) continue;
            GameModFormats.SpriteSet row = srcRow.copy();
            int oldSetId = row.id;
            if (row.id >= 0 && !usedSets.contains(row.id)) {
                usedSets.add(row.id);
            } else {
                while (usedSets.contains(nextSet)) nextSet++;
                row.id = nextSet++;
                usedSets.add(row.id);
                spriteSetIdMap.put(oldSetId, row.id);
            }
            for (GameModFormats.Sprite mb : row.members) {
                if (mb.id >= 0 && mb.id < 65536 && !usedMembers.contains(mb.id)) {
                    usedMembers.add(mb.id);
                } else {
                    while (usedMembers.contains(nextMember)) nextMember++;
                    mb.id = nextMember++;
                    usedMembers.add(mb.id);
                    if (mb.id >= 65536) throw new IOException("Sprite member ID overflow");
                }
            }
            selectedSets.add(row);
            if (copiedSpriteArchives.add(archRel)) {
                copyOut(archPath, outRomfs, "rom_switch/" + archRel);
            }
        }

        // Merge SPR_SEL_PVTMB thumbnail atlas + write spr_db.bin across all base Switch/DLC18/PS4 namespaces.
        GameModStore.log("INFO", "Building SPR_SEL_PVTMB & spr_db.bin across " + baseSprDbs.size() + " namespace(s)...");
        Map<String, Integer> smallMemberIds = new HashMap<>();
        for (String sprDbRel : baseSprDbs) {
            List<GameModFormats.SpriteSet> baseRows = GameModFormats.readSprites(base.read(sprDbRel));
            String dir = dirOf(sprDbRel);
            String tmbRel = dir + "/spr_sel_pvtmb.farc";
            List<GameModFormats.SpriteSet> merged = new ArrayList<>(baseRows);
            Map<String, Integer> idxByName = new HashMap<>();
            for (int i = 0; i < merged.size(); i++) idxByName.put(merged.get(i).name, i);

            for (GameModFormats.SpriteSet s : selectedSets) {
                if (idxByName.containsKey(s.name)) {
                    throw new GameModAnalysis.Problem(GameModAnalysis.Kind.CONFLICT, "Sprite set already exists in base: " + s.name);
                }
                idxByName.put(s.name, merged.size());
                merged.add(s);
            }

            if (base.exists(tmbRel)) {
                List<GameModFarc.Block> tmbBlks = GameModFarc.read(base.read(tmbRel));
                if (tmbBlks.size() == 1) {
                    GameModFormats.SpritePayload tmbPayload = new GameModFormats.SpritePayload(tmbBlks.get(0).data);
                    byte[] displayLike = tmbPayload.sprites.isEmpty() ? null : tmbPayload.sprites.get(0);
                    Integer tmbPos = idxByName.get("SPR_SEL_PVTMB");
                    if (tmbPos != null) {
                        GameModFormats.SpriteSet tmbRow = merged.get(tmbPos).copy();
                        Set<String> existingNames = new HashSet<>();
                        for (GameModFormats.Sprite mb : tmbRow.members) existingNames.add(mb.name);
                        for (int id : ids) {
                            String idStr = id < 1000 ? String.format(Locale.ROOT, "%03d", id) : String.valueOf(id);
                            String spLabel = "SPR_SEL_PVTMB_" + idStr;
                            if (existingNames.contains(spLabel)) continue;
                            Object[] srcInfo = smallCovers.get(id);
                            GameModFormats.SpritePayload srcPayload = (GameModFormats.SpritePayload) srcInfo[0];
                            int jkIdx = (Integer) srcInfo[1];
                            int texIdx = tmbPayload.textures.size();
                            int pos = tmbPayload.add(srcPayload, jkIdx, idStr, "PJDV_" + id + "_", displayLike);
                            String txLabel = "SPRTEX_SEL_PVTMB_PJDV_" + id + "_0";
                            Integer txIdObj = smallMemberIds.get(txLabel);
                            int txId;
                            if (txIdObj != null) {
                                txId = txIdObj;
                            } else {
                                while (usedMembers.contains(nextMember)) nextMember++;
                                txId = nextMember++;
                                smallMemberIds.put(txLabel, txId);
                            }
                            usedMembers.add(txId);
                            Integer spIdObj = smallMemberIds.get(spLabel);
                            int spId;
                            if (spIdObj != null) {
                                spId = spIdObj;
                            } else {
                                while (usedMembers.contains(nextMember)) nextMember++;
                                spId = nextMember++;
                                smallMemberIds.put(spLabel, spId);
                            }
                            usedMembers.add(spId);
                            tmbRow.members.add(new GameModFormats.Sprite(txId, txLabel, texIdx, true));
                            tmbRow.members.add(new GameModFormats.Sprite(spId, spLabel, pos, false));
                            existingNames.add(txLabel);
                            existingNames.add(spLabel);
                        }
                        merged.set(tmbPos, tmbRow);
                        writeOut(outRomfs, tmbRel, GameModFarc.encodeFArC(
                                Collections.singletonList(new GameModFarc.Block(tmbBlks.get(0).name, tmbPayload.encode()))));
                    }
                }
            }
            byte[] sprOut = GameModFormats.writeSprites(merged);
            writeOut(outRomfs, sprDbRel, sprOut);
            // Base game.romfs does not include DLC 36's dlc18/rom/2d/spr_db.bin; emit it from
            // rom_switch so GameModLayers.syncDlcMirrors() patches 0100F3100DA47024 automatically.
            if ("rom_switch/rom/2d/spr_db.bin".equals(sprDbRel)
                    && !baseSprDbs.contains("rom_switch_dlc/dlc18/rom/2d/spr_db.bin")) {
                writeOut(outRomfs, "rom_switch_dlc/dlc18/rom/2d/spr_db.bin", sprOut);
            }
        }

        // Optional mod_pv_field.txt merge (externalized field.* definitions used by EdenXPack/EdenEditPVPack).
        if (romFiles.containsKey("rom/mod_pv_field.txt")) {
            Map<String, String> fieldProps = GameModFormats.readProps(Files.readAllBytes(romFiles.get("rom/mod_pv_field.txt")));
            String baseFieldRel = findBaseFile(base, "/rom/pv_field.txt");
            if (baseFieldRel != null) {
                Map<String, String> mergedField = GameModFormats.readProps(base.read(baseFieldRel));
                mergedField.putAll(fieldProps);
                writeOut(outRomfs, baseFieldRel, GameModFormats.writeProps(mergedField, false));
                GameModStore.log("INFO", "Merged pv_field.txt: +" + fieldProps.size() + " key(s)");
            } else {
                // Fallback when base RomFS has no standalone pv_field.txt: fold field.* entries into pv_db.txt.
                pv.putAll(fieldProps);
                GameModStore.log("INFO", "Folded mod_pv_field.txt into pv_db.txt: +" + fieldProps.size() + " key(s)");
            }
        }

        // Merge pv_db.txt and gm_pv_list_tbl.farc across base namespaces.
        boolean wrotePvDb = false, wrotePlaylist = false;
        for (String rel : base.listFiles("rom_")) {
            if (rel.endsWith("/rom/pv_db.txt")) {
                Map<String, String> merged = GameModFormats.readProps(base.read(rel));
                for (int id : ids) {
                    String prefix = "pv_" + (id < 1000 ? String.format(Locale.ROOT, "%03d", id) : String.valueOf(id)) + ".";
                    for (String k : merged.keySet()) {
                        if (k.startsWith(prefix)) {
                            throw new GameModAnalysis.Problem(GameModAnalysis.Kind.CONFLICT,
                                    "PV " + id + " already exists in stock game database");
                        }
                    }
                }
                merged.putAll(pv);
                writeOut(outRomfs, rel, GameModFormats.writeProps(merged, false));
                wrotePvDb = true;
            } else if (rel.endsWith("/rom/gm_pv_list_tbl.farc")) {
                List<GameModFarc.Block> blks = GameModFarc.read(base.read(rel));
                List<GameModFarc.Block> outBlks = new ArrayList<>();
                for (GameModFarc.Block blk : blks) {
                    Map<String, String> d = GameModFormats.readProps(blk.data);
                    List<Map<String, String>> rows = GameModFormats.group(d, "pv_list");
                    Map<String, String> template = null;
                    for (Map<String, String> r : rows) {
                        if ("2".equals(r.get("id"))) { template = r; break; }
                    }
                    if (template == null) throw new IOException("Missing template PV 2 in " + rel);
                    for (int id : ids) {
                        String idPlain = String.valueOf(id);
                        String idPad = id < 1000 ? String.format(Locale.ROOT, "%03d", id) : idPlain;
                        for (Map<String, String> r : rows) {
                            if (idPlain.equals(r.get("id"))) {
                                throw new GameModAnalysis.Problem(GameModAnalysis.Kind.CONFLICT,
                                        "PV " + id + " already exists in gm_pv_list_tbl.farc");
                            }
                        }
                        Map<String, String> row = new LinkedHashMap<>(template);
                        row.put("id", idPlain);
                        row.put("name", pv.getOrDefault("pv_" + idPad + ".song_name", "PV " + id));
                        row.put("ignore", "0");
                        for (String diff : DIFFS) {
                            String dp = diff + ".";
                            row.keySet().removeIf(k -> k.startsWith(dp));
                            int cnt = parseIntOrZero(pv.get("pv_" + idPad + ".difficulty." + diff + ".length"));
                            row.put(dp + "length", String.valueOf(cnt));
                            for (int j = 0; j < cnt; j++) {
                                row.put(dp + j + ".edition", String.valueOf(j));
                                row.put(dp + j + ".ver", "1");
                                row.put(dp + j + ".st_day", "1");
                                row.put(dp + j + ".st_month", "1");
                                row.put(dp + j + ".st_year", "2000");
                                row.put(dp + j + ".ed_day", "1");
                                row.put(dp + j + ".ed_month", "1");
                                row.put(dp + j + ".ed_year", "2099");
                            }
                        }
                        rows.add(row);
                    }
                    outBlks.add(new GameModFarc.Block(blk.name,
                            GameModFormats.writeProps(GameModFormats.setGroup(d, "pv_list", rows, "pv_list.data_list.length"), false)));
                    wrotePlaylist = true;
                }
                writeOut(outRomfs, rel, GameModFarc.encodeFArC(outBlks));
            }
        }
        if (!wrotePvDb || !wrotePlaylist) throw new IOException("Base game.romfs missing pv_db.txt or gm_pv_list_tbl.farc");

        // Merge incremental 3D stage registries (obj_db, tex_db, aet_db, auth_3d_db, stage_data)
        // and stream-copy 3D asset archives without loading huge .farc files into memory.
        if (stage3dSongs > 0 || hasAny3dModDb(romFiles)) {
            mergeStage3dRegistries(romFiles, base, outRomfs, spriteSetIdMap);
            copyStage3dAssets(romFiles, outRomfs);
        }

        GameModStore.log("OK", "Converted " + ids.size() + " PC song(s) ("
                + movieSongs + " MV, " + stage3dSongs + " 3D) to Switch LayeredFS");
        return ids.size();
    }

    private static boolean hasAny3dModDb(Map<String, Path> romFiles) {
        return romFiles.containsKey("rom/objset/mod_obj_db.bin")
                || romFiles.containsKey("rom/objset/mod_tex_db.bin")
                || romFiles.containsKey("rom/2d/mod_aet_db.bin")
                || romFiles.containsKey("rom/auth_3d/mod_auth_3d_db.bin")
                || romFiles.containsKey("rom/rob/mod_mot_db.farc")
                || romFiles.containsKey("rom/mod_stage_data.bin");
    }

    private static void mergeStage3dRegistries(Map<String, Path> romFiles, RomFsReader.Lookup base,
                                               Path outRomfs, Map<Integer, Integer> spriteSetIdMap) throws IOException {
        Map<Integer, Integer> objectIdMap = new HashMap<>();
        Map<Integer, Integer> textureIdMap = new HashMap<>();

        if (romFiles.containsKey("rom/objset/mod_obj_db.bin")) {
            List<GameModFormats.ObjectSet> modObjs = GameModFormats.readObjects(Files.readAllBytes(romFiles.get("rom/objset/mod_obj_db.bin")));
            String baseRel = findBaseFile(base, "/rom/objset/obj_db.bin");
            if (baseRel == null) throw new IOException("Base game.romfs missing obj_db.bin");
            List<GameModFormats.ObjectSet> merged = new ArrayList<>(GameModFormats.readObjects(base.read(baseRel)));
            Set<Integer> usedSetIds = new HashSet<>(), usedObjIds = new HashSet<>();
            Set<String> usedNames = new HashSet<>();
            for (GameModFormats.ObjectSet s : merged) {
                usedSetIds.add(s.id);
                usedNames.add(s.name);
                for (GameModFormats.Named o : s.objects) usedObjIds.add(o.id);
            }
            int nextSet = 1, nextObj = 1;
            for (GameModFormats.ObjectSet s : merged) {
                if (s.id >= nextSet) nextSet = s.id + 1;
                for (GameModFormats.Named o : s.objects) if (o.id >= nextObj) nextObj = o.id + 1;
            }
            for (GameModFormats.ObjectSet raw : modObjs) {
                if (usedNames.contains(raw.name)) continue;
                GameModFormats.ObjectSet copy = raw.copy();
                int oldSet = copy.id;
                if (copy.id < 0 || copy.id >= 65536 || usedSetIds.contains(copy.id)) {
                    while (usedSetIds.contains(nextSet)) nextSet++;
                    copy.id = nextSet++;
                    objectIdMap.put(oldSet, copy.id);
                }
                usedSetIds.add(copy.id);
                usedNames.add(copy.name);
                for (GameModFormats.Named o : copy.objects) {
                    if (o.id < 0 || o.id >= 65536 || usedObjIds.contains(o.id)) {
                        while (usedObjIds.contains(nextObj)) nextObj++;
                        o.id = nextObj++;
                    }
                    usedObjIds.add(o.id);
                }
                merged.add(copy);
            }
            writeOut(outRomfs, baseRel, GameModFormats.writeObjects(merged));
            GameModStore.log("INFO", "Merged obj_db.bin: +" + modObjs.size() + " object set(s)");
        }

        if (romFiles.containsKey("rom/objset/mod_tex_db.bin")) {
            List<GameModFormats.Named> modTex = GameModFormats.readTextures(Files.readAllBytes(romFiles.get("rom/objset/mod_tex_db.bin")));
            String baseRel = findBaseFile(base, "/rom/objset/tex_db.bin");
            if (baseRel == null) throw new IOException("Base game.romfs missing tex_db.bin");
            List<GameModFormats.Named> merged = new ArrayList<>(GameModFormats.readTextures(base.read(baseRel)));
            Set<Integer> usedIds = new HashSet<>();
            Set<String> usedNames = new HashSet<>();
            int nextTex = 1;
            for (GameModFormats.Named t : merged) {
                usedIds.add(t.id);
                usedNames.add(t.name);
                if (t.id >= nextTex && t.id < 0x10000000) nextTex = t.id + 1;
            }
            for (GameModFormats.Named t : modTex) {
                if (usedNames.contains(t.name)) continue;
                int tid = t.id;
                if (tid < 0 || usedIds.contains(tid)) {
                    while (usedIds.contains(nextTex)) nextTex++;
                    tid = nextTex++;
                    textureIdMap.put(t.id, tid);
                }
                usedIds.add(tid);
                usedNames.add(t.name);
                merged.add(new GameModFormats.Named(tid, t.name));
            }
            writeOut(outRomfs, baseRel, GameModFormats.writeTextures(merged));
            GameModStore.log("INFO", "Merged tex_db.bin: +" + modTex.size() + " texture(s)");
        }

        if (romFiles.containsKey("rom/2d/mod_aet_db.bin")) {
            List<GameModFormats.Animation> modAet = GameModFormats.readAnimations(Files.readAllBytes(romFiles.get("rom/2d/mod_aet_db.bin")));
            String baseRel = findBaseFile(base, "/rom/2d/aet_db.bin");
            if (baseRel == null) throw new IOException("Base game.romfs missing aet_db.bin");
            List<GameModFormats.Animation> merged = new ArrayList<>(GameModFormats.readAnimations(base.read(baseRel)));
            Set<Integer> usedIds = new HashSet<>(), usedMemberIds = new HashSet<>();
            Set<String> usedNames = new HashSet<>();
            for (GameModFormats.Animation a : merged) {
                usedIds.add(a.id);
                usedNames.add(a.name);
                for (GameModFormats.Sprite mb : a.members) usedMemberIds.add(mb.id);
            }
            for (GameModFormats.Animation raw : modAet) {
                if (usedNames.contains(raw.name)) continue;
                GameModFormats.Animation copy = raw.copy();
                if (!usedIds.add(copy.id)) {
                    throw new GameModAnalysis.Problem(GameModAnalysis.Kind.CONFLICT, "aet_db ID conflict: " + copy.name);
                }
                for (GameModFormats.Sprite mb : copy.members) {
                    if (!usedMemberIds.add(mb.id)) {
                        throw new GameModAnalysis.Problem(GameModAnalysis.Kind.CONFLICT, "aet_db member ID conflict: " + mb.name);
                    }
                }
                Integer mappedSpr = spriteSetIdMap.get(copy.sprite);
                if (mappedSpr != null) copy.sprite = mappedSpr;
                usedNames.add(copy.name);
                merged.add(copy);
            }
            writeOut(outRomfs, baseRel, GameModFormats.writeAnimations(merged));
            GameModStore.log("INFO", "Merged aet_db.bin: +" + modAet.size() + " AET set(s)");
        }

        if (romFiles.containsKey("rom/auth_3d/mod_auth_3d_db.bin")) {
            Map<String, String> modAuth = GameModFormats.readProps(Files.readAllBytes(romFiles.get("rom/auth_3d/mod_auth_3d_db.bin")));
            String baseRel = findBaseFile(base, "/rom/auth_3d/auth_3d_db.bin");
            if (baseRel == null) throw new IOException("Base game.romfs missing auth_3d_db.bin");
            Map<String, String> baseAuth = GameModFormats.readProps(base.read(baseRel));
            boolean hasMax = baseAuth.remove("uid.max") != null;
            List<Map<String, String>> cats = new ArrayList<>(GameModFormats.group(baseAuth, "category"));
            List<Map<String, String>> uids = new ArrayList<>(GameModFormats.group(baseAuth, "uid"));
            Map<String, Map<String, String>> catByName = new HashMap<>();
            for (Map<String, String> c : cats) if (c.get("value") != null) catByName.put(c.get("value"), c);

            for (Map<String, String> c : GameModFormats.group(modAuth, "category")) {
                String val = c.get("value");
                if (val == null || catByName.containsKey(val)) continue;
                catByName.put(val, c);
                cats.add(c);
            }
            int addedUids = 0;
            for (Map<String, String> u : GameModFormats.group(modAuth, "uid")) {
                int targetIdx = parseIntOrZero(u.get("org_uid"));
                if (targetIdx < 0 || targetIdx > 65535) {
                    throw new IOException("auth_3d org_uid out of range: " + u.get("org_uid"));
                }
                while (uids.size() <= targetIdx) {
                    uids.add(Collections.singletonMap("value", "D PJDV_UNUSED_" + uids.size()));
                }
                String curVal = uids.get(targetIdx).get("value");
                String blank = "D PJDV_UNUSED_" + targetIdx;
                if (curVal != null && !curVal.equals(blank) && !uids.get(targetIdx).equals(u)) {
                    throw new GameModAnalysis.Problem(GameModAnalysis.Kind.CONFLICT, "auth_3d UID slot occupied: " + targetIdx);
                }
                uids.set(targetIdx, new LinkedHashMap<>(u));
                addedUids++;
            }
            Map<String, String> outAuth = GameModFormats.setGroup(
                    GameModFormats.setGroup(baseAuth, "category", cats, null), "uid", uids, null);
            if (hasMax || addedUids > 0) outAuth.put("uid.max", String.valueOf(uids.size() - 1));
            writeOut(outRomfs, baseRel, GameModFormats.writeProps(outAuth, true));
            GameModStore.log("INFO", "Merged auth_3d_db.bin: +" + addedUids + " UID(s), max=" + (uids.size() - 1));
        }

        if (romFiles.containsKey("rom/rob/mod_mot_db.farc")) {
            List<GameModFarc.Block> modBlks = GameModFarc.read(Files.readAllBytes(romFiles.get("rom/rob/mod_mot_db.farc")));
            if (modBlks.size() != 1) throw new IOException("Unsupported mod_mot_db.farc entry count");
            GameModFormats.Motions modMot = new GameModFormats.Motions(modBlks.get(0).data);
            String baseRel = findBaseFile(base, "/rom/rob/mot_db.farc");
            if (baseRel == null) throw new IOException("Base game.romfs missing mot_db.farc");
            List<GameModFarc.Block> baseBlks = GameModFarc.read(base.read(baseRel));
            if (baseBlks.size() != 1) throw new IOException("Unsupported base mot_db.farc entry count");
            GameModFormats.Motions baseMot = new GameModFormats.Motions(baseBlks.get(0).data);
            Set<Integer> usedIds = new HashSet<>(), usedActionIds = new HashSet<>();
            Set<String> usedNames = new HashSet<>();
            for (GameModFormats.Motions.Row r : baseMot.rows) {
                usedIds.add(r.id);
                usedNames.add(r.name);
                for (GameModFormats.Named en : r.entries) usedActionIds.add(en.id);
            }
            int added = 0;
            for (GameModFormats.Motions.Row r : modMot.rows) {
                if (usedNames.contains(r.name)) continue;
                if (!usedIds.add(r.id)) {
                    throw new GameModAnalysis.Problem(GameModAnalysis.Kind.CONFLICT, "mot_db set ID conflict: " + r.name);
                }
                for (GameModFormats.Named en : r.entries) {
                    if (!usedActionIds.add(en.id)) {
                        throw new GameModAnalysis.Problem(GameModAnalysis.Kind.CONFLICT, "mot_db action ID conflict: " + en.name);
                    }
                }
                baseMot.rows.add(r);
                usedNames.add(r.name);
                added++;
            }
            byte[] encoded = GameModFarc.encodeFArc(Collections.singletonList(
                    new GameModFarc.Block(baseBlks.get(0).name, baseMot.encode())));
            writeOut(outRomfs, baseRel, encoded);
            GameModStore.log("INFO", "Merged mot_db.farc: +" + added + " motion set(s)");
        }

        if (romFiles.containsKey("rom/mod_stage_data.bin")) {
            byte[] modStage = Files.readAllBytes(romFiles.get("rom/mod_stage_data.bin"));
            String baseRel = findBaseFile(base, "/rom/stage_data.bin");
            if (baseRel == null) throw new IOException("Base game.romfs missing stage_data.bin");
            GameModFormats.StageTable table = new GameModFormats.StageTable(base.read(baseRel));
            table.appendAdditive(modStage, objectIdMap, textureIdMap);
            writeOut(outRomfs, baseRel, table.encode());
            GameModStore.log("INFO", "Merged stage_data.bin: +" + GameModFormats.u32(modStage, 0) + " stage(s)");
        }
    }

    private static void copyStage3dAssets(Map<String, Path> romFiles, Path outRomfs) throws IOException {
        int copied = 0;
        for (Map.Entry<String, Path> e : romFiles.entrySet()) {
            String rel = e.getKey();
            String baseName = rel.substring(rel.lastIndexOf('/') + 1);
            if (baseName.startsWith("mod_")) continue;
            if (rel.equals("rom/2d/spr_sel_pvtmb.farc")) continue;
            boolean want = (rel.startsWith("rom/objset/") && rel.endsWith(".farc"))
                    || (rel.startsWith("rom/auth_3d/") && rel.endsWith(".farc"))
                    || (rel.startsWith("rom/rob/") && (rel.endsWith(".farc") || rel.endsWith(".bin")))
                    || (rel.startsWith("rom/2d/aet_") && (rel.endsWith(".bin") || rel.endsWith(".farc")))
                    || rel.startsWith("rom/ibl/")
                    || rel.startsWith("rom/light_param/")
                    || rel.startsWith("rom/material_adjust_param/")
                    || rel.startsWith("rom/pv_param/")
                    || rel.startsWith("rom/pv_expression/")
                    || rel.startsWith("rom/particle/")
                    || rel.startsWith("rom/add_param/")
                    || rel.startsWith("rom/stage_param/");
            if (!want) continue;
            copyOut(e.getValue(), outRomfs, "rom_switch/" + rel);
            copied++;
        }
        GameModStore.log("INFO", "Copied " + copied + " 3D stage/effect asset file(s)");
    }

    private static String findBaseFile(RomFsReader.Lookup base, String suffix) throws IOException {
        for (String rel : base.listFiles("rom_switch/")) {
            if (rel.endsWith(suffix)) return rel;
        }
        for (String rel : base.listFiles("rom_")) {
            if (rel.endsWith(suffix)) return rel;
        }
        return null;
    }

    static void validateStageChartHeader(byte[] input, String path) throws IOException {
        if (input.length < 8 || (input.length % 4) != 0) {
            throw new IOException("Invalid 3D DSC size: " + path);
        }
        int sig = ByteBuffer.wrap(input).order(ByteOrder.LITTLE_ENDIAN).getInt(0);
        if (sig != 0x12020220 && sig != 0x14050921 && sig != 0x15122517) {
            throw new IOException(String.format(Locale.ROOT, "Unsupported 3D DSC format 0x%08x: %s", sig, path));
        }
    }

    private static int allocNext(Set<Integer> used, int start) {
        int v = start;
        while (used.contains(v)) v++;
        return v;
    }

    private static String resolveMovieInput(String declared, Set<String> available) throws IOException {
        if (!declared.startsWith("rom/movie/") || (!declared.endsWith(".usm") && !declared.endsWith(".mp4"))) {
            throw new IOException("Unsupported movie path: " + declared);
        }
        if (available.contains(declared)) return declared;
        if (declared.endsWith(".mp4")) {
            String usm = stripExt(declared) + ".usm";
            if (available.contains(usm)) return usm;
        }
        throw new IOException("Movie file missing: " + declared);
    }

    static byte[] validateAndNormalizeMovieChart(byte[] input, boolean infer) throws IOException {
        if (input.length < 8 || (input.length % 4) != 0) throw new IOException("Invalid DSC size");
        ByteBuffer bb = ByteBuffer.wrap(input).order(ByteOrder.LITTLE_ENDIAN);
        int sig = bb.getInt(0);
        if (sig != 0x12020220 && sig != 0x14050921) {
            throw new IOException(String.format(Locale.ROOT, "Unsupported DSC format 0x%08x", sig));
        }
        byte[] data = input;
        int[] first = {0x12020220, 1, 0, 4, 0, 0, 14, 1};
        boolean normalized = false;
        int[][] prefixes = {
                concatInt(first, new int[]{65, 0}),
                concatInt(first, new int[]{25, 65, 0})
        };
        for (int[] pref : prefixes) {
            if (input.length >= pref.length * 4) {
                boolean match = true;
                for (int i = 0; i < pref.length; i++) {
                    if (bb.getInt(i * 4) != pref[i]) { match = false; break; }
                }
                if (match) {
                    int cutStart = (pref.length - 2) * 4;
                    int cutEnd = pref.length * 4;
                    data = new byte[input.length - 8];
                    System.arraycopy(input, 0, data, 0, cutStart);
                    System.arraycopy(input, cutEnd, data, cutStart, input.length - cutEnd);
                    normalized = true;
                    break;
                }
            }
        }
        if (infer && !normalized) throw new IOException("Cannot infer movie-only DSC prologue");

        ByteBuffer db = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        int at = 4, lastTime = -1;
        boolean ended = false, movie = false, targets = false;
        while (at < data.length) {
            int code = db.getInt(at);
            Integer count = DSC_LENGTHS.get(code);
            if (count == null) {
                throw new IOException("Unsupported DSC opcode " + code + " at byte " + at);
            }
            if (count > (data.length - at - 4) / 4) throw new IOException("Truncated DSC command");
            if (code == 1) {
                int time = db.getInt(at + 4);
                if (time < lastTime || time > 360_000_000) {
                    throw new IOException("DSC timestamp out of order: " + time + " < " + lastTime);
                }
                lastTime = time;
            } else if (code == 67 && db.getInt(at + 4) == 1) {
                movie = true;
            } else if (code == 6) {
                targets = true;
                int t = db.getInt(at + 4);
                if (t < 0 || t > 23) throw new IOException("Unsupported DSC target type: " + t);
            } else if (code == 14) {
                int v = db.getInt(at + 4);
                if (v < 0 || v > 1) throw new IOException("Invalid DSC opcode 14 arg: " + v);
            } else if (code == 4) {
                int a = db.getInt(at + 4), b = db.getInt(at + 8);
                if (a < 0 || a > 5 || b != 0) throw new IOException("Invalid DSC opcode 4 args");
            }
            at += 4 + count * 4;
            if (code == 0) { ended = true; break; }
        }
        if (!ended || (infer && (!movie || !targets))) {
            throw new IOException("Incomplete or non-movie DSC chart");
        }
        return data;
    }

    private static int[] concatInt(int[] a, int[] b) {
        int[] out = new int[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    private static int parseIntOrZero(String s) {
        if (s == null || s.isEmpty()) return 0;
        try { return Integer.parseInt(s.trim()); } catch (NumberFormatException ignored) { return 0; }
    }

    private static void writeOut(Path romfs, String rel, byte[] data) throws IOException {
        Path p = romfs.resolve(rel);
        Files.createDirectories(p.getParent());
        Files.write(p, data, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
    }

    private static void copyOut(Path src, Path romfs, String rel) throws IOException {
        Path p = romfs.resolve(rel);
        Files.createDirectories(p.getParent());
        Files.copy(src, p, StandardCopyOption.REPLACE_EXISTING);
    }

    private static String extOf(String rel) {
        int dot = rel.lastIndexOf('.');
        return dot < 0 ? "" : rel.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private static String stripExt(String rel) {
        int dot = rel.lastIndexOf('.');
        return dot < 0 ? rel : rel.substring(0, dot);
    }

    private static String dirOf(String rel) {
        int slash = rel.lastIndexOf('/');
        return slash < 0 ? "" : rel.substring(0, slash);
    }
}
