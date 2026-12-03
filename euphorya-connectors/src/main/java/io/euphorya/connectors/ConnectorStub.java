package io.euphorya.connectors;

import io.euphorya.algebra.ParsedQuery;
import io.euphorya.source.*;

/** Fail closed until the connector's semantics and I/O lifecycle are implemented. */
public abstract class ConnectorStub implements SourceConnector {
    @Override public final Negotiation negotiate(SourceSpec source, VirtualGraphMapping mapping, ParsedQuery requested) {
        throw new UnsupportedOperationException(kind() + " connector is an architectural stub; see README.md#supported-scope");
    }
    @Override public final ReadSession open(SourceSpec source, QueryBudget budget) {
        budget.check();
        throw new UnsupportedOperationException(kind() + " source reads are not implemented");
    }
}
