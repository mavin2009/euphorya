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
# Zero disables the quad-count quota; request/query budgets still apply.
store.max-quads=0
store.cache-mib=64
# Empty means ephemeral memory; use a dedicated MVStore file for persistence.
store.path=
query.timeout-seconds=120
query.memory-bytes=67108864
server.max-request-bytes=1048576
server.max-response-bytes=8388608
server.max-concurrent-queries=16
rya.displayqueryplan=false
# External read-only access; add enrichment-file to combine with a native reference store.
source.file=
source.enrichment-file=
# Optional comma-separated identity columns, including composite keys.
source.key-columns=
source.namespace=urn:euphorya:lake:
source.id=file
source.relation=rows
source.discovery-bytes=16777216
```

Precedence is defaults, classpath `environment.properties`, deployment file, environment variables, JVM properties, then CLI overrides. The deployment file is `--config`, `-Deuphorya.config`, or `EUPHORYA_CONFIG`, otherwise an existing working-directory `environment.properties`. Environment names use `EUPHORYA_` followed by the uppercase key with dots/hyphens replaced by underscores, such as `EUPHORYA_SERVER_PORT`. JVM properties use the exact key, such as `-Dserver.port=9090`. CLI accepts `--key=value` plus `--host`, `--port`, `--context-path`, and `--file` aliases in `--name=value` form. Empty or `/` context paths mount at the root; port `0` requests an available port.

The `server.*`, `query.*`, `source.*`, `store.*`, and `inference.*` settings are Euphorya controls; Rya's port was a servlet-container setting. The legacy `rya.displayqueryplan` key logs physical plans. Accumulo/MongoDB settings (`instance.*`, `mongo.*`, `sc.*`, `rya.tableprefix`, etc.) fail startup with a migration diagnostic rather than being ignored or assigned misleading meanings. Backend passwords are never echoed. Remove those settings and configure an Euphorya source or embed `RyaHttpServer` with a request-scoped `Sessions` factory.

With no `source.file`, the CLI serves a mutable native RDF store: ephemeral by default, or durable through MVStore when `store.path` is set. Its versioned quad codec preserves scoped blank nodes, literal types/languages and empty named graphs. A write publishes an immutable state only after a successful storage commit; an uncertain commit outcome requires closing and reopening the store before further use. `store.writes-enabled=false` returns `403` for mutations. Combining `source.file` with `store.path` requires `source.enrichment-file`, described below. Without enrichment, external-source sessions reject native write, graph-store and inference operations with `501`; no implicit ingestion occurs. With enrichment, these operations address only the native reference store. External files always remain read-only. File discovery happens at startup; restart after changing a discovered file.

New persistent native stores use dictionary-encoded terms and six ordered disk indexes (GSPO, GPOS, GOSP, SPOG, POSG and OSPG). Opening a query pins a read transaction without hydrating assertions or rebuilding indexes. Prefix cardinalities come from MVStore tree metadata; bounded HyperLogLog sketches estimate distinct terms for planning. Atomic mutations update indexes, counts and sketches together. `store.max-quads=0` (default) removes the count quota; capacity depends on disk and configured operation budgets. `store.cache-mib` controls the MVStore page-cache target, separately from query working memory and JVM heap. Dictionary caches and mutation batches are bounded. Bulk loading should use bounded atomic requests; a single enormous graph mutation can still require substantial storage-engine working memory.

Readers share access, while writes wait for pinned readers to close; this is a single-writer local store, not distributed storage or concurrent-write MVCC. Existing version-one files retain the legacy memory-resident implementation without an implicit migration. Ephemeral stores also remain memory-resident and reuse their asserted index until a mutation. Inference and reference-index construction still require explicitly budgeted materialization; disabling the count quota does not make these operations unbounded. Deleted dictionary terms remain on disk; compaction of unreachable terms is future work. Distinct-count sketches retain historical values after deletion until their scope empties, affecting estimates but never query membership.

Every request opens, uses and closes its source session on one worker thread. Persistent access indexes are shared; physical plans are not cached across HTTP requests. The server is HTTP-only with no authentication implementation and defaults to loopback.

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

Automatic CSV discovery validates the complete file and preserves identifier columns such as `id` as text. Mixed integer/base-ten fractional columns promote to `DECIMAL`, retaining their original lexical spelling and avoiding binary floating-point rounding. Oversized integers can also use decimal values. Leading-zero codes remain text. Null markers are ignored during inference; empty cells remain empty strings, so a column containing blanks remains text. JDBC `DECIMAL`/`NUMERIC` uses the same exact scalar type. Decimal lexical values are limited to 4,096 characters. SPARQL maps them to `xsd:decimal` for numeric comparisons and arithmetic; Cypher returns exact decimal values. This does not add SPARQL aggregates or Parquet decimal decoding. Stable row identity is required: use the `id` convention, database primary-key metadata, or explicit identity columns. Discovery and index construction consume real work; counters report them separately from subsequent queries.

For SQL, use `new JdbcConnector().table(connectionFactory, relation)` to discover schema, primary keys, and foreign keys. Each opened table snapshot owns its source transaction and bounded prepared-statement pool. Database indexes remain under the database's control, and separate tables/sources do not share a global snapshot guarantee.

Parquet support is optional. Add the `io.euphorya:euphorya-connectors-parquet` artifact alongside the engine and connectors to register its file provider. The default CLI excludes Parquet/Hadoop dependencies. The current reader supports a flat scalar profile with footer discovery, projection, and conservative row-group pruning.

Files without an `id` column can declare row identity with `source.key-columns=document,revision` in server configuration, or a final `--key-columns=document,revision` argument to `query-file`. These are metadata overrides; no synthetic column or rewritten file is created. Column names must exist, be distinct, and name a stable non-null unique key (the declaration itself does not prove uniqueness). Omit the setting to use the source's existing key metadata. The override also works with reference enrichment. The embedded `AutoCatalog.Builder.add` overload accepts key columns directly.

## Reference graph enrichment

The federated RDF view unions native triples with virtual table triples. A union alone does not establish that a text value identifies a reference entity. **Virtual enrichment** adds that connection: a city-only source can expose its state from an imported reference graph, without adding columns to the file or maintaining a city-to-state dictionary.

For a CSV whose only column is `city`, create `/data/enrichment.properties`:

```properties
profile=wikidata-us-cities
column=city
language=en
```

Set these server properties and start with `bash scripts/euphorya.sh serve --config /data/environment.properties`:

```properties
source.file=/data/cities.csv
source.enrichment-file=/data/enrichment.properties
store.path=/data/reference.mv
```

Import the reference RDF through `/web.rya/loadrdf`, or use an existing native store. The profile uses Wikidata's [direct RDF vocabulary](https://www.mediawiki.org/wiki/Wikibase/Indexing/RDF_Dump_Format): normalized labels/aliases in the configured language, city types through `P31`/`P279`, United States context through `P17`, and `P131` administrative relationships up to a U.S. state. City, county and state facts come entirely from the imported graph. Include the relevant class hierarchy and intermediate relationships; incomplete reference data can leave values unresolved. There are no runtime requests to Wikidata.

```sparql
PREFIX col: <urn:euphorya:lake:file/rows/column/>
SELECT ?city ?state ?entity ?status WHERE {
  ?row col:city ?city ; col:city_status ?status .
  OPTIONAL { ?row col:state ?state }
  OPTIONAL { ?row col:city_entity ?entity }
}
```

The original city value stays intact. `city_entity` and `state_entity` are real RDF IRIs, so queries can follow further predicates on the imported entities. `city_status` distinguishes `MATCHED`, `AMBIGUOUS`, `UNMATCHED`, `MISSING_CONTEXT` and `NULL`. `state_status` also reports missing or ambiguous canonical labels (`UNLABELLED`/`AMBIGUOUS_LABEL`); a uniquely identified state keeps its entity IRI even without a usable label. An absolute IRI in the source is treated as an entity identifier and still checked against the profile's type/context rules. The properties adapter and Wikidata profile default to `text.match=folded`: Unicode NFKC normalization, surrounding-whitespace removal, then locale-independent upper/lower case normalization. Accents and punctuation remain significant. This is normalized whole-label equality, not fuzzy guessing. `text.match=exact` preserves exact-label behavior. Original values, RDF literal equality and entity IRI case remain unchanged. Multiple eligible entities remain ambiguous even if a query filters for one state; uniqueness is relative to the imported graph.

For embedded CSV, JDBC or Parquet sources, wrap the discovered `TableSource` before registering it:

```java
var enriched = new EnrichedTable(table, reference,
    EnrichmentPlan.wikidataUsCities("city", "en"));
