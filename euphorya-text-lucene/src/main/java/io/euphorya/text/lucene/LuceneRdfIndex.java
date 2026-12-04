package io.euphorya.text.lucene;

import io.euphorya.algebra.LogicalPlan;
import io.euphorya.algebra.GraphScope;
import io.euphorya.algebra.Slot;
import io.euphorya.model.*;
import io.euphorya.model.Term;
import io.euphorya.source.*;
import io.euphorya.source.support.SourceCursor;
import org.apache.lucene.document.*;
import org.apache.lucene.index.*;
import org.apache.lucene.store.*;
import org.apache.lucene.util.BytesRef;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.util.*;

/** Immutable disk postings for normalized labels. Owns a temporary index, never the RDF dataset. */
public final class LuceneRdfIndex implements RdfDataset,AutoCloseable {
    public record Limits(double ramBufferMiB,long diskBytes){
        public Limits{if(!Double.isFinite(ramBufferMiB)||ramBufferMiB<1||ramBufferMiB>64||diskBytes<1)throw new IllegalArgumentException("Invalid text index limits");}
        public static Limits defaults(){return new Limits(2,256L<<20);}
    }
    public record Stats(int documents,long diskBytes,double ramBufferMiB){}
    private final Stats stats;
    public Stats stats(){check();return stats;}
    private final RdfDataset source;
    private final Set<Term.Iri> predicates;
    private final String version;
    private final DataVersion pinned;
    private static final List<LogicalPlan.Match> DEPENDENCIES=List.of(
            new LogicalPlan.Match(new GraphScope.Default(),new Slot.Variable("s"),new Slot.Variable("p"),new Slot.Variable("o")),
            new LogicalPlan.Match(new GraphScope.Named(new Slot.Variable("g")),new Slot.Variable("s"),new Slot.Variable("p"),new Slot.Variable("o")));
    private final Path path;
    private final Directory directory;
    private final DirectoryReader reader;
    private boolean closed;
    public LuceneRdfIndex(RdfDataset source,Iterable<Quad> quads,Set<Term.Iri> predicates,Limits limits,QueryBudget budget){
        this.source=Objects.requireNonNull(source);this.version=source.version();this.predicates=Set.copyOf(predicates);this.pinned=source.dataVersion(DEPENDENCIES).orElseThrow(()->new IllegalArgumentException("Text indexes require a verified immutable reference snapshot"));Path created=null;Directory opened=null;DirectoryReader ready=null;
        try{
            budget.check();created=Files.createTempDirectory("euphorya-text-");opened=FSDirectory.open(created);
            var config=new IndexWriterConfig().setRAMBufferSizeMB(limits.ramBufferMiB()).setMaxBufferedDocs(256)
                    .setMergeScheduler(new SerialMergeScheduler()).setUseCompoundFile(false);
            try(var writer=new IndexWriter(opened,config)){
                long admitted=0;
                for(var q:quads){
                    budget.check();
                    if(!(q.subject() instanceof Term.Iri subject)||!(q.object() instanceof Term.Literal label)||!predicates.contains(q.predicate()))continue;
                    String lang=label.language().orElse("");
                    if(!label.datatype().value().equals(lang.isEmpty()?"http://www.w3.org/2001/XMLSchema#string":"http://www.w3.org/1999/02/22-rdf-syntax-ns#langString"))continue;
                    if(label.lexical().length()>65536||subject.value().length()>65536)throw new IllegalStateException("Text index field limit exceeded");
                    admitted+=1024+8L*(label.lexical().length()+subject.value().length());
                    if(admitted>limits.diskBytes())throw new IllegalStateException("Text index admission budget exceeded");
                    var graph=q.graph().map(g->(Term.Iri)g);var match=new TextMatch(graph,q.predicate(),label.lexical(),lang,true);
                    var doc=new Document();doc.add(new StringField("key",key(match),Field.Store.NO));
                    doc.add(new StoredField("graph",graph.map(Term.Iri::value).orElse("")));doc.add(new StoredField("predicate",q.predicate().value()));
                    doc.add(new StoredField("entity",subject.value()));doc.add(new StoredField("label",label.lexical()));doc.add(new StoredField("language",lang));
                    writer.addDocument(doc);
                }
                budget.check();writer.commit();
            }
            long bytes=0;for(String file:opened.listAll())bytes+=opened.fileLength(file);
            if(bytes>limits.diskBytes())throw new IllegalStateException("Text index disk budget exceeded");
            ready=DirectoryReader.open(opened);budget.check();validate();path=created;directory=opened;reader=ready;stats=new Stats(ready.numDocs(),bytes,limits.ramBufferMiB());
        }catch(IOException e){try{cleanup(ready,opened,created);}catch(RuntimeException cleanup){e.addSuppressed(cleanup);}throw new UncheckedIOException(e);}
        catch(RuntimeException|Error e){try{cleanup(ready,opened,created);}catch(RuntimeException cleanup){e.addSuppressed(cleanup);}throw e;}
    }
    private void check(){if(!version.equals(source.version()))throw new IllegalStateException("Reference generation changed; reopen the text index");if(closed)throw new IllegalStateException("Text index closed");}
    private void validate(){check();if(!Optional.of(pinned).equals(source.dataVersion(DEPENDENCIES)))throw new IllegalStateException("Reference data changed; reopen the text index");}
    public String name(){return source.name();}public String version(){check();return source.version();}
    public Optional<DataVersion> dataVersion(List<LogicalPlan.Match> patterns){validate();return source.dataVersion(patterns);}
    public PlanningVersion planningVersion(){check();return source.planningVersion();}
    public PlanningVersion planningVersion(List<LogicalPlan.Match> patterns){check();return source.planningVersion(patterns);}
    public ScanSource source(LogicalPlan.Match pattern){check();return source.source(pattern);}
    public ScanSource textSource(TextMatch match){
        check();if(!match.folded()||!predicates.contains(match.predicate()))return source.textSource(match);
        var term=new BytesRef(key(match));final int count;
        try{count=reader.docFreq(new org.apache.lucene.index.Term("key",term));}catch(IOException e){throw new UncheckedIOException(e);}
        return new ScanSource(){
            public Set<String> variables(){return Set.of("entity");}public Set<String> lookupVariables(){return Set.of();}
            public Statistics statistics(){return new Statistics(count,Map.of("entity",(double)count));}
            public CloseableIterator<QueryRow> open(Map<String,QueryValue> bindings,QueryBudget budget,QueryMetrics metrics){
                validate();budget.check();if(!bindings.isEmpty())throw new IllegalArgumentException("Text match takes no runtime bindings");
                metrics.increment(QueryMetrics.Counter.TEXT_INDEX_LOOKUPS);
                return new SourceCursor<QueryRow>(budget,metrics){
                    PostingsEnum postings;StoredFields fields;boolean started;
                    protected QueryRow fetch(){
                        validate();budget.check();
                        try{
                            if(!started){started=true;postings=MultiTerms.getTermPostingsEnum(reader,"key",term);fields=reader.storedFields();}
                            if(postings==null)return null;
                            for(int id=postings.nextDoc();id!=PostingsEnum.NO_MORE_DOCS;id=postings.nextDoc()){
                                budget.check();metrics.increment(QueryMetrics.Counter.TEXT_INDEX_CANDIDATES);var doc=fields.document(id);
                                String lang=doc.get("language");var label=new Term.Literal(doc.get("label"),new Term.Iri(lang.isEmpty()?"http://www.w3.org/2001/XMLSchema#string":"http://www.w3.org/1999/02/22-rdf-syntax-ns#langString"),lang.isEmpty()?Optional.empty():Optional.of(lang));
                                // Recheck normalized text after hash lookup; hashes never define equality.
                                if(match.graph().map(Term.Iri::value).orElse("").equals(doc.get("graph"))&&match.predicate().value().equals(doc.get("predicate"))&&match.accepts(label))return new QueryRow(Map.of("entity",new Term.Iri(doc.get("entity"))));
                            }
                            return null;
                        }catch(IOException e){throw new UncheckedIOException(e);}
                    }
                    protected void release(){postings=null;fields=null;}
                };
            }
        };
    }
    private static String key(TextMatch match){
        try{
            var digest=MessageDigest.getInstance("SHA-256");
            for(String part:List.of(match.graph().map(Term.Iri::value).orElse(""),match.predicate().value(),match.language(),match.key())){
                var bytes=part.getBytes(StandardCharsets.UTF_8);digest.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.length).array());digest.update(bytes);
            }
            return HexFormat.of().formatHex(digest.digest());
        }catch(NoSuchAlgorithmException e){throw new IllegalStateException(e);}
    }
    public void close(){if(closed)return;closed=true;cleanup(reader,directory,path);}
    private static void cleanup(DirectoryReader reader,Directory directory,Path path){
        try{if(reader!=null)reader.close();}catch(IOException ignored){}
        try{if(directory!=null)directory.close();}catch(IOException ignored){}
        if(path!=null)try(var files=Files.walk(path)){for(var file:files.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(file);}catch(IOException e){throw new UncheckedIOException(e);}
    }
}
