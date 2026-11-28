package com.example.healthme.payment;

import com.example.healthme.domain.product.entity.ProductStore;
import com.example.healthme.domain.product.repository.ProductStoreRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 재고 차감 방식 비교 실험 (결제 승인 후 재고 차감 단계만 떼어 측정).
 *
 * 비교 대상 — 세 방식 모두 같은 JDBC 계층, 같은 트랜잭션 경계(재고 차감 + 주문 행 1건 INSERT 후 커밋)를 쓴다.
 *  - PESSIMISTIC : SELECT ... FOR UPDATE → 재고 확인 → UPDATE (운영 ApprovalService와 같은 SQL 흐름)
 *  - OPTIMISTIC  : 잠금 없이 SELECT(amount, version) → UPDATE ... WHERE version = ? ; 충돌 시 최대 3회 시도
 *  - CONDITIONAL : UPDATE ... SET amount = amount - ? WHERE amount >= ? ; 바뀐 행 0개면 재고 부족
 * 낙관적 락용 version 컬럼은 이 테스트가 healthme_test의 product_store에만 추가한다(create-drop, 운영 엔티티 무변경).
 *
 * 시나리오 (동시 작업자 50명, 주문 1건 = 상품 1개 수량 1)
 *  - HOT      : 상품 1개, 재고 100,000, 주문 1,000건 — 충돌 최대
 *  - SPREAD   : 상품 100개, 재고 각 100,000, 주문 1,000건 — 충돌 적음
 *  - SHORTAGE : 상품 1개, 재고 100, 주문 200건 — 정확히 100건만 팔려야 함
 * 각 시나리오를 3회 반복하고 회차마다 방식 실행 순서를 돌린다. 시작 전 워밍업 1회는 버린다.
 *
 * 방식별 결과(실패·재시도·지연)는 단정하지 않고 EVIDENCE로 출력한다.
 * 단정하는 것은 정합성뿐이다: 초과 판매 0, 재고 + 판매량 = 초기 재고, 주문 행 수 = 성공 수, 예상 밖 오류 0.
 *
 * 실행: RUN_MYSQL_CONCURRENCY_TEST=true, DB_PASSWORD 설정 후
 *   gradlew test --tests '*StockStrategyComparisonTest*' --rerun
 * 결과는 build/stock-strategy-comparison/ 아래 텍스트 파일로도 저장한다.
 */