// Register enriched with AutoCatalog; reference is a pinned RdfDataset.
// Pass the same reference to session.rdf("default", reference).
```

These classes live in `io.euphorya.federation.enrichment`. For indexed embedded lookup, wrap the pinned reference snapshot and its matching quads in `io.euphorya.text.lucene.LuceneRdfIndex`, then pass that wrapper as `reference`; close it after all source sessions/cursors. Generic `RdfDataset` implementations retain a cancellable scan fallback. The legacy explicit `EnrichmentPlan` constructor retains exact matching; its extended constructor accepts normalization and row context. Both graph views expose the virtual columns; the embedded Cypher API can run `MATCH (n:rows) RETURN n.city, n.state, n.city_status`. The HTTP API remains SPARQL. A one-column source without a primary key uses distinct non-null city values as node identity: duplicate identical rows collapse and null-only rows are omitted. Multi-column sources retain the usual primary-key requirement.

Configure a semantic role once per source; individual names and relationships require no mappings. For other vocabularies, use `profile=custom` with `entity.type`, `projection.relation` and `projection.type` as absolute IRIs. Optional controls are `column`, `projection.column`, comma-separated `labels` (canonical first, aliases after), `language` (empty for plain strings), `type.predicate`, `subclass.predicate`, `reference.graph`, and the paired `constraint.predicate`/`constraint.iri`. `reference.graph` selects a named reference graph; omission selects the default graph. Both Java and properties configuration support up to 16 projections, 16 constant constraints and eight row-context fields. The singular settings remain compatible. Named lists use `projections=region,parent`, `constraints=country,active` and `contexts=region,registry`, with settings under `projection.<id>.`, `constraint.<id>.` and `context.<id>.`. `projections=` permits entity resolution without derived relationships. Unknown, conflicting and orphaned settings, duplicate declarations and output-column collisions fail startup.

Row context disambiguates homonyms using data already present in the row, without a dictionary of city names. Add `context.column=region` to match the resolved state's labels/aliases against the source's `region` column. `context.projection=state` selects the configured target projection. For identifiers, `context.predicate` selects a reference predicate and `context.prefix` adds a vocabulary-specific prefix. Context columns resolve case-insensitively only when the source header is unambiguous; text, integer, decimal, floating and boolean scalar fields are accepted. Original field names remain unchanged. A context's `match=exact|folded|inherit` controls literal comparison independently of label matching; IRI identifiers always retain exact case. Explicit predicate checks compare scalar lexical values, not numeric ranges or approximate similarity.

Missing or blank required context fails closed with `MISSING_CONTEXT`. `required=false` skips only missing evidence; present contradictions still reject the candidate. All present evidence must agree, and multiple surviving entities remain `AMBIGUOUS`. Cache keys distinguish every context value and missing value. For example, resolve organizations using a label and two independent identifiers, with no organization-name dictionary:

```properties
profile=custom
column=organization_name
entity.type=urn:ontology:Organization
projections=
contexts=registry,country
context.registry.column=registry_id
context.registry.projection=@self
context.registry.predicate=urn:ontology:registrationCode
context.registry.match=exact
context.country.column=country_iri
context.country.projection=@self
context.country.predicate=urn:ontology:country
```

`@self` checks the candidate entity. A projection context instead names the configured output column (for example, `resolved_region`), which can differ from its declaration ID. Semantic roles and vocabularies remain explicit metadata; the resolver does not infer arbitrary ontology alignments.

The index layers serve different jobs:

| Data/access path | Current index mechanism |
| --- | --- |
| Imported reference labels and aliases | Lucene normalized whole-label postings |
| CSV equality lookups | Bounded adaptive value-to-file-offset postings, scoped to a table session |
| Parquet reads | Projection, row-group statistics pruning and supported predicate pushdown |
| JDBC reads | SQL pushdown and the external database's indexes |
| Ordered native storage | MVStore; optional RocksDB key/value adapter |

RocksDB does **not** currently persist the lake indexes, and Lucene does **not** index every lake column. Native server persistence uses MVStore. Derived enrichment columns currently use residual filtering over source rows.

The HTTP enrichment adapter builds a **Lucene disk index** for configured label predicates on first query access to a committed reference generation. Posting keys include graph, predicate, language and normalized text; candidates are rechecked after lookup. Readers are shared across requests, and active requests lease their old generation across writes. A new generation is published only after a complete build; retired indexes are removed when their last lease closes. This also reuses the native reference snapshot and its graph indexes between enrichment requests. Index construction is source-opening work, not hidden query planning work.

The enrichment file accepts `text.ram-buffer-mib=2` (1–64 MiB) and `text.disk-bytes=268435456`. A conservative input-admission allowance and a completed-file size check enforce the disk limit; exceeding it rejects the build rather than publishing a partial index. The [Lucene RAM buffer](https://lucene.apache.org/core/10_3_2/core/org/apache/lucene/index/IndexWriterConfig.html#setRAMBufferSizeMB(double)) controls flushing, not total JVM memory. Index files are temporary, rebuilt after restart, and never contain source-table payloads. This is a whole-label/entity lookup index, not a general phrase, ranking or fuzzy-search query language.

Resolution runs only when a query needs derived values, using the reference dataset's existing access paths. Original source indexes and projection remain available. Derived-column filters currently use exact residual checks over source rows, not a persisted state index. Each open enrichment snapshot has a bounded LRU result cache (`cache-bytes=1048576`, zero disables it, maximum 64 MiB). The cache stores compact resolutions, not source rows; it is separate from query scratch memory. Repeated resolutions within that session reuse it, while HTTP requests open fresh table/resolution sessions and share the reference postings. CSV adaptive indexes still belong to their table session. Verified source and reference identities participate in materialized-result validity; unverifiable references bypass resolution caching. New sessions see reference updates; existing sessions remain pinned to their reference snapshot.

Traversal scratch shares the query memory budget, checks cancellation/deadlines and closes on early termination. `projection.depth` and `type.depth` default to 8 (maximum 32); `max-visited=4096` limits reference rows examined per resolution (maximum 65,536). Exhausting a limit fails the query instead of returning a partially checked match. Single-column identity deduplication is also query-budgeted. This feature does not change the native store's size limits or establish full-Wikidata-scale support.

Tests cover both languages over CSV/JDBC/Parquet, ambiguity, cycles, named graphs, cache eviction, cancellation and materialized-result invalidation. A controlled graph with **10,023 triples** requires **26 reference-row reads** on the first lookup pass and **zero** on repetition, with **3,480 accounted cache bytes**; these are work-count checks, not latency measurements. The normalized/context fixture indexes **10,008 labels** into about **756 KB of disk files** and examines **11 posting candidates with zero reference-label scan rows**; repeated resolutions use the bounded cache. A separate HTTP test imports a [pinned Wikidata extract](euphorya-cli/src/test/resources/wikidata/provenance.json), resolves Chicago through Cook County to Illinois, updates the reference, and verifies persistence after restart without changing the CSV.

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
    App --> Text[Lucene normalized reference postings]
    Text --> Sources
    Sources --> Algebra[Owned algebra and value model]
    Frontends --> Algebra
    Server --> RdfIO[Isolated RDF syntax adapter]
    App --> Native[Native RDF store / graph-local inference]
    Native --> Sources
    Native --> KV[Ordered key/value interface]
    Storage[MVStore / optional RocksDB] --> KV
```

