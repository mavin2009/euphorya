# Euphorya

**SPARQL and Cypher over native graphs and data where it lives.**

Euphorya is an independent Java graph database and query engine. It combines disk-indexed RDF storage, direct access to CSV/Parquet/SQL sources, and an optional three-member replicated RDF database. Its algebra, cost-based planner, and streaming runtime are owned by the engine; syntax parsers, storage providers, and source readers sit behind module interfaces.

The project is in active development. The supported language subsets and operating boundaries below describe the current implementation; full standards conformance and partitioned execution remain unfinished.

## Capabilities

- **Two graph views:** SPARQL over RDF and Cypher over property graphs, including virtual views of registered tables without importing their rows.
- **Cost-based execution:** bounded join-order search, selective index joins, hash joins, correlated source batches, projection/filter pushdown, and bounded top-k sorting for eligible queries.
- **Native RDF storage:** dictionary encoding, six ordered indexes, atomic mutations, pinned snapshots, MVStore by default, and optional RocksDB.
- **Direct source access:** whole-file CSV type discovery and adaptive offset indexes, JDBC projection/equality pushdown and statement reuse, and an optional flat-scalar Parquet reader with row-group pruning.
- **Reference enrichment:** configurable entity resolution against an imported knowledge graph, normalized Lucene label postings, row-context disambiguation, and virtual relationships. Source data stays in place.
- **Bounded reuse:** syntax/plan caches, query preparation admission, and explicit in-process materialized results with snapshot validation and lazy equality indexes.
- **High availability:** three fixed RDF replicas with quorum commits, fenced reads, durable retry receipts, verified checkpoints, and operational telemetry.

## Build and verify

Use **JDK 25**, **Maven 3.6.3+**, and **Python 3.9+**. Java preview features are not required.

```bash
git clone https://github.com/mavin2009/euphorya.git
cd euphorya

# Set JAVA_HOME and PATH to JDK 25 first.
mvn -B verify

# Include the optional RocksDB adapter and test the cluster with that backend.
mvn -B -Procksdb -Deuphorya.cluster.test.backend=rocksdb verify
```

For architecture, pinned-input, and compatibility evidence, run `bash scripts/verify-certification.sh`. The real-data acceptance suite is `bash scripts/verify-real-data.sh`. Both write local evidence under `target/`. Verification runs on demand; no GitHub Actions workflow is installed.

## Start a standalone server

The source-tree launcher builds the project and starts the CLI:

```bash
# Durable native RDF; defaults to MVStore.
bash scripts/euphorya.sh serve --store.path=/data/euphorya.mv.db

# Direct, read-only access to an existing file.
bash scripts/euphorya.sh serve --file=/data/records.csv

# Deployment configuration, with an explicit override.
bash scripts/euphorya.sh serve --config /etc/euphorya/server.properties --port=9090
```

Without `store.path`, native storage is ephemeral and memory-resident. Standalone HTTP defaults to **127.0.0.1:8080**, has no built-in authentication, and should sit behind an authenticated TLS proxy when exposed. Cluster authentication is described separately below.

Load RDF and query it:

```bash
curl http://127.0.0.1:8080/web.rya/loadrdf \
  -H 'Content-Type: text/turtle' \
  --data-binary '<urn:alice> <urn:name> "Alice" .'

curl --get http://127.0.0.1:8080/web.rya/queryrdf \
  --data-urlencode 'query=SELECT ?s ?name WHERE { ?s <urn:name> ?name }' \
  --data-urlencode 'query.resultformat=json'
```

The `web.rya` profile provides a compatibility subset of Apache Rya's paths and request parameters. It does not emulate legacy storage, visibility, or all Rya services.

| Default endpoint | Behavior |
|---|---|
| `GET /web.rya/sparqlQuery.jsp` | Query form |
| `GET/POST /web.rya/queryrdf` | Supported SPARQL SELECT/ASK/CONSTRUCT; POST accepts form or raw SPARQL |
| `POST /web.rya/loadrdf` | Atomic RDF document load |
| `POST /web.rya/update` | Supported SPARQL data/graph updates |
| `GET/HEAD /web.rya/statements?default` | Read the default graph; use `?graph=IRI` for a named graph |
| `POST/PUT/DELETE /web.rya/statements?graph=IRI` | Merge, replace, or remove a graph; `?default` is also accepted |

