package io.euphorya.algebra;

/** Parsers implement this seam; parser-library types never escape it. */
public interface QueryFrontend {
    QueryLanguage language();
    ParsedQuery parse(QueryRequest request);
}
