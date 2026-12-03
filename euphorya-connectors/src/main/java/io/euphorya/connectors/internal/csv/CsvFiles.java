package io.euphorya.connectors.internal.csv;
import io.euphorya.connectors.*;

import org.apache.commons.csv.*;
import java.io.*;
import java.nio.channels.*;
import java.nio.charset.*;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;

/** One CSV dialect/decoder for discovery, scans, index construction and positioned reads. */
final class CsvFiles {
    private CsvFiles() {}
    static BasicFileAttributes attributes(Path file) {
        try { return Files.readAttributes(file, BasicFileAttributes.class); }
        catch (IOException e) { throw new UncheckedIOException(e); }
    }
    static void unchanged(Path file, BasicFileAttributes pinned) {
        var now = attributes(file);
        if (now.size() != pinned.size() || !now.lastModifiedTime().equals(pinned.lastModifiedTime())
                || !java.util.Objects.equals(now.fileKey(), pinned.fileKey()))
            throw new IllegalStateException("CSV generation changed during source snapshot");
    }
    static CSVParser open(Path file, long offset, String[] header, boolean trackBytes) throws IOException {
        var channel = FileChannel.open(file, StandardOpenOption.READ);
        try {
            channel.position(offset);
            var decoder = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT);
            var reader = new InputStreamReader(Channels.newInputStream(channel), decoder);
            var format = CSVFormat.RFC4180.builder().setDuplicateHeaderMode(DuplicateHeaderMode.DISALLOW)
                    .setAllowMissingColumnNames(false).setHeader(header == null ? new String[0] : header)
                    .setSkipHeaderRecord(header == null).get();
            return CSVParser.builder().setReader(reader).setCharset(StandardCharsets.UTF_8)
                    .setFormat(format).setTrackBytes(trackBytes).get();
        } catch (IOException | RuntimeException e) { channel.close(); throw e; }
    }
}
