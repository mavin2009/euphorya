package io.euphorya.connectors;
import io.euphorya.source.QueryBudget;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class ConnectorStubTest {
    @Test void unfinishedReadersFailRatherThanReturnAnEmptyResult() {
        var budget = new QueryBudget(1024, 0, Instant.now().plusSeconds(10), () -> false);
        for (var connector : List.of(new CsvConnector(), new ParquetConnector(), new GeoParquetConnector(), new JdbcConnector()))
            assertThrows(UnsupportedOperationException.class, () -> connector.open(null, budget));
    }
}
