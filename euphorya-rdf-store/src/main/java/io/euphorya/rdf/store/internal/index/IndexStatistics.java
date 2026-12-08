package io.euphorya.rdf.store.internal.index;

import java.nio.ByteBuffer;
import java.util.Arrays;

/** Exact row count plus small HyperLogLog NDV estimates for S/P/O (64 registers each).
 * Deletes retain historical sketches until a scope empties; counts remain exact.
 * Sketches affect plan cost only, never membership or result correctness.
 */
public final class IndexStatistics {
    private static final int REGISTERS=64;
    public long rows;
    private final byte[][] registers={new byte[REGISTERS],new byte[REGISTERS],new byte[REGISTERS]};
    public void add(long[] quad){rows=Math.incrementExact(rows);for(int i=0;i<3;i++)offer(registers[i],quad[i+1]);}
    public void remove(){if(rows<1)throw new IllegalStateException("Negative RDF statistics");if(--rows==0)for(var r:registers)Arrays.fill(r,(byte)0);}
    private static void offer(byte[] registers,long id){
        long h=id;h=(h^(h>>>33))*0xff51afd7ed558ccdL;h=(h^(h>>>33))*0xc4ceb9fe1a85ec53L;h^=h>>>33;
        int bucket=(int)(h&63),rank=Math.min(59,Long.numberOfLeadingZeros(h>>>6)-5);
        registers[bucket]=(byte)Math.max(registers[bucket],rank);
    }
    public double distinct(int component){
        if(rows==0)return 0;var r=registers[component-1];double sum=0;int zeros=0;
        for(byte rank:r){sum+=Math.scalb(1d,-rank);if(rank==0)zeros++;}
        double estimate=.709*REGISTERS*REGISTERS/sum;
        if(estimate<=2.5*REGISTERS&&zeros>0)estimate=REGISTERS*Math.log((double)REGISTERS/zeros);
        return Math.min(rows,Math.max(1,estimate));
    }
    public byte[] encode(){var b=ByteBuffer.allocate(8+3*REGISTERS).putLong(rows);for(var r:registers)b.put(r);return b.array();}
    public static IndexStatistics decode(byte[] value){
        if(value.length!=8+3*REGISTERS)throw new IllegalStateException("Invalid RDF statistics");
        var b=ByteBuffer.wrap(value);var result=new IndexStatistics();result.rows=b.getLong();if(result.rows<0)throw new IllegalStateException("Invalid RDF count");
        for(var r:result.registers){b.get(r);for(byte rank:r)if(rank<0||rank>59)throw new IllegalStateException("Invalid cardinality sketch");}
        return result;
    }
}
