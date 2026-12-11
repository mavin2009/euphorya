package io.euphorya.federation.resolution;

import io.euphorya.model.Term;
import io.euphorya.source.*;
import io.euphorya.source.resolution.*;
import java.util.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import static io.euphorya.federation.resolution.ReconciliationResult.Status.*;

/** Bounded batch reconciliation before publication. Pair evidence creates candidate components;
 * component-wide constraints prevent transitive bridges from joining incompatible identities.
 * Incomplete retrieval or conflicting anchors quarantine a component rather than choose a winner.
 */
public final class EntityReconciler {
    private final ReconciliationPolicy policy;
    private final EntityCandidateIndex.Factory indexes;
    public EntityReconciler(ReconciliationPolicy policy,EntityCandidateIndex.Factory indexes){this.policy=Objects.requireNonNull(policy);this.indexes=Objects.requireNonNull(indexes);}
    public ReconciliationResult reconcile(Iterable<EntityMention> input, ReferenceProfiles.Snapshot reference, QueryBudget budget) {
        reference.validate().run();var result=reconcile(input,reference.profiles(),budget);reference.validate().run();return result;
    }
    public ReconciliationResult reconcile(Iterable<EntityMention> input, Iterable<EntityProfile> reference, QueryBudget budget) {
        var work=new Work(budget);var profiles=new TreeMap<String,EntityProfile>();var mentions=new ArrayList<EntityMention>();
        var mentionIds=new HashSet<Term.Iri>();var referenceIds=new HashSet<Term.Iri>();
        for(var p:reference){
            work.check();var id=p.existingEntity().orElseThrow(()->new IllegalArgumentException("Reference profile requires a canonical IRI"));
            if(!referenceIds.add(id))throw new IllegalArgumentException("Provide one complete reference profile per canonical entity");
            add(profiles,p,work);
        }
        for(var m:input){
            work.check();if(mentions.size()==policy.maxMentions())throw new IllegalStateException("Mention limit exceeded");
            if(!mentionIds.add(m.id())||referenceIds.contains(m.id()))throw new IllegalArgumentException("Mention IDs must be unique and distinct from canonical IDs");
            work.charge(2048L+8L*m.toString().length());mentions.add(m);add(profiles,m.profile(),work);
        }
        if(mentions.isEmpty())return new ReconciliationResult(policy.version(),List.of(),List.of(),
                new ReconciliationResult.Stats(0,profiles.size(),0,0,0,0,0,work.bytes));
        var keys=new ArrayList<>(profiles.keySet());var values=new ArrayList<>(profiles.values());var offsets=new HashMap<String,Integer>();
        for(int i=0;i<keys.size();i++)offsets.put(keys.get(i),i);
        int n=keys.size();var parent=new int[n];var strongParent=new int[n];var limit=new boolean[n];var conflict=new boolean[n];
        for(int i=0;i<n;i++){parent[i]=i;strongParent[i]=i;}
        var evidence=new ArrayList<List<ReconciliationResult.Candidate>>();for(int i=0;i<n;i++)evidence.add(new ArrayList<>());
        long lookups=0,comparisons=0;
        try(var index=indexes.build(List.copyOf(values),budget)) {
            for(int i=0;i<n;i++) {
                work.check();var p=values.get(i);EntityCandidateIndex.Candidates candidates=null;
                if(!p.identifiers().isEmpty()){
                    candidates=index.find(p,true,policy.maxCandidates(),budget);lookups++;
                    int self=i;
                    if(candidates.complete()&&candidates.profiles().stream().noneMatch(j->j!=self))candidates=null;
                }
                if(candidates==null){candidates=index.find(p,false,policy.maxCandidates(),budget);lookups++;}
                limit[i]=!candidates.complete();
                for(int j:candidates.profiles()) {
                    work.check();if(j<0||j>=n)throw new IllegalStateException("Candidate index returned an invalid profile");
                    if(i==j)continue;comparisons++;
                    var other=values.get(j);if(!p.type().equals(other.type()))continue;
                    var ids=new TreeSet<String>();var contexts=new TreeSet<String>();var conflicts=new TreeSet<String>();
                    for(var e:p.identifiers().entrySet())if(other.identifiers().containsKey(e.getKey())) {
                        if(e.getValue().equals(other.identifiers().get(e.getKey())))ids.add(e.getKey());else conflicts.add("identifier:"+e.getKey());
                    }
                    for(var e:p.context().entrySet())if(other.context().containsKey(e.getKey())) {
                        if(EntityNames.normalize(e.getValue()).equals(EntityNames.normalize(other.context().get(e.getKey()))))contexts.add(e.getKey());else conflicts.add("context:"+e.getKey());
                    }
                    double similarity=0;
                    for(var a:p.names())for(var b:other.names()){work.check();similarity=Math.max(similarity,EntityNames.similarity(a,b));}
                    boolean identifierConflict=conflicts.stream().anyMatch(c->c.startsWith("identifier:"));
                    // A trusted identifier can survive a changed address/name. Context-only links
                    // cannot overrule contradictory identifiers or contradictory observed context.
                    boolean accepted=!identifierConflict&&(!ids.isEmpty()||conflicts.isEmpty()&&contexts.size()>=policy.minimumContext()&&similarity>=policy.nameThreshold());
                    if(!ids.isEmpty()&&identifierConflict){conflict[i]=true;conflict[j]=true;}
                    work.charge(1024L+8L*(keys.get(j).length()+ids.toString().length()+contexts.toString().length()+conflicts.toString().length()));
                    evidence.get(i).add(new ReconciliationResult.Candidate(keys.get(j),other.existingEntity(),similarity,ids,contexts,conflicts,accepted));
                    if(accepted){union(parent,i,j);if(!ids.isEmpty())union(strongParent,i,j);}
                }
            }
        }
        var groups=new TreeMap<Integer,List<Integer>>();for(int i=0;i<n;i++)groups.computeIfAbsent(find(parent,i),k->new ArrayList<>()).add(i);
        var resolved=new HashMap<Integer,Term.Iri>();var statuses=new HashMap<Integer,ReconciliationResult.Status>();
        var entities=new LinkedHashMap<Term.Iri,ReconciliationResult.Entity>();
        for(var group:groups.entrySet()) {
            work.check();var anchors=new TreeSet<Term.Iri>(Comparator.comparing(Term.Iri::value));
            var ids=new TreeMap<String,String>();var context=new TreeMap<String,String>();var names=new TreeSet<String>();
            var disputedContext=new HashSet<String>();var strongRoots=new HashSet<Integer>();
            boolean bad=false,incomplete=false,plausible=false;int mentionsInGroup=0;
            for(int i:group.getValue()) {
                strongRoots.add(find(strongParent,i));
                var p=values.get(i);p.existingEntity().ifPresent(anchors::add);if(p.existingEntity().isEmpty())mentionsInGroup++;
                bad|=conflict[i];incomplete|=limit[i];names.addAll(p.names());
                for(var e:p.identifiers().entrySet()){var old=ids.putIfAbsent(e.getKey(),e.getValue());if(old!=null&&!old.equals(e.getValue()))bad=true;}
                for(var e:p.context().entrySet()){
                    if(disputedContext.contains(e.getKey()))continue;
                    String normalized=EntityNames.normalize(e.getValue());var old=context.putIfAbsent(e.getKey(),normalized);
                    if(old!=null&&!old.equals(normalized)){disputedContext.add(e.getKey());context.remove(e.getKey());}
                }
                for(var candidate:evidence.get(i))if(find(parent,offsets.get(candidate.profile()))!=group.getKey()
                        &&!candidate.supportsLink()&&candidate.conflicts().isEmpty()
                        &&(candidate.nameSimilarity()>=policy.nameThreshold()||candidate.context().size()>=policy.minimumContext()))plausible=true;
            }
            if(mentionsInGroup==0)continue;
            // Mutable context can differ inside an identifier-proven group; do not promote
            // those disputed values into canonical evidence. Weak transitive bridges still fail.
            bad|=!disputedContext.isEmpty()&&strongRoots.size()>1;
            int root=group.getKey();ReconciliationResult.Status status;
            if(incomplete)status=REVIEW_LIMIT;
            else if(bad||anchors.size()>1)status=REVIEW_CONFLICT;
            else if(anchors.size()==1)status=LINKED_EXISTING;
            else if(plausible||ids.isEmpty()&&context.size()<policy.minimumContext())status=REVIEW_INSUFFICIENT;
            else status=NEW_ENTITY;
            statuses.put(root,status);
            if(status==LINKED_EXISTING||status==NEW_ENTITY) {
                // Stable for an unchanged evidence component, independent of row order/role/count.
                String identity=ids.isEmpty()?keys.get(group.getValue().getFirst()):canonicalMap(ids);
                var entity=status==LINKED_EXISTING?anchors.first():new Term.Iri(policy.namespace().value()+"entity/"+hash(values.get(root).type().value()+"|"+identity));
                if(mentionIds.contains(entity))throw new IllegalArgumentException("Canonical ID collides with mention ID");
                resolved.put(root,entity);
                // Keep profile width bounded; additional spellings remain in the mention audit trail.
                var profile=new EntityProfile(values.get(root).type(),new LinkedHashSet<>(names.stream().limit(8).toList()),ids,context,Optional.of(entity));
                work.charge(2048L+8L*profile.toString().length());
                if(entities.putIfAbsent(entity,new ReconciliationResult.Entity(entity,profile))!=null)
                    throw new IllegalStateException("Canonical identity collision; review evidence components");
            }
        }
        var decisions=new ArrayList<ReconciliationResult.Decision>();long linked=0,review=0;
        for(var mention:mentions){
            work.check();int i=offsets.get(fingerprint(mention.profile())),root=find(parent,i);var status=statuses.get(root);
            var candidates=evidence.get(i).stream().sorted(Comparator.comparing(ReconciliationResult.Candidate::profile)).toList();
            work.charge(256L+16L*candidates.size());
            decisions.add(new ReconciliationResult.Decision(mention,status,Optional.ofNullable(resolved.get(root)),candidates));
            if(status==LINKED_EXISTING)linked++;if(status.name().startsWith("REVIEW"))review++;
        }
        work.check();long newCount=entities.values().stream().filter(e->!referenceIds.contains(e.id())).count();
        return new ReconciliationResult(policy.version(),new ArrayList<>(entities.values()),decisions,
                new ReconciliationResult.Stats(mentions.size(),n,lookups,comparisons,linked,newCount,review,work.bytes));
    }
    private void add(Map<String,EntityProfile> profiles,EntityProfile p,Work work){
        String key=fingerprint(p);if(profiles.containsKey(key))return;
        if(profiles.size()==policy.maxProfiles())throw new IllegalStateException("Distinct entity profile limit exceeded");
        work.charge(2048L+8L*p.toString().length());profiles.put(key,p);
    }
    private static int find(int[] p,int i){while(p[i]!=i){p[i]=p[p[i]];i=p[i];}return i;}
    private static void union(int[] p,int a,int b){a=find(p,a);b=find(p,b);if(a!=b)p[Math.max(a,b)]=Math.min(a,b);}
    public static String fingerprint(EntityProfile p){
        return hash(parts(List.of(p.type().value(),parts(p.names().stream().map(EntityNames::normalize).sorted().distinct().toList()),
                canonicalMap(p.identifiers()),canonicalMap(p.context().entrySet().stream().collect(java.util.stream.Collectors.toMap(Map.Entry::getKey,e->EntityNames.normalize(e.getValue())))),p.existingEntity().map(Term.Iri::value).orElse(""))));
    }
    private static String canonicalMap(Map<String,String> values){var parts=new ArrayList<String>();new TreeMap<>(values).forEach((k,v)->{parts.add(k);parts.add(v);});return parts(parts);}
    private static String parts(List<String> values){var b=new StringBuilder();for(var v:values)b.append(v.length()).append(':').append(v);return b.toString();}
    public static String hash(String value){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));}catch(NoSuchAlgorithmException e){throw new IllegalStateException(e);}}
    private static final class Work {
        final QueryBudget budget;long bytes;Work(QueryBudget budget){this.budget=budget;check();}
        void check(){budget.check();}
        void charge(long n){check();if(n>budget.memoryBytes()-bytes)throw new IllegalStateException("Reconciliation retained-memory budget exceeded");bytes+=n;}
    }
}