Seven Maven layer aggregators organize twenty-three implementation and verification modules:

| Layer | Modules | Responsibility |
|---|---|---|
| Foundation | `model`, `algebra` | Typed values, identity, logical plans, language contracts |
| Storage | `storage-api`, `storage-mvstore`, `storage-rocksdb` | Ordered bytes, providers, transactions, cursor ownership |
| Sources | `source-api`, `rdf-memory`, `rdf-store`, `graph-memory`, `federation`, `text-lucene` | Source/mutation contracts, native snapshots, RDF persistence, virtual graph mappings |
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

Virtual RDF source estimates now account for bound constant keys, while a separate scan-cost estimate retains the actual work of an unindexed scan. Warm postings expose their selectivity to join planning; source projections and residual filters preserve these costs. In the 1,000-row contracts exercise, the warmed selective join examines **2 source rows**, down from **1,001**, with **1,810 accounted query bytes**, down from **1,184,608**. These are work and memory-accounting measurements, not total process memory or throughput claims.

The planner pushes safe conjuncts into fully bound scans before joining. `sameTerm(?variable, constant)` and IRI equality can become exact source bindings; numeric `=` retains value comparison so different lexical forms are not lost. Residuals preserve source lookup and batch capabilities. `PlannerOptions.predicatePushdown` disables this optimization for comparison. Fully bound subquery/VALUES/UNION regions use the same cost model for hash, scalar, memoized, and eligible batched index joins; nullable regions retain SPARQL compatibility semantics. Adjacent BGP patterns around VALUES remain one join-search region, while VALUES retains duplicate and UNDEF compatibility semantics. Reordering does not cross OPTIONAL, FILTER, BIND or subquery scope boundaries. Large BGPs use deterministic connected-first fallback with up to four starting points, comparing complete plan costs so a cheap reference scan cannot always hide a better selective lake key. Additional starts are limited by the candidate allowance and region size; the required fallback still completes when DP exhausts its budget. Reported planning candidates count DP alternatives, not fallback cost evaluations. This remains bounded heuristic search, not a global optimality guarantee.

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
| Native graph storage | Atomic RDF mutations, immutable snapshots, optional MVStore persistence and bounded RDFS/OWL RL core inference; in-memory property graphs | Durable property graphs, partitioning, dictionary reclamation |
| Scale | Local streaming execution, bounded compilation admission, and bounded metadata/execution state | Distributed exchanges, execution backpressure, spill, recovery |

