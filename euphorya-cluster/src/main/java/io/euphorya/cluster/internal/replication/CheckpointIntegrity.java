package io.euphorya.cluster.internal.replication;

import java.io.IOException;
import java.nio.file.Path;
import org.apache.ratis.io.MD5Hash;
import org.apache.ratis.util.MD5FileUtil;

/** Verify both checksum metadata and actual file bytes before restoring any entries. */
public final class CheckpointIntegrity {
    private CheckpointIntegrity() {}
    public static void verify(Path source,MD5Hash expected)throws IOException{
        if(expected==null)throw new IOException("Checkpoint checksum missing");
        MD5FileUtil.verifySavedMD5(source.toFile(),expected);
        if(!expected.equals(MD5FileUtil.computeMd5ForFile(source.toFile())))throw new IOException("Checkpoint payload checksum mismatch");
    }
}
