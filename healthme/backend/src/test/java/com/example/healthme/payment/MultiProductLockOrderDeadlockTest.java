package com.example.healthme.payment;

import com.example.healthme.domain.approval.dto.PaymentCompleteRequestDto;
import com.example.healthme.domain.approval.dto.PaymentPrepareItemDto;
import com.example.healthme.domain.approval.dto.PaymentPrepareRequestDto;
import com.example.healthme.domain.approval.dto.PaymentPrepareResponseDto;
import com.example.healthme.domain.approval.dto.PortOnePaymentDto;
import com.example.healthme.domain.approval.repository.ApprovalOrderRepository;
import com.example.healthme.domain.approval.service.ApprovalService;
import com.example.healthme.domain.approval.service.PaymentRecoveryResult;
import com.example.healthme.domain.approval.service.PaymentRecoveryScheduler;
import com.example.healthme.domain.approval.service.PortOneClient;
import com.example.healthme.domain.mypage.entity.Address;
import com.example.healthme.domain.mypage.repository.AddressRepository;
import com.example.healthme.domain.product.entity.ProductStore;
import com.example.healthme.domain.product.repository.ProductStoreRepository;
import com.example.healthme.domain.user.entity.User;
import com.example.healthme.domain.user.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;

/**
 * MySQL 동시성 관찰: 같은 두 상품을 서로 반대 순서로 담은 주문들이 동시에 결제 완료되면
 * 실제 결제 경로(completePayment)에서 상품 락 순서가 엇갈려 데드락이 나는지 센다.
 *
 * - 래치로 트랜잭션 중간을 멈추지 않는다. 주문 준비 후 완료 요청들을 같은 순간에 출발시키기만 한다.
 * - 회차마다 [A, B] 주문 PAIRS건과 [B, A] 주문 PAIRS건을 동시에 완료한다. 주문마다 사용자를 달리해
 *   사용자 행 경합이 섞이지 않게 한다.
 * - 데드락 수는 단정하지 않고 EVIDENCE로 출력한다(개선 전후 같은 테스트로 비교).
 * - 데드락으로 롤백된 주문은 PENDING으로 남아야 하고, 이후 보정 배치가 전부 PAID로 복구해야 한다.
 *   마지막에 재고·판매량·누적 구매금액이 정확히 맞는지는 단정한다.
 *
 * 실행 방법은 PaymentRecoveryConcurrencyTest와 같다(healthme_test, RUN_MYSQL_CONCURRENCY_TEST=true).
 *   gradlew test --tests '*MultiProductLockOrderDeadlockTest*'
 */
