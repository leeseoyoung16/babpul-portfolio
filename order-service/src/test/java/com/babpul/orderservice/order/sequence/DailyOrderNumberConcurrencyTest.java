package com.babpul.orderservice.order.sequence;

import com.babpul.orderservice.order.Order;
import com.babpul.orderservice.order.OrderRepository;
import com.babpul.orderservice.order.OrderStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 가게별 일일 주문 번호(A-12)의 동시성 검증.
 *
 * 각 요청은 실제 주문 생성처럼 "번호 발급 → 주문 저장 → 커밋"을 한 트랜잭션에서 수행한다.
 */
@DataJpaTest
@Import({DailyOrderNumberGenerator.class, DailyOrderSequenceInitializer.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class DailyOrderNumberConcurrencyTest {

    private static final Long STORE_ID = 1L;
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 4);

    @Autowired
    private DailyOrderNumberGenerator generator;

    @Autowired
    private OrderRepository orderRepository;

    @Autowired
    private DailyOrderSequenceRepository sequenceRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    private TransactionTemplate tx;

    @BeforeEach
    void setUp() {
        tx = new TransactionTemplate(transactionManager);
    }

    @AfterEach
    void tearDown() {
        orderRepository.deleteAll();
        sequenceRepository.deleteAll();
    }

    @Test
    void 기존_MAX_플러스_1_방식은_동시_주문에_같은_번호를_발급한다() throws Exception {
        // 두 트랜잭션이 모두 MAX를 읽은 뒤에 저장하도록 맞춘다
        CountDownLatch bothRead = new CountDownLatch(2);
        Callable<Integer> legacyOrder = () -> tx.execute(status -> {
            int seq = orderRepository.findMaxDailySeq(STORE_ID, TODAY) + 1;
            bothRead.countDown();
            await(bothRead);
            orderRepository.saveAndFlush(order(STORE_ID, TODAY, seq));
            return seq;
        });

        List<Future<Integer>> results = runConcurrently(List.of(legacyOrder, legacyOrder));

        // 둘 다 1번을 받았고, 유니크 제약이 없었다면 같은 번호의 주문이 두 건 저장됐을 것이다
        List<Throwable> failures = new ArrayList<>();
        List<Integer> issued = new ArrayList<>();
        for (Future<Integer> f : results) {
            try {
                issued.add(f.get());
            } catch (Exception e) {
                failures.add(e.getCause());
            }
        }
        assertThat(issued).containsExactly(1);
        assertThat(failures).singleElement().isInstanceOf(DataIntegrityViolationException.class);
        assertThat(orderRepository.count()).isEqualTo(1);
    }

    @Test
    void 그날_첫_주문_10건이_동시에_들어와도_번호가_1부터_10까지_겹치지_않는다() throws Exception {
        List<Integer> issued = issueConcurrently(STORE_ID, TODAY, 10);

        assertThat(issued).containsExactlyInAnyOrderElementsOf(IntStream.rangeClosed(1, 10).boxed().toList());
        assertThat(orderRepository.count()).isEqualTo(10);
        assertThat(sequenceRepository.count()).isEqualTo(1);
    }

    @Test
    void 이미_주문이_있는_날에도_동시_주문_20건이_연속_번호를_받는다() throws Exception {
        issueOne(STORE_ID, TODAY);

        List<Integer> issued = issueConcurrently(STORE_ID, TODAY, 20);

        assertThat(issued).containsExactlyInAnyOrderElementsOf(IntStream.rangeClosed(2, 21).boxed().toList());
    }

    @Test
    void 가게와_날짜가_다르면_각각_1번부터_발급한다() {
        assertThat(issueOne(1L, TODAY)).isEqualTo(1);
        assertThat(issueOne(1L, TODAY)).isEqualTo(2);
        assertThat(issueOne(2L, TODAY)).isEqualTo(1);
        assertThat(issueOne(1L, TODAY.plusDays(1))).isEqualTo(1);
    }

    @Test
    void 시퀀스_도입_전에_들어온_오늘_주문이_있으면_그_다음_번호부터_발급한다() {
        orderRepository.saveAndFlush(order(STORE_ID, TODAY, 7));

        assertThat(issueOne(STORE_ID, TODAY)).isEqualTo(8);
    }

    @Test
    void 트랜잭션_밖에서는_번호를_발급하지_않는다() {
        // 락이 주문 저장까지 유지돼야 하므로 주문 트랜잭션 안에서만 호출할 수 있다
        assertThatThrownBy(() -> generator.next(STORE_ID, TODAY))
                .isInstanceOf(org.springframework.transaction.IllegalTransactionStateException.class);
    }

    @Test
    void 주문_번호는_가게_알파벳과_순번으로_표시한다() {
        assertThat(DailyOrderNumberGenerator.format(1L, 12)).isEqualTo("A-12");
        assertThat(DailyOrderNumberGenerator.format(27L, 3)).isEqualTo("A-3");
        assertThat(DailyOrderNumberGenerator.format(2L, 1)).isEqualTo("B-1");
    }

    private int issueOne(Long storeId, LocalDate date) {
        return tx.execute(status -> {
            int seq = generator.next(storeId, date);
            orderRepository.saveAndFlush(order(storeId, date, seq));
            return seq;
        });
    }

    private List<Integer> issueConcurrently(Long storeId, LocalDate date, int count) throws Exception {
        List<Callable<Integer>> tasks = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            tasks.add(() -> issueOne(storeId, date));
        }
        List<Integer> issued = new ArrayList<>();
        for (Future<Integer> f : runConcurrently(tasks)) {
            issued.add(f.get());
        }
        return issued;
    }

    /** 모든 작업이 준비된 뒤 한꺼번에 출발시킨다. */
    private <T> List<Future<T>> runConcurrently(List<Callable<T>> tasks) throws InterruptedException {
        ExecutorService executor = Executors.newFixedThreadPool(tasks.size());
        CountDownLatch ready = new CountDownLatch(tasks.size());
        CountDownLatch start = new CountDownLatch(1);
        List<Future<T>> futures = new ArrayList<>();
        for (Callable<T> task : tasks) {
            futures.add(executor.submit(() -> {
                ready.countDown();
                start.await();
                return task.call();
            }));
        }
        ready.await();
        start.countDown();
        executor.shutdown();
        assertThat(executor.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
        return futures;
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static Order order(Long storeId, LocalDate date, int seq) {
        Order order = new Order();
        order.setUserId(1L);
        order.setStoreId(storeId);
        order.setStatus(OrderStatus.PENDING);
        order.setTotalPrice(5000);
        order.setOrderDate(date);
        order.setDailySeq(seq);
        order.setOrderNumber(DailyOrderNumberGenerator.format(storeId, seq));
        return order;
    }
}