The remaining SPARQL completion work includes aggregates/GROUP BY/HAVING; EXISTS/NOT EXISTS; remaining scalar functions, casts, regex and date/time value comparison; property paths; FROM/FROM NAMED and SERVICE; CONSTRUCT/DESCRIBE; DELETE/INSERT WHERE, DELETE WHERE and LOAD; and full protocol/service-description coverage. Full OWL 2 RL additionally requires the rule families listed above and a complete normative/differential test inventory. These are outstanding implementation tasks, not certified features.

Unsupported constructs fail explicitly. SPARQL and Cypher retain their own identity, null, bag, and traversal rules throughout planning and execution.

## Verification

The latest local verification passed **519 Java tests and nine Python gate tests**, with no failures or skips. The gate records the tested source fingerprint. Selected compatibility coverage includes:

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

Python's CSV reader supplies independent expected result bags. Checks cover all 471 records, a 13-network join, filtered/ranked numeric and CSV queries, exact timestamps and decimal depths, 84 absent RDF optional values, JSON/XML responses, all five RDF format roundtrips, graph isolation, mutations/rollback, inference retraction, persistence across JVM restart, and direct CSV access through SPARQL HTTP and the Cypher CLI. RDF is rendered only as a test fixture with a small explicit test ontology; connector tests query the original CSV directly. CSV intentionally preserves empty cells as empty strings (`\N` is the null marker) and keeps mixed integer/decimal spellings as exact decimals; the test verifies those semantics separately from the explicitly typed RDF fixture.