@EnabledIfEnvironmentVariable(named = "RUN_MYSQL_CONCURRENCY_TEST", matches = "true")
@DataJpaTest(properties = {
        "spring.config.location=optional:classpath:/payment-test-isolated.properties",
        "spring.datasource.url=jdbc:mysql://localhost:3306/healthme_test?serverTimezone=Asia/Seoul",
        "spring.datasource.username=${DB_USERNAME:root}",
        "spring.datasource.password=${DB_PASSWORD}",
        "spring.datasource.driver-class-name=com.mysql.cj.jdbc.Driver",
        "spring.datasource.hikari.maximum-pool-size=30",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.sql.init.mode=never",
        "spring.jpa.show-sql=false"
}, showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ContextConfiguration(classes = MultiProductLockOrderDeadlockTest.Config.class)
@Import({ApprovalService.class, PaymentRecoveryScheduler.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class MultiProductLockOrderDeadlockTest {

    @SpringBootConfiguration
    @EntityScan("com.example.healthme.domain")
    @EnableJpaRepositories(basePackages = {
            "com.example.healthme.domain.approval.repository",
            "com.example.healthme.domain.user.repository",
            "com.example.healthme.domain.mypage.repository",
            "com.example.healthme.domain.product.repository"
    })
    static class Config {
    }

    private static final int ROUNDS = 100;
    private static final int PAIRS = 5; // 회차당 [A,B] 5건 + [B,A] 5건 = 동시 완료 요청 10건
    private static final int INITIAL_STOCK = 100_000;

    @Autowired ApprovalService service;
    @Autowired PaymentRecoveryScheduler recoveryBatch;
    @Autowired ApprovalOrderRepository orders;
    @Autowired UserRepository users;
    @Autowired AddressRepository addresses;
    @Autowired ProductStoreRepository products;
    @MockitoBean PortOneClient portOne;

    private final Map<String, PortOnePaymentDto> paymentsByImpUid = new ConcurrentHashMap<>();
    private final Map<String, PortOnePaymentDto> paymentsByMerchantUid = new ConcurrentHashMap<>();

    private ProductStore productA;
    private ProductStore productB;
    private final List<User> buyers = new ArrayList<>();

    @BeforeEach
    void setUp() {
        productA = saveProduct("product A");
        productB = saveProduct("product B");
        for (int i = 0; i < PAIRS * 2; i++) {
            User user = users.save(User.builder().userid("deadlock-" + i + "-" + UUID.randomUUID())
                    .username("test").grade("새싹").totalPurchaseAmount(0).build());
            addresses.save(Address.builder().user(user).recipient("test").zip("00000")
                    .address("test address").recipientPhone("010-0000-0000").isDefault(true).build());
            buyers.add(user);
        }
        doAnswer(inv -> paymentsByImpUid.get(inv.<String>getArgument(0)))
                .when(portOne).getPayment(anyString());
        doAnswer(inv -> Optional.ofNullable(paymentsByMerchantUid.get(inv.<String>getArgument(0))))
                .when(portOne).findPaidPaymentByMerchantUid(anyString());
    }

    @Test
    void reverseOrderedMultiProductOrdersCompletingConcurrently() throws Exception {
        Map<String, Integer> completeOutcomes = new TreeMap<>();
        int deadlocks = 0;
        int lockWaitTimeouts = 0;
        int otherErrors = 0;
        int roundsWithDeadlock = 0;
        long expectedPurchaseTotal = 0;
        List<Long> latenciesMs = new ArrayList<>();

        ExecutorService pool = Executors.newFixedThreadPool(PAIRS * 2);
        try {
            for (int round = 1; round <= ROUNDS; round++) {
                // 1) 주문 준비: 앞의 절반은 [A, B], 뒤의 절반은 [B, A] 순서로 담는다
                List<Callable<String>> tasks = new ArrayList<>();
                CountDownLatch ready = new CountDownLatch(PAIRS * 2);
                CountDownLatch start = new CountDownLatch(1);
                for (int i = 0; i < PAIRS * 2; i++) {
                    User buyer = buyers.get(i);
                    boolean forward = i < PAIRS;
                    PaymentPrepareResponseDto prepared = service.preparePayment(
                            prepareRequest(forward ? productA : productB, forward ? productB : productA),
                            buyer.getUserid());
                    String impUid = registerPaidPayment(prepared);
                    expectedPurchaseTotal += prepared.getAmount();
                    tasks.add(raceTask(ready, start, () -> {
                        service.completePayment(completeRequest(impUid, prepared.getMerchantUid()), buyer.getUserid());
                        return "OK";
                    }, latenciesMs));
                }

                // 2) 완료 요청을 같은 순간에 출발 (트랜잭션 중간 동기화 없음)
                List<Future<String>> futures = new ArrayList<>();
                for (Callable<String> task : tasks) {
                    futures.add(pool.submit(task));
                }
                assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
                start.countDown();

                // 3) 결과 분류
                boolean deadlockThisRound = false;
                for (Future<String> future : futures) {
                    String outcome = outcome(future);
                    if (outcome.equals("OK")) {
                        completeOutcomes.merge("OK", 1, Integer::sum);
                    } else if (outcome.equals("DEADLOCK")) {
                        deadlocks++;
                        deadlockThisRound = true;
                        completeOutcomes.merge("DEADLOCK", 1, Integer::sum);
                    } else if (outcome.equals("LOCK_WAIT_TIMEOUT")) {
                        lockWaitTimeouts++;
                        completeOutcomes.merge("LOCK_WAIT_TIMEOUT", 1, Integer::sum);
                    } else {
                        otherErrors++;
                        completeOutcomes.merge(outcome, 1, Integer::sum);
                    }
                }
                if (deadlockThisRound) {
                    roundsWithDeadlock++;
                }
            }
        } finally {
            pool.shutdownNow();
        }

        int totalOrders = ROUNDS * PAIRS * 2;
        long pendingAfterComplete = orders.findAll().stream().filter(o -> "PENDING".equals(o.getStatus())).count();

        // 4) 데드락으로 롤백된 주문을 보정 배치가 복구하는지 확인 (단일 스레드라 데드락 없음)
        Map<PaymentRecoveryResult, Integer> recovery = new TreeMap<>();
        Map<PaymentRecoveryResult, Integer> pass;
        do {
            pass = recoveryBatch.recoverPendingPayments(LocalDateTime.now().plusMinutes(10));
            pass.forEach((k, v) -> recovery.merge(k, v, Integer::sum));
        } while (!pass.isEmpty());
        long paidAfterRecovery = orders.findAll().stream().filter(o -> "PAID".equals(o.getStatus())).count();

        // 5) 증거 출력
        latenciesMs.sort(Long::compare);
        System.out.println("EVIDENCE deadlock-test rounds=" + ROUNDS + " perRound=[A,B]x" + PAIRS + " + [B,A]x" + PAIRS
                + " totalOrders=" + totalOrders);
        System.out.println("EVIDENCE completeOutcomes=" + completeOutcomes);
        System.out.println("EVIDENCE deadlocks=" + deadlocks + " roundsWithDeadlock=" + roundsWithDeadlock + "/" + ROUNDS
                + " lockWaitTimeouts=" + lockWaitTimeouts + " otherErrors=" + otherErrors);
        System.out.println("EVIDENCE completeLatencyMs p50=" + percentile(latenciesMs, 50)
                + " p95=" + percentile(latenciesMs, 95) + " max=" + latenciesMs.get(latenciesMs.size() - 1));
        System.out.println("EVIDENCE pendingAfterComplete=" + pendingAfterComplete
                + " recoveryBatch=" + recovery + " paidAfterRecovery=" + paidAfterRecovery + "/" + totalOrders);
        System.out.println("EVIDENCE stockA " + INITIAL_STOCK + "->" + stock(productA).getAmount()
                + " stockB " + INITIAL_STOCK + "->" + stock(productB).getAmount()
                + " expectedEach=" + (INITIAL_STOCK - totalOrders));

        // 6) 정합성 단정: 데드락이 나더라도 최종 상태는 정확해야 한다
        assertThat(otherErrors).as("데드락·락 대기 초과 외 오류").isZero();
        assertThat(pendingAfterComplete).as("완료 요청 후 남은 PENDING = 실패한 완료 요청 수")
                .isEqualTo(deadlocks + lockWaitTimeouts);
        assertThat(paidAfterRecovery).isEqualTo(totalOrders);
        assertThat(stock(productA).getAmount()).isEqualTo(INITIAL_STOCK - totalOrders);
        assertThat(stock(productB).getAmount()).isEqualTo(INITIAL_STOCK - totalOrders);
        assertThat(stock(productA).getSales_count()).isEqualTo(totalOrders);
        assertThat(stock(productB).getSales_count()).isEqualTo(totalOrders);
        long purchaseTotal = buyers.stream()
                .mapToLong(b -> users.findById(b.getId()).orElseThrow().getTotalPurchaseAmount()).sum();
        assertThat(purchaseTotal).isEqualTo(expectedPurchaseTotal);
    }

    private String registerPaidPayment(PaymentPrepareResponseDto prepared) {
        String impUid = "imp_" + UUID.randomUUID();
        PortOnePaymentDto payment = PortOnePaymentDto.builder().impUid(impUid).merchantUid(prepared.getMerchantUid())
                .status("paid").amount(prepared.getAmount()).currency("KRW").paidAt(LocalDateTime.now()).build();
        paymentsByImpUid.put(impUid, payment);
        paymentsByMerchantUid.put(prepared.getMerchantUid(), payment);
        return impUid;
    }

    private Callable<String> raceTask(CountDownLatch ready, CountDownLatch start, Callable<String> task,
                                      List<Long> latenciesMs) {
        return () -> {
            ready.countDown();
            start.await();
            long begin = System.nanoTime();
            try {
                return task.call();
            } finally {
                long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin);
                synchronized (latenciesMs) {
                    latenciesMs.add(elapsed);
                }
            }
        };
    }

    private String outcome(Future<String> future) throws InterruptedException {
        try {
            return future.get(120, TimeUnit.SECONDS);
        } catch (Exception e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            for (Throwable t = cause; t != null; t = t.getCause()) {
                String message = String.valueOf(t.getMessage());
                if (message.contains("Deadlock found")) {
                    return "DEADLOCK";
                }
                if (message.contains("Lock wait timeout")) {
                    return "LOCK_WAIT_TIMEOUT";
                }
            }
            return "ERROR " + cause.getClass().getSimpleName() + ": " + cause.getMessage();
        }
    }

    private long percentile(List<Long> sorted, int p) {
        int index = (int) Math.ceil(p / 100.0 * sorted.size()) - 1;
        return sorted.get(Math.max(index, 0));
    }

    private ProductStore saveProduct(String name) {
        return products.save(ProductStore.builder().name(name).price(10_000)
                .salprice(10_000).amount(INITIAL_STOCK).sales_count(0).imageUrl("test.png").build());
    }

    private PaymentPrepareRequestDto prepareRequest(ProductStore first, ProductStore second) {
        PaymentPrepareRequestDto request = new PaymentPrepareRequestDto();
        request.setItems(List.of(item(first), item(second)));
        return request;
    }

    private PaymentPrepareItemDto item(ProductStore product) {
        PaymentPrepareItemDto item = new PaymentPrepareItemDto();
        item.setProductId(product.getProductId());
        item.setQuantity(1);
        return item;
    }

    private PaymentCompleteRequestDto completeRequest(String impUid, String merchantUid) {
        PaymentCompleteRequestDto request = new PaymentCompleteRequestDto();
        request.setImpUid(impUid);
        request.setMerchantUid(merchantUid);
        return request;
    }

    private ProductStore stock(ProductStore product) {
        return products.findById(product.getProductId()).orElseThrow();
    }
}