@EnabledIfEnvironmentVariable(named = "RUN_MYSQL_CONCURRENCY_TEST", matches = "true")
@DataJpaTest(properties = {
        "spring.config.location=optional:classpath:/payment-test-isolated.properties",
        "spring.datasource.url=jdbc:mysql://localhost:3306/healthme_test?serverTimezone=Asia/Seoul",
        "spring.datasource.username=${DB_USERNAME:root}",
        "spring.datasource.password=${DB_PASSWORD}",
        "spring.datasource.driver-class-name=com.mysql.cj.jdbc.Driver",
        "spring.datasource.hikari.maximum-pool-size=60",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.sql.init.mode=never",
        "spring.jpa.show-sql=false"
}, showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ContextConfiguration(classes = StockStrategyComparisonTest.Config.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class StockStrategyComparisonTest {

    @SpringBootConfiguration
    @EntityScan("com.example.healthme.domain")
    @EnableJpaRepositories(basePackages = "com.example.healthme.domain.product.repository")
    static class Config {
    }

    private static final int WORKERS = 50;
    private static final int REPETITIONS = 3;
    private static final int OPTIMISTIC_MAX_ATTEMPTS = 3;

    enum Strategy { PESSIMISTIC, OPTIMISTIC, CONDITIONAL }

    enum Outcome { SUCCESS, OUT_OF_STOCK, RETRY_EXHAUSTED, DEADLOCK, LOCK_WAIT_TIMEOUT, ERROR }

    record Scenario(String name, int productCount, int initialStock, int orders) {
    }

    private static final List<Scenario> SCENARIOS = List.of(
            new Scenario("HOT", 1, 100_000, 1_000),
            new Scenario("SPREAD", 100, 100_000, 1_000),
            new Scenario("SHORTAGE", 1, 100, 200));

    @Autowired DataSource dataSource;
    @Autowired PlatformTransactionManager txManager;
    @Autowired ProductStoreRepository products;

    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private final List<String> evidence = new ArrayList<>();

    /** 재고 부족 등 정상적인 거절을 트랜잭션 롤백과 함께 알리기 위한 신호. */
    private static final class Rejected extends RuntimeException {
        final Outcome outcome;

        Rejected(Outcome outcome) {
            super(outcome.name(), null, false, false);
            this.outcome = outcome;
        }
    }

    /** 낙관적 락 버전 충돌 신호(재시도 대상). */
    private static final class VersionConflict extends RuntimeException {
        VersionConflict() {
            super("version conflict", null, false, false);
        }
    }

    record RunResult(Map<Outcome, Integer> outcomes, int conflicts, List<Long> latenciesMs, long elapsedMs,
                     int finalStockTotal, int salesTotal, int orderRows, int initialStockTotal) {
        int count(Outcome o) {
            return outcomes.getOrDefault(o, 0);
        }

        long percentile(int p) {
            int index = (int) Math.ceil(p / 100.0 * latenciesMs.size()) - 1;
            return latenciesMs.get(Math.max(index, 0));
        }

        long max() {
            return latenciesMs.get(latenciesMs.size() - 1);
        }
    }

    @Test
    void compareStockDecrementStrategies() throws Exception {
        jdbc = new JdbcTemplate(dataSource);
        tx = new TransactionTemplate(txManager);
        prepareSchema();

        // 워밍업: JIT·커넥션 풀·버퍼 풀을 데운다. 결과는 버린다.
        for (Strategy strategy : Strategy.values()) {
            run(strategy, new Scenario("WARMUP", 1, 100_000, 300));
        }

        Map<String, Map<Strategy, List<RunResult>>> all = new LinkedHashMap<>();
        for (Scenario scenario : SCENARIOS) {
            Map<Strategy, List<RunResult>> byStrategy = new EnumMap<>(Strategy.class);
            for (int rep = 0; rep < REPETITIONS; rep++) {
                List<Strategy> order = new ArrayList<>(List.of(Strategy.values()));
                Collections.rotate(order, -rep); // 회차마다 실행 순서를 돌려 순서 효과를 줄인다
                for (Strategy strategy : order) {
                    RunResult result = run(strategy, scenario);
                    byStrategy.computeIfAbsent(strategy, k -> new ArrayList<>()).add(result);
                    log(String.format("EVIDENCE run scenario=%s rep=%d strategy=%s success=%d outOfStock=%d "
                                    + "retryExhausted=%d deadlock=%d lockWaitTimeout=%d error=%d conflicts=%d "
                                    + "p50=%d p95=%d max=%d elapsedMs=%d stock=%d sales=%d orderRows=%d",
                            scenario.name(), rep + 1, strategy, result.count(Outcome.SUCCESS),
                            result.count(Outcome.OUT_OF_STOCK), result.count(Outcome.RETRY_EXHAUSTED),
                            result.count(Outcome.DEADLOCK), result.count(Outcome.LOCK_WAIT_TIMEOUT),
                            result.count(Outcome.ERROR), result.conflicts(), result.percentile(50),
                            result.percentile(95), result.max(), result.elapsedMs(), result.finalStockTotal(),
                            result.salesTotal(), result.orderRows()));
                    assertConsistent(strategy, scenario, result);
                }
            }
            all.put(scenario.name(), byStrategy);
        }

        // 요약: 시나리오·방식별 3회 합계(건수)와 중앙값(지연)
        log("EVIDENCE ---- summary (counts = sum of " + REPETITIONS + " reps, latency = median of reps) ----");
        for (Scenario scenario : SCENARIOS) {
            for (Strategy strategy : Strategy.values()) {
                List<RunResult> runs = all.get(scenario.name()).get(strategy);
                log(String.format("EVIDENCE summary scenario=%s strategy=%s orders=%d success=%d outOfStock=%d "
                                + "retryExhausted=%d deadlock=%d conflicts=%d p50=%d p95=%d max=%d elapsedMs=%d",
                        scenario.name(), strategy, scenario.orders() * REPETITIONS,
                        sum(runs, Outcome.SUCCESS), sum(runs, Outcome.OUT_OF_STOCK),
                        sum(runs, Outcome.RETRY_EXHAUSTED), sum(runs, Outcome.DEADLOCK),
                        runs.stream().mapToInt(RunResult::conflicts).sum(),
                        median(runs.stream().map(r -> r.percentile(50)).toList()),
                        median(runs.stream().map(r -> r.percentile(95)).toList()),
                        median(runs.stream().map(RunResult::max).toList()),
                        median(runs.stream().map(RunResult::elapsedMs).toList())));
            }
        }
        writeEvidenceFile();
    }

    // ---------------------------------------------------------------- 실행

    private RunResult run(Strategy strategy, Scenario scenario) throws Exception {
        List<Long> productIds = new ArrayList<>();
        for (int i = 0; i < scenario.productCount(); i++) {
            productIds.add(products.save(ProductStore.builder().name("stock-exp " + scenario.name() + " " + i)
                    .price(10_000).salprice(10_000).amount(scenario.initialStock()).sales_count(0)
                    .imageUrl("test.png").build()).getProductId());
        }
        String runId = strategy + "-" + scenario.name() + "-" + System.nanoTime();

        Map<Outcome, AtomicInteger> outcomes = new EnumMap<>(Outcome.class);
        for (Outcome o : Outcome.values()) {
            outcomes.put(o, new AtomicInteger());
        }
        AtomicInteger conflicts = new AtomicInteger();
        AtomicInteger next = new AtomicInteger();
        List<Long> latencies = Collections.synchronizedList(new ArrayList<>());
        List<String> unexpected = Collections.synchronizedList(new ArrayList<>());

        CountDownLatch ready = new CountDownLatch(WORKERS);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(WORKERS);
        try {
            for (int w = 0; w < WORKERS; w++) {
                pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    int i;
                    while ((i = next.getAndIncrement()) < scenario.orders()) {
                        long productId = productIds.get(i % productIds.size());
                        long begin = System.nanoTime();
                        Outcome outcome = decrement(strategy, productId, runId, conflicts, unexpected);
                        latencies.add(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin));
                        outcomes.get(outcome).incrementAndGet();
                    }
                    return null;
                });
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            long t0 = System.nanoTime();
            start.countDown();
            pool.shutdown();
            assertThat(pool.awaitTermination(10, TimeUnit.MINUTES)).as("run finished").isTrue();
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);

            Map<Outcome, Integer> counted = new EnumMap<>(Outcome.class);
            outcomes.forEach((k, v) -> {
                if (v.get() > 0) {
                    counted.put(k, v.get());
                }
            });
            if (!unexpected.isEmpty()) {
                log("EVIDENCE unexpected errors (" + strategy + "/" + scenario.name() + "): "
                        + unexpected.subList(0, Math.min(3, unexpected.size())));
            }
            List<Long> sorted = new ArrayList<>(latencies);
            sorted.sort(Long::compare);
            String in = inClause(productIds);
            Integer stock = jdbc.queryForObject("select sum(amount) from product_store where product_id in " + in,
                    Integer.class);
            Integer sales = jdbc.queryForObject("select sum(sales_count) from product_store where product_id in " + in,
                    Integer.class);
            Integer rows = jdbc.queryForObject("select count(*) from stock_experiment_order where run_id = ?",
                    Integer.class, runId);
            return new RunResult(counted, conflicts.get(), sorted, elapsedMs, stock, sales, rows,
                    scenario.initialStock() * scenario.productCount());
        } finally {
            pool.shutdownNow();
        }
    }

    private Outcome decrement(Strategy strategy, long productId, String runId, AtomicInteger conflicts,
                              List<String> unexpected) {
        try {
            switch (strategy) {
                case PESSIMISTIC -> tx.executeWithoutResult(s -> pessimistic(productId, runId));
                case CONDITIONAL -> tx.executeWithoutResult(s -> conditional(productId, runId));
                case OPTIMISTIC -> {
                    for (int attempt = 1; ; attempt++) {
                        try {
                            tx.executeWithoutResult(s -> optimistic(productId, runId));
                            break;
                        } catch (VersionConflict conflict) {
                            conflicts.incrementAndGet();
                            if (attempt >= OPTIMISTIC_MAX_ATTEMPTS) {
                                return Outcome.RETRY_EXHAUSTED;
                            }
                            sleepQuietly(ThreadLocalRandom.current().nextInt(5, 21)); // 5~20ms 무작위 대기 후 재시도
                        }
                    }
                }
            }
            return Outcome.SUCCESS;
        } catch (Rejected rejected) {
            return rejected.outcome;
        } catch (RuntimeException e) {
            for (Throwable t = e; t != null; t = t.getCause()) {
                String message = String.valueOf(t.getMessage());
                if (message.contains("Deadlock found")) {
                    return Outcome.DEADLOCK;
                }
                if (message.contains("Lock wait timeout")) {
                    return Outcome.LOCK_WAIT_TIMEOUT;
                }
            }
            unexpected.add(e.getClass().getSimpleName() + ": " + e.getMessage());
            return Outcome.ERROR;
        }
    }

    // ---------------------------------------------------------------- 방식별 SQL

    /** 운영 ApprovalService.lockAndValidateStock + 차감과 같은 흐름: 행을 잠그고 읽은 뒤 차감한다. */
    private void pessimistic(long productId, String runId) {
        Integer amount = jdbc.queryForObject("select amount from product_store where product_id = ? for update",
                Integer.class, productId);
        if (amount == null || amount < 1) {
            throw new Rejected(Outcome.OUT_OF_STOCK);
        }
        jdbc.update("update product_store set amount = amount - 1, sales_count = sales_count + 1 "
                + "where product_id = ?", productId);
        insertOrderRow(productId, runId);
    }

    /** JPA @Version과 같은 방식: 잠그지 않고 읽은 값으로 계산해 쓰고, 그 사이 누가 바꿨으면 실패한다. */
    private void optimistic(long productId, String runId) {
        Map<String, Object> row = jdbc.queryForMap("select amount, version from product_store where product_id = ?",
                productId);
        int amount = ((Number) row.get("amount")).intValue();
        long version = ((Number) row.get("version")).longValue();
        if (amount < 1) {
            throw new Rejected(Outcome.OUT_OF_STOCK);
        }
        int updated = jdbc.update("update product_store set amount = ?, sales_count = sales_count + 1, "
                + "version = version + 1 where product_id = ? and version = ?", amount - 1, productId, version);
        if (updated == 0) {
            throw new VersionConflict();
        }
        insertOrderRow(productId, runId);
    }

    /** 재고 확인과 차감을 UPDATE 한 문장으로 처리한다. UPDATE가 행을 잠그는 시간만 남는다. */
    private void conditional(long productId, String runId) {
        int updated = jdbc.update("update product_store set amount = amount - 1, sales_count = sales_count + 1 "
                + "where product_id = ? and amount >= 1", productId);
        if (updated == 0) {
            throw new Rejected(Outcome.OUT_OF_STOCK);
        }
        insertOrderRow(productId, runId);
    }

    /** 실제 결제 확정처럼 재고 차감과 같은 트랜잭션에서 주문 쪽 쓰기를 한 번 한다. */
    private void insertOrderRow(long productId, String runId) {
        jdbc.update("insert into stock_experiment_order (run_id, product_id) values (?, ?)", runId, productId);
    }

    // ---------------------------------------------------------------- 검증·보조

    private void assertConsistent(Strategy strategy, Scenario scenario, RunResult r) {
        String label = strategy + "/" + scenario.name();
        assertThat(r.count(Outcome.ERROR)).as(label + " 예상 밖 오류").isZero();
        assertThat(r.finalStockTotal()).as(label + " 초과 판매(재고 음수) 없음").isGreaterThanOrEqualTo(0);
        assertThat(r.finalStockTotal() + r.salesTotal()).as(label + " 재고 + 판매량 = 초기 재고")
                .isEqualTo(r.initialStockTotal());
        assertThat(r.orderRows()).as(label + " 주문 행 수 = 성공 수").isEqualTo(r.count(Outcome.SUCCESS));
        assertThat(r.salesTotal()).as(label + " 판매량 = 성공 수").isEqualTo(r.count(Outcome.SUCCESS));
        int total = r.outcomes().values().stream().mapToInt(Integer::intValue).sum();
        assertThat(total).as(label + " 모든 주문 처리됨").isEqualTo(scenario.orders());
    }

    private void prepareSchema() {
        Integer hasVersion = jdbc.queryForObject("select count(*) from information_schema.columns "
                + "where table_schema = database() and table_name = 'product_store' and column_name = 'version'",
                Integer.class);
        if (hasVersion == null || hasVersion == 0) {
            jdbc.execute("alter table product_store add column version bigint not null default 0");
        }
        jdbc.execute("drop table if exists stock_experiment_order");
        jdbc.execute("create table stock_experiment_order (id bigint auto_increment primary key, "
                + "run_id varchar(80) not null, product_id bigint not null, index idx_run (run_id))");
    }

    private static int sum(List<RunResult> runs, Outcome outcome) {
        return runs.stream().mapToInt(r -> r.count(outcome)).sum();
    }

    private static long median(List<Long> values) {
        List<Long> sorted = new ArrayList<>(values);
        sorted.sort(Long::compare);
        return sorted.get(sorted.size() / 2);
    }

    private static String inClause(List<Long> ids) {
        StringBuilder sb = new StringBuilder("(");
        for (int i = 0; i < ids.size(); i++) {
            sb.append(i == 0 ? "" : ",").append(ids.get(i));
        }
        return sb.append(")").toString();
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void log(String line) {
        System.out.println(line);
        evidence.add(line);
    }

    private void writeEvidenceFile() throws IOException {
        Path dir = Path.of("build", "stock-strategy-comparison");
        Files.createDirectories(dir);
        String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
        Path file = dir.resolve("evidence-" + stamp + ".txt");
        Files.write(file, evidence, StandardCharsets.UTF_8);
        System.out.println("EVIDENCE file=" + file.toAbsolutePath());
    }
}