The suite writes its checks, dataset/source fingerprints and startup logs to `target/real-data/`. It is a correctness acceptance test, not a throughput or hyperscale benchmark. It does not add any push-triggered build.

To exercise another local CSV without making it an application fixture, pass its identity and query columns explicitly:

```bash
bash scripts/exercise-csv.sh /path/to/contracts.csv \
  --key-column contract_transaction_unique_key \
  --group-column contract_award_unique_key \
  --value-column recipient_name \
  --filter-column recipient_state_code
```

The opt-in runner uses Python's CSV reader as an independent result-bag oracle, checks key uniqueness in that input, and executes all-column Cypher projection, SPARQL projections/filters/self-joins/ordering, cold and warm lookups, `LIMIT 0`, and HTTP access. Repeat `--key-column` for composite identity. Query counters, accounted memory and local elapsed times are written to `target/csv-exercise/report.json`; the original file remains external and its SHA-256 must be unchanged. The runner is under test sources, and these column names are command arguments, not runtime discovery rules. It builds the current CLI and runs JVMs with a 256 MiB heap cap; this does not measure total process memory or certify production throughput.

Add `--numeric-column amount` to compare decimal filtering and arithmetic against Python Decimal. Optional `--enrichment-file /path/to/rules.properties --reference-rdf /path/to/reference.ttl --enrichment-column city` adds an HTTP enrichment diagnostic against an independent Turtle reference extract. Use `--enrichment-projection state --expected-state-column region --expect-matches N` to assert a known reference fixture's matching count and compare derived state labels against independent source values. It reports resolution statuses and verifies row preservation and absent links for unresolved values; it does not infer geographic completeness from a partial extract. Existing source columns must not collide with derived output names; set `projection.column` in the enrichment file when needed.

