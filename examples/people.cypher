// Parses into the property-graph IR today; query execution is still pending.
MATCH (a:Person)-[r:KNOWS]->(b:Person)
RETURN a.name AS person, r, b.name AS friend
LIMIT 20;
