# Euphorya

**One graph query engine. Two query languages. Data where it lives.**

Euphorya is an independent Java graph query engine for **SPARQL** and **Cypher**, with embedded storage options and direct access to CSV, Parquet, and SQL data. A single source registration can expose both RDF and property-graph views, without importing source rows into a graph database.

The engine owns its algebra, cost-based planner, and execution runtime. Language parsers, storage providers, and file/database readers sit behind explicit interfaces so each can evolve independently.

> **Development status:** executable prototype with tested language subsets. Durable graph storage, distributed execution, full SPARQL/openCypher support, and GeoParquet are still in development.

## What works today

- **Two graph models:** RDF terms and SPARQL solution bindings alongside property-graph identities, properties, adjacency, and Cypher null semantics.
- **Cost-based query planning:** bounded bushy join search, projection pruning, hash/nested/indexed joins, bounded lookup reuse, and selective Cypher anchor selection.
- **Direct source access:** validated CSV type discovery, demand-driven key/offset indexes, JDBC projection and equality pushdown, and optional Parquet column/row-group pruning.
- **Bounded source probes:** correlated table batches, JDBC combined reads with parameter/SQL limits, and exact scalar fallback for CSV and Parquet.
- **Adaptive metadata:** completed source scans can correct cardinality estimates; new indexes refresh affected plans while unrelated queries keep their cached plans.
- **Bounded preparation:** shared compilation limits for both languages, a finite queue, coordination of identical requests, cancellation-aware waiting, and pressure/work counters.
- **Controlled retention:** independent syntax and physical-plan caches with entry limits, estimated-byte limits, oversized-query bypass, and observable eviction counters.
- **Storage choice:** a pure-Java MVStore default and an optional RocksDB JNI provider behind a shared ordered-key/value contract.
- **Executable verification:** end-to-end source/lifecycle tests, pinned standards fixtures, independent Jena comparisons, and module-boundary checks.

## Build

Use **JDK 25**, **Maven 3.6.3+**, and **Python 3.9+**. No Java preview features are required.

```bash
git clone https://github.com/mavin2009/euphorya.git
cd euphorya

# Set JAVA_HOME and PATH to your JDK 25 installation first.
bash scripts/verify-certification.sh
```

The verification script checks architecture boundaries and pinned fixtures, runs `mvn -B clean verify`, and writes JSON/EARL evidence to `target/certification/`. Maven may need network access to resolve dependencies. Build outputs stay outside version control.

For a Maven-only build:

```bash
mvn -B verify
```

## Try it

The CLI script builds the reactor and assembles the application classpath.

```bash
# Execute both languages over a CSV graph view.
bash scripts/demo.sh lake-demo

# Execute and compare native graph query strategies.
bash scripts/demo.sh benchmark-demo 10000
bash scripts/demo.sh benchmark-graph

# Inspect supported query lowering.
bash scripts/demo.sh parse 'SELECT ?s WHERE { ?s <urn:knows> ?o }'
bash scripts/demo.sh parse-cypher 'MATCH (a:Person)-[r:KNOWS]->(b) RETURN a.name AS name, r, b'
```

Query a local CSV directly:

```bash
printf 'id,name\n1,Ada\n2,Bob\n' > /tmp/people.csv

bash scripts/demo.sh query-file /tmp/people.csv sparql \
  'SELECT ?name WHERE { ?s <urn:euphorya:lake:file/rows/column/name> ?name }'

bash scripts/demo.sh query-file /tmp/people.csv cypher \
  'MATCH (n:rows) RETURN n.name AS name'
```

The `query-csv` command is an alias for `query-file`. Additional workload commands include `benchmark-reuse`, `benchmark-distinct`, and `benchmark-projection`. Their operation counts describe specific fixtures; they do not establish production throughput or latency.

## Embed a source-backed graph

Discover a file once, register it, and query either graph view:

```java
var path = Path.of("people.csv");
var budget = new QueryBudget(
    64L << 20, 0, Instant.now().plusSeconds(30), () -> false);

var discovered = TableFiles.discover(path, 16L << 20, budget);
var spec = new SourceSpec(
    "lake", discovered.kind(), path.toAbsolutePath().toUri(), Map.of());
var registration = AutoCatalog.builder("urn:lake:", "g")
    .add(spec, "people", discovered.table())
    .build();

try (var session = registration.open(budget)) {
    var engine = new EuphoryaEngine(
        session.rdf("default", null), session.graph("g"));
    var query = QueryRequest.sparql(
        "SELECT ?name WHERE { ?s <urn:lake:lake/people/column/name> ?name }",
        "urn:lake:");

    try (var rows = engine.query(query, budget)) {
        rows.forEachRemaining(System.out::println);
    }
}
```

Imports come from `io.euphorya.algebra`, `io.euphorya.engine`, `io.euphorya.federation`, `io.euphorya.source`, and the JDK. Close query results before their session. CSV/JDBC sessions and execution cursors are thread confined.

Automatic CSV discovery validates the complete file and preserves identifier columns such as `id` as text. Stable row identity is required: use the `id` convention, database primary-key metadata, or explicit identity columns. Discovery and index construction consume real work; counters report them separately from subsequent queries.

For SQL, use `new JdbcConnector().table(connectionFactory, relation)` to discover schema, primary keys, and foreign keys. Each opened table snapshot owns its source transaction and bounded prepared-statement pool. Database indexes remain under the database's control, and separate tables/sources do not share a global snapshot guarantee.

Parquet support is optional. Add the `io.euphorya:euphorya-connectors-parquet` artifact alongside the engine and connectors to register its file provider. The default CLI excludes Parquet/Hadoop dependencies. The current reader supports a flat scalar profile with footer discovery, projection, and conservative row-group pruning.

## Batched source lookups

`TableSource.Snapshot.scanBatch(...)` and `FederatedSession.scanBatch(...)` accept up to 64 equality probes. Every result carries its zero-based `requestIndex`; duplicates retain their multiplicity, and missing matches produce no row. Output order is unspecified. A probe must bind 1–64 columns; explicit `GraphValue.Null.INSTANCE` matches a null cell and is distinct from an unbound graph variable.

```java
var table = new FederatedSession.Table("lake", "people");
var probes = List.<Map<String, GraphValue>>of(
    Map.of("id", new GraphValue.Text("1")),
    Map.of("id", new GraphValue.Text("2")));
var metrics = new QueryMetrics();
try (var matches = session.scanBatch(table, Set.of("name"), probes, budget, metrics)) {
    matches.forEachRemaining(match ->
        System.out.println(match.requestIndex() + ": " + match.values()));
}
```

JDBC streams correlated `UNION ALL` reads through its existing statement pool. Default `JdbcConnector.BatchOptions` limits each read to 32 requests, 256 parameters, and 32,768 SQL characters; pass custom limits as the fourth `JdbcConnector.Options` argument. `session.batchAccess()` exposes source capabilities. CSV and Parquet use one scalar cursor at a time, retaining their projection, indexing and pruning behavior. Database collation/coercion is checked against exact values locally.

Batch request metadata has a 1 MiB ceiling within the query's remaining accounted memory; output projection is limited to 256 columns. Results stream without a batch result buffer. Close the cursor on early termination; later chunks are opened lazily, and failed partial batches are never silently replayed. SQL/driver buffers and total JVM memory remain outside this request estimate. Counters report `TABLE_BATCHES`, `TABLE_BATCH_REQUESTS`, and attempted `SQL_BATCH_READS` separately.

This source API is executable through the same sessions used by both query languages. Automatic SPARQL/Cypher join batching and its cost model are the next runtime milestone; current query plans continue to use scalar lookups.

## Architecture

