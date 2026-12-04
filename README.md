# Euphorya

**One graph query engine. Two query languages. Data where it lives.**

Euphorya is an independent Java graph query engine for **SPARQL** and **Cypher**, with embedded storage options and direct access to CSV, Parquet, and SQL data. A single source registration can expose both RDF and property-graph views, without importing source rows into a graph database.

The engine owns its algebra, cost-based planner, and execution runtime. Language parsers, storage providers, and file/database readers sit behind explicit interfaces so each can evolve independently.

> **Development status:** executable prototype with tested language subsets. Native RDF persistence is bounded and memory-resident; disk-indexed graph storage, distributed execution, full SPARQL/openCypher support, and GeoParquet remain in development.

## What works today

- **Two graph models:** RDF terms and SPARQL solution bindings alongside property-graph identities, properties, adjacency, and Cypher null semantics.
- **Cost-based query planning:** bounded bushy join search, projection pruning, hash/nested/indexed joins, bounded lookup reuse, and selective Cypher anchor selection.
- **Direct source access:** validated CSV type discovery, demand-driven key/offset indexes, JDBC projection and equality pushdown, and optional Parquet column/row-group pruning.
- **Bounded source probes:** correlated table batches, JDBC combined reads with parameter/SQL limits, and exact scalar fallback for CSV and Parquet.
- **Adaptive metadata:** completed source scans can correct cardinality estimates; new indexes refresh affected plans while unrelated queries keep their cached plans.
- **Bounded preparation:** shared compilation limits for both languages, a finite queue, coordination of identical requests, cancellation-aware waiting, and pressure/work counters.
- **Materialized query reuse:** complete SPARQL/Cypher result bags, lazy equality indexes, verified snapshot freshness, bounded build admission, and accounting that includes open leases.
- **Controlled retention:** independent syntax and physical-plan caches with entry limits, estimated-byte limits, oversized-query bypass, and observable eviction counters.
- **Storage choice:** a pure-Java MVStore default and an optional RocksDB JNI provider behind a shared ordered-key/value contract.
- **Configurable HTTP access:** a `web.rya` profile on port 8080 with SELECT/ASK, atomic RDF loads/data updates, graph reads/replacement/deletion, and opt-in graph-local RDFS inference.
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

## Query your data

The source-tree launcher builds the reactor and assembles the application classpath.
Supply an existing CSV or Parquet file; no sample dataset is created or loaded.

```bash
bash scripts/euphorya.sh query-file /path/to/data.csv sparql \
  'SELECT ?s ?p ?o WHERE { ?s ?p ?o } LIMIT 100'

bash scripts/euphorya.sh query-file /path/to/data.csv cypher \
  'MATCH (n:rows) RETURN n LIMIT 100'
```

The `query-csv` command is an alias for `query-file`. Missing or invalid sources
fail explicitly. Synthetic graph and lake workloads live under `src/test` and
are excluded from the application artifact. The production CLI exposes `serve`,
`query-file`, `query-csv`, `parse`, and `parse-cypher`.

## Run the web.rya endpoint profile

Start the endpoints on `127.0.0.1:8080`:

```bash
# Native RDF, durable across restarts (omit store.path for ephemeral memory):
bash scripts/euphorya.sh serve --store.path=euphorya.mv.db
# Alternatively, query an external source without importing it (read-only):
bash scripts/euphorya.sh serve --file=/path/to/data.csv
# Or select a deployment properties file and override its port:
bash scripts/euphorya.sh serve --config environment.properties --port=9090
```

The default context and query parameters follow Apache Rya's [web controller](https://github.com/apache/rya/blob/master/web/web.rya/src/main/java/org/apache/cloud/rdf/web/sail/RdfController.java) and [deployment configuration](https://github.com/apache/rya/blob/master/web/web.rya/src/main/webapp/WEB-INF/spring/spring-root-accumulo.xml). This is an explicit compatibility subset. It preserves the legacy query/load paths and adds configurable graph-store and update paths; it does not emulate every Rya service or backend.

