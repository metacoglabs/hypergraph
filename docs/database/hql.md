# HQL reference

HQL is the statement language of the database. It is implemented by
`database/src/main/java/io/hstore/db/query/` — `Lexer` (tokens), `Parser` (recursive descent, one method per
production), `Ast` (sealed statement/expression records), `Session` (session state, transactions, branches,
time travel), `Executor` (statement execution), `Planner`/`AccessPath`/`Evaluator` (`MATCH`, see
[planner](planner.md)).

Every example on this page was executed with the native binary against the demo dataset
`examples/clinical-claims.hql`:

```sh
hstore init /tmp/demo
hstore exec /tmp/demo examples/clinical-claims.hql
hstore exec /tmp/demo -c "MATCH NODE p:Patient WHERE p.age >= 80 RETURN p.name AS who, p.age AS years;"
```

Atom ids in outputs depend on insertion order. `$variables` live in a session, so examples that bind and reuse a
variable must run in one `-c` script, one `shell` session or one wire-protocol connection.

## Lexical structure

`Lexer.tokenize` produces `WORD`, `VARIABLE`, `NUMBER`, `STRING`, `SYMBOL` and `END` tokens.

| Element | Rule |
|---|---|
| Whitespace | any `Character.isWhitespace` |
| Comment | `--` to end of line |
| Identifier / keyword | `[\p{L}_][\p{L}\p{N}_]*`; keywords are case-insensitive identifiers, there are no reserved words |
| String | `'…'` or `"…"`; the quote character is escaped by doubling (`'it''s'`); no backslash escapes |
| Number | digits with an optional fraction (a `.` belongs to the number only when a digit follows it), exponent `e`/`E` (with optional `-`), `_` separators removed (`1_000`); a leading `-` is part of the number only after a symbol other than `)`/`]` |
| Variable | `$` followed by letters, digits, `_` |
| Symbols | `( ) { } [ ] , . : ; = < > + - * / @ \| &` and the pairs `<= >= != <>` |

Statements are separated by `;`. `Parser.script` parses the whole script before anything executes, so a syntax
error anywhere aborts the entire script. `Parser.sourced` additionally returns each statement's own source text
(`Parser.Sourced(statement, text)`), which the wire protocol and Studio use for per-statement logging.
`hstore exec <dir> -c <script>` always takes the next argument as the script, so scripts may start with a `--`
comment. Execution then proceeds statement by statement and stops at the first
failing statement (`Endpoint.render`, `Server.execute`).

### Atom references

```ebnf
ref        = "@" integer                 (* atom id *)
           | "@" identifier ":" key      (* canonical key; key = string | identifier *)
           | "$" name ;                  (* session variable *)
```

`@Type:'key'` resolves through the canonical-key index for the session's tenant (`Reader.resolve`). Variables
are bound with `AS $name` by `INSERT`, `QUALIFY`, `EVIDENCE` and set algebra `INTO`, and remain bound for the
session (`Session.bind`).

Because a `.` is part of a number only when a digit follows it, `@103.status` lexes as `@`, `103`, `.`, `status`,
so `SET @103.status = 'flagged'` addresses property `status` of atom 103.

### Literals

```ebnf
literal    = "TRUE" | "FALSE" | "NULL"
           | "TIMESTAMP" string          (* ISO-8601 instant or date *)
           | "DECIMAL" (string | number)
           | string
           | ["-"] number ;              (* integral and in range -> INT, otherwise FLOAT *)
instant    = string | integer ;          (* ISO-8601 or epoch milliseconds *)
interval   = "[" (instant | "*") "," (instant | "*") ")" ;   (* half-open; * = unbounded *)
properties = "{" [ (identifier | string) ":" literal { "," … } ] "}" ;
```

A number literal may have at most 400 characters, and a decimal's exponent must stay within ±1000; the same
limits apply to numbers inside JSON documents and to text converted to `DECIMAL`. Expressions may nest
parentheses and `NOT` up to 256 levels, and JSON documents may nest up to 256 levels. Larger inputs fail with
`INVALID_SCHEMA` instead of using up the server's memory or stack.