```mermaid
flowchart TD
    App[Application / CLI] --> Engine[Engine: dispatch, compilation, plan caches]
    Engine --> Frontends[SPARQL / Cypher syntax adapters]
    Engine --> Runtime[Language-specific streaming execution]
    Runtime --> Planner[Cost-based planning]
    Planner --> Sources[Source interfaces and metadata]
    App --> Federation[Virtual RDF / property-graph mappings]
    Federation --> Sources
    App --> Readers[CSV / JDBC / optional Parquet]
    Readers --> Sources
    Sources --> Algebra[Owned algebra and value model]
    Frontends --> Algebra
    Storage[MVStore / optional RocksDB] --> KV[Ordered key/value interface]
```

Seven Maven layer aggregators organize nineteen implementation and verification modules:

| Layer | Modules | Responsibility |
|---|---|---|
| Foundation | `model`, `algebra` | Typed values, identity, logical plans, language contracts |
| Storage | `storage-api`, `storage-mvstore`, `storage-rocksdb` | Ordered bytes, providers, transactions, cursor ownership |
| Sources | `source-api`, `rdf-memory`, `graph-memory`, `federation` | Read contracts, native indexes, virtual graph mappings |
| Adapters | `connectors`, `connectors-parquet`, `sparql`, `cypher` | Source readers and isolated parser dependencies |
| Query | `planner`, `runtime` | Physical planning, streaming operators, resource accounting |
| Application | `engine`, `cli` | Composition, preparation, execution APIs, examples |
| Verification | `integration-tests`, `conformance` | End-to-end contracts and compatibility evidence |

Each module exposes focused entry points and keeps implementation details in named internal packages. Automated checks enforce dependency boundaries, package layout, and ownership of internal imports. Storage providers currently implement the byte-store layer; durable RDF/property-graph codecs remain a separate milestone.

## Query preparation and resource limits

A source planning version separates data identity from changing access metadata. Query-specific dependency tracking covers OPTIONAL branches, graph scopes, candidate Cypher anchors, relationships, and endpoint sources. Index publication or a corrected source estimate refreshes affected plans without re-parsing their syntax.

`PlanCachePolicy` controls syntax, SPARQL, and Cypher caches independently. Defaults allow 128 entries each, with estimated metadata budgets of 4 MiB, 8 MiB, and 4 MiB respectively. `engine.cacheRetention()` reports admission pressure; `engine.clearPlanCaches()` releases cached references while caller-held prepared plans remain usable. These estimates exclude source-owned data, compilation scratch, and total JVM memory.

`PreparationPolicy` limits active and waiting compilation stages across all three caches. Defaults allow up to eight active stages (capped by available processors) and 64 waiters per engine. Configure them independently of cache retention:

```java
var engine = new EuphoryaEngine(rdf, graph,
    PlanCachePolicy.defaults(), new PreparationPolicy(2, 32));
var pressure = engine.preparationStats();
```

Cache hits bypass admission. Cold stages run on the calling thread, and a full queue throws `PreparationOverloadedException`; applications choose their own retry/backoff policy. Waiting callers check their own cancellation and deadline every 25 ms, subject to scheduling. Counters expose current/peak active and waiting stages, admissions, overload rejections, and abandoned waits. Permits cover compilation, metadata weighing, and cache publication, and are released on failures. Identical cache keys in the same cache generation share one active compilation slot: followers wait without occupying compiler capacity, then reuse the published plan. The queue is FIFO among runnable keys, so duplicates waiting for one compiler do not hold up unrelated work. `engine.compilationStats()` reports started compilations (including failures) and reuse after admission separately for syntax, SPARQL, and Cypher.

Coordination retains no extra plan or failure cache. If a result is oversized or evicted before a follower resumes, the follower compiles again; disabled caches allow independent compilation. Each caller validates its own budget and source metadata, and an owner's failure allows another caller to retry using its own compiler. Cache clearing starts a separate generation: older active or waiting work cannot repopulate it.

These are per-engine compilation limits, not execution-concurrency or heap limits. Direct `parse()` calls are outside admission, parsers are not forcibly preempted, and source thread-confinement rules still apply. Syntax and physical planning acquire separate permits so one stage never waits while holding another. Distributed admission, bounded exchanges, spill, and durable graph partitioning remain future milestones.

