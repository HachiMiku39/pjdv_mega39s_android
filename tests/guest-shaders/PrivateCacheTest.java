package org.pjdv.android;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/** Uses locally prepared files, never stores game bytecode in the checkout. */
public class PrivateCacheTest {
    public static void main(String[] args) throws Exception {
        Path input=Path.of(args[0]), cache=Files.createTempDirectory(Path.of(args[1]),"shader-test.");
        Path dir=Files.createDirectories(cache.resolve("pjdv-shaders/game-sprites-v1"));
        var held=new boolean[3];
        GuestSpriteShaderStore.Consumer receive=(i,vs,fs,c1)->{
            if (vs==null || fs==null || c1==null) {
                if (vs!=null || fs!=null || c1!=null) throw new AssertionError();
                held[i]=false;
            } else {
                if (c1.length!=256 || vs.length<20 || fs.length<20) throw new AssertionError();
                held[i]=true;
            }
            return true;
        };
        if (GuestSpriteShaderStore.preload(cache.toFile(),receive)!=0) throw new AssertionError();
        for (String name:new String[]{"sprite_pctdn","sprite_pct_movie","sprite_pct2"})
            for (String part:new String[]{"vs.spv","ps.spv","c1.bin"}) {
                String file=name+"-"+part;
                Files.copy(input.resolve(file),dir.resolve(file),StandardCopyOption.REPLACE_EXISTING);
            }
        if (GuestSpriteShaderStore.preload(cache.toFile(),receive)!=7) throw new AssertionError();
        Path part=dir.resolve("sprite_pct_movie-vs.spv");
        byte[] modified=Files.readAllBytes(part);
        modified[modified.length-1]^=1;
        Files.write(part,modified);
        if (GuestSpriteShaderStore.preload(cache.toFile(),receive)!=5 || held[1]) throw new AssertionError();
        Files.delete(dir.resolve("sprite_pct2-c1.bin"));
        if (GuestSpriteShaderStore.preload(cache.toFile(),receive)!=1 || !held[0] || held[2]) throw new AssertionError();
        System.out.println("PASS: verified shader pairs, same-size corruption, missing constants, stale entries cleared");
    }
}
