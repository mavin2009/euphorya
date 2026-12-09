package io.euphorya.cluster.internal.protocol;

import java.nio.ByteBuffer;
import java.util.Arrays;

/** Durable outcome. Digest mismatch is conflict even if a repeated graph operation is a no-op. */
public record Receipt(int status, boolean graphExisted, long revision, long index, byte[] digest) {
    public Receipt { digest=digest.clone();if(digest.length!=32)throw new IllegalArgumentException("SHA-256 required"); }
    @Override public byte[] digest(){return digest.clone();}
    public byte[] encode(){return ByteBuffer.allocate(54).put((byte)1).putInt(status).put((byte)(graphExisted?1:0)).putLong(revision).putLong(index).put(digest).array();}
    public static Receipt decode(byte[] bytes){
        if(bytes.length!=54||bytes[0]!=1)throw new IllegalStateException("Invalid receipt");
        var b=ByteBuffer.wrap(bytes);b.get();int status=b.getInt();boolean existed=b.get()!=0;long revision=b.getLong(),index=b.getLong();var digest=new byte[32];b.get(digest);
        return new Receipt(status,existed,revision,index,digest);
    }
    public boolean matches(byte[] other){return java.security.MessageDigest.isEqual(digest,other);}
}
