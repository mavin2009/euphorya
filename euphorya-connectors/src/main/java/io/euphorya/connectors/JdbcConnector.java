package io.euphorya.connectors;
import io.euphorya.connectors.internal.jdbc.JdbcDiscovery;

import io.euphorya.connectors.internal.jdbc.JdbcTables;
import io.euphorya.source.*;
import java.sql.*;
import java.util.Map;

/** SELECT-only typed tables. Each snapshot owns its transaction and bounded statement cache. */
public final class JdbcConnector extends ConnectorStub {
    @Override public SourceSpec.Kind kind() { return SourceSpec.Kind.JDBC; }
    @FunctionalInterface public interface Connections { Connection open() throws SQLException; }
    public record Options(int fetchSize, int maxStatements, boolean reuseStatements) {
        public Options {
            if (fetchSize < 1 || fetchSize > 100_000 || maxStatements < 1 || maxStatements > 1024)
                throw new IllegalArgumentException("Invalid JDBC fetch/statement limits");
        }
        public static Options defaults() { return new Options(128,32,true); }
    }
    public TableSource table(Connections connections, String relation) { return table(connections,relation,Options.defaults()); }
    public TableSource table(Connections connections, String relation, Options options) {
        return JdbcDiscovery.table(this,connections,relation,options);
    }
    public TableSource table(Connections connections, String relation, Map<String,TableSource.Type> schema) {
        return table(connections,relation,schema,Options.defaults());
    }
    public TableSource table(Connections connections, String relation, Map<String,TableSource.Type> schema, Options options) {
        return JdbcTables.declared(connections,relation,schema,options);
    }
}
