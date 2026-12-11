package org.pjdv.android;

import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/** Pretranslated, version-specific title shaders from the player's private cache. */
final class GuestSpriteShaderStore {
    private GuestSpriteShaderStore() {}
    private static final String[][] PAIRS = {
        {"sprite_pctdn","01725afce577675f7ea2f0c7f171991be79fe6b7571e88c0373287b7c23f2149","2eaf704909acf697198f29c7909b5d323bc4d5074ca531911d64e5d4e1d88f74","6c58f89d64bd41e87e2452bd849b5bc1822ba9b23ae7e208c209b2e09c4b1ea6"},
        {"sprite_pct_movie","2eaf2d7dd7540c7cf1152a66dec315b5eb19f6e2888372d724b930c0de4ada9a","0ed0e65a36ab492a5fda5b08aa9a54baec9c2f74f207e01bde5d7282e3a71433","f0be48e547d6fea8d81e6f919b7188041f135ae37ba2ac9a021d73e1f4693970"},
        {"sprite_pct2","a524c54c2cdce3b6ff9b64228465a020e7a38eebc374f0cef6f9de3e5f14d1fb","75b97020fd0222fa22f5b80a78bf4387c4ff3df36e56fa8150565fed5bf8de8e","6c58f89d64bd41e87e2452bd849b5bc1822ba9b23ae7e208c209b2e09c4b1ea6"}
    };
    interface Consumer { boolean install(int kind, byte[] vertex, byte[] fragment, byte[] constants); }

    static int preload(File cache, Consumer consumer) {
        File directory = new File(cache,"pjdv-shaders/game-sprites-v1");
        int mask = 0;
        for (int kind=0;kind<PAIRS.length;kind++) {
            String[] pair=PAIRS[kind];
            try {
                byte[] vertex=verified(directory,pair[0]+"-vs.spv",pair[1]);
                byte[] fragment=verified(directory,pair[0]+"-ps.spv",pair[2]);
                byte[] constants=verified(directory,pair[0]+"-c1.bin",pair[3]);
                if (vertex!=null && fragment!=null && constants!=null && consumer.install(kind,vertex,fragment,constants))
                    mask |= 1<<kind;
            } catch (IOException inaccessible) {
                // A cache miss leaves ordinary guest execution available.
            }
            if ((mask & (1<<kind)) == 0) consumer.install(kind,null,null,null);
        }
        return mask;
    }

    private static byte[] verified(File directory,String name,String digest) throws IOException {
        File file=new File(directory,name);
        long length=file.length();
        if (length<20 || length>32768 || (length&3)!=0) return null;
        byte[] bytes=new byte[(int)length];
        try (DataInputStream input=new DataInputStream(new FileInputStream(file))) {
            input.readFully(bytes);
            if (input.read()!=-1) return null;
        }
        byte[] actual;
        try { actual=MessageDigest.getInstance("SHA-256").digest(bytes); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
        for (int i=0;i<actual.length;i++) {
            int expected=Integer.parseInt(digest.substring(i*2,i*2+2),16);
            if ((actual[i]&255)!=expected) return null;
        }
        return bytes;
    }
}
