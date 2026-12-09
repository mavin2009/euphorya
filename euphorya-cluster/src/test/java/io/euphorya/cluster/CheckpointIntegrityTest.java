package io.euphorya.cluster;

import io.euphorya.cluster.internal.replication.CheckpointIntegrity;
import java.io.IOException;
import java.nio.file.*;
import org.apache.ratis.util.MD5FileUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class CheckpointIntegrityTest {
    @TempDir Path directory;
    @Test void payloadMutationCannotPassUnchangedChecksumMetadata()throws Exception{
        Path file=directory.resolve("checkpoint");Files.writeString(file,"valid-header|subject predicate original-value");
        var digest=MD5FileUtil.computeAndSaveMd5ForFile(file.toFile());CheckpointIntegrity.verify(file,digest);
        Files.writeString(file,"valid-header|subject predicate modified-value");
        assertEquals(digest,MD5FileUtil.readStoredMd5ForFile(file.toFile()),"Checksum sidecar is deliberately unchanged");
        var failure=assertThrows(IOException.class,()->CheckpointIntegrity.verify(file,digest));assertTrue(failure.getMessage().contains("payload"));
    }
    @Test void missingOrMismatchedChecksumMetadataFailsClosed()throws Exception{
        Path file=directory.resolve("checkpoint");Files.writeString(file,"payload");
        assertThrows(IOException.class,()->CheckpointIntegrity.verify(file,null));
        var digest=MD5FileUtil.computeMd5ForFile(file.toFile());
        assertThrows(IOException.class,()->CheckpointIntegrity.verify(file,digest));
    }
}
