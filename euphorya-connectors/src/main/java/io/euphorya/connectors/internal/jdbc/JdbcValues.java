package io.euphorya.connectors.internal.jdbc;

import io.euphorya.connectors.JdbcConnector;
import io.euphorya.connectors.internal.shared.TableSnapshotBase;
import io.euphorya.model.*;
import io.euphorya.source.*;
import java.sql.*;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import static io.euphorya.source.QueryMetrics.Counter.*;

final class JdbcValues {
    private JdbcValues() {}
    static Object parameter(GraphValue value) {
        return switch (value) {
            case GraphValue.Text t -> t.value();
            case GraphValue.Decimal d -> d.value();case GraphValue.Integer i -> i.value();
            case GraphValue.Floating f -> f.value();
            case GraphValue.Bool b -> b.value();
            default -> throw new IllegalArgumentException("Scalar SQL binding required");
        };
    }
}