| Default endpoint | Behavior |
|---|---|
| `GET /web.rya/sparqlQuery.jsp` | Query form, served directly without a JSP container |
| `GET /web.rya/queryrdf?query=...` | Supported SPARQL SELECT and ASK queries; XML by default |
| `POST /web.rya/queryrdf` | Form-encoded `query`, raw `application/sparql-query`, or `application/sparql-update`; SELECT, ASK or supported data updates |
| `POST /web.rya/loadrdf` | Atomic RDF load; optional `format` and `graph` parameters |
| `POST /web.rya/update` | Raw `application/sparql-update` or form-encoded `update` |
| `GET/HEAD /web.rya/statements?default` | Read the default graph; use `?graph=IRI` for a named graph |
| `POST/PUT/DELETE /web.rya/statements?graph=IRI` | Merge, replace, or delete a graph; `?default` also supported |

`query.resultformat=json` selects SPARQL Results JSON; `xml` selects SPARQL Results XML. Accept negotiation also supports their standard media types. Duplicate parameters, unknown parameters and malformed queries are rejected. CONSTRUCT/DESCRIBE, authorization/visibility options, JSONP and `nullout` remain unsupported and return explicit errors. Cypher remains available through the CLI and Java APIs; these HTTP endpoints expose RDF/SPARQL.

```bash
curl --get http://127.0.0.1:8080/web.rya/queryrdf \
  --data-urlencode 'query=SELECT ?name WHERE { ?s <urn:euphorya:lake:file/rows/column/name> ?name }' \
  --data-urlencode 'query.resultformat=json'
```

For a native store, load RDF and query it immediately:

```bash
curl -X POST http://127.0.0.1:8080/web.rya/loadrdf \
  -H 'Content-Type: text/turtle' --data-binary '<urn:alice> <urn:name> "Alice" .'
curl --get http://127.0.0.1:8080/web.rya/queryrdf \
  --data-urlencode 'query=SELECT ?s ?name WHERE { ?s <urn:name> ?name }' \
  --data-urlencode 'query.resultformat=json'
curl -X POST http://127.0.0.1:8080/web.rya/update \
  -H 'Content-Type: application/sparql-update' \
  --data-binary 'INSERT DATA { GRAPH <urn:people> { <urn:bob> <urn:name> "Bob" } }'
curl 'http://127.0.0.1:8080/web.rya/statements?graph=urn:people'
```

