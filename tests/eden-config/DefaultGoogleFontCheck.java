package org.pjdv.android;

import java.io.*;
import java.nio.file.*;
import java.util.*;

/** Private local game fixtures only. Compare decoded resources with the Apple port. */
public final class DefaultGoogleFontCheck {
    public static void main(String[] a) throws Exception {
        Path recipes=Paths.get(a[0]), expected=Paths.get(a[2]),stage=Files.createTempDirectory(Paths.get(a[3]),"default-google-");
        List<Path> roots=new ArrayList<>();
        for(int i=4;i<a.length;i++)roots.add(Paths.get(a[i]));
        ScopedGameFont.Sources inputs=path->{
            for(Path root:roots){Path f=root.resolve(path);if(Files.isRegularFile(f))return Files.newInputStream(f);}
            throw new FileNotFoundException(path);
        };
        try(InputStream recipe=Files.newInputStream(recipes.resolve(a[1]+".pfnz"))){
            GoogleFontRecipe.apply(recipe,a[1],inputs,stage);
        }
        ScopedGameFont.verify(stage,a[1],inputs);
        int files=0;
        for(String row:Files.readAllLines(expected.resolve("pjdv-font.tsv")).subList(2,Files.readAllLines(expected.resolve("pjdv-font.tsv")).size())){
            String path=row.split("\t")[0];
            try(InputStream ignore=inputs.openWinning(path)){}catch(FileNotFoundException absent){continue;}
            byte[] actual=Files.readAllBytes(stage.resolve("romfs").resolve(path));
            byte[] gold=Files.readAllBytes(expected.resolve("romfs").resolve(path));
            if(path.endsWith(".farc")){
                Map<String,byte[]> x=GameFontFarc.unpack(actual),y=GameFontFarc.unpack(gold);
                if(!x.keySet().equals(y.keySet()))throw new AssertionError(path+" archive entry names");
                for(String k:x.keySet())compare(path+"/"+k,x.get(k),y.get(k));
            }else compare(path,actual,gold);
            files++;
        }
        System.out.println(a[1]+" verified "+files+" files against Apple output, including default atlas, lyrics, song and costume names.");
        Files.walk(stage).sorted(Comparator.reverseOrder()).forEach(f->{try{Files.delete(f);}catch(IOException e){throw new UncheckedIOException(e);}});
    }
    static void compare(String path,byte[] a,byte[] b) {
        if(!Arrays.equals(a,b)){
            int at=0;while(at<Math.min(a.length,b.length) && a[at]==b[at])at++;
            throw new AssertionError(path+" first difference at "+at+" lengths "+a.length+"/"+b.length);
        }
    }
}