SELECT/ASK queries return SPARQL Results XML by default; request JSON with `query.resultformat=json` or the standard `Accept` media type. Loads and graph reads support Turtle, TriG, N-Triples, N-Quads, and RDF/XML. XML external entities and DTDs are disabled. Blank nodes are scoped per document.

`CONSTRUCT` returns an RDF graph through the same query endpoint. Request `Accept: text/turtle`, `application/n-triples`, or `application/rdf+xml` (N-Quads and TriG are also supported). `query.resultformat=xml` selects RDF/XML for graph results; SELECT/ASK keep their existing result formats.

```sh
curl -G http://localhost:8080/web.rya/queryrdf \
  --data-urlencode 'query=CONSTRUCT { ?s <urn:displayName> ?name } WHERE { ?s <urn:name> ?name } LIMIT 100' \
  -H 'Accept: text/turtle'
```

The Java API exposes `engine.prepareConstruct(request, budget)` and `engine.construct(request, budget)`; close the returned triple cursor. Templates lower into owned `RdfConstruction` algebra over the ordinary optimized solution plan. Template blank nodes are fresh per solution and execution, invalid/unbound triples are omitted, and duplicate triples are eliminated. ORDER/OFFSET/LIMIT apply before template expansion. Exact deduplication shares the query memory budget and fails explicitly when it is exhausted; disk spill is not implemented. Construct plans can be prepared and reused explicitly; automatic plan/result caching currently applies to tabular queries.

For Cypher, `engine.prepareGraph(request, budget)` / `engine.queryGraph(request, budget)` assemble a detached property graph from `MATCH … RETURN` node/relationship variables, for example `MATCH (a)-[r]->(b) RETURN r`. `PropertyGraphConstruction` preserves entity identities, labels, properties, parallel relationships and the endpoints of returned edges, using the entities already fetched by execution. The result is bounded by the query memory budget during construction and owned by the caller afterward. Scalar property projections remain tabular queries. This is a read-only Java API result mode, not a new Cypher keyword or a write operation. The file CLI accepts SPARQL CONSTRUCT and the `cypher-graph` language mode; HTTP graph construction is SPARQL only.

Updates support **INSERT DATA, DELETE DATA, CREATE, COPY, MOVE, ADD, CLEAR, and DROP**, including multiple operations in one atomic request. Parsing and validation precede mutation. Unsupported operations fail explicitly. HTTP exposes RDF/SPARQL; Cypher is available through the CLI and Java API.

### Configuration

Common standalone settings and defaults:

```properties
server.host=127.0.0.1
server.port=8080
server.context-path=/web.rya
store.backend=mvstore
store.path=
store.writes-enabled=true
store.max-quads=0
store.cache-mib=64
store.compaction.enabled=true
store.compaction.idle-ms=5000
store.compaction.slice-ms=25
query.timeout-seconds=120
query.memory-bytes=67108864
server.max-request-bytes=1048576
server.max-response-bytes=8388608
server.max-concurrent-queries=16
inference.enabled=true
inference.profile=rdfs
```

`store.max-quads=0` disables the count quota; disk, request, and execution limits still apply. Cache targets are separate from query memory and total process memory. Request/response sizes and concurrent work are bounded; overload returns `503`, oversized requests `413`, and configured storage/result limits `507`. Deadlines signal cooperative cancellation and close the exchange.

Standalone configuration precedence is defaults, classpath `environment.properties`, deployment file, environment, JVM properties, then CLI overrides. Select a deployment file with `--config`, `EUPHORYA_CONFIG`, or `-Deuphorya.config`. Environment keys use `EUPHORYA_` and uppercase names with dots/hyphens replaced by underscores, such as `EUPHORYA_SERVER_PORT`. JVM properties use the exact setting name. Endpoint paths are configurable through `server.query-path`, `server.form-path`, `server.load-path`, `server.graph-path`, and `server.update-path`.

Unknown settings fail startup. Legacy Accumulo/MongoDB/security settings are rejected with a migration diagnostic. `rya.displayqueryplan=true` enables physical-plan logging.