Loads accept Turtle, TriG, N-Triples, N-Quads and RDF/XML. `format` overrides Content-Type; with neither, `/loadrdf` uses legacy RDF/XML. An explicit `graph` overrides document contexts; otherwise loads preserve them. Blank nodes have a fresh scope for each document. XML DTDs and external entities are disabled. Graph reads default to N-Triples and negotiate those same RDF formats via `Accept` or `format`. Graph names must be absolute IRIs. Empty named graphs remain addressable until deleted; the default graph always exists. The [Graph Store HTTP protocol](https://www.w3.org/TR/sparql11-http-rdf-update/) informs the graph methods: creation returns `201`, successful mutations `204`, and missing named graphs `404`. Automatic graph naming and conditional requests are not implemented.

The supported [SPARQL Update](https://www.w3.org/TR/sparql11-update/) subset is **INSERT DATA, DELETE DATA, CREATE, COPY, MOVE, ADD, CLEAR and DROP**, including prefixes, named graphs and multiple operations in one atomic request. Parsing and validation finish before mutation. Unsupported operations such as DELETE WHERE and LOAD fail the whole request; GET updates return `405`. Use graph PUT/DELETE for replacement/removal. DELETE DATA rejects blank nodes. Duplicate asserted quads are stored once.

CLEAR retains named-graph metadata; DROP removes it. Both accept DEFAULT, GRAPH, NAMED and ALL targets and SILENT. The default graph always remains addressable.

CREATE reports an existing graph as HTTP 409 unless SILENT is specified. COPY replaces the destination, ADD merges it, and MOVE removes the source after copying; the default graph always remains present. Missing source graphs fail with HTTP 404 unless SILENT is specified. Each update request is atomic, including mixed data/graph operations, and graph transfers preserve blank-node identity.

Set `query.infer=true` on SELECT, ASK or graph reads to request a **graph-local RDFS subset**: subclass/subproperty transitivity, inherited types/properties, domain typing and resource-object range typing. Rules follow [RDFS entailment](https://www.w3.org/TR/rdf11-mt/#rdfs-entailment), but axiomatic triples and datatype entailment are not implemented in this profile. Schema does not cross graph boundaries. Inference is recomputed over an immutable request snapshot, is bounded by query memory/deadline and `store.max-quads`, and never persists derived facts. Deleting assertions therefore retracts their consequences on subsequent reads. `inference.enabled=false` disables this mode.

Set `inference.profile=owl2-rl-core` to opt into the currently implemented **OWL 2 RL rule subset**. It adds resource-valued `owl:sameAs` replacement, equivalent classes/properties, inverse/symmetric/transitive properties, functional/inverse-functional properties, and selected contradiction checks (differentFrom, disjoint classes/properties, asymmetric/irreflexive properties and owl:Nothing). Contradictory inferred snapshots return HTTP 422; asserted reads remain available. Derived facts are recomputed and never persisted. Memory estimates conservatively include the rule working set; reasoning stops at memory, quad-count, cancellation or deadline limits.

This is **not full OWL 2 RL**. Unsupported OWL predicates/class-expression types are rejected during inferred reads, including list-based axioms, restrictions, keys and imports. Datatype entailment, literal equality and axiomatic triples remain unimplemented. The unqualified `owl2-rl` profile name is rejected to avoid advertising conformance that has not been established. Rules are based on the [W3C OWL 2 RL/RDF specification](https://www.w3.org/TR/owl2-profiles/#Reasoning_in_OWL_2_RL_and_RDF_Graphs_using_Rules).

ASK uses `engine.prepareAsk(request, budget)` / `engine.ask(request, budget)` and returns a boolean, stopping at the first solution and closing its cursors. HTTP serializes SPARQL Results JSON/XML booleans. SELECT/ASK patterns now support bag-preserving UNION, VALUES (including UNDEF), and MINUS; joins across partially bound branches use compatibility semantics. MINUS only removes compatible mappings whose bound domains intersect; its initial implementation streams a bounded nested anti-join. VALUES is limited to 4,096 rows per block and the existing query-text limit. ASK preparation uses compilation admission and source-version checks but is not yet retained in the SELECT prepared-plan cache.


Create `environment.properties` locally (it is ignored by Git):

```properties
server.host=127.0.0.1
server.port=8080
server.context-path=/web.rya
server.query-path=/queryrdf
server.form-path=/sparqlQuery.jsp
server.load-path=/loadrdf
server.graph-path=/statements
server.update-path=/update
store.writes-enabled=true
inference.enabled=true
inference.profile=rdfs
store.max-quads=100000
# Empty means ephemeral memory; use a dedicated MVStore file for persistence.
store.path=
query.timeout-seconds=120
query.memory-bytes=67108864
server.max-request-bytes=1048576
server.max-response-bytes=8388608
server.max-concurrent-queries=16
rya.displayqueryplan=false
# Set source.file instead of store.path for external read-only access.
source.file=
source.namespace=urn:euphorya:lake:
source.id=file
source.relation=rows
source.discovery-bytes=16777216
```

Precedence is defaults, classpath `environment.properties`, deployment file, environment variables, JVM properties, then CLI overrides. The deployment file is `--config`, `-Deuphorya.config`, or `EUPHORYA_CONFIG`, otherwise an existing working-directory `environment.properties`. Environment names use `EUPHORYA_` followed by the uppercase key with dots/hyphens replaced by underscores, such as `EUPHORYA_SERVER_PORT`. JVM properties use the exact key, such as `-Dserver.port=9090`. CLI accepts `--key=value` plus `--host`, `--port`, `--context-path`, and `--file` aliases in `--name=value` form. Empty or `/` context paths mount at the root; port `0` requests an available port.

The `server.*`, `query.*`, `source.*`, `store.*`, and `inference.*` settings are Euphorya controls; Rya's port was a servlet-container setting. The legacy `rya.displayqueryplan` key logs physical plans. Accumulo/MongoDB settings (`instance.*`, `mongo.*`, `sc.*`, `rya.tableprefix`, etc.) fail startup with a migration diagnostic rather than being ignored or assigned misleading meanings. Backend passwords are never echoed. Remove those settings and configure an Euphorya source or embed `RyaHttpServer` with a request-scoped `Sessions` factory.

With no `source.file`, the CLI serves a mutable native RDF store: ephemeral by default, or durable through MVStore when `store.path` is set. Its versioned quad codec preserves scoped blank nodes, literal types/languages and empty named graphs. A write publishes an immutable state only after a successful storage commit; an uncertain commit outcome requires closing and reopening the store before further use. `store.writes-enabled=false` returns `403` for mutations. `source.file` and `store.path` are mutually exclusive. External sources remain read-only and reject native write, graph-store and inference operations with `501`; no implicit ingestion occurs. File discovery happens at startup; restart after changing a discovered file.

The initial native store hydrates all assertions in memory and rebuilds query indexes per snapshot. It is bounded to 100,000 quads by default (configurable up to 1,000,000) plus conservative working-memory estimates; this is a functional persistence foundation, not a disk-indexed or distributed graph database. Every request opens, uses and closes its source session on one worker thread. This preserves source ownership but does not share physical plan caches across requests. The server is HTTP-only with no authentication implementation and defaults to loopback.

Active queries, worker count, pending tasks, request bytes and buffered response bytes are bounded. Saturated handlers return `503`; a full transport task queue can reject a connection before an HTTP response. Deadlines close the exchange and signal cooperative cancellation; a timed-out client may see a closed connection. Results are buffered within the configured cap so errors do not masquerade as truncated successful results; exceeding it returns `507`. Request bodies exceeding their cap return `413`. Native count/estimated-memory limits also return `507`; transport buffers are separate from the engine's query memory account. A lost connection during commit can leave the client uncertain whether a write succeeded; no automatic replay is performed.

## Embed a source-backed graph

Discover a file once, register it, and query either graph view:

```java
var path = Path.of("/path/to/data.csv");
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

This source API is executable through the same sessions used by both query languages. The SPARQL planner now compares bounded batch index joins against hash, scalar and memoized joins. Eligible single-branch virtual RDF mappings pass correlated probes directly into JDBC; snapshot metadata advertises single-column primary-key access without claiming selectivity for composite keys. Set `PlannerOptions.batchedJoins` to false for scalar/hash comparisons. Native unions, multiple contributing mappings, OPTIONAL and Cypher joins retain their existing execution paths.

Batch joins retain at most 64 outer rows (normally 32 for JDBC), use a memory-aware window and stream matching results. Request metadata and RDF deduplication share the query memory budget; underestimated or oversized rows fail cleanly when that budget is exhausted. Every shared RDF variable is rechecked, duplicate requests retain multiplicity, and LIMIT/cancellation closes active readers. `RDF_BATCHES`, `RDF_BATCH_REQUESTS` and `BATCH_JOIN_INPUT_ROWS` expose this execution separately from physical SQL reads.

The CSV-to-H2 regression first observes CSV cardinality, then compares the same 64-row join with batching disabled/enabled: **64 scalar SQL reads versus two combined SQL reads**, with identical result bags and zero retained bytes after completion. This is a work-count regression, not a production latency claim.

## Architecture

```mermaid
flowchart TD
    App[Application / CLI] --> Server[Configurable HTTP server]
    Server --> Engine[Engine: dispatch, compilation, plan caches]
    App --> Engine
    Engine --> Frontends[SPARQL / Cypher syntax adapters]
    Engine --> Runtime[Language-specific streaming execution]
    Engine --> Results[Bounded materialized results / lazy postings]
    Runtime --> Planner[Cost-based planning]
    Planner --> Sources[Source interfaces and metadata]
    App --> Federation[Virtual RDF / property-graph mappings]
    Federation --> Sources
    App --> Readers[CSV / JDBC / optional Parquet]
    Readers --> Sources
    Sources --> Algebra[Owned algebra and value model]
    Frontends --> Algebra
    Server --> RdfIO[Isolated RDF syntax adapter]
    App --> Native[Native RDF store / graph-local inference]
    Native --> Sources
    Native --> KV[Ordered key/value interface]
    Storage[MVStore / optional RocksDB] --> KV
```

Seven Maven layer aggregators organize twenty-two implementation and verification modules:

| Layer | Modules | Responsibility |
|---|---|---|
| Foundation | `model`, `algebra` | Typed values, identity, logical plans, language contracts |
| Storage | `storage-api`, `storage-mvstore`, `storage-rocksdb` | Ordered bytes, providers, transactions, cursor ownership |
| Sources | `source-api`, `rdf-memory`, `rdf-store`, `graph-memory`, `federation` | Source/mutation contracts, native snapshots, RDF persistence, virtual graph mappings |
| Adapters | `connectors`, `connectors-parquet`, `rdf-io`, `sparql`, `cypher` | Source readers and isolated query/RDF syntax dependencies |
| Query | `planner`, `runtime` | Physical planning, streaming operators, resource accounting |
| Application | `engine`, `server`, `cli` | Composition, HTTP endpoints, preparation, bounded materialization, execution APIs |
| Verification | `integration-tests`, `conformance` | End-to-end contracts and compatibility evidence |

Each module exposes focused entry points and keeps implementation details in named internal packages. Automated checks enforce dependency boundaries, package layout, and ownership of internal imports. The native RDF codec uses the storage contract; CLI composition selects MVStore. Durable property-graph codecs and disk-based RDF indexes remain separate milestones.

## Materialized queries across datasets

`EuphoryaEngine.materialize(request, cache, budget)` executes a supported query once and retains its complete result for repeated lookups. It works over the same federated views as streaming execution: a SPARQL join can combine native RDF, CSV, Parquet and JDBC relations; supported Cypher patterns can follow mapped relationships across source tables. Registration and graph mappings remain metadata. Only the requested query result is materialized, with no import of external tables into native storage.

Keep the source session and cache alive while serving lookups. For example, with `registration` containing CSV `people`, SQL `locations` and Parquet `scores`:

```java
var query = QueryRequest.sparql("""
    SELECT ?id ?name ?score WHERE {
      ?p <urn:lake:csv/people/column/id> ?id .
      ?p <urn:lake:csv/people/column/name> ?name .
      ?l <urn:lake:sql/locations/column/ID> ?id .
      ?s <urn:lake:parquet/scores/column/id> ?id .
      ?s <urn:lake:parquet/scores/column/score> ?score
    }
    """, "urn:lake:");
try (var cache = new MaterializedQueryCache();
     var session = registration.open(budget)) {
    var engine = new EuphoryaEngine(session.rdf("default", nativeDataset),
                                   session.graph("default"));
    try (var result = engine.materialize(query, cache, budget)) {
        var id = new Term.Literal("p7",
            new Term.Iri("http://www.w3.org/2001/XMLSchema#string"), Optional.empty());
        try (var matches = result.lookup(Map.of("id", id), budget)) {
            matches.forEachRemaining(System.out::println);
        }
    }
    // The completed result is reused while its source snapshot remains valid.
    try (var reused = engine.materialize(query, cache, budget)) {
        System.out.println(reused.rowCount());
    }
    System.out.println(cache.stats());
}
```

Use `QueryRequest.cypher(...)` with the same API. Lookup keys retain their language types (`Term` for RDF, `GraphValue` for Cypher). Lookups filter the **final projected result**, after DISTINCT/offset/LIMIT; they do not push a new WHERE condition ahead of those operations. Duplicate rows retain multiplicity, SPARQL unbound variables never match a supplied value, and explicit Cypher null remains distinct. A `MaterializedResult` also implements `ScanSource` for composition with the planner/runtime's existing scan contract.

The first lookup builds a posting index only for a requested column; later lookups choose the smallest available posting and check all supplied keys exactly. If an index cannot fit, the same materialized rows are scanned with cancellation checks. Empty results retain their projected variable names. Concurrent requests for the same query/data version coordinate one build; execution stays on the owning caller thread so source thread confinement is preserved.

Default `MaterializationPolicy` limits:

| Control | Default |
|---|---|
| Total estimated retained/reserved cache memory | 16 MiB |
| One result, including its indexes | 4 MiB / 10,000 rows |
| Cached entries | 32 |
| Lazy indexes per result | 2, at most 1 MiB each |
| Concurrent builds / waiting callers | 2 / 32 |
| Retention | Five minutes; expiration is checked on acquisition |

Pass a custom policy to `new MaterializedQueryCache(policy)`. Builders reserve their allowance before reading sources. Rows, keys, posting indexes, active builds and leased entries share the total cache accounting. LRU eviction releases unleased entries; `clear()` invalidates pending publication but keeps existing leases charged until closed. Close results and their cursors promptly. Oversized results and exhausted build/memory capacity throw `MaterializationCapacityException` before any partial result is published; use a smaller projection/LIMIT or ordinary streaming `engine.query(...)`. Cache accounting uses conservative estimates, separate from source indexes, driver buffers, per-query operator memory and JVM RSS.

`DataVersion` deliberately differs from `PlanningVersion`: publishing a source index or improving a cardinality estimate does not invalidate a complete result. CSV/Parquet verify the pinned file generation before reuse; JDBC results stay inside their source transaction; immutable native snapshots retain their identity. Changing data, closing a source session, or requesting a new snapshot prevents reuse of the old result. Custom sources decline materialization by default until they implement the verified data-version contract. Retention time is a memory policy, never permission to serve stale data.

This release exposes explicit, in-process materialization through the Java API. Reuse is scoped to the originating graph view and its live snapshots; the HTTP request-per-session profile does not yet share these materializations across requests. Persistent named views, automatic subquery substitution, incremental refresh, spill and distributed/global snapshot coordination remain future work. GeoParquet still requires its geometry adapter, and existing SPARQL/Cypher language limits apply.

Verification includes a four-source native/CSV/JDBC/Parquet join followed by 1,000 lookups with **zero additional source scans**, plus a Cypher relationship across CSV and JDBC. The pinned 471-event USGS fixture exercises both languages: **2,000 lookups, two builds, two indexes, 2,000 examined result rows and 915,718 estimated retained bytes**. These are correctness and work-count checks, not production latency or throughput claims.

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

## SPARQL filtering and ordered queries

SELECT and ASK support `FILTER`, `BIND`, expression projections, conditional `OPTIONAL`, `ORDER BY`, `REDUCED`, and SELECT subqueries over the implemented algebra. Expressions include numeric arithmetic/comparison, boolean logic, `sameTerm`, `BOUND`, `IF`, `COALESCE`, `IN`/`NOT IN`, RDF type tests, `STR`, `LANG`, `DATATYPE`, `STRLEN`, case conversion, `CONTAINS`, `STRSTARTS`, `STRENDS`, `LANGMATCHES`, and `CONCAT`.

```sparql
SELECT ?subject ?score ?doubled
WHERE {
  ?subject <urn:score> ?score .
  ?subject <urn:category> <urn:active> .
  FILTER(?score >= 10)
  BIND(?score * 2 AS ?doubled)
}
ORDER BY DESC(?doubled) ?subject
LIMIT 20
```

The planner pushes safe conjuncts into fully bound scans before joining. `sameTerm(?variable, constant)` and IRI equality can become exact source bindings; numeric `=` retains value comparison so different lexical forms are not lost. Residuals preserve source lookup and batch capabilities. `PlannerOptions.predicatePushdown` disables this optimization for comparison. Fully bound subquery/VALUES/UNION regions use the same cost model for hash, scalar, memoized, and eligible batched index joins; nullable regions retain SPARQL compatibility semantics.

Eligible `ORDER BY ... OFFSET ... LIMIT` plans retain at most `OFFSET + LIMIT` candidates in a heap, evaluate and decode sort expressions once per input row, and preserve all required comparisons before slicing. DISTINCT is a barrier to that bound. Sorting still reads its input; unbounded sorting consumes accounted memory and fails at the query budget because disk spill is not implemented. Cursors release retained state on exhaustion, early close, cancellation, and failures.

FILTER discards expression-error rows; BIND leaves an errored target unbound; OPTIONAL tests its condition against the merged mapping before deciding whether to emit an unmatched left row. Boolean operators, IF and COALESCE preserve their error/short-circuit semantics. Resource failures propagate rather than becoming unbound values. Numeric inputs/arithmetic and CONCAT have a 65,536-character scalar limit. Invalid numeric/boolean lexical EBVs and NaN relational operators follow [SPARQL expression rules](https://www.w3.org/TR/sparql11-query/#expressions); dedicated normative tests cover these cases where the pinned independent evaluator differs.

Controlled 10,000-row fixtures reduce examined rows from **20,000 to 2** for a selective exact-term join, and join candidates from **10,000 to 10** for a numeric residual. `OFFSET 5 LIMIT 10` sorting uses **16,860 bytes of accounted retained state**. A 1,000-row subquery join examines **2,000 rows**, rather than rescanning one branch per outer row. These are deterministic work/memory checks, not throughput claims. Integration tests also execute filtered, ranked joins across native RDF, CSV, JDBC and Parquet, and verify that filtered JDBC batches retain the two-read path for 64 probes.

## Supported scope

| Area | Current support | Remaining work |
|---|---|---|
| SPARQL | SELECT/ASK, BGP, UNION, VALUES/UNDEF, MINUS, conditional OPTIONAL, FILTER/BIND, scalar expressions, ORDER BY/top-k, subqueries, DISTINCT/REDUCED, slices; native data and graph-transfer updates | Remaining scalar functions, aggregates, EXISTS, paths, broader query forms and updates |
| Cypher | Node scans and one fixed relationship, labels/directions, property projection, DISTINCT, slices | WHERE, multi-hop/variable-length traversal, broader clauses and writes |
| CSV | Full-column type validation, direct reads, bounded adaptive/eager offset indexes | Persistent generation-safe auxiliary indexes and richer predicates |
| JDBC | Metadata mapping, projected/equality reads, bounded correlated batches, statement reuse, cardinality feedback | Cypher join batching, broader driver qualification, shared snapshot coordination |
| Parquet | Optional flat scalar reader, projection, row-group pruning | Richer logical types, page/Bloom access, object stores, GeoParquet |
| Native graph storage | Atomic RDF mutations, immutable snapshots, optional MVStore persistence and bounded RDFS/OWL RL core inference; in-memory property graphs | Disk-based RDF indexes, durable property graphs, partitioning |
| Scale | Local streaming execution, bounded compilation admission, and bounded metadata/execution state | Distributed exchanges, execution backpressure, spill, recovery |

The remaining SPARQL completion work includes aggregates/GROUP BY/HAVING; EXISTS/NOT EXISTS; remaining scalar functions, casts, regex and date/time value comparison; property paths; FROM/FROM NAMED and SERVICE; CONSTRUCT/DESCRIBE; DELETE/INSERT WHERE, DELETE WHERE and LOAD; and full protocol/service-description coverage. Full OWL 2 RL additionally requires the rule families listed above and a complete normative/differential test inventory. These are outstanding implementation tasks, not certified features.

Unsupported constructs fail explicitly. SPARQL and Cypher retain their own identity, null, bag, and traversal rules throughout planning and execution.

## Verification

The latest local verification passed **490 Java tests and nine Python gate tests**, with no failures or skips. The gate records the tested source fingerprint. Selected compatibility coverage includes:

- 28 W3C basic SPARQL cases.
- Five selected openCypher M23 scenarios.
- 600 generated SPARQL queries compared with Jena under optimized and baseline configurations.
- Differential expression/error, FILTER/BIND, conditional OPTIONAL, ordering and subquery cases with optimizations enabled and disabled; ordered cases compare result sequences as well as bags.
- Explicit rejection boundaries, source failure/cleanup probes, storage recovery smoke tests, concurrent cache tests, compilation saturation/cancellation probes, same-query compilation coordination, mixed-language concurrent native graph execution, and HTTP/configuration compatibility tests. Native HTTP tests additionally cover graph lifecycle, atomic malformed-batch rejection, persistence restart, inference retraction, media negotiation and read-only source boundaries; store tests inject write/commit/close failures.

In the controlled compilation test, eight simultaneous identical misses invoke one compiler and reuse its retained result for seven followers while unrelated work progresses. The mixed native-graph fixture executes 64 SPARQL/Cypher queries over 1,000-row graphs with exactly four cached compilation stages (two syntax, two physical), versus 128 stages with caching disabled. These are work-count and correctness checks, not production throughput measurements.

A real H2 fixture executes 64 correlated probes in two combined reads instead of 64 scalar reads, with identical result bags across duplicate rows/requests, nulls, composite bindings, empty projections and case-insensitive database collation. CSV and Parquet fallback paths retain exact results and close their cursors and accounted buffers. The SPARQL federation tests also verify this reduction with scan residuals, while preserving result bags. These counters do not measure production latency.

Run the real-data acceptance suite locally:

```bash
bash scripts/verify-real-data.sh
```

It builds the current CLI and starts separate JVM server processes against a pinned **471-event USGS catalog from January 1, 2024**. The original CSV and its source URL/SHA-256 are in [the fixture provenance](euphorya-cli/src/test/resources/usgs/provenance.json). Credit: U.S. Geological Survey; USGS-produced data are [public domain](https://www.usgs.gov/faqs/are-usgs-reportspublications-copyrighted). Tests use this frozen input offline, after Maven dependencies have been resolved.

Python's CSV reader supplies independent expected result bags. Checks cover all 471 records, a 13-network join, filtered/ranked numeric and CSV queries, exact timestamps and decimal depths, 84 absent RDF optional values, JSON/XML responses, all five RDF format roundtrips, graph isolation, mutations/rollback, inference retraction, persistence across JVM restart, and direct CSV access through SPARQL HTTP and the Cypher CLI. RDF is rendered only as a test fixture with a small explicit test ontology; connector tests query the original CSV directly. CSV intentionally preserves empty cells as empty strings (`\N` is the null marker) and keeps mixed integer/decimal spellings as text; the test verifies those semantics separately from the explicitly typed RDF fixture.

The suite writes its checks, dataset/source fingerprints and startup logs to `target/real-data/`. It is a correctness acceptance test, not a throughput or hyperscale benchmark. It does not add any push-triggered build.

This is partial compatibility evidence. Full standards conformance, independent certification, production latency distributions, and distributed-scale performance remain release goals. Run verification locally when needed with `bash scripts/verify-certification.sh`; no GitHub Actions workflow runs automatically.

## Provenance and third-party notices

Euphorya is an independent implementation. It contains no Apache Rya evaluator or storage code and does not promise Rya format compatibility.

The Cypher frontend uses the unmodified openCypher M23 grammar with pinned ANTLR generation. Its source attribution remains in the grammar, and its Apache 2.0 license and notice are retained with the adapter. Pinned W3C/openCypher test fixtures retain their upstream licenses. Original URLs, revisions, and file hashes are recorded in [fixture provenance](euphorya-conformance/src/test/resources/upstream/provenance.json).

RDF4J supplies SPARQL parsing, Jena is a test-only reference evaluator, and RocksDB is an optional JNI dependency. Their runtime/library boundaries are checked automatically. See the retained [Apache 2.0 license text](third-party/Apache-2.0.txt) and bundled upstream license/notice files for third-party terms.
