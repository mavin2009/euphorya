package io.euphorya.text.lucene.resolution;

import io.euphorya.source.QueryBudget;
import io.euphorya.source.resolution.*;
import org.apache.lucene.document.*;
import org.apache.lucene.index.*;
import org.apache.lucene.search.*;
import org.apache.lucene.store.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;

/** Disposable disk-backed identity-evidence index; index IDs refer to the caller's immutable batch.
 * No company dictionaries, remote services, or all-pairs comparisons.
 */
public final class LuceneEntityCandidates implements EntityCandidateIndex {
    private final Path path;
    private final Directory directory;
    private final DirectoryReader reader;
    private boolean closed;
    public LuceneEntityCandidates(List<EntityProfile> profiles, long diskBytes, QueryBudget budget) {
        if (diskBytes < 1) throw new IllegalArgumentException("Positive disk limit required");
        Path created=null; Directory opened=null; DirectoryReader ready=null;
        try {
            budget.check(); created=Files.createTempDirectory("euphorya-entities-"); opened=FSDirectory.open(created);
            var config=new IndexWriterConfig().setRAMBufferSizeMB(2).setMaxBufferedDocs(256)
                    .setMergeScheduler(new SerialMergeScheduler()).setUseCompoundFile(false);
            try(var writer=new IndexWriter(opened,config)) {
                long admitted=0;
                for(int i=0;i<profiles.size();i++) {
                    budget.check();var p=profiles.get(i);
                    admitted=Math.addExact(admitted,8192L+32L*p.toString().length());
                    if(admitted>diskBytes)throw new IllegalStateException("Entity index disk admission limit exceeded");
                    var doc=new Document();doc.add(new StoredField("profile",i));
                    doc.add(new StringField("type",p.type().value(),Field.Store.NO));
                    for(var name:p.names())for(var token:EntityNames.tokens(name))doc.add(new StringField("name",token,Field.Store.NO));
                    p.identifiers().forEach((k,v)->doc.add(new StringField("identifier",key(k,v),Field.Store.NO)));
                    p.context().forEach((k,v)->doc.add(new StringField("context",key(k,EntityNames.normalize(v)),Field.Store.NO)));
                    writer.addDocument(doc);
                    if ((i & 255)==0) checkDisk(opened,diskBytes);
                }
                budget.check();writer.commit();
            }
            checkDisk(opened,diskBytes); ready=DirectoryReader.open(opened);budget.check();
            path=created;directory=opened;reader=ready;
        } catch(IOException e) {try{cleanup(ready,opened,created);}catch(RuntimeException c){e.addSuppressed(c);}throw new UncheckedIOException(e);}
        catch(RuntimeException|Error e) {try{cleanup(ready,opened,created);}catch(RuntimeException c){e.addSuppressed(c);}throw e;}
    }
    @Override public Candidates find(EntityProfile profile, boolean identifiersOnly, int limit, QueryBudget budget) {
        if(closed)throw new IllegalStateException("Entity index closed");budget.check();
        if(limit<1||limit>1024)throw new IllegalArgumentException("Candidate limit must be 1..1024");
        var alternatives=new BooleanQuery.Builder();int clauses=0;
        for(var e:profile.identifiers().entrySet()) {alternatives.add(new TermQuery(new Term("identifier",key(e.getKey(),e.getValue()))),BooleanClause.Occur.SHOULD);clauses++;}
        if(!identifiersOnly) {
            for(var e:profile.context().entrySet()) {alternatives.add(new TermQuery(new Term("context",key(e.getKey(),EntityNames.normalize(e.getValue())))),BooleanClause.Occur.SHOULD);clauses++;}
            var tokens=new TreeSet<String>();profile.names().forEach(n->tokens.addAll(EntityNames.tokens(n)));
            for(var token:tokens){alternatives.add(new FuzzyQuery(new Term("name",token),2,0,64,true,MultiTermQuery.CONSTANT_SCORE_REWRITE),BooleanClause.Occur.SHOULD);clauses++;}
        }
        if(clauses==0)return new Candidates(List.of(),true);
        var query=new BooleanQuery.Builder().add(new TermQuery(new Term("type",profile.type().value())),BooleanClause.Occur.FILTER)
                .add(alternatives.build(),BooleanClause.Occur.MUST).build();
        try {
            var searcher=new IndexSearcher(reader);
            searcher.setTimeout(()->{budget.check();return false;});
            var hits=searcher.search(query,limit+1);budget.check();
            var result=new ArrayList<Integer>();var stored=reader.storedFields();
            for(var hit:hits.scoreDocs){budget.check();result.add(stored.document(hit.doc).getField("profile").numericValue().intValue());}
            return new Candidates(result.size()>limit?result.subList(0,limit):result,result.size()<=limit);
        } catch(IOException e){throw new UncheckedIOException(e);}
    }
    private static String key(String k,String v){return k.length()+":"+k+v;}
    private static void checkDisk(Directory directory,long limit)throws IOException {
        long bytes=0;for(var file:directory.listAll()){bytes=Math.addExact(bytes,directory.fileLength(file));if(bytes>limit)throw new IllegalStateException("Entity index disk limit exceeded");}
    }
    @Override public void close(){if(!closed){closed=true;cleanup(reader,directory,path);}}
    private static void cleanup(DirectoryReader reader,Directory directory,Path path) {
        IOException failure=null;
        try{if(reader!=null)reader.close();}catch(IOException e){failure=e;}
        try{if(directory!=null)directory.close();}catch(IOException e){if(failure==null)failure=e;else failure.addSuppressed(e);}
        if(path!=null)try(var files=Files.walk(path)){for(var p:files.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(p);}
        catch(IOException e){if(failure==null)failure=e;else failure.addSuppressed(e);}
        if(failure!=null)throw new UncheckedIOException(failure);
    }
}