### RocksDB and storage maintenance

RocksDB is an optional JNI dependency. Build and generate the CLI classpath with its profile enabled on both commands:

```bash
mvn -B -Procksdb -pl euphorya-cli -am install -DskipTests
mvn -B -Procksdb -pl euphorya-cli dependency:build-classpath \
  -Dmdep.outputFile=target/classpath.txt

java --enable-native-access=ALL-UNNAMED \
  -cp "euphorya-cli/target/classes:$(cat euphorya-cli/target/classpath.txt)" \
  io.euphorya.cli.Main serve \
  --store.backend=rocksdb --store.path=/data/euphorya-rocksdb
```

Both persistent backends support RDF ingestion, queries, updates, and restart recovery. RocksDB uses synchronous WAL commits, indexed atomic write batches, compression, Bloom filters, and a bounded block-cache target. MVStore files and RocksDB directories are not interchangeable.

New native stores include covering payloads for sequential graph/predicate scans and an ordered resource index for eligible ascending resource top-k queries. Older supported layouts retain their existing paths; opening does not silently migrate or rebuild them.

The idle maintenance worker defers work while transactions are pinned or foreground jobs are queued. Foreground admission requests cancellation of cooperative maintenance. Compaction still shares CPU/I/O with queries, and `slice-ms` is a cooperative target, not a latency guarantee. Disabling the worker does not disable essential RocksDB flush/level compaction.

Native storage currently permits shared readers and a single writer; pinned readers can delay writes. Dictionary reclamation and concurrent-write MVCC remain outstanding.

## Query files and SQL without importing rows

```bash
bash scripts/euphorya.sh query-file /data/records.csv sparql \
  'SELECT ?s ?p ?o WHERE { ?s ?p ?o } LIMIT 100'

bash scripts/euphorya.sh query-file /data/records.csv cypher \
  'MATCH (n:rows) RETURN n LIMIT 100'
```

`query-csv` is an alias for `query-file`. Supply an existing file; the application does not create sample data. Declare a stable key with `--key-columns=column[,column...]` when the source has no suitable key metadata. For HTTP file access, use `source.key-columns`.

CSV discovery validates all rows, preserves identifier spelling and leading-zero codes, and promotes suitable numeric columns to exact decimals. Literal `\N` means null; an empty cell remains empty text. Query-driven equality indexes contain values and physical offsets, are bounded, and belong to the open table session. CSV cursors compile column access once and allocate result maps only for matching rows while retaining required-value validation and file-generation checks. Discovery and first-use index builds consume work; they are not hidden planning operations.

The default CLI excludes Parquet/Hadoop dependencies. Add `io.euphorya:euphorya-connectors-parquet` to an embedded application's classpath for the optional file provider. GeoParquet and richer Parquet logical types remain unfinished.

For SQL, `new JdbcConnector().table(connectionFactory, relation)` discovers columns, primary keys, and foreign keys. Each opened table snapshot owns its transaction and bounded statement pool. The external database supplies its indexes; separate source transactions do not establish a global snapshot.

A source registration exposes RDF and property-graph mappings through `AutoCatalog`. Mappings are metadata; source rows stay external. Source sessions and cursors are thread confined and must be closed. Materialized results are explicit Java API objects scoped to live source snapshots; they are not persistent views or a shared HTTP result cache.

### Knowledge-graph enrichment

A union of source triples and native RDF does not automatically identify entities. Configure enrichment rules to resolve source values against an imported reference graph and expose derived entity/relationship columns. Resolution supports normalized labels/aliases, types, constant constraints, and row context; ambiguous values remain ambiguous rather than selecting an arbitrary entity.

For example, an enrichment properties file can select the built-in vocabulary profile:

```properties
profile=wikidata-us-cities
column=city
language=en
```

Connect it to a file and a native reference store:

```properties
source.file=/data/records.csv
source.enrichment-file=/etc/euphorya/enrichment.properties
store.path=/data/reference.mv.db
```

Import the required reference facts through the RDF load endpoint. The profile obtains entities and administrative relationships from that graph; it makes no runtime requests to Wikidata and contains no city-name dictionary. A custom profile can specify another vocabulary, projections, constraints, and row-context predicates. Normalized whole-label matching preserves original source values and exact IRI identity; fuzzy matching and arbitrary ontology alignment are not implemented.

