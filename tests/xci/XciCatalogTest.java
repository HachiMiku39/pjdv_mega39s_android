package org.pjdv.android;

import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

public class XciCatalogTest {
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    private static byte[] directory(String name, long offset, long size) {
        byte[] utf8 = name.getBytes(StandardCharsets.UTF_8);
        ByteBuffer bytes = ByteBuffer.allocate(16 + 64 + utf8.length + 1).order(ByteOrder.LITTLE_ENDIAN);
        bytes.putInt(0x30534648).putInt(1).putInt(utf8.length + 1).putInt(0);
        bytes.putLong(offset).putLong(size);
        bytes.position(80);
        bytes.put(utf8);
        return bytes.array();
    }

    private static void rejects(RandomAccessFile file) throws Exception {
        try {
            XciCatalog.inspect(file.getChannel());
        } catch (XciCatalog.Invalid expected) {
            return;
        }
        throw new AssertionError("Rejected input was accepted");
    }

    private static void fixture() throws Exception {
        Path path = Files.createTempFile("pjdv-dir-", ".xci");
        try (RandomAccessFile file = new RandomAccessFile(path.toFile(), "rw")) {
            long relative = 0x100000009L;
            int root = 0x200;
            byte[] content = directory("content.nca", 0, 4);
            byte[] index = directory("secure", relative, content.length + 4);
            ByteBuffer header = ByteBuffer.allocate(512).order(ByteOrder.LITTLE_ENDIAN);
            header.putInt(0x100, 0x44414548).putLong(0x130, root).putLong(0x138, index.length);
            file.write(header.array());
            file.write(index);
            file.seek(root + index.length + relative);
            file.write(content);
            file.writeInt(0);
            XciCatalog valid = XciCatalog.inspect(file.getChannel());
            check(valid.imageBytes > 0x100000000L && valid.partitions.size() == 1);
            check(valid.directoryBytesRead == 512 + index.length + content.length);
            check(valid.partitions.get(0).ncas == 1 && valid.partitions.get(0).name.equals("secure"));

            file.setLength(file.length() - 1);
            rejects(file);
            file.setLength(file.length() + 1);
            file.seek(root + 16);
            file.writeLong(-1);
            rejects(file);
            file.seek(root);
            file.write(index);
            file.seek(root + 4);
            file.writeInt(-1);
            rejects(file);
        } finally {
            Files.deleteIfExists(path);
        }
        System.out.println("PASS: >4 GiB offsets, bounded reads, truncation, invalid offsets and entry counts");
    }

    public static void main(String[] args) throws Exception {
        fixture();
        if (args.length > 0) {
            try (RandomAccessFile file = new RandomAccessFile(Paths.get(args[0]).toFile(), "r")) {
                XciCatalog game = XciCatalog.inspect(file.getChannel());
                System.out.printf("XCI size=%d metadata_read=%d%n", game.imageBytes, game.directoryBytesRead);
                for (XciCatalog.Partition part : game.partitions) {
                    System.out.printf("%s files=%d nca=%d%n", part.name, part.files, part.ncas);
                }
            }
        }
    }
}
