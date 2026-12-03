package io.euphorya.cli;

import io.euphorya.cli.benchmark.QueryBenchmark;
import io.euphorya.cli.demo.GraphAndLakeDemo;
import org.junit.jupiter.api.Test;

/** Synthetic comparison fixtures are executable tests, never application commands. */
class SyntheticWorkloadTest {
    @Test void indexedJoinComparison(){QueryBenchmark.run(1000);}
    @Test void reuseComparison(){QueryBenchmark.runReuse();}
    @Test void distinctComparison(){QueryBenchmark.runDistinct();}
    @Test void projectionComparison(){QueryBenchmark.runProjection();}
    @Test void graphComparison(){GraphAndLakeDemo.benchmarkGraph();}
    @Test void federatedFixture() throws Exception {GraphAndLakeDemo.lake();}
}