Index responsibilities are distinct:

| Access path | Index owner |
|---|---|
| Reference labels/aliases | Lucene normalized postings, shared by committed reference generation |
| CSV equality | Session-scoped adaptive value/offset postings |
| Parquet | File metadata and supported row-group pruning |
| SQL | External database indexes and pushed-down predicates |
| Native RDF | Ordered indexes in MVStore or RocksDB |

RocksDB does not persist lake indexes, and Lucene does not index every lake column. Derived enrichment predicates still use residual source filtering. File data stays read-only; when enrichment is configured, RDF writes affect the native reference store only.

### Entity reconciliation before publication

`EntityReconciler` resolves repeated mentions across fields, rows, and documents into canonical entity IRIs before graph publication. It combines disk-backed Lucene candidate retrieval with exact, scheme-qualified identifiers and configurable contextual evidence. Repeated evidence profiles share candidate searches. Names are normalized for Unicode, case and separators; fuzzy candidates support spelling variants without a company-name dictionary or blanket removal of legal suffixes.

Acceptance requires a shared trusted identifier, or sufficient name similarity plus at least two configured context fields. Context fields must represent independent, reliable identity evidence; the score is a heuristic, not a calibrated probability. A recipient and its parent keep their roles and separate identities unless evidence supports their being the same entity. Contradictory evidence, multiple existing entity IRIs within a proposed group, and truncated candidate searches go to review. Component-wide checks prevent a weak intermediate mention from bridging incompatible entities. Name similarity alone never authorizes a merge. A shared trusted identifier can tolerate changed context, such as an address; disputed context is retained on mentions but excluded from canonical evidence. Unexplained abbreviations with corroborating context remain review candidates instead of producing duplicate provisional entities.

Each result retains the original mention, source generation, location, role, candidate evidence and policy version. Accepted mentions point to an existing IRI or one deterministic provisional IRI per supported new group. Mention/provenance nodes remain distinct from organization nodes. The output includes identifier/context evidence for reuse, and emits no `owl:sameAs`. Native RDF facts and knowledge-graph relationships become queryable through the reused entity IRIs. `ReconciledPropertyGraph` exposes the same decisions as `Mention` nodes linked by `REFERS_TO` to `Entity` nodes for Cypher.

The file command discovers CSV or optional Parquet sources, checks the configuration, and emits a complete N-Triples staging graph only after successful reconciliation:

```sh
bash scripts/euphorya.sh reconcile-file /data/contracts.csv /etc/euphorya/reconciliation.properties
```

Example configuration (field mappings describe the source schema, not particular companies):

```properties
entity.namespace=urn:organizations:
entity.type=urn:Organization
source.key=contract_id
source.fields=recipient,parent
field.recipient.column=recipient_name
field.recipient.identifier.registration=recipient_registration
field.recipient.context.website=recipient_website
field.recipient.context.location=recipient_city
field.parent.column=parent_name
field.parent.role=parent recipient
field.parent.identifier.registration=parent_registration
field.parent.context.website=parent_website
field.parent.context.location=parent_city
```

Optional `reference.path`, `reference.format`, `reference.labels`, `reference.identifier.<scheme>` and `reference.context.<key>` map an existing RDF graph into reference profiles. The CLI accepts a bounded reference document; the Java `ReferenceProfiles.read` API reads a verified imported dataset snapshot and checks its generation before and after reconciliation. `TableMentions` works with CSV, JDBC and Parquet snapshots. Document extractors can submit `EntityMention` records with span locations through the same API; raw PDF extraction and automatic named-entity detection are separate capabilities and are **not** supplied by this feature.

This is an explicit, bounded staging job, not an automatic interceptor on HTTP loads or a distributed identity registry. It leaves source data unchanged and performs no graph writes. Persist accepted canonical profiles and use them as references for subsequent batches; concurrent publishers must serialize identity decisions themselves. Without retained reference state, changed evidence in a later batch can produce different provisional IRIs. `REVIEW_INSUFFICIENT`, `REVIEW_CONFLICT` and `REVIEW_LIMIT` retain candidates but produce no canonical links. Limits cover mentions, distinct profiles, candidate counts, estimated retained state, temporary index disk, response bytes and deadlines; spill and streaming cross-batch clustering are not implemented. In-memory result views are caller-owned after the bounded job completes.

