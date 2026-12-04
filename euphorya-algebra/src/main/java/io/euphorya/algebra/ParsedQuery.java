package io.euphorya.algebra;

import java.util.Objects;

/** Language/graph scope must accompany the plan through resolution and optimization. */
public record ParsedQuery(QueryLanguage language, String graph, LogicalPlan plan) {
    public ParsedQuery {
        Objects.requireNonNull(language); Objects.requireNonNull(plan);
        if (graph == null || graph.isBlank()) throw new IllegalArgumentException("Graph scope required");
        validate(plan, language);
    }
    private static void validate(LogicalPlan plan, QueryLanguage language) {
        switch (plan) {
            case LogicalPlan.Match ignored -> require(language, QueryLanguage.SPARQL_11);
            case LogicalPlan.PropertyMatch ignored -> require(language, QueryLanguage.OPENCYPHER_9);
            case LogicalPlan.Order o -> {require(language,QueryLanguage.SPARQL_11);validate(o.input(),language);}
            case LogicalPlan.Filter f -> {require(language,QueryLanguage.SPARQL_11);validate(f.input(),language);}
            case LogicalPlan.Extend e -> {require(language,QueryLanguage.SPARQL_11);validate(e.input(),language);}
            case LogicalPlan.Project p -> { require(language, QueryLanguage.SPARQL_11); validate(p.input(), language); }
            case LogicalPlan.GraphProject p -> { require(language, QueryLanguage.OPENCYPHER_9); validate(p.input(), language); }
            case LogicalPlan.LeftJoin j -> { require(language, QueryLanguage.SPARQL_11); validate(j.left(), language); validate(j.right(), language); }
            case LogicalPlan.Join j -> { validate(j.left(), language); validate(j.right(), language); }
            case LogicalPlan.Distinct d -> validate(d.input(), language);
            case LogicalPlan.Slice s -> validate(s.input(), language);
            case LogicalPlan.Minus m -> {require(language,QueryLanguage.SPARQL_11);validate(m.left(),language);validate(m.right(),language);}
            case LogicalPlan.Union u -> {require(language,QueryLanguage.SPARQL_11);validate(u.left(),language);validate(u.right(),language);}
            case LogicalPlan.Values ignored -> require(language,QueryLanguage.SPARQL_11);
            case LogicalPlan.Unit ignored -> { }
        }
    }
    private static void require(QueryLanguage actual, QueryLanguage expected) {
        if (actual != expected) throw new IllegalArgumentException("Algebra requires " + expected + ", not " + actual);
    }
}
