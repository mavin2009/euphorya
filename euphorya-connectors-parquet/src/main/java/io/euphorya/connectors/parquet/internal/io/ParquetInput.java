package io.euphorya.connectors.parquet.internal.io;
import io.euphorya.connectors.parquet.*;

import io.euphorya.source.*;
import org.apache.parquet.io.*;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import static io.euphorya.source.QueryMetrics.Counter.SOURCE_BYTES;

/** Local seekable I/O with actual bytes-read counters and cancellation checks. */
public final class ParquetInput implements InputFile {
    private final Path file;
    private final QueryBudget budget;
    private final QueryMetrics metrics;
    public ParquetInput(Path file,QueryBudget budget,QueryMetrics metrics){this.file=file;this.budget=budget;this.metrics=metrics;}
    public long getLength() throws IOException {return java.nio.file.Files.size(file);}
    public SeekableInputStream newStream() throws IOException {
        var input=new RandomAccessFile(file.toFile(),"r");
        return new SeekableInputStream() {
            public long getPos() throws IOException{return input.getFilePointer();}
            public void seek(long position) throws IOException{budget.check();input.seek(position);}
            public int read() throws IOException{budget.check();int b=input.read();if(b>=0)metrics.increment(SOURCE_BYTES);return b;}
            public int read(byte[] bytes,int offset,int length) throws IOException {
                budget.check();int n=input.read(bytes,offset,length);if(n>0)metrics.add(SOURCE_BYTES,n);return n;
            }
            public void readFully(byte[] bytes) throws IOException{readFully(bytes,0,bytes.length);}
            public void readFully(byte[] bytes,int offset,int length) throws IOException {
                int n=0;while(n<length){int r=read(bytes,offset+n,length-n);if(r<0)throw new EOFException();n+=r;}
            }
            public int read(ByteBuffer buffer) throws IOException {
                if(!buffer.hasRemaining())return 0;
                byte[] chunk=new byte[Math.min(8192,buffer.remaining())];int n=read(chunk,0,chunk.length);
                if(n>0)buffer.put(chunk,0,n);return n;
            }
            public void readFully(ByteBuffer buffer) throws IOException {while(buffer.hasRemaining())if(read(buffer)<0)throw new EOFException();}
            public void close() throws IOException{input.close();}
        };
    }
}