For complex lake-to-knowledge-graph queries, the test-only federation runner additionally uses RDFLib 7 as an independent SPARQL oracle. After the CSV exercise has built the CLI and test classpath, run:

```bash
python3 scripts/exercise_federation.py /path/to/contracts.csv \
  --workload euphorya-cli/src/test/resources/workloads/contracts-federation.json \
  --reference-rdf euphorya-cli/src/test/resources/wikidata/chicago-reference.ttl \
  --enrichment-file euphorya-cli/src/test/resources/workloads/contracts-enrichment.properties
```

The workload manifest supplies the source columns, independent reference-resolution query and query cases; dataset-specific names live only in test fixtures. The oracle constructs a test graph, while Euphorya queries the original CSV through its connector. Seven cases cover multi-hop relationships, alias fan-out, exact decimal expressions, OPTIONAL, UNION, VALUES/UNDEF and duplicate bags, MINUS, nested top-N, and source self-joins through entity IRIs. Separate JVMs compare baseline and optimized settings; each query repeats within its session. JSONL outputs include physical plans, DP candidate counts, fallback flags, counters, accounted scratch and local timings.

On the external 1,000-row, 297-column contracts sample, all **28 executions** agree with the independent oracle. The pinned four-entity reference extract resolves two source rows; it is deliberately incomplete. Representative repeat-execution source reads:

| Query | Baseline rows read | Optimized rows read | Result rows |
| --- | ---: | ---: | ---: |
| Selective source key → city → county → state, with alias fan-out | 5,002 | 6 | 10 |
| Multi-hop decimal expression and OPTIONAL | 9,000 | 1,008 | 2 |
| VALUES, multi-hop joins, MINUS and DISTINCT | 9,000 | 1,008 | 1 |
| UNION of county/state relationships | 2,000 | 2,000 | 4 |

`target/federation-exercise/report.json` records source/reference/workload fingerprints and assertions, including a selective-query read ceiling. These are correctness and source-work regressions, not throughput measurements; first access still pays discovery/index construction, and derived columns still lack persistent reverse indexes.

This is partial compatibility evidence. Full standards conformance, independent certification, production latency distributions, and distributed-scale performance remain release goals. Run verification locally when needed with `bash scripts/verify-certification.sh`; no GitHub Actions workflow runs automatically.

## EC2 Wikidata capacity benchmark

An unmodified-server test of commit `3149859` on December 8, 2026 used an AWS `r7i.2xlarge` (8 vCPU, 64 GiB RAM), a 40 GiB JVM heap and MVStore persistence. A **2 GiB uncompressed truthy-RDF prefix** was downloaded directly on EC2. The server accepted **1,000,000 input records / 999,376 distinct triples (111.1 MiB of input)**, then rejected the next atomic batch with HTTP 507 at its configured one-million-quad ceiling. **The requested 2 GiB ingestion did not complete.** Successful request throughput was about 19,326 input records/s; end-to-end time including the rejected batch was 52.6 seconds.

Repeated HTTP query medians were 4.33–4.85 seconds for the initial eight bounded query shapes. A full scan/filter/top-k measured 5.70 seconds, and a separately derived direct-property join measured 4.52 seconds. All ten shapes had six successful repetitions. A separate read-only diagnostic recovered the store, built one indexed snapshot in **4.70 seconds**, and reused prepared plans: subject lookup measured **0.14 ms**, the broader join **6.74 ms**, and full scan/filter/top-k **1.18 seconds**. These prepared-execution times exclude recovery, snapshot construction, preparation and HTTP handling; they are diagnostic measurements, not improved server latency. That baseline request path rebuilt snapshot indexes.