Values and their storage are described in [data model](data-model.md#values).

## Statement index

| Group | Statements |
|---|---|
| [Schema](#schema-ddl) | `CREATE NODE TYPE`, `CREATE SET EDGE TYPE`, `CREATE ORDERED EDGE TYPE`, `CREATE INDEX`, `CREATE JSON INDEX`, `SHOW TYPES` |
| [Data](#data-manipulation) | `INSERT NODE`, `INSERT EDGE`, `ADD`, `REMOVE`, `REMOVE AT`, `SET`, `UNSET`, `DOCUMENT`, `DELETE` |
| [Queries](#queries) | `MATCH`, `EXPLAIN`, `FUSE`, `RANK`, `SELECT EVIDENCE`, `HYPERMATCH`, `MOTIFS`, `MOTIF`, `SIMILAR TO`, `DIFFUSE`, `EXPAND FROM`, `REFINE`, `TRANSITIONS`, `MEMBERS OF`, `INCIDENT TO`, `DESCRIBE`, set algebra |
| [HORA](#hora-operators) | `GATHER`, `REDUCE`, `SCATTER`, `PROPAGATE`, `NEIGHBORS`, `OVERLAP JOIN`, `CLOSURE`, `EXPAND`, `PATTERN`, `SAMPLE` |
| [Semantic](#semantic) | `EMBED … TEXT`, `EMBED … VECTOR`, `SIMILAR TO` |
| [Memory documents](#memory-documents) | `RETRIEVE`, `REVISE`, `REVISIONS OF`, `REVISION OF`, `SECTIONS OF`, `SECTION`, `PURGE`, `SEARCH TEXT`, `EMBED … VIEW`, `VECTORS OF`, `NEAREST VECTORS`, `CREATE HIERARCHY`, `REFRESH HIERARCHY`, `REBUILD HIERARCHY`, `DROP HIERARCHY`, `SHOW HIERARCHIES`, `REGIONS OF HIERARCHY`, `CALIBRATE HIERARCHY`, `REFERENCE REGION`, `ROUTE` |
| [Evidence and state](#evidence-state-and-signals) | `EVIDENCE`, `QUALIFY`, `TRACE`, `STATE`, `SIGNAL`, `SIGNALS FOR` |
| [Transactions, branches, time](#transactions-branches-and-time-travel) | `BEGIN`, `COMMIT`, `ROLLBACK`, `USE BRANCH`, `USE MAIN`, `CREATE BRANCH`, `DROP BRANCH`, `MERGE BRANCH`, `BRANCH DELTA`, `BRANCH SURVIVORS`, `BRANCH AFTER`, `COMPARE BRANCH`, `NEAREST BRANCH`, `DIFF`, `AT GENERATION`, `AS OF`, `HISTORY`, `SHOW BRANCHES` |
| [Views](#materialized-views) | `CREATE VIEW`, `REFRESH VIEW`, `DROP VIEW`, `VIEW`, `SHOW VIEWS` |
| [Tenancy](#tenancy-and-users) | `CREATE TENANT`, `ALTER TENANT`, `SHOW TENANTS`, `CREATE USER`, `ALTER USER`, `DROP USER`, `SHOW USERS`, `USE TENANT`, `AUTHENTICATE` |
| [Session](#session-and-output) | `WHOAMI`, `FORMAT` |
| [Maintenance](#maintenance) | `CHECKPOINT`, `CHECKPOINT AT`, `COMPACT`, `REBUILD TEXT INDEX`, `STATS` |

Statements marked **ADMIN** are rejected for non-admin principals before execution. Users, tenants listings and
views (`CREATE/ALTER/DROP USER`, `SHOW USERS`, `SHOW TENANTS`, `CREATE/REFRESH VIEW`, `VIEW`) accept an admin of
any tenant, limited to that tenant (`Executor.administrative`). Every other ADMIN statement changes or reveals the
whole engine and needs an admin of the default tenant (`Executor.engineWide`), as do `USE BRANCH` and
`SHOW BRANCHES`. See [security](security.md#principals-and-roles). Write statements additionally require the
WRITER role (`Principal.requireWrite`).
Results are tables (`QueryResult.table`) or messages (`QueryResult.message`); `MATCH` results carry a trace line.

## Schema DDL

### CREATE TYPE (ADMIN)

```ebnf
create_type = "CREATE" ( "NODE" | "SET" "EDGE" | "ORDERED" "EDGE" ) "TYPE" identifier
              [ "(" property_def { "," property_def } ")" ]
              [ "ROLES" "(" identifier { "," identifier } ")" ] ;
property_def = identifier type_name { "INDEXED" | "REQUIRED" } ;
type_name    = "BOOL" | "BOOLEAN" | "INT" | "INTEGER" | "LONG" | "FLOAT" | "DOUBLE" | "REAL"
             | "STRING" | "TEXT" | "TIMESTAMP" | "TIME" | "DECIMAL" | "PAYLOAD" | "BLOB" | "JSON" | "NULL" ;
```

`ROLES` is accepted for node types by the parser but ignored (`Writer.defineNode`). Result: message
`created <KIND> type <name> #<id>`.

```sql
CREATE NODE TYPE Lab (name STRING INDEXED REQUIRED, accredited BOOL, founded TIMESTAMP, budget DECIMAL);
-- created NODE type Lab #9
CREATE SET EDGE TYPE Panel (score FLOAT INDEXED) ROLES (chair, member);
-- created SET_EDGE type Panel #10
CREATE ORDERED EDGE TYPE Workflow;
-- created ORDERED_EDGE type Workflow #11
```

### CREATE INDEX / CREATE JSON INDEX (ADMIN)

```ebnf
create_index      = "CREATE" "INDEX" "ON" identifier "(" identifier ")" ;
create_json_index = "CREATE" "JSON" "INDEX" "ON" identifier "(" string ")" "AS" type_name ;
```

Both bump the type version and backfill all tenants in the same transaction ([data model](data-model.md#backfill)).

```sql
CREATE INDEX ON Patient (city);
-- indexed Patient.city
CREATE JSON INDEX ON Patient ('$.insurance.plan') AS STRING;
-- indexed Patient documents at $.insurance.plan as STRING
```

### SHOW TYPES

Columns: `id, name, kind, properties, roles, version`.

```
| 6  | Claim         | SET_EDGE     | amount FLOAT INDEXED, status STRING INDEXED       | patient, provider, drug, pharmacy   | 1 |
| 7  | CarePathway   | ORDERED_EDGE | condition STRING INDEXED                          |                                     | 1 |
```

## Data manipulation

### INSERT NODE

```ebnf
insert_node = "INSERT" "NODE" identifier [ string ] [ properties ] [ "AS" variable ] ;
```

The optional string is the canonical key. Missing `REQUIRED` properties fail with
`<Type> requires property '<p>'`. Result column `id` with an atom cell.

```sql
INSERT NODE Lab 'lab-a' {name: 'Lab A', accredited: true, founded: TIMESTAMP '2001-05-01', budget: DECIMAL '1250000.50'} AS $a;
-- | @123 Lab:'lab-a' |
```

### INSERT EDGE

```ebnf
insert_edge   = "INSERT" "EDGE" identifier [ properties ]
                [ "MEMBERS" "(" [ member_clause { "," member_clause } ] ")" ] [ "AS" variable ] ;
member_clause = ref [ "AS" identifier { "|" identifier } ] [ "WEIGHT" number ] [ "VALID" interval ] ;
```

Roles are joined with `|`; each role must be declared by the edge type when the type declares roles. For ordered
types members are appended in clause order.

```sql
INSERT NODE Lab 'lab-b' {name: 'Lab B'} AS $b;
INSERT EDGE Panel {score: 0.8} MEMBERS ($a AS chair WEIGHT 0.9, $b AS member VALID ['2026-01-01', *)) AS $p;
-- | @125 Panel |
```

### ADD, REMOVE, REMOVE AT

```ebnf
add       = "ADD" member_clause "TO" ref [ "AT" integer ] ;
remove    = "REMOVE" ref "FROM" ref ;
remove_at = "REMOVE" "AT" integer "FROM" ref ;
```

`ADD … AT i` inserts at zero-based position `i` of an ordered edge; without `AT`, an ordered edge appends a new
member and a set edge upserts (an existing member's roles/weight/validity are replaced). A member may occur at
most once per hyperedge: `ADD … AT` of an existing member fails with
`atom <m> already participates in hyperedge <e>`.

```sql
INSERT NODE Lab 'lab-d' {name: 'Lab D'} AS $d;
ADD $d TO @127 AT 1;
-- @128 is a member of @127
MEMBERS OF @127;
-- | 0 | @123 Lab:'lab-a' | … | 1 | @128 Lab:'lab-d' | … | 2 | @124 Lab:'lab-b' | … | 3 | @126 Lab:'lab-c' |
REMOVE AT 0 FROM @127;
-- removed position 0
REMOVE @Lab:'lab-c' FROM @125;
-- removed
```

### SET, UNSET

```ebnf
set   = "SET" ref "." identifier "=" literal [ "VALID" interval ] ;
unset = "UNSET" ref "." identifier ;
```

`SET` replaces the property value and its validity interval (it does not keep older values; see
[data model](data-model.md#validity-intervals)).

```sql
SET @Lab:'lab-b'.accredited = false;
SET @Lab:'lab-b'.name = 'Lab B (north)' VALID ['2026-01-01', '2027-01-01');
UNSET @Lab:'lab-a'.budget;
```

### DOCUMENT

```ebnf
document = "DOCUMENT" ref string ;
```

```sql
DOCUMENT @Patient:'asha-rao' '{"insurance": {"plan": "gold", "id": 77}}';
-- document stored
```

### DELETE

```ebnf
delete = "DELETE" ref ;
```

Removes the catalog record, properties and embedding of the atom. An atom that has revisions is refused; use
[`PURGE`](#memory-documents) to remove it together with its revisions and sections. Revisions and sections themselves
cannot be deleted or changed.

```sql
INSERT NODE Lab 'tmp' {name: 'Temp'} AS $t;
DELETE $t;
-- deleted @129
```

## Queries

### MATCH

```ebnf
match      = "MATCH" ( "NODE" | "NODES" | "EDGE" | "EDGES" ) identifier [ ":" identifier ]
             [ "WHERE" expr ]
             [ "RETURN" expr [ "AS" identifier ] { "," expr [ "AS" identifier ] } ]
             [ "ORDER" "BY" expr [ "ASC" | "DESC" ] ]
             [ "LIMIT" integer ] ;
expr       = conj { "OR" conj } ;
conj       = neg { "AND" neg } ;
neg        = "NOT" neg | predicate ;
predicate  = identifier "CONTAINS" "(" ref { "," ref } ")"
           | identifier "HAS" ref [ "AS" identifier ]
           | identifier "IN" ref
           | identifier "SIMILAR" "TO" string [ "TOP" integer ] [ "SNAPSHOT" | "FRESH" ]
           | identifier "VALID" "AT" additive
           | additive "BETWEEN" additive "AND" additive
           | additive [ ( "=" | "!=" | "<>" | "<" | "<=" | ">" | ">=" ) additive ] ;
additive   = term { ( "+" | "-" ) term } ;
term       = primary { ( "*" | "/" ) primary } ;
primary    = "(" expr ")" | ref | literal | "*"
           | identifier "(" [ expr { "," expr } ] ")"      (* function call *)
           | identifier "." identifier                     (* property *)
           | identifier ;                                  (* the match variable *)
```

Without `RETURN` the match variable is returned. Column names default to the rendered expression
(`p.name`, `card(c)`) and to `expr` for arithmetic/comparisons; use `AS`. A `RETURN` containing any aggregate
(`count`, `sum`, `avg`, `min`, `max`) produces exactly one row; `LIMIT` is then ignored.

Predicate semantics (`Evaluator.test`):

| Predicate | True when |
|---|---|
| `e CONTAINS (r1, …, rn)` | `e` is a hyperedge containing every `ri` |
| `e HAS r [AS role]` | `r` is a member of `e` (with `role` in its role set) |
| `x IN r` | `x` is a member of hyperedge `r` |
| `x SIMILAR TO 'text' TOP k` | `x` is among the global top-`k` neighbours of the text embedding (`k` from 1 to 1000, default 10) |
| `x VALID AT t` | edge: some member valid at `t`; node: some membership valid at `t` |
| comparisons | `Value.compareTo`; any comparison with `NULL` is false except `a != NULL` with non-null `a` |

Functions (`Evaluator.call`):

| Function | Result |
|---|---|
| `id(x)` | atom id |
| `type(x)`, `key(x)` | type name, canonical key or `NULL` |
| `card(e)`, `cardinality(e)` | member count |
| `degree(x)` | number of incident hyperedges |
| `weight(e)`, `weightsum(e)` | sum of member weights (from the membership summary) |
| `overlap(a, b)`, `jaccard(a, b)` | shared members, Jaccard similarity |
| `members(e)` | list cell of member atoms |
| `state(x)`, `state(x, t)` | current state binding / binding valid at `t` |
| `json(x, '$.path')` | first value selected by the JSON path from `x`'s document, `NULL` if there is no document or no match |
| `lower(s)`, `upper(s)`, `length(s)` | text functions |
| `now()` | current wall time as `TIMESTAMP` |
| `count(*)`, `count(e)`, `sum(e)`, `avg(e)`, `min(e)`, `max(e)` | aggregates; `NULL` inputs ignored |

Arithmetic on two `INT`s (except `/`) stays exact (`Math.addExact` etc.); everything else is `FLOAT`.

Result: a table plus `QueryResult.Trace` (`generation, pages read, cache hits, ms`).

```sql
MATCH EDGE c:Claim WHERE c CONTAINS (@Patient:'ines-duarte', @Provider:'dr-ada-park') RETURN c, c.amount, card(c);
```
```
+------------+----------+---------+
| c          | c.amount | card(c) |
+------------+----------+---------+
| @101 Claim | 8036.86  | 3       |
| @103 Claim | 922.63   | 4       |
| @106 Claim | 7457.51  | 2       |
+------------+----------+---------+
3 rows
generation 188, pages read 0, cache hits 8, 1.530334 ms
```

```sql
MATCH NODE p:Patient WHERE p.age BETWEEN 30 AND 40 RETURN count(*), avg(p.age), min(p.name), max(p.age), sum(p.age);
-- | 5 | 32.4 | Dara Okafor | 36 | 162 |
MATCH NODE p:Patient WHERE p.city = 'Boston' AND NOT p.age > 50 RETURN p.name, p.age ORDER BY p.age;
MATCH NODE p:Patient WHERE p IN @101 RETURN p.name, p.age, degree(p);
MATCH EDGE c:Claim WHERE c VALID AT TIMESTAMP '2026-01-01' AND card(c) >= 4 RETURN c LIMIT 3;
MATCH NODE p WHERE p = @Patient:'asha-rao' RETURN type(p), key(p), degree(p);
MATCH EDGE e WHERE e.amount > 9000 RETURN e;
MATCH EDGE c:Claim WHERE c CONTAINS (@Provider:'dr-gil-moran') RETURN count(*);
```

JSON paths are addressed with `json(x, '$.path')`. A comparison or `BETWEEN` of that call with literals is planned
as an `IndexRange` when the match type has a JSON index on exactly that path
([planner](planner.md#access-paths)); otherwise it is evaluated per atom by parsing its document. From
`QueryLanguageTest.jsonPathPredicatesUseJsonIndexes`:

```sql
CREATE JSON INDEX ON Person ('$.address.zip') AS INT;
DOCUMENT $alice '{"address": {"zip": 94110}}';
DOCUMENT $bob '{"address": {"zip": 10001}}';
DOCUMENT $carol '{}';
EXPLAIN MATCH NODE p:Person WHERE json(p, '$.address.zip') = 94110;   -- IndexRange(Person.$.address.zip [94110, 94110]) …
MATCH NODE p:Person WHERE json(p, '$.address.zip') = 94110 RETURN p.name;   -- Alice
MATCH NODE p:Person WHERE json(p, '$.address.zip') < 50000 RETURN p.name;   -- Bob
MATCH NODE p:Person WHERE p.name = 'Bob' RETURN json(p, '$.address.zip');   -- 10001
```

### EXPLAIN

```ebnf
explain = "EXPLAIN" ( match | hypermatch | retrieval ) ;
retrieval = rank | transitions | branch_delta | branch_survivors | compare_branch | nearest_branch | branch_after
          | refine | diffuse | expand_from | select_evidence | motifs | motif_profile | motif | similar | fuse ;
```

For a retrieval statement, `EXPLAIN` returns its family, whether its answer is exact, approximate with a
certificate, or may fail, the plan chosen with the counts behind it, and the rule that chose it. The statement itself
is not run, but its atoms and types are checked as if it were, and the counts it reports are read.
See [planner](planner.md#retrieval-statements).

Returns the plan as a message: the chosen access path with estimated rows and cost, the residual `Verify`
filters in evaluation order, `Project`, `Sort`, `Limit`, and every rejected candidate. See
[planner](planner.md#explain-output).

```
IncidentIntersection[@9, @25]  rows≈1  cost≈12
  -> Verify(c.amount > 100)
  -> Project(c)
  rejected CatalogScan(edges) rows≈128 cost≈49
  rejected TypeScan(Claim) rows≈28 cost≈19
  rejected IndexRange(Claim.amount (100, +inf]) rows≈28 cost≈17
```

### RANK

```ebnf
rank       = "RANK" ( "EDGE" | "EDGES" ) identifier [ ":" identifier ]
             "LIKE" "(" slot { "," slot } ")"
             [ "VALID" ( "AT" additive [ "TAU" number ] | "DURING" interval ) ]
             [ "PREFER" preference { "," preference } ]
             [ "SIZE" integer ]
             [ "WEIGHTS" "(" component number { "," component number } ")" ]
             "TOP" integer ;
slot       = ( ref | "ANY" identifier ) [ "AS" identifier { "OR" identifier } ] [ "WEIGHT" number ] [ "REQUIRED" ] ;
preference = identifier "." identifier ( "=" literal | "NEAR" number "SCALE" number ) [ "WEIGHT" number ] ;
component  = "members" | "roles" | "attributes" | "time" | "topology" ;
```

Returns the `TOP` hyperedges that best fit a query hyperedge, best first. `MATCH` answers which hyperedges satisfy
a condition; `RANK` scores how well each one fits and never changes what `MATCH` returns.

A slot asks for a named atom or for any atom of a type, optionally in one of several roles (`AS actor OR reviewer`
means either role). `REQUIRED` makes the slot a hard condition: the hyperedge must have that member in an accepted
role. Every other part of the query only changes the score. The score is a weighted sum of five parts, each between
0 and 1:

| Part | Meaning of 1 |
|---|---|
| `members` | every slot is filled |
| `roles` | every slot is filled in an accepted role |
| `attributes` | every `PREFER` holds (`=` exactly; `NEAR t SCALE s` scores `1 - |x - t| / s`, at least 0) |
| `time` | every filled member is valid at the `VALID AT` instant, or covers the whole `VALID DURING` window |
| `topology` | the hyperedge has exactly `SIZE` members |

The default weights are `members 0.3, roles 0.2, attributes 0.2, time 0.2, topology 0.1`. A part the query does not
use (no `PREFER`, no `VALID`, no `SIZE`) gets weight 0 and the rest are scaled to add up to 1. `VALID AT t TAU d`
scores a member outside its validity `exp(-distance / d)`; without `TAU` it scores 0. `VALID DURING` needs a finite
interval (no `*`). Ties are broken by the lower hyperedge id.

Output columns: `edge, score, members, roles, attributes, time, topology`; unused parts are `NULL`. `TOP` is at most
10,000, a query has at most 16 slots and 16 preferences. The algorithm, its bounds and its costs are in
[ranking](ranking.md).

```
RANK EDGE e:Review
  LIKE ($alice AS actor REQUIRED, $bob AS reviewer, ANY Document AS target)
  VALID AT 100 TAU 100
  PREFER e.status = 'approved'
  SIZE 3
  TOP 3;
-- | edge          | score  | members | roles  | attributes | time   | topology |
-- | @14 Review    | 0.9734 | 1       | 1      | 1          | 0.8668 | 1        |
-- | @16 Review    | 0.8083 | 0.6667  | 0.6667 | 1          | 1      | 0.75     |
-- | @15 Review    | 0.7333 | 1       | 0.6667 | 0          | 1      | 1        |
```

### SELECT EVIDENCE

```ebnf
select_evidence = "SELECT" "EVIDENCE" "FOR" "(" rank ")" [ "FROM" ref { "," ref } ] [ "CONNECTED" ]
                  ( "BUDGET" integer [ "TOP" integer ] | "TOP" integer ) [ "KAPPA" number ] [ "LAMBDA" number ] [ "CANDIDATES" integer ] ;
```

Chooses a small set of hyperedges that together answer a `RANK` query, for handing to an agent: at most `TOP`
hyperedges, at most `BUDGET` members in total, or both. Columns: `edge, gain, relevance`, in the order chosen. See
[evidence selection](ranking.md#evidence-selection).

```
SELECT EVIDENCE FOR (RANK EDGE e:Meeting LIKE (@Person:'alice' AS actor, ANY Topic AS subject) TOP 50) FROM @Person:'alice' CONNECTED BUDGET 40;
```

### EXPAND FROM

```ebnf
expand_from = "EXPAND" "FROM" ref [ "WEIGHT" number ] { "," ref [ "WEIGHT" number ] }
              [ "THROUGH" identifier [ ( "FACTOR" | "WEIGHT" ) number ] { "," identifier [ ( "FACTOR" | "WEIGHT" ) number ] } ]
              [ "EXIT" factors ] [ "ENTER" factors ] [ "VALID" "AT" additive ]
              [ "TOWARDS" "(" rank ")" [ "GATE" number ] ] [ "DAMPING" number number ] [ "MIN" number ] "TOP" integer ;
```

The best-connected hyperedges around the seeds, in exact order of chain value, optionally steered by a `RANK` query.
Seed weights lie in `(0, 1]`, factors and `MIN` in `[0, 1]`. Columns: `edge, value, relevance, via, parent`. See
[expansion](hora.md#expansion-towards-a-query).

### DIFFUSE

```ebnf
diffuse = "DIFFUSE" "FROM" ref [ "WEIGHT" number ] { "," ref [ "WEIGHT" number ] }
          [ "THROUGH" identifier [ ( "WEIGHT" | "FACTOR" ) number ] { "," identifier [ ( "WEIGHT" | "FACTOR" ) number ] } ]
          [ "EXIT" factors ] [ "ENTER" factors ] [ "VALID" "AT" additive | "VALID" "DURING" interval ] [ "POLICY" policy ]
          [ "WEIGHTED" "BY" "CONFIDENCE" ] [ "ALPHA" number ] [ "EPSILON" number | "READS" integer ] "TOP" integer [ "EDGES" integer ] ;
factors = "(" identifier number { "," identifier number } ")" ;
```

Personalized PageRank from the seed atoms over the hypergraph's memberships, with role, type, time and evidence
constraints. Columns: `kind` (`atom` or `edge`), `id`, `score`, `upper`; atoms first, best first. The message gives the
residual, which bounds the total error. See [diffusion](hora.md#diffusion).

```
DIFFUSE FROM @Person:'alice' THROUGH Meeting, Project WEIGHT 2 EXIT (participant 1, observer 0.2) VALID AT 1700000000000 TOP 10 EDGES 5;
```

### REFINE

```ebnf
refine = "REFINE" "FROM" ( ref { "," ref } | "TYPE" type_name )
         { "THROUGH" type_name [ "AS" identifier { "OR" identifier } ] }
         "TO" [ type_name ] [ "AS" identifier { "OR" identifier } ] [ "=" ref ]
         [ "VALID" "AT" additive ] [ "WEIGHT" "BETWEEN" number "AND" number ] [ "DISTINCT" ] "TOP" integer ;
```

Best paths from root hyperedges down through nested hyperedges to leaf members, scored by the product of membership
weights (which must lie in `[0, 1]`). Columns: `path, leaf, score`, best first. See
[hierarchical refinement](hora.md#hierarchical-refinement).

```
REFINE FROM @50 THROUGH Claim AS subject TO Provider AS provider VALID AT 7 DISTINCT TOP 2;
-- | @50 Investigation > @62 Claim | @10 Provider:'p10' | 0.63 |
-- | @50 Investigation > @62 Claim | @13 Provider:'p13' | 0.42 |
```

### HYPERMATCH

```ebnf
hypermatch = "HYPERMATCH" hyperedge { "," hyperedge } [ "WHERE" anchor { "AND" anchor } ]
             [ "MODE" ( "AUTO" | "HGMATCH" | "MACH" ) ] ( "COUNT" | [ "BINDINGS" ] [ "LIMIT" integer ] ) ;
hyperedge  = identifier ":" identifier "(" vertex { "," vertex } ")" ;
vertex     = identifier [ ":" identifier ] ;
anchor     = identifier "=" ref ;
```

Finds every occurrence of a pattern of hyperedges. Each query hyperedge names its type and its members; a vertex
names its type the first time it appears. A match is exact: a query hyperedge with three members only matches a
stored hyperedge with exactly those three members, and distinct query vertices map to distinct atoms. `WHERE u = @…`
pins a vertex to an atom. The pattern must be connected and has at most 64 hyperedges and anchors.

Columns: one per query hyperedge, holding the matched hyperedge; with `BINDINGS` also one per vertex, one row per
vertex assignment. `COUNT` returns the number of hyperedge tuples. `LIMIT` cuts the
returned rows but not the search: every tuple is found first, so a pattern with too many matches runs out of budget
even with a small `LIMIT`. `EXPLAIN HYPERMATCH …` shows the mode and matching
order. How the search works is in [structural matching](structural-matching.md).

```
HYPERMATCH q0:R(u2:A, u4:B), q1:R(u0:A, u1:C, u2), q2:R(u0, u1, u3:A, u4);
-- | q0  | q1  | q2  |
-- | @8  | @10 | @12 |
-- | @9  | @11 | @13 |
```

### MOTIFS

```ebnf
motifs        = "MOTIFS" [ "OF" identifier ] [ "EXACT" | "SAMPLE" integer | "AUTO" ] [ "SEED" integer ] ;
motif_profile = "MOTIF" "PROFILE" ref [ "OF" identifier ] ;
motif         = "MOTIF" integer [ "TYPES" "(" slot_type "," slot_type "," slot_type ")" ] [ "AROUND" ref ]
                { "REGION" string "HAS" ( ref | "ANY" [ identifier | string ] ) [ "ROLES" "(" roles { "," roles } ")" ] }
                [ "NESTED" ] [ "RANK" "BY" ( "COMMON" | "DISJOINT" | "INDEPENDENT" ) ] [ "LIMIT" integer ] ;
slot_type     = identifier | "ANY" ;
roles         = "ANY" | identifier { "OR" identifier } ;
```

`MOTIFS` counts the triples of overlapping hyperedges by class, over one hyperedge type or all of them. Columns:
`class, shape, count, standard_error`. `EXACT` counts every triple, `SAMPLE n` estimates from `n` random hyperedges
(1 to 1,000,000), and the default tries an exact count first and samples if the budget runs out. `MOTIF PROFILE @e`
counts the triples containing one hyperedge, with columns `class, shape, count`.

`MOTIF <code>` lists triples whose regions match the code with `e1`, `e2` and `e3` in that order. Columns:
`e1, e2, e3`, plus `weight` with `RANK BY`. A region is three bits for `e3`, `e2` and `e1`, such as `'011'`, and must be
non-empty in the code; `ROLES` has one entry per hyperedge of the region, in the order `e1`, `e2`, `e3` (the reverse of
the bits). `SEED` applies to sampled counts only. `LIMIT` defaults to 1000 and takes up to
100,000. The classes, regions and weights are explained in [motifs](motifs.md).

```
MOTIFS OF Meeting EXACT;
-- | class | shape  | count | standard_error |
-- | 30    | open   | 1     | 0              |
-- | 31    | open   | 1     | 0              |
-- | 94    | closed | 1     | 0              |

MOTIF 94 REGION '111' HAS ANY Person ROLES (guest, host OR guest, ANY) LIMIT 10;
```

### SIMILAR TO

```ebnf
similar = "SIMILAR" "TO" ( "(" hyperedge { "," hyperedge } ")" | "EDGES" "(" ref { "," ref } ")" | "CHILDREN" "OF" ref ) [ "IDENTITY" ]
          "IN" ( "CHILDREN" "OF" identifier
               | "AROUND" ref [ "SIZE" integer ] [ "THROUGH" identifier { "," identifier } ]
               | "SETS" "(" "(" ref { "," ref } ")" { "," "(" ref { "," ref } ")" } ")" )
          ( "WITHIN" number | "TOP" integer ) ;
```

Finds groups of hyperedges close to the query by hypergraph edit distance. `hyperedge` is written as in
[HYPERMATCH](#hypermatch). `IDENTITY` keeps the query's atoms fixed and needs a query taken from the data. `SIZE` is 1
to 6 (default 3), `TOP` 1 to 10,000. Columns: `candidate, edges, lower, upper`; the distance is exact when `lower`
equals `upper`. See [similarity search](similarity.md).

```
SIMILAR TO (q1:Meeting(a:Person, b:Person, d:Doc), q2:Meeting(b, c:Person)) IN CHILDREN OF Episode TOP 5;
SIMILAR TO CHILDREN OF @Episode:'2024-03' IN CHILDREN OF Episode WITHIN 3;
SIMILAR TO EDGES (@41, @42) IDENTITY IN AROUND @41 SIZE 3 TOP 10;
```

### FUSE

```ebnf
fuse = "FUSE" "(" part ")" "," "(" part ")" { "," "(" part ")" } [ "LIMIT" integer ] ;
part = match | rank | hypermatch | refine | diffuse | expand_from | select_evidence | motif | similar | transitions ;
```

Runs two to eight retrieval statements on the same snapshot and merges their answers by reciprocal rank fusion:
an item's score is the sum of `1 / (60 + rank)` over the lists it appears in. An item is the first atom of a row.
Columns: `item, score, sources, exact`; `sources` lists each statement and the item's rank in it, and `exact` says
whether one of the lists that returned it is exact. Scores of different statements are never added directly. When a
`LIMIT` leaves out items that an exact list returned, the message says how many. The parts share the statement's
budget in equal shares, and a part that ran out of its share is named in the message and counted as approximate. A
`DIFFUSE` part ranks its atoms and its hyperedges separately.

```
FUSE (RANK EDGE e:Meeting LIKE (@Person:'alice' AS host) TOP 20), (DIFFUSE FROM @Person:'alice' TOP 20) LIMIT 10;
```

### TRANSITIONS

```ebnf
transitions = "TRANSITIONS" "EDGE" identifier [ ":" identifier ]
              "FROM" instant "TO" instant ( "APPEARED" | "DISAPPEARED" ) [ "MEMBERS" ] [ "LIMIT" integer ] ;
instant     = "GENERATION" integer | string ;     (* a string is an ISO-8601 time *)
```

Lists the hyperedges, or with `MEMBERS` the memberships, that were present at the first generation and absent at the
second (`DISAPPEARED`), or the other way round (`APPEARED`), on the session's branch. This is generation time: a
membership closed with `VALID [f, u)` is still present; one removed with `REMOVE` or by deleting its edge is not. For
validity time use `MATCH … WHERE e VALID AT a AND NOT e VALID AT b` ([temporal](evidence-and-temporal.md#validity-time)).

A string instant names the last commit stamped at or before it. Something that came and went inside the window, or
went and came back, is not listed. Columns: `edge`, or `edge, member` with `MEMBERS`, ordered by edge id then member
id. Only the reader's own tenant's edges and members are returned, so the statement is open to every role that can
read; how it is answered is in [evidence and time](evidence-and-temporal.md#transitions-between-generations).

```
TRANSITIONS EDGE e:Collaboration FROM GENERATION 100 TO GENERATION 104 DISAPPEARED MEMBERS;
-- | edge                | member        |
-- | @32 Collaboration   | @3 Person:'c' |
-- | @33 Collaboration   | @4 Person:'d' |
-- | @33 Collaboration   | @5 Person:'f' |
```

### MEMBERS OF

```ebnf
members = "MEMBERS" "OF" ref [ "ROLE" identifier ] [ "WEIGHT" "BETWEEN" number "AND" number ]
          [ "VALID" "AT" additive ] [ "POLICY" policy ] [ "LIMIT" integer ] ;
policy  = "OBSERVED" | "ANY" | "SUPPORTED" [ number ] ;     (* SUPPORTED default 0.5 *)
```

Columns: `position, member, roles, weight, valid, qualifier`. `position` is `-1` for set edges. Role, weight and
validity filters use the membership summaries for pruning (`Hyperedge.withRoleSets`, `weightedBetween`,
`validAt`). `POLICY` filters by the member's qualifier ([evidence](evidence-and-temporal.md#evidence-policies));
the default is `ANY`.

```sql
MEMBERS OF @125 ROLE chair;
-- | -1 | @123 Lab:'lab-a' | chair | 0.9 | [*, *) | null |
MEMBERS OF @125 WEIGHT BETWEEN 0.5 AND 1.0 LIMIT 5;
MEMBERS OF @125 VALID AT TIMESTAMP '2025-06-01';
```

### INCIDENT TO

```ebnf
incident = "INCIDENT" "TO" ref [ "VALID" "AT" additive ] ;
```

Columns: `edge, roles, position` — the hyperedges the atom belongs to, its roles in each and its position in
ordered ones. With `VALID AT t` only memberships whose validity contains `t` are listed
(`Temporal.activeEdges`).

```sql
INCIDENT TO @Lab:'lab-b' VALID AT TIMESTAMP '2025-06-01';
-- | @127 Workflow |  | 1 |
```

### DESCRIBE

```ebnf
describe = "DESCRIBE" ref ;
```

Columns `attribute, value`: `id, type, kind, key`, for edges `cardinality, weight sum, fingerprint, height`
(membership tree height), then `degree`, all properties, `document` and `state`.

### Set algebra

```ebnf
set_algebra = ( "INTERSECT" | "UNION" | "DIFFERENCE" | "SUBSET" | "EQUAL" | "JACCARD" | "CONTAINMENT" | "OVERLAP" )
              ref [ "," ] ref [ "INTO" variable ] ;
```

Operates on the membership trees of two hyperedges (`TreeAlgebra`). `SUBSET`, `EQUAL` return a boolean,
`JACCARD`, `CONTAINMENT` (|A∩B|/min(|A|,|B|)) a float, `OVERLAP` the intersection size, `INTERSECT`/`UNION`/
`DIFFERENCE` a `member` list. With `INTO $v`, `UNION`, `INTERSECT` and `DIFFERENCE` of two **set** hyperedges
create a new hyperedge of the left operand's type, built from the result incidences (left incidence wins on
`UNION`), and bind it; the new edge has no properties.

```sql
INTERSECT @101, @103;      -- member: @9, @25
JACCARD @101, @103;        -- 0.4
SUBSET @106, @103;         -- true
OVERLAP @101 @103;         -- 2
CONTAINMENT @106, @101;    -- 1.0
UNION @101, @106 INTO $u;  -- | @130 Claim | 3 |
```

## HORA operators

Grammar here, semantics and complexity in [HORA](hora.md). A `field` is `weight`, `state`, `degree` or a
property name (`Field.parse`).

```ebnf
gather    = "GATHER" field "FROM" ref ;
reduce    = "REDUCE" ( "SUM" | "MIN" | "MAX" | "MEAN" | "AVG" | "COUNT" ) "(" field ")" "OVER" ref [ "WEIGHTED" ] ;
scatter   = "SCATTER" field "FROM" "EDGES" identifier [ "WEIGHTED" ] ;
propagate = "PROPAGATE" field "OVER" "EDGES" identifier [ "WEIGHTED" ] ;
neighbors = "NEIGHBORS" "OF" ref [ "THRESHOLD" integer ] [ "LIMIT" integer ] ;
overlap   = "OVERLAP" "JOIN" identifier "THRESHOLD" integer [ "LIMIT" integer ] ;
closure   = "CLOSURE" ref "DIM" integer [ "LIMIT" integer ] ;
expand    = "EXPAND" ref [ "DEPTH" integer ] [ "LIMIT" integer ] ;     (* DEPTH 1-64, default 4 *)
pattern   = "PATTERN" "(" pvar { "," pvar } ")" [ "WHERE" pcons { "AND" pcons } ] [ "LIMIT" integer ] ;
pvar      = identifier ":" ( "EDGE" | "NODE" ) [ identifier ] ;
pcons     = "CARD" "(" identifier ")" bounds
          | "SHARED" "(" identifier "," identifier ")" bounds
          | identifier "CONTAINS" identifier
          | identifier "HAS" identifier "AS" identifier
          | identifier "SUBSET" identifier
          | identifier "VALID" "AT" instant
          | identifier ( "!=" | "<>" ) identifier
          | identifier "=" ref ;
bounds    = "BETWEEN" integer "AND" integer | ( ">=" | ">" | "<=" | "<" | "=" ) integer ;
sample    = "SAMPLE" integer "SWAPS" "ON" identifier [ "SEED" integer ] "INTO" "BRANCH" identifier ;   (* ADMIN *)
```

| Statement | Columns |
|---|---|
| `GATHER` | `member, value, weight, roles` |
| `REDUCE` | one column named after the reducer (`sum`, `min`, `max`, `mean`, `count`) |
| `SCATTER`, `PROPAGATE` | `node, value` |
| `NEIGHBORS` | `neighbor` |
| `OVERLAP JOIN` | `left, right, overlap` |
| `CLOSURE` | `simplex` |
| `EXPAND` | `path, atom, status` |
| `PATTERN` | one column per pattern variable |
| `SAMPLE` | message `branch <b> holds <a> accepted and <r> rejected swaps (seed <s>)` |

These statements run under the HORA budget: at most 1,000,000 rows and 30 seconds. `LIMIT` can lower the row
budget but not raise it. Every read statement also counts page visits against the tenant's `query_pages` quota.

```sql
GATHER age FROM @103;
REDUCE sum(weight) OVER @103;          -- 3.88
REDUCE avg(age) OVER @103;             -- mean: 49
REDUCE max(degree) OVER @103 WEIGHTED; -- 12.32
SCATTER amount FROM EDGES Claim WEIGHTED;
PROPAGATE age OVER EDGES CarePathway;
NEIGHBORS OF @Patient:'ines-duarte' THRESHOLD 2;
NEIGHBORS OF @103 THRESHOLD 2 LIMIT 5;
OVERLAP JOIN Claim THRESHOLD 3 LIMIT 5;
CLOSURE @106 DIM 1;                    -- [@9], [@25], [@9, @25]
EXPAND @120 DEPTH 2 LIMIT 20;
PATTERN (c: EDGE Claim, p: NODE Patient, d: NODE Provider)
  WHERE c HAS p AS patient AND c HAS d AS provider AND p = @Patient:'ines-duarte' AND d = @Provider:'dr-ada-park'
  LIMIT 10;
PATTERN (a: EDGE Claim, b: EDGE Prescription) WHERE SHARED(a, b) >= 3 AND CARD(a) >= 3 LIMIT 5;
PATTERN (s: EDGE Claim, i: EDGE Investigation) WHERE i CONTAINS s AND i = @120;
PATTERN (inner: EDGE Claim, outer: EDGE Claim) WHERE inner SUBSET outer AND inner != outer LIMIT 5;
SAMPLE 200 SWAPS ON Claim SEED 42 INTO BRANCH null_model;
-- branch null_model holds 170 accepted and 30 rejected swaps (seed 42)
```

## Semantic

```ebnf
embed_text   = "EMBED" ref "TEXT" string ;
embed_vector = "EMBED" ref "VECTOR" "[" number { "," number } "]" "MODEL" ( identifier | string ) ;
```

`EMBED … TEXT` encodes with the configured encoder (default `hashing-256`); `EMBED … VECTOR` stores a
caller-supplied vector under the named model (version 1). Similarity search is the `SIMILAR TO` predicate of
`MATCH`. See [semantic](semantic.md).

```sql
EMBED @Drug:'warfarin' TEXT 'anticoagulant blood thinner that prevents clots';
-- embedded with hashing-256
EMBED @Drug:'sertraline' VECTOR [0.1, 0.9, 0.2] MODEL 'custom-3d';
-- embedded 3-dimensional vector with custom-3d
MATCH NODE d:Drug WHERE d SIMILAR TO 'blood clot prevention' TOP 2 RETURN d.name;
```

## Memory documents

```ebnf
revise       = "REVISE" ref "MARKDOWN" string { revise_option } [ "AS" variable ] ;
revise_option = "VALID" "FROM" instant | "VALID" "TO" instant
              | "SOURCES" "(" ref { "," ref } ")" | "NOTE" string | "EMBED" ;
revisions    = "REVISIONS" "OF" ref ;
revision_of  = "REVISION" "OF" ref [ "NUMBER" integer | [ "VALID" "AT" instant ] [ "RECORDED" "AT" instant ] ]
               [ "AS" variable ] ;
sections_of  = "SECTIONS" "OF" ref ;
section      = "SECTION" ref ;
purge        = "PURGE" ref ;
search_text  = "SEARCH" "TEXT" string [ "IN" type_name { "," type_name } ] [ "HISTORY" ] [ "TOP" integer ] ;
embed_view   = "EMBED" ref "VIEW" string ( "TEXT" string | "VECTOR" "[" number { "," number } "]" "MODEL" ( identifier | string ) ) ;
vectors_of   = "VECTORS" "OF" ref ;
nearest      = "NEAREST" "VECTORS" "TO" ( string | "[" number { "," number } "]" "MODEL" ( identifier | string ) )
               [ "VIEW" string ] [ "HISTORY" ] [ "TOP" integer ] ;
retrieve     = "RETRIEVE" string { "ANCHORS" "(" ref { "," ref } ")" | "RESOLVE" "IN" "(" type_name { "," type_name } ")"
               | "IN" "(" type_name { "," type_name } ")" | "VALID" "AT" instant | "RECORDED" "AT" instant
               | "POLICY" policy | "THROUGH" "HIERARCHY" identifier | "HISTORY" | "TOP" integer } ;
create_hier  = "CREATE" "HIERARCHY" identifier "ON" "MODEL" ( identifier | string ) "VIEW" string [ "OF" type_name ]
               [ "FANOUT" integer ] [ "LEAVES" integer ] [ "CONTINUOUS" ] ;                     (* tenant ADMIN *)
hier_admin   = ( "REBUILD" | "DROP" ) "HIERARCHY" identifier ;                                    (* tenant ADMIN *)
refresh_hier = "REFRESH" "HIERARCHY" identifier ;
show_hier    = "SHOW" "HIERARCHIES" | "REGIONS" "OF" "HIERARCHY" identifier ;
calibrate    = "CALIBRATE" "HIERARCHY" identifier [ "TEMPERATURE" number ]
               { "LEVEL" integer "SCALE" number "SHIFT" number } ;                                (* tenant ADMIN *)
reference    = "REFERENCE" "REGION" integer "OF" "HIERARCHY" identifier
               "VECTORS" "(" vector { "," vector } ")" ;                                          (* tenant ADMIN *)
route        = "ROUTE" ( string | vector ) "IN" "HIERARCHY" identifier { route_option } ;
route_option = "MASS" number | "MIN" integer | "MAX" integer | "DEPTH" integer | "REGIONS" integer
             | "TEMPERATURE" number | "FALLBACK" number | "RECALL" | "TOP" integer ;
instant      = integer | string ;
```

Any node can hold Markdown revisions. `REVISE` stores a new immutable revision, numbered from 1, splits it into
sections at its headings and returns `revision, number, sections, recorded_at, valid_from`. A revision is valid from
`VALID FROM` (default: the time it was recorded) until `VALID TO` (default: open). `SOURCES` names up to 16 evidence
records or readable atoms the revision came from, and `NOTE` is up to 200 characters.

`REVISIONS OF` lists every revision of a node. `REVISION OF` returns one revision with its Markdown: the latest by
default, the given `NUMBER`, the revision in force at `VALID AT` as far as the database knew at `RECORDED AT`, or with
only `RECORDED AT`, the latest revision recorded by then. Instants are milliseconds or ISO-8601 strings.

`SECTIONS OF` takes a revision, or a node for its latest revision, and lists `section, ordinal, level, path, anchor,
bytes`. `SECTION` returns one section with its text. Sections are atoms of the system type `$Section`, so hyperedges
can name them as members; revisions are atoms of `$Revision`. Both are visible exactly when their node is.

`PURGE` removes a node with all its revisions and sections, deletes hyperedges left with no members, and erases the
stored Markdown and the node's large property values from the payload files. It runs on the main branch only.

`SEARCH TEXT` ranks the sections of the latest revisions by BM25 and returns `section, document, revision, score,
path, terms` (`TOP` defaults to 10, at most 1000). `IN` keeps sections of nodes of the listed types, and `HISTORY`
searches every revision. Exact technical terms such as `Reader.retrieve` or `PR-123` are indexed whole as well as in
parts, so they rank above texts that only contain the parts.

`EMBED … VIEW` stores a vector under a named view of an atom, encoding `TEXT` with the configured encoder or taking
the given `VECTOR`. An atom holds any number of views, one vector per view and model; storing a view again replaces
it. `REVISE … EMBED` stores a `content` vector for every section. `VECTORS OF` lists an atom's vectors and
`NEAREST VECTORS TO` searches them, optionally in one view, returning `owner, view, distance, vector`; vectors of
older revisions' sections are left out unless `HISTORY` is given.

`RETRIEVE` answers a question with sections of memory documents: it runs `SEARCH TEXT`, a vector search (or `ROUTE`
with `THROUGH HIERARCHY`) and a diffusion from the anchors, fuses the three rankings, resolves each section to the
revision in force, attaches evidence and picks a set of at most `TOP` (default 10, at most 100) sections that covers
the question. It returns `section, document, revision, score, lexical, semantic, structural, temporal, provenance,
current, later, path, evidence, heading, text`; the message lists the anchors used. See
[memory](memory.md#unified-retrieval).

`CREATE HIERARCHY` groups the sections that have a vector in a model and view into nested regions (`FANOUT` children
per region, default 16; `LEAVES` sections per lowest region, default 64), `REFRESH`, `REBUILD` and `DROP` maintain it,
and `CONTINUOUS` refreshes it after every relevant commit. `SHOW HIERARCHIES` lists `name, model, view, type, leaves,
regions, fanout, leaves_per_region, continuous, generation, behind`; `REGIONS OF HIERARCHY` lists `region, parent,
level, leaves, children`. `ROUTE` sends a query down the hierarchy, keeping the children that hold `MASS` of the
probability at each step, and returns `section, document, score, probability, path`; its message reports regions
scored and expanded, sections examined, entropy, mass kept, whether the fallback was used and, with `RECALL`, the
recall against an exact ranking. `REFERENCE REGION` and `CALIBRATE HIERARCHY` load routing data trained elsewhere.
See [memory](memory.md).

```sql
INSERT NODE Note 'claimsbay' AS $n;
REVISE $n MARKDOWN '# ClaimsBay
## Decision
Move claims storage to HStore.
' SOURCES ($meeting) NOTE 'after the 12 May review' AS $r;
SECTIONS OF $r;
REVISION OF $n VALID AT '2026-06-01' RECORDED AT '2026-06-15';
SEARCH TEXT 'HStore decision' IN Note TOP 5;
EMBED $n VIEW 'decisions' TEXT 'move claims storage to HStore';
NEAREST VECTORS TO 'where do claims live' VIEW 'decisions' TOP 3;
PURGE $n;
-- purged @131: 1 revisions, 2 sections
```

## Evidence, state and signals

```ebnf
evidence = "EVIDENCE" string [ "SOURCE" ref ] [ "ATTRIBUTES" properties ] [ "AS" variable ] ;
qualify  = "QUALIFY" ref "IN" ref "AS" assertion_type [ "CONFIDENCE" number ]
           [ "EVIDENCE" "(" ref { "," ref } ")" ] [ "AS" variable ] ;
assertion_type = "OBSERVED" | "INFERRED" | "HYPOTHESIZED" | "PROJECTED" | "SIMULATED" | "REJECTED" ;
trace    = "TRACE" ref [ "DEPTH" integer ] ;                                   (* DEPTH 1-64, default 8 *)
state    = "STATE" ref "=" literal [ "SCHEMA" ( identifier | string ) ] [ "VALID" interval ] ;
signal   = "SIGNAL" "ON" ref "CLOCK" ( identifier | string ) "FROM" instant "TO" instant
           [ "RESOLUTION" integer ] [ "SCHEMA" ( identifier | string ) ] ;
signals  = "SIGNALS" "FOR" ref { "," ref } "DURING" interval ;
```

`TRACE` columns: `depth, step, id, detail`; `SIGNALS FOR` columns: `atom, signal, clock, from, to`. Semantics in
[evidence and temporal](evidence-and-temporal.md) and [views, signals and statistics](views-signals-stats.md).

```sql
EVIDENCE 'claims-audit-2026' SOURCE @Pharmacy:'harbor-rx' ATTRIBUTES {method: 'manual review', batch: 7} AS $e;
QUALIFY @Provider:'dr-ada-park' IN @103 AS INFERRED CONFIDENCE 0.6 EVIDENCE ($e) AS $q;
MEMBERS OF @103 POLICY OBSERVED;        -- the INFERRED member is excluded
MEMBERS OF @103 POLICY SUPPORTED 0.5;   -- included (0.6 >= 0.5)
TRACE $q DEPTH 4;
```
```
+-------+-----------+--------------------------+------------------------------------------------------+
| depth | step      | id                       | detail                                               |
+-------+-----------+--------------------------+------------------------------------------------------+
| 0     | assertion | @133                     | INFERRED confidence 0.6                              |
| 1     | evidence  | @132                     | by claims-audit-2026 {method=manual review, batch=7} |
| 2     | source    | @44 Pharmacy:'harbor-rx' |                                                      |
+-------+-----------+--------------------------+------------------------------------------------------+
```

```sql
STATE @Patient:'asha-rao' = 'admitted' SCHEMA 'care' VALID ['2026-03-01', '2026-03-09');
MATCH NODE p:Patient WHERE p.name = 'Asha Rao'
  RETURN state(p), state(p, TIMESTAMP '2026-03-05'), state(p, TIMESTAMP '2026-04-01');
-- | admitted | admitted | null |
SIGNAL ON @Patient:'ines-duarte' CLOCK 'icu-monitor' FROM '2026-03-01T00:00:00Z' TO '2026-03-02T00:00:00Z'
  RESOLUTION 1000 SCHEMA 'heart-rate';
SIGNALS FOR @103, @101 DURING ['2026-03-01T12:00:00Z', '2026-03-01T13:00:00Z');
-- | @9 Patient:'ines-duarte' | @134 | icu-monitor | 1772323200000 | 1772409600000 |
```

## Transactions, branches and time travel

```ebnf
begin    = "BEGIN" [ "SERIALIZABLE" ] ;
commit   = "COMMIT" ;
rollback = "ROLLBACK" | "ABORT" ;
use      = "USE" ( "MAIN" | "BRANCH" identifier | "TENANT" identifier ) ;
at       = "AT" "GENERATION" integer statement ;
as_of    = "AS" "OF" instant statement ;
create_branch = "CREATE" "BRANCH" identifier [ "FROM" identifier ] ;                         (* ADMIN *)
drop_branch   = "DROP" "BRANCH" identifier ;                                                (* ADMIN *)
merge_branch  = "MERGE" "BRANCH" identifier [ "INTO" identifier ]
                [ "ON" "CONFLICT" ( "FAIL" | "SOURCE" | "TARGET" ) ] ;                      (* ADMIN *)
diff     = "DIFF" ( "GENERATION" integer "AND" integer | "BRANCH" identifier "AND" identifier ) ;   (* ADMIN *)
history  = "HISTORY" [ "LIMIT" integer ] ;                                                  (* ADMIN *)
show_branches = "SHOW" "BRANCHES" ;                                                         (* ADMIN *)
```

Session semantics (`Session`):

- Without `BEGIN`, every statement runs in its own transaction (`HypergraphDatabase.write`, retried up to 8 times
  on conflict) or snapshot.
- `BEGIN` opens a session transaction with `SNAPSHOT` isolation; subsequent reads see its writes. `COMMIT`
  publishes it, `ROLLBACK` aborts it; closing a session aborts an open transaction. Under `SNAPSHOT`, two
  transactions can each read a predicate, write something the other's predicate depends on, and both commit
  (write skew).
- `BEGIN SERIALIZABLE` also records what each statement read: the atoms and properties it looked at, the posting
  lists behind `HAS`, `CONTAINS`, `degree()` and type scans, the property index range of an indexed `WHERE`, and
  canonical key lookups, including ones that found nothing. `COMMIT` fails with a retryable conflict
  (`RETRYABLE_CONFLICT`, "serializable read of ... was invalidated") if a transaction that committed in the
  meantime changed any of it. The session transaction is closed either way; run it again from `BEGIN`. Planner
  estimates and `EXPLAIN` are not recorded. See [transactions](../transactions/transactions.md#6-isolation) for the
  exact granularity.
- `USE BRANCH b` / `USE MAIN` / `USE TENANT t` are rejected inside a transaction.
- `AT GENERATION g s` and `AS OF t s` run the single statement `s` against a retained historical generation
  (`Database.readAt`); writes inside are rejected (`historical generations are read-only`). `AS OF` resolves the
  newest retained generation whose wall time is at or before `t`; the number of retained generations is the
  engine `history_limit` and `history_max_mb`.
- `MERGE BRANCH s` defaults the target to the branch's parent; merging a branch marks it merged and it disappears
  from `SHOW BRANCHES`. `DIFF` lists topology changes only (`created`, `deleted`, `added`, `removed`, `updated`
  members), not property changes.
- Branch retrieval, for global admins (the grammar is below). `BRANCH DELTA b` lists what `b` changed since its fork
  (or since `SINCE GENERATION g`): one row per incidence, atom or property, with its value before and after.
  `BRANCH SURVIVORS b` lists the entries of `b`'s head untouched since the fork. `COMPARE BRANCH b AND c` classifies
  every entry either branch changed since their common ancestor as `ONLY_LEFT`, `ONLY_RIGHT`, `BOTH_SAME` or
  `BOTH_DIFFERENT`. `NEAREST BRANCH TO b` ranks other active branches by the number of differing entries. `BRANCH
  AFTER b GENERATION g` lists later commits on `b` within `WINDOW` generations (default 1,000) that touched an atom
  commit `g` touched; it shows what came after, not what was caused. How they are answered is in
  [evidence and time](evidence-and-temporal.md#branch-retrieval).

```ebnf
branch_delta     = "BRANCH" "DELTA" identifier [ "SINCE" "GENERATION" integer ] [ scope ] [ "LIMIT" integer ] ;
branch_survivors = "BRANCH" "SURVIVORS" identifier [ scope ] [ "LIMIT" integer ] ;
branch_after     = "BRANCH" "AFTER" identifier "GENERATION" integer [ "WINDOW" integer ] [ "LIMIT" integer ] ;
compare_branch   = "COMPARE" "BRANCH" identifier "AND" identifier [ scope ] [ "LIMIT" integer ] ;
nearest_branch   = "NEAREST" "BRANCH" "TO" identifier [ "AMONG" "(" identifier { "," identifier } ")" ] [ scope ] "TOP" integer ;
scope            = "SCOPE" ( "INCIDENCES" | "TYPE" identifier | "AROUND" ref ) ;
```

- `HISTORY LIMIT n` replays the change feed from generation `last - n` (default 20), so it shows the commits among
  the last `n` generations; commits that changed nothing are not in the feed. Columns:
  `generation, txn, time, branch, members, slots`.
- `SHOW BRANCHES` columns: `id, name, parent, base, created`.

```sql
BEGIN; INSERT NODE Lab 'lab-x' {name: 'X'}; ROLLBACK;
MATCH NODE l:Lab WHERE key(l) = 'lab-x' RETURN count(*);   -- 0
BEGIN SERIALIZABLE; SET @Lab:'lab-a'.accredited = true; COMMIT;
-- committed transaction 192 at generation 192
AT GENERATION 185 MATCH NODE l:Lab RETURN count(*);         -- 3  (current: 4)
AS OF '2026-10-04T01:06:00Z' MATCH NODE l:Lab RETURN count(*);
AT GENERATION 185 SET @Lab:'lab-a'.accredited = true;      -- error: historical generations are read-only
DIFF GENERATION 186 AND 190;
-- | @127 Workflow | removed | @123 |
-- | @127 Workflow | added   | @128 |
HISTORY LIMIT 3;

CREATE BRANCH whatif; USE BRANCH whatif;
SET @Lab:'lab-b'.accredited = true;
INSERT NODE Lab 'lab-w' {name: 'What-if lab'};
USE MAIN;
DIFF BRANCH main AND whatif;          -- | @131 Lab:'lab-w' | created | |
MERGE BRANCH whatif;
-- merged whatif: 1 atoms created, 0 deleted, 0 membership and 2 property changes

CREATE BRANCH experiment; USE BRANCH experiment; SET @Lab:'lab-a'.name = 'Lab A (experiment)';
USE MAIN; SET @Lab:'lab-a'.name = 'Lab A (main)';
MERGE BRANCH experiment;
-- error [RETRYABLE_CONFLICT, retryable]: merging experiment conflicts on 1 keys: property @123/1
MERGE BRANCH experiment INTO main ON CONFLICT target;
-- merged experiment: 0 atoms created, 0 deleted, 0 membership and 0 property changes, 1 conflicts resolved for TARGET
CREATE BRANCH b1; CREATE BRANCH b2 FROM b1; DROP BRANCH b2; DROP BRANCH b1;
```

## Materialized views

```ebnf
create_view  = "CREATE" "VIEW" identifier "AS"
               ( "DEGREE" | "CARDINALITY" | "ACTIVITY" [ "BUCKET" integer ] | "OVERLAP" "TOP" integer
               | "MOTIFS" [ "OF" identifier ] )
               [ "CONTINUOUS" ] ;                                        (* ADMIN; BUCKET default 60000 ms *)
refresh_view = "REFRESH" "VIEW" identifier ;                              (* ADMIN *)
drop_view    = "DROP" "VIEW" identifier ;                                 (* ADMIN *)
view         = "VIEW" identifier [ "KEY" ( ref | integer ) ] [ "LIMIT" integer ] ;   (* ADMIN *)
show_views   = "SHOW" "VIEWS" ;
```

`VIEW v KEY k` columns: `key, value, staleness`; `VIEW v` columns: `key, value`; `SHOW VIEWS` columns:
`id, name, kind, refresh, parameter, generation`. See [views](views-signals-stats.md#materialized-views).

`type_name` is an identifier, or a string for a type whose name is also a keyword (`REFINE FROM TYPE 'Top' …`).

`OVERLAP TOP k` takes k from 1 to 1000, and `ACTIVITY BUCKET` takes 1 ms up to 366 days; anything else is rejected
when the view is created. A tenant can hold 32 views at most. `DROP VIEW` removes the view and all of its cells, and
like the other view statements it only sees views of the session's tenant.

```sql
CREATE VIEW provider_degree AS DEGREE CONTINUOUS;
CREATE VIEW claim_overlap AS OVERLAP TOP 3;
CREATE VIEW activity AS ACTIVITY BUCKET 3600000;
VIEW provider_degree KEY @Provider:'dr-ada-park';   -- | 25 | 14 | 0 |
VIEW claim_overlap KEY @103;                         -- | 103 | @50×2, @101×2, @106×2 | 1 |
REFRESH VIEW claim_overlap;                          -- view claim_overlap refreshed to generation 234
VIEW activity LIMIT 3;                               -- | 497521 | +299 -2 |
DROP VIEW activity;                                  -- dropped view activity
```

## Tenancy and users

```ebnf
create_tenant = "CREATE" "TENANT" identifier [ "QUOTA" quota ] ;       (* ADMIN *)
alter_tenant  = "ALTER" "TENANT" identifier "QUOTA" quota ;            (* ADMIN *)
quota         = "(" quota_key number { "," quota_key number } ")" ;
quota_key     = "atoms" | "edges" | "payload_bytes" | "transaction_pages" | "query_pages" | "connections" ;
create_user   = "CREATE" "USER" ( identifier | string ) "PASSWORD" string
                [ "TENANT" identifier ] [ "ROLE" role ] [ valid_until ] [ connections ] ;  (* ADMIN; ROLE default writer *)
alter_user    = "ALTER" "USER" ( identifier | string )
                ( "PASSWORD" string | "ROLE" role | valid_until | connections ) { … } ;  (* ADMIN; each clause at most once *)
role          = "admin" | "writer" | "reader" | "none" ;
valid_until   = "VALID" "UNTIL" ( instant | "'infinity'" ) ;
connections   = "CONNECTION" "LIMIT" integer ;                                        (* -1 = no limit, else 0-100000 *)
drop_user     = "DROP" "USER" ( identifier | string ) ;                               (* ADMIN *)
grant         = "GRANT" ( ( "READ" | "WRITE" ) "ON" "TYPE" identifier | "MONITOR" | "MAINTAIN" )
                "TO" ( identifier | string ) ;                                        (* ADMIN; MONITOR, MAINTAIN: global admin *)
revoke        = "REVOKE" ( ( "READ" | "WRITE" ) "ON" "TYPE" identifier | "MONITOR" | "MAINTAIN" )
                "FROM" ( identifier | string ) ;                                      (* ADMIN; MONITOR, MAINTAIN: global admin *)
use_tenant    = "USE" "TENANT" identifier ;
authenticate  = "AUTHENTICATE" ( identifier | string ) "PASSWORD" string ;
show          = "SHOW" ( "TENANTS" | "USERS" ) ;                                      (* ADMIN *)
show_grants   = "SHOW" "GRANTS" [ "FOR" ( identifier | string ) ] ;                   (* FOR another user: ADMIN *)
```

`SHOW TENANTS` columns: `id, name, atoms, edges, payload bytes, max atoms, max edges, connections, max connections`; `SHOW USERS`: `user,
tenant, role, valid until, connection limit` (tenant id); `SHOW GRANTS`: `user, privilege, type`. The model
behind roles, grants, `VALID UNTIL` and `CONNECTION LIMIT` is specified in
[security](security.md#principals-and-roles).

A password must be 8 to 1,024 characters long. In its place `CREATE USER` and `ALTER USER` accept a SCRAM-SHA-256
verifier (`hstore verifier` prints one), so the password never reaches the server. `AUTHENTICATE` works in
embedded sessions (`hstore shell`, `hstore exec`, the Java API) and in Studio's console. The wire protocol refuses
it, because it would carry the password in clear text; clients sign in there with SCRAM, and `hstore connect`
turns an `AUTHENTICATE` typed at its prompt into that exchange ([wire protocol](../operations/wire-protocol.md#authentication)).

```sql
CREATE TENANT clinic_b QUOTA (atoms 3, edges 1);
ALTER TENANT clinic_b QUOTA (payload_bytes 1048576, query_pages 100000);
CREATE USER analyst PASSWORD 's3cret-pass' TENANT clinic_b ROLE writer;
CREATE USER auditor PASSWORD 'pw-secret' ROLE reader;
ALTER USER auditor PASSWORD 'pw2-secret';
CREATE USER clerk PASSWORD 'clerk-pass' TENANT clinic_b ROLE none VALID UNTIL '2027-01-01' CONNECTION LIMIT 2;
GRANT WRITE ON TYPE Lab TO clerk;
REVOKE WRITE ON TYPE Lab FROM clerk;     -- clerk keeps READ
ALTER USER auditor ROLE writer CONNECTION LIMIT 5;
GRANT MONITOR TO auditor;                -- STATS without being an admin
DROP USER auditor;
USE TENANT clinic_b;
INSERT NODE Lab 'b1' {name: 'B1'}; INSERT NODE Lab 'b2' {name: 'B2'}; INSERT NODE Lab 'b3' {name: 'B3'};
INSERT NODE Lab 'b4' {name: 'B4'};
-- error [ABORTED_RESOURCE_LIMIT]: tenant #1 would exceed its quota: usage Usage[atoms=4, edges=0, payloadBytes=0] against Quota[…]
AUTHENTICATE analyst PASSWORD 's3cret-pass';
CREATE NODE TYPE Y;
-- error [INVALID_SCHEMA]: user analyst lacks the ADMIN role required for this statement
```

## Session and output

```ebnf
whoami = "WHOAMI" ;
format = "FORMAT" ( "table" | "json" ) ;
```

`WHOAMI` columns: `user, tenant, role, branch`. `FORMAT JSON` switches the session renderer to
`QueryResult.toJson()`:

```json
{"columns":["d","d.name"],"rows":[[{"label":"Drug:'atorvastatin'","id":35},"Atorvastatin"]],"message":"1 row",
 "trace":{"generation":246,"plan":"IndexRange(Drug.class ['statin', 'statin'])","estimatedRows":1,"pagesRead":1,"cacheHits":7,"elapsedMicros":4819}}
```

Atom cells render as `{"id", "label"}`, list cells as arrays, `NULL` as `null`, non-finite floats as strings.

## Maintenance

```ebnf
checkpoint    = "CHECKPOINT" ;                                     (* ADMIN *)
checkpoint_at = "CHECKPOINT" "AT" ( "AUTO" | number unit ) ;       (* ADMIN *)
unit          = "B" | "KB" | "MB" | "GB" | "TB" | "KiB" | "MiB" | "GiB" | "TiB" ;   (* any case *)
compact       = "COMPACT" ;                                        (* ADMIN *)
rebuild_text  = "REBUILD" "TEXT" "INDEX" ;                         (* ADMIN, not inside BEGIN *)
stats         = "STATS" ;                                          (* ADMIN *)
```

```sql
CHECKPOINT;              -- checkpoint at generation 246, lsn 222166
CHECKPOINT AT 64MB;      -- checkpoint after 67108864 bytes of log, set by CHECKPOINT AT
CHECKPOINT AT 1 gb;      -- checkpoint after 1073741824 bytes of log, set by CHECKPOINT AT
CHECKPOINT AT AUTO;      -- checkpoint after 2097152 bytes of log, sized from the store
COMPACT;                 -- compacted segments [] at generation 246
REBUILD TEXT INDEX;      -- rebuilt the text index from 1204 sections
STATS;
```

`CHECKPOINT AT` sets how much WAL, or how many bytes of pages, the background maintenance thread lets build up
before it takes a checkpoint. Units are powers of 1024 (`1KB` is 1,024 bytes) and the space before the unit is
optional. The size must be a whole, positive number of bytes; a size without a unit is a syntax error. The value
is stored in the database and committed like any other change, so it survives a restart or a crash, and it takes
effect on the next maintenance pass. It wins over the `checkpoint_wal_mb` setting. `CHECKPOINT AT AUTO` removes
it, and the threshold goes back to `checkpoint_wal_mb`, or to the automatic rule when that is `auto` (see
[configuration](../operations/configuration.md#reference)). The statement commits on its own, outside any open
transaction, and needs the ADMIN role.

The value is kept in an engine slot that builds without `CHECKPOINT AT` don't know. Once a database has run
`CHECKPOINT AT <size>`, older builds can no longer open it: they fail with `no slot registered with id 8`.

`STATS` columns `metric, value`: catalog statistics (see [statistics](views-signals-stats.md#statistics)),
engine counters (`commits`, `rebased commits`, `conflicts`, `pages read`, `pages written`, `data bytes written`,
`wal bytes`, `wal segments`, `checkpoint after wal bytes`, `checkpoint threshold` (`automatic`, `database` or
`configuration`), `cache hit rate`, `data segments`, `feed bytes`), the `semantic index generation`
and one `planner feedback <path>` row per access-path kind with a learned correction factor.

## Errors

Errors render as `error [<CODE>(, retryable)]: <message>` (`HStoreException.Code`):

| Code | Retryable | Raised for |
|---|---|---|
| `RETRYABLE_CONFLICT` | yes | OCC conflicts, merge conflicts under `FAIL` |
| `RETRYABLE_IO` | yes | transient I/O failures |
| `ABORTED_RESOURCE_LIMIT` | no | quotas, query page budgets, HORA budgets |
| `INVALID_SCHEMA` | no | syntax errors, unknown names, role violations, type mismatches |
| `CORRUPT_PAGE` | no | page checksum failures |
| `CORRUPT_LOG` | no | write-ahead log corruption detected at a given LSN (see [WAL and recovery](../transactions/wal-and-recovery.md)) |
