package io.euphorya.model;

/** Shared transport type, not shared equality/coercion semantics. */
public sealed interface QueryValue permits Term, GraphValue {}