The benchmark uses a contiguous, incomplete dump prefix and sequential requests, not representative random sampling or a throughput/concurrency certification. This baseline motivated the persistent-index architecture described above. All temporary AWS resources were removed, and only metrics, query definitions and machine metadata were returned to the development workspace.

The subsequent **disk-indexed working-tree build** completed the same 2,147,483,672-byte prefix on a fresh `r7i.2xlarge`, using encrypted 160 GiB gp3 storage, a 512 MiB MVStore cache target and `store.max-quads=0`. It accepted **17,905,075 input records / 17,880,991 distinct triples** in **715.5 seconds** end to end, with no rejected batches. Acknowledged durable-request throughput was **25,766 records/s** (2.95 MiB/s); end-to-end throughput includes client batching overhead. Ingestion peak RSS was 9.8 GiB despite a 40 GiB heap ceiling.

| HTTP workload | Repeated median |
| --- | ---: |
| Subject lookup | 2.32 ms |
| Predicate/object lookup | 1.57 ms |
| Bounded scan, 100 rows | 3.50 ms |
| Anchored two-hop join | 2.08 ms |
| Unanchored two-hop/top-k | 10.88 ms |
| VALUES / UNION / MINUS / DISTINCT | 900.56 ms |
| Full scan / filter / top-k | 39.24 s |

All ten HTTP shapes passed six repetitions with stable, nonempty result bags. A separate JVM restart with a **4 GiB heap** ran a direct Wikidata relationship query whose ordered top 100 matched an independent source-record oracle over **46,461 joined paths**, on all six executions: median **313 ms**, peak RSS **788 MiB**. A second 4 GiB prepared-execution diagnostic completed 61 executions with balanced cursor/memory-account lifetimes, including the full 17,880,991-row scan, and peaked at **2.22 GiB RSS**. Store reopen took 161 ms and snapshot creation 5.3 ms; these are restart measurements with warm OS caches, not cold-device timings.

**Outstanding storage cost:** the MVStore file reached **59.1 GiB** with only **8% live-page utilization** after shutdown/reopen. Online compaction and write amplification remain significant work; removing the quad ceiling does not establish production storage efficiency. This benchmark demonstrates local capacity and selected SPARQL behavior, not distributed scalability, full SPARQL conformance or representative production latency. The two runs use different ingested sizes, so their timings are not a controlled equal-dataset speedup comparison. Metrics and source fingerprints are retained locally under `target/aws-wikidata-indexed/`; no Wikidata payload was copied back.

`scripts/benchmarks/aws_wikidata.py` provides an opt-in HTTP harness. Run it **on EC2** after building the CLI and its `target/classpath.txt`, with `/opt/jdk` pointing to JDK 25:

```bash
python3 scripts/benchmarks/aws_wikidata.py \
  --repo /path/to/euphorya --work /path/to/empty-benchmark-directory
```

It verifies EC2 instance metadata before downloading, requires an empty work directory, records the subset SHA-256 and source headers, reports acknowledged bytes separately from downloaded bytes, and preserves ingestion failures in its JSON report. The default target is 2 GiB of uncompressed N-Triples, with six repetitions per query. Provisioning, an instance lifetime limit and resource cleanup must be managed separately; the harness itself does not create or terminate AWS resources.

## Provenance and third-party notices

Euphorya is an independent implementation. It contains no Apache Rya evaluator or storage code and does not promise Rya format compatibility.

The Cypher frontend uses the unmodified openCypher M23 grammar with pinned ANTLR generation. Its source attribution remains in the grammar, and its Apache 2.0 license and notice are retained with the adapter. Pinned W3C/openCypher test fixtures retain their upstream licenses. Original URLs, revisions, and file hashes are recorded in [fixture provenance](euphorya-conformance/src/test/resources/upstream/provenance.json).

RDF4J supplies SPARQL parsing, Lucene supplies normalized reference postings, Jena is a test-only reference evaluator, and RocksDB is an optional JNI dependency. Their runtime/library boundaries are checked automatically. See the retained [Apache 2.0 license text](third-party/Apache-2.0.txt) and bundled upstream license/notice files for third-party terms.