## Replicated RDF database

`euphorya-cluster` runs **one fully replicated RDF database across three fixed members**. Apache Ratis provides leader election and the durable quorum log. Each replica serves the indexed native engine through the RDF HTTP profile.

```bash
mvn -B -pl euphorya-cluster -am -Procksdb package

# Configure and initialize each new member once.
java -jar euphorya-cluster/target/euphorya-cluster-0.1.0-SNAPSHOT.jar \
  --initialize /etc/euphorya/node.properties

java --enable-native-access=ALL-UNNAMED -Xms128m -Xmx1g \
  -jar euphorya-cluster/target/euphorya-cluster-0.1.0-SNAPSHOT.jar \
  /etc/euphorya/node.properties
```

Start from [the node configuration](examples/cluster/node.properties). Generate a fresh database UUID and use it on all three members. Give each member a unique node ID, directory, and certificate; keep the peer list and semantic/resource settings consistent. The cluster requires at least a 512 MiB Java heap.

Peer transport requires mutual TLS. `cluster.trusted-network=true` is an explicit exception for isolated test networks. HTTP requires a bearer credential from `cluster.token-file`; bind it to loopback behind a TLS proxy or use an encrypted tunnel. The credential grants access to the entire database and control API. Tenant/row-level authorization is unavailable.

**Writes** route to the leader and succeed after quorum commit and leader application. **Reads** commit a fresh quorum barrier before pinning a local snapshot; only readers registered before submission may share that barrier. A minority cannot serve strong reads. Long local snapshots can delay replica application, so query deadlines and admission remain necessary.

Send an **`Idempotency-Key`** on every mutation. Effects and their durable receipt commit atomically. Retry the same key and payload after an uncertain response; a changed payload with that key returns `409`. Blank-node identities remain stable across retries. `503 UNKNOWN` means the mutation may commit. A missing receipt means unresolved, not aborted. Keys are database-wide; clients should generate random UUIDs before submission.

| Authenticated endpoint | Purpose |
|---|---|
| `GET /_cluster/live` | Process liveness, independent of quorum |
| `GET /_cluster/ready` | Current quorum read fence |
| `GET /_cluster/status` | Local role, leader, applied position, integrity, receipt count |
| `GET /_cluster/metrics` | Prometheus counters, histograms, replication/resource gauges |
| `GET /_cluster/transactions/{key}` | Durable COMMITTED/REJECTED receipt |
| `POST /_cluster/checkpoint` | Consistent local checkpoint |

Telemetry covers request errors/latency, read fences, consensus writes, apply/checkpoint duration, role, last-applied term, commit/apply lag, retries/conflicts, uncertain outcomes, restores, active sessions, disk reserve, and JVM resources. Responses include `X-Request-Id`; mutations return `X-Euphorya-Commit-Index`, and reads return a lower-bound `X-Euphorya-Read-Fence`. Collect metrics outside the cluster. Deployment examples include [Prometheus scraping](examples/cluster/prometheus.yml), [alerts](examples/cluster/euphorya-rules.yml), and [independent readiness probes](examples/cluster/blackbox.yml).

Checkpoints contain native indexes, dictionaries, graph metadata, and receipts. Startup verifies checkpoint payload integrity and replays the committed log tail. Receipts stay on disk; `cluster.max-receipts=0` disables their count quota. Configure disk reserve and monitoring. Apply/log failures quarantine a member; lost voting metadata requires operator recovery rather than automatic rebootstrap.

The supported backup procedure is **cold**: stop all members, archive every complete node directory and configuration, and preserve peer identities. Restore the coordinated set only after fencing old members and clients, then rotate the HTTP credential. Restore returns to the backup point and may discard subsequent commits.