`session.cardinalities()` exposes exact row-count evidence from successful complete unfiltered scans. Partial, filtered, cancelled, or failed scans do not establish table-wide counts. Query budgets govern cancellation, deadlines, and accounted retained execution state; spill is still pending.

## Supported scope

| Area | Current support | Remaining work |
|---|---|---|
| SPARQL | SELECT/BGP, condition-free OPTIONAL, projection, DISTINCT, slices | Full expressions, FILTER, paths, broader algebra, updates |
| Cypher | Node scans and one fixed relationship, labels/directions, property projection, DISTINCT, slices | WHERE, multi-hop/variable-length traversal, broader clauses and writes |
| CSV | Full-column type validation, direct reads, bounded adaptive/eager offset indexes | Persistent generation-safe auxiliary indexes and richer predicates |
| JDBC | Metadata mapping, projected/equality reads, bounded correlated batches, statement reuse, cardinality feedback | Planner-driven join batching, broader driver qualification, shared snapshot coordination |
| Parquet | Optional flat scalar reader, projection, row-group pruning | Richer logical types, page/Bloom access, object stores, GeoParquet |
| Native graph storage | Immutable in-memory RDF/property graphs; tested byte-store providers | Durable graph codecs, restartable indexes, partitioning |
| Scale | Local streaming execution, bounded compilation admission, and bounded metadata/execution state | Distributed exchanges, execution backpressure, spill, recovery |

Unsupported constructs fail explicitly. SPARQL and Cypher retain their own identity, null, bag, and traversal rules throughout planning and execution.

## Verification

The latest local verification passed **311 Java tests and nine Python gate tests**, with no failures or skips. Selected compatibility coverage includes:

- 28 W3C basic SPARQL cases.
- Five selected openCypher M23 scenarios.
- 600 generated SPARQL queries compared with Jena under optimized and baseline configurations.
- Explicit rejection boundaries, source failure/cleanup probes, storage recovery smoke tests, concurrent cache tests, compilation saturation/cancellation probes, same-query compilation coordination, and mixed-language concurrent native graph execution.

In the controlled compilation test, eight simultaneous identical misses invoke one compiler and reuse its retained result for seven followers while unrelated work progresses. The mixed native-graph fixture executes 64 SPARQL/Cypher queries over 1,000-row graphs with exactly four cached compilation stages (two syntax, two physical), versus 128 stages with caching disabled. These are work-count and correctness checks, not production throughput measurements.

A real H2 fixture executes 64 correlated probes in two combined reads instead of 64 scalar reads, with identical result bags across duplicate rows/requests, nulls, composite bindings, empty projections and case-insensitive database collation. CSV and Parquet fallback paths retain exact results and close their cursors and accounted buffers. This verifies the source API; it does not establish faster end-to-end graph queries yet.

This is partial compatibility evidence. Full standards conformance, independent certification, production latency distributions, and distributed-scale performance remain release goals. Run verification locally when needed with `bash scripts/verify-certification.sh`; no GitHub Actions workflow runs automatically.

## Provenance and third-party notices

Euphorya is an independent implementation. It contains no Apache Rya evaluator or storage code and does not promise Rya format compatibility.

The Cypher frontend uses the unmodified openCypher M23 grammar with pinned ANTLR generation. Its source attribution remains in the grammar, and its Apache 2.0 license and notice are retained with the adapter. Pinned W3C/openCypher test fixtures retain their upstream licenses. Original URLs, revisions, and file hashes are recorded in [fixture provenance](euphorya-conformance/src/test/resources/upstream/provenance.json).

RDF4J supplies SPARQL parsing, Jena is a test-only reference evaluator, and RocksDB is an optional JNI dependency. Their runtime/library boundaries are checked automatically. See the retained [Apache 2.0 license text](third-party/Apache-2.0.txt) and bundled upstream license/notice files for third-party terms.
