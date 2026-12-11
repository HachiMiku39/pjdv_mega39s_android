import org.pjdv.android.GameModAnalysis;
import java.nio.file.*;
import java.util.*;
import java.io.*;

/** Reads directory entries, ZIP indexes and small configs. Does not unpack or modify any input. */
public class LocalModCatalogCheck {
    public static void main(String[] args)throws Exception{
        List<Path> inputs=new ArrayList<>();
        try(DirectoryStream<Path> packs=Files.newDirectoryStream(Paths.get(args[0]))){
            for(Path p:packs)if(Files.isDirectory(p,LinkOption.NOFOLLOW_LINKS) && !p.getFileName().toString().startsWith("."))inputs.add(p);
        }
        inputs.sort(Comparator.comparing(Path::toString));
        for(int i=1;i<args.length;i++)inputs.add(Paths.get(args[i]));
        System.out.println("Package\tClassification\tMountable resource count\tMountable resource bytes\tDetail");
        for(Path path:inputs){
            try{
                GameModAnalysis info=GameModAnalysis.inspect(path);
                System.out.println(path+"\t"+info.kind+"\t"+info.assetCount+"\t"+info.assetBytes+"\t"+info.detail);
            }catch(GameModAnalysis.Problem e){System.out.println(path+"\t"+e.kind+"\t0\t0\t"+e.getMessage());}
        }
    }
}