This release has fixed membership and full replication. Partitioning, distributed query operators, MVCC, clustered lake registrations, online member replacement, online backup, fresh-cluster cloning, and rolling upgrades remain unfinished or unqualified. HA qualification covers process failure, peer isolation, quorum loss, retry ambiguity, disk-reserve rejection, checkpoint corruption, restart, and cold restore; power-loss durability and prolonged production soak remain open qualification work.

## Architecture and supported scope

```mermaid
flowchart TD
    App[CLI / Java application] --> Engine[Engine and preparation caches]
    HTTP[Standalone HTTP / replicated RDF server] --> Engine
    Engine --> Frontends[SPARQL / Cypher adapters]
    Engine --> Runtime[Streaming runtime]
    Runtime --> Planner[Cost-based planner]
    Planner --> Sources[Source contracts and metadata]
    Sources --> Native[Native RDF indexes]
    Sources --> Lake[Virtual tables and enrichment]
    Native --> KV[MVStore / optional RocksDB]
    Lake --> Readers[CSV / JDBC / optional Parquet]
    Lake --> Text[Lucene reference postings]
    Cluster[Ratis replication and checkpoints] --> Native
```

Maven groups the modules into foundation, storage, sources, query, adapters, application, and verification layers under `modules/`. Import/dependency checks keep parser, consensus, storage, and source libraries inside their adapters. Property graphs currently remain memory-resident or virtual; native persistence and clustering apply to RDF.

| Area | Current boundary |
|---|---|
| SPARQL | SELECT/ASK/CONSTRUCT, BGP, UNION, VALUES/UNDEF, MINUS, conditional OPTIONAL, FILTER/BIND, supported scalar expressions, ordering/top-k, subqueries, DISTINCT/REDUCED, slices, and the data/graph updates listed above |
| Outstanding SPARQL | Aggregates/GROUP BY/HAVING, EXISTS, property paths, broader scalar functions, FROM/SERVICE, DESCRIBE, and WHERE-based updates |
| Cypher | Node scans and one fixed relationship, labels/directions, property projection, read-only graph results, DISTINCT, and slices; broader clauses, WHERE, multi-hop paths, and writes remain unfinished |
| Inference | Opt-in graph-local RDFS and `owl2-rl-core`; inference is budgeted, recomputed, and not persisted |
| OWL boundary | Selected sameAs, equivalence, property-characteristic and contradiction rules; full OWL 2 RL, restrictions, lists, keys, imports, datatype entailment, and axiomatic triples remain unsupported |
| Resource control | Bounded caches/admission and accounted execution state; spill is unimplemented, and memory accounts do not measure total JVM/native RSS |
| Federation consistency | Native snapshots, checked file generations, and source-local SQL transactions; no atomic snapshot across independent sources |

Unsupported constructs fail explicitly. Inferred queries use `query.infer=true`; contradictory supported OWL-core snapshots return `422`, while asserted reads remain available. The unqualified `owl2-rl` profile is rejected because full conformance has not been established.

## Verification and provenance

The latest local run passed **587 Java tests and nine Python gate tests**, including RocksDB-backed three-node HTTP/consensus failover and recovery. Coverage includes selected pinned W3C/openCypher cases, generated and targeted SPARQL comparisons against Jena, source/result-bag oracles, optimization-on/off comparisons, cancellation/cleanup, storage fault injection, cache pressure, and HTTP lifecycle tests. These are partial compatibility and correctness evidence, not independent standards certification or a production performance guarantee.

Reusable HA tests live under `euphorya-cluster/src/test/`. Cloud fault runners require explicit disposable endpoints and a caller-supplied control executable; they do not provision infrastructure implicitly. Benchmark outputs and operational reports remain local build artifacts.

Euphorya is an independent implementation and contains no Apache Rya evaluator or storage code. RDF4J supplies SPARQL parsing and RDF syntax adapters; the Cypher adapter uses the unmodified pinned openCypher M23 grammar. Lucene supplies reference postings, Ratis supplies optional replication, and RocksDB is optional JNI. Jena is a test-only reference evaluator.

Upstream fixtures and grammar retain their licenses and notices. Original revisions, URLs, and hashes are recorded in [fixture provenance](euphorya-conformance/src/test/resources/upstream/provenance.json). See [Apache 2.0 license text](third-party/Apache-2.0.txt) and bundled dependency license/notice resources for third-party terms.
