package com.babpul.orderservice.order;

import com.babpul.orderservice.KakaoPayProperties;
import com.babpul.orderservice.cart.CartRepository;
import com.babpul.orderservice.client.MatchingServiceClient;
import com.babpul.orderservice.client.StoreServiceClient;
import com.babpul.orderservice.client.UserServiceClient;
import com.babpul.orderservice.order.sequence.DailyOrderNumberGenerator;
import com.babpul.orderservice.payment.Payment;
import com.babpul.orderservice.payment.PaymentRepository;
import com.babpul.orderservice.payment.PaymentService;
import com.babpul.orderservice.payment.PaymentStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 주문 취소 시 결제가 끝난 주문은 카카오페이 환불까지 이뤄지는지 검증한다.
 *
 * 수정 전에는 사용자·사장님이 결제 완료 주문을 취소해도 주문 상태만 CANCELLED로 바뀌고
 * 결제는 PAID로 남아, 돈은 빠져나갔는데 환불되지 않았다.
 */
@DataJpaTest
@Import({OrderService.class, PaymentService.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class OrderCancelRefundTest {

    private static final long USER_ID = 1L;
    private static final long OWNER_ID = 7L;
    private static final String CANCEL_URL = "/payment/cancel";

    @Autowired
    private OrderService orderService;

    @Autowired
    private OrderRepository orderRepository;

    @Autowired
    private PaymentRepository paymentRepository;

    @MockitoBean
    private RestTemplate restTemplate;

    @MockitoBean
    private KakaoPayProperties kakaoPayProperties;

    @MockitoBean
    private OrderSocketPublisher orderSocketPublisher;

    @MockitoBean
    private CartRepository cartRepository;

    @MockitoBean
    private UserServiceClient userServiceClient;

    @MockitoBean
    private StoreServiceClient storeServiceClient;

    @MockitoBean
    private MatchingServiceClient matchingServiceClient;

    @MockitoBean
    private DailyOrderNumberGenerator dailyOrderNumberGenerator;

    @AfterEach
    void tearDown() {
        paymentRepository.deleteAll();
        orderRepository.deleteAll();
    }

    // ── 사용자 취소 ──

    @Test
    void 결제_완료된_주문을_취소하면_카카오페이로_환불한다() {
        Long orderId = saveOrder(OrderStatus.PAID, PaymentStatus.PAID);

        Order cancelled = orderService.cancelOrder(USER_ID, orderId);

        assertThat(cancelled.getStatus()).isEqualTo(OrderStatus.CANCELLED);
        verify(restTemplate, times(1)).postForObject(contains(CANCEL_URL), any(), eq(Map.class));
        assertThat(paymentStatus(orderId)).isEqualTo(PaymentStatus.REFUNDED);
        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED);
    }

    @Test
    void 결제_전_주문은_환불_없이_취소한다() {
        Long orderId = saveOrder(OrderStatus.PENDING, PaymentStatus.PENDING);

        orderService.cancelOrder(USER_ID, orderId);

        verify(restTemplate, never()).postForObject(anyString(), any(), eq(Map.class));
        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED);
    }

    @Test
    void 결제_요청_전인_주문도_취소할_수_있다() {
        Long orderId = saveOrderWithoutPayment(OrderStatus.PENDING);

        orderService.cancelOrder(USER_ID, orderId);

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED);
    }

    @Test
    void 환불이_실패하면_주문_취소도_되돌려_결제_완료_상태로_남는다() {
        Long orderId = saveOrder(OrderStatus.PAID, PaymentStatus.PAID);
        when(restTemplate.postForObject(contains(CANCEL_URL), any(), eq(Map.class)))
                .thenThrow(new ResourceAccessException("timeout"));

        assertThatThrownBy(() -> orderService.cancelOrder(USER_ID, orderId))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("결제 취소 요청에 실패했습니다.");

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.PAID);
        assertThat(paymentStatus(orderId)).isEqualTo(PaymentStatus.PAID);
        verify(orderSocketPublisher, never()).sendCancelled(any());
    }

    @Test
    void 조리_중인_주문은_취소도_환불도_하지_않는다() {
        Long orderId = saveOrder(OrderStatus.COOKING, PaymentStatus.PAID);

        assertThatThrownBy(() -> orderService.cancelOrder(USER_ID, orderId))
                .isInstanceOf(IllegalStateException.class);

        verify(restTemplate, never()).postForObject(anyString(), any(), eq(Map.class));
        assertThat(paymentStatus(orderId)).isEqualTo(PaymentStatus.PAID);
    }

    @Test
    void 다른_사용자의_주문은_취소하거나_환불할_수_없다() {
        Long orderId = saveOrder(OrderStatus.PAID, PaymentStatus.PAID);

        assertThatThrownBy(() -> orderService.cancelOrder(999L, orderId))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("본인의 주문만 취소할 수 있습니다.");

        verify(restTemplate, never()).postForObject(anyString(), any(), eq(Map.class));
        assertThat(paymentStatus(orderId)).isEqualTo(PaymentStatus.PAID);
    }

    // ── 사장님 취소 ──

    @Test
    void 사장님이_수락한_주문을_취소하면_환불한다() {
        Long orderId = saveOrder(OrderStatus.ACCEPTED, PaymentStatus.PAID);

        orderService.updateOrderStatus(OWNER_ID, orderId, OrderStatus.CANCELLED);

        verify(restTemplate, times(1)).postForObject(contains(CANCEL_URL), any(), eq(Map.class));
        assertThat(paymentStatus(orderId)).isEqualTo(PaymentStatus.REFUNDED);
        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED);
    }

    @Test
    void 사장님이_주문을_수락하면_환불하지_않는다() {
        Long orderId = saveOrder(OrderStatus.PAID, PaymentStatus.PAID);

        orderService.updateOrderStatus(OWNER_ID, orderId, OrderStatus.ACCEPTED);

        verify(restTemplate, never()).postForObject(anyString(), any(), eq(Map.class));
        assertThat(paymentStatus(orderId)).isEqualTo(PaymentStatus.PAID);
    }

    // ── 동시 요청 ──

    @RepeatedTest(5)
    void 사용자_취소와_사장님_수락이_동시에_와도_환불된_주문이_조리되지_않는다() throws InterruptedException {
        Long orderId = saveOrder(OrderStatus.PAID, PaymentStatus.PAID);

        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        Runnable cancel = () -> orderService.cancelOrder(USER_ID, orderId);
        Runnable accept = () -> orderService.updateOrderStatus(OWNER_ID, orderId, OrderStatus.ACCEPTED);
        for (Runnable task : new Runnable[]{cancel, accept}) {
            executor.submit(() -> {
                ready.countDown();
                try {
                    start.await();
                    task.run();
                } catch (Exception ignored) {
                    // 늦게 온 요청은 바뀐 상태 때문에 거절될 수 있다
                }
            });
        }
        ready.await();
        start.countDown();
        executor.shutdown();
        assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();

        // 둘 중 먼저 락을 잡은 쪽만 반영된다: (취소+환불) 또는 (수락+결제 유지)
        OrderStatus order = orderStatus(orderId);
        PaymentStatus payment = paymentStatus(orderId);
        if (order == OrderStatus.CANCELLED) {
            assertThat(payment).isEqualTo(PaymentStatus.REFUNDED);
        } else {
            assertThat(order).isEqualTo(OrderStatus.ACCEPTED);
            assertThat(payment).isEqualTo(PaymentStatus.PAID);
        }
    }

    private Long saveOrder(OrderStatus orderStatus, PaymentStatus paymentStatus) {
        Long orderId = saveOrderWithoutPayment(orderStatus);
        paymentRepository.save(Payment.builder()
                .order(orderRepository.findById(orderId).orElseThrow())
                .tid("test-tid")
                .status(paymentStatus)
                .amount(10000)
                .createdAt(LocalDateTime.now())
                .build());
        return orderId;
    }

    private Long saveOrderWithoutPayment(OrderStatus orderStatus) {
        Order order = new Order();
        order.setUserId(USER_ID);
        order.setStoreId(1L);
        order.setOwnerIdSnapshot(OWNER_ID);
        order.setStoreNameSnapshot("학생식당");
        order.setStatus(orderStatus);
        order.setTotalPrice(10000);
        return orderRepository.save(order).getId();
    }

    /** 잠금 조회(findTopBy…)는 트랜잭션 밖에서 쓸 수 없어 findAll로 확인한다. */
    private PaymentStatus paymentStatus(Long orderId) {
        return paymentRepository.findAll().stream()
                .filter(p -> p.getOrder().getId().equals(orderId))
                .findFirst().orElseThrow()
                .getStatus();
    }

    private OrderStatus orderStatus(Long orderId) {
        return orderRepository.findById(orderId).orElseThrow().getStatus();
    }
}
