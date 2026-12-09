package io.euphorya.rdf.store.internal.index;

import io.euphorya.storage.KeyValueStore;
import java.nio.ByteBuffer;
import java.util.*;

/** Version-two on-disk namespaces. Quad components are graph/subject/predicate/object IDs.
 * Zero is reserved for the default graph; all dictionary IDs are positive signed longs.
 * Namespaces 0x70..0x7f are reserved for atomic service metadata (replicated receipts).
 */
public final class IndexLayout {
    private IndexLayout(){}
    public static final byte[] FORMAT={0}, META={1}, IDENTITY={2};
    public static final byte TERM=0x10, ID=0x11, GRAPH=0x20, GRAPH_COUNT=0x30, PREDICATE_COUNT=0x31, GRAPH_PREDICATE_COUNT=0x32;
    public static final int[][] ORDERS={{0,1,2,3},{0,2,3,1},{0,3,1,2},{1,2,3,0},{2,3,1,0},{3,1,2,0}};
    public static byte index(int order){return (byte)(0x40+order);}
    public static byte[] key(byte namespace,long... ids){var b=ByteBuffer.allocate(1+8*ids.length).put(namespace);for(long id:ids)b.putLong(id);return b.array();}
    public static byte[] prefixed(byte prefix,byte[] value){byte[] result=new byte[value.length+1];result[0]=prefix;System.arraycopy(value,0,result,1,value.length);return result;}
    public static byte[] indexKey(int order,long[] quad){var b=ByteBuffer.allocate(33).put(index(order));for(int component:ORDERS[order])b.putLong(quad[component]);return b.array();}
    public static long[] decodeKey(byte[] key){
        int order=(key[0]&255)-0x40;if(order<0||order>=ORDERS.length||key.length!=33)throw new IllegalStateException("Invalid RDF index key");
        var b=ByteBuffer.wrap(key,1,32);var quad=new long[4];for(int component:ORDERS[order])quad[component]=b.getLong();return quad;
    }
    public static byte[] upper(byte[] prefix){
        byte[] result=prefix.clone();for(int i=result.length-1;i>=0;i--)if((result[i]&255)!=255){result[i]++;return Arrays.copyOf(result,i+1);}
        throw new IllegalArgumentException("Prefix has no finite successor");
    }
    public static byte[] number(long value){return ByteBuffer.allocate(8).putLong(value).array();}
    public static long number(byte[] value){if(value.length!=8)throw new IllegalStateException("Invalid RDF counter");return ByteBuffer.wrap(value).getLong();}
    public static long count(KeyValueStore.Transaction tx,byte[] key){return tx.get(key).map(IndexLayout::number).orElse(0L);}
    public static final class Metadata {
        public long revision,quads,nextId,graphs;
        public Metadata(long revision,long quads,long nextId,long graphs){this.revision=revision;this.quads=quads;this.nextId=nextId;this.graphs=graphs;}
        public byte[] encode(){return ByteBuffer.allocate(32).putLong(revision).putLong(quads).putLong(nextId).putLong(graphs).array();}
        public static Metadata read(KeyValueStore.Transaction tx){
            var value=tx.get(META).orElseThrow(()->new IllegalStateException("Missing RDF metadata"));
            if(value.length!=32)throw new IllegalStateException("Invalid RDF metadata");var b=ByteBuffer.wrap(value);
            var result=new Metadata(b.getLong(),b.getLong(),b.getLong(),b.getLong());
            if(result.revision<0||result.quads<0||result.nextId<1||result.graphs<1)throw new IllegalStateException("Invalid RDF counters");return result;
        }
    }
}
