package com.babpul.orderservice.payment;

import com.babpul.orderservice.KakaoPayProperties;
import com.babpul.orderservice.order.Order;
import com.babpul.orderservice.order.OrderRepository;
import com.babpul.orderservice.order.OrderSocketPublisher;
import com.babpul.orderservice.order.OrderStatus;
import org.junit.jupiter.api.AfterEach;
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
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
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
 * 결제 승인·환불에서 외부 API가 실패하거나 요청이 겹칠 때 결제와 주문 상태가 어긋나지 않는지 검증한다.
 * (동시 승인은 PaymentServiceConcurrencyTest에서 검증)
 */
@DataJpaTest
@Import(PaymentService.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class PaymentServiceFailureTest {

    private static final String APPROVE_URL = "/payment/approve";
    private static final String CANCEL_URL = "/payment/cancel";

    @Autowired
    private OrderRepository orderRepository;

    @Autowired
    private PaymentRepository paymentRepository;

    @Autowired
    private PaymentService paymentService;

    @MockitoBean
    private RestTemplate restTemplate;

    @MockitoBean
    private OrderSocketPublisher orderSocketPublisher;

    @MockitoBean
    private KakaoPayProperties kakaoPayProperties;

    @AfterEach
    void tearDown() {
        paymentRepository.deleteAll();
        orderRepository.deleteAll();
    }

    // ── 승인 ──

    @Test
    void 카카오_승인_API가_실패하면_결제와_주문이_대기_상태로_남아_다시_승인할_수_있다() {
        Long orderId = saveOrderWithPayment(OrderStatus.PENDING, PaymentStatus.PENDING);
        when(restTemplate.postForObject(contains(APPROVE_URL), any(), eq(KakaoApproveResponse.class)))
                .thenThrow(new ResourceAccessException("timeout"))
                .thenReturn(approveResponse());

        assertThatThrownBy(() -> paymentService.approve(orderId, "pg_token"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("결제 승인 요청에 실패했습니다.");

        assertThat(paymentStatus(orderId)).isEqualTo(PaymentStatus.PENDING);
        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.PENDING);
        verify(orderSocketPublisher, never()).sendNewOrder(any());

        // 실패 후 재시도는 정상 승인된다
        paymentService.approve(orderId, "pg_token");
        assertThat(paymentStatus(orderId)).isEqualTo(PaymentStatus.PAID);
        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.PAID);
    }

    @Test
    void 카카오_승인_응답에_tid가_없으면_승인_처리하지_않는다() {
        Long orderId = saveOrderWithPayment(OrderStatus.PENDING, PaymentStatus.PENDING);
        when(restTemplate.postForObject(contains(APPROVE_URL), any(), eq(KakaoApproveResponse.class)))
                .thenReturn(new KakaoApproveResponse());

        assertThatThrownBy(() -> paymentService.approve(orderId, "pg_token"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("결제 승인 응답이 올바르지 않습니다.");

        assertThat(paymentStatus(orderId)).isEqualTo(PaymentStatus.PENDING);
        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.PENDING);
    }

    @Test
    void 이미_환불된_결제는_다시_승인하지_않고_카카오_API도_호출하지_않는다() {
        Long orderId = saveOrderWithPayment(OrderStatus.CANCELLED, PaymentStatus.REFUNDED);

        assertThatThrownBy(() -> paymentService.approve(orderId, "pg_token"))
                .isInstanceOf(IllegalStateException.class);

        verify(restTemplate, never()).postForObject(anyString(), any(), eq(KakaoApproveResponse.class));
        assertThat(paymentStatus(orderId)).isEqualTo(PaymentStatus.REFUNDED);
        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED);
    }

    // ── 환불 ──

    @Test
    void 카카오_취소_API가_실패하면_결제_완료_상태를_유지한다() {
        Long orderId = saveOrderWithPayment(OrderStatus.PAID, PaymentStatus.PAID);
        when(restTemplate.postForObject(contains(CANCEL_URL), any(), eq(Map.class)))
                .thenThrow(new ResourceAccessException("timeout"));

        assertThatThrownBy(() -> paymentService.refund(orderId))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("결제 취소 요청에 실패했습니다.");

        // 돈은 돌려주지 못했으므로 환불 완료로 바꾸면 안 된다
        assertThat(paymentStatus(orderId)).isEqualTo(PaymentStatus.PAID);
        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.PAID);
    }

    @Test
    void 이미_환불된_결제에_다시_취소를_요청해도_카카오_취소_API를_다시_호출하지_않는다() {
        Long orderId = saveOrderWithPayment(OrderStatus.CANCELLED, PaymentStatus.REFUNDED);

        paymentService.refund(orderId);

        verify(restTemplate, never()).postForObject(anyString(), any(), eq(Map.class));
        assertThat(paymentStatus(orderId)).isEqualTo(PaymentStatus.REFUNDED);
    }

    @Test
    void 같은_결제에_환불_요청이_동시에_와도_카카오_취소_API는_한_번만_호출된다() throws InterruptedException {
        Long orderId = saveOrderWithPayment(OrderStatus.PAID, PaymentStatus.PAID);
        when(restTemplate.postForObject(contains(CANCEL_URL), any(), eq(Map.class))).thenReturn(Map.of());

        int threadCount = 2;
        ExecutorService executor = Executors.newFixedThreadPool(threadCount);
        CountDownLatch ready = new CountDownLatch(threadCount);
        CountDownLatch start = new CountDownLatch(1);
        List<Throwable> failures = new CopyOnWriteArrayList<>();
        for (int i = 0; i < threadCount; i++) {
            executor.submit(() -> {
                ready.countDown();
                try {
                    start.await();
                    paymentService.refund(orderId);
                } catch (Throwable e) {
                    failures.add(e);
                }
            });
        }
        ready.await();
        start.countDown();
        executor.shutdown();
        assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();

        // 뒤따른 요청은 락을 기다린 뒤 이미 환불된 상태를 읽으므로 외부 취소를 다시 호출하지 않는다
        assertThat(failures).isEmpty();
        verify(restTemplate, times(1)).postForObject(contains(CANCEL_URL), any(), eq(Map.class));
        assertThat(paymentStatus(orderId)).isEqualTo(PaymentStatus.REFUNDED);
        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED);
    }

    // ── 결제 취소 콜백 (로그인 없이 호출되는 /payment/cancel) ──

    @Test
    void 결제_화면에서_취소하면_대기_중인_결제와_주문을_취소한다() {
        Long orderId = saveOrderWithPayment(OrderStatus.PENDING, PaymentStatus.PENDING);

        paymentService.handleCancelCallback(orderId);

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED);
        verify(restTemplate, never()).postForObject(anyString(), any(), eq(Map.class));
    }

    @Test
    void 취소_콜백으로는_결제_완료된_주문을_환불할_수_없다() {
        // 수정 전: 주문 ID만 알면 누구나 GET /payment/cancel 로 결제 완료된 남의 주문을 환불시킬 수 있었다
        Long orderId = saveOrderWithPayment(OrderStatus.PAID, PaymentStatus.PAID);

        paymentService.handleCancelCallback(orderId);

        verify(restTemplate, never()).postForObject(anyString(), any(), eq(Map.class));
        assertThat(paymentStatus(orderId)).isEqualTo(PaymentStatus.PAID);
        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.PAID);
    }

    @Test
    void 조리_중인_주문도_취소_콜백으로_바뀌지_않는다() {
        Long orderId = saveOrderWithPayment(OrderStatus.COOKING, PaymentStatus.PAID);

        paymentService.handleCancelCallback(orderId);

        verify(restTemplate, never()).postForObject(anyString(), any(), eq(Map.class));
        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.COOKING);
    }

    @Test
    void 결제_대기_중인_주문은_환불_API를_호출하지_않는다() {
        Long orderId = saveOrderWithPayment(OrderStatus.PENDING, PaymentStatus.PENDING);

        paymentService.refund(orderId);

        verify(restTemplate, never()).postForObject(anyString(), any(), eq(Map.class));
        assertThat(paymentStatus(orderId)).isEqualTo(PaymentStatus.PENDING);
    }

    // ── 결제 실패 콜백 ──

    @Test
    void 승인_전_결제에_실패_콜백이_오면_결제는_실패_주문은_대기로_남는다() {
        Long orderId = saveOrderWithPayment(OrderStatus.PENDING, PaymentStatus.PENDING);

        paymentService.handleFailCallback(orderId);

        assertThat(paymentStatus(orderId)).isEqualTo(PaymentStatus.FAILED);
        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.PENDING);
    }

    @Test
    void 이미_결제_완료된_주문에_실패_콜백이_와도_결제_완료_상태를_유지한다() {
        // 수정 전: 결제는 FAILED, 주문은 PENDING으로 돌아가 돈은 빠져나갔는데 다시 결제할 수 있었다
        Long orderId = saveOrderWithPayment(OrderStatus.PAID, PaymentStatus.PAID);

        paymentService.handleFailCallback(orderId);

        assertThat(paymentStatus(orderId)).isEqualTo(PaymentStatus.PAID);
        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.PAID);
        assertThatThrownBy(() -> paymentService.ready(orderId, 0))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("이미 결제가 완료된 주문입니다.");
    }

    @Test
    void 이미_환불된_주문에_실패_콜백이_와도_환불_상태를_유지한다() {
        Long orderId = saveOrderWithPayment(OrderStatus.CANCELLED, PaymentStatus.REFUNDED);

        paymentService.handleFailCallback(orderId);

        assertThat(paymentStatus(orderId)).isEqualTo(PaymentStatus.REFUNDED);
        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED);
    }

    // ── 결제 준비 ──

    @Test
    void 이미_결제된_주문은_결제_준비를_다시_요청할_수_없다() {
        Long orderId = saveOrderWithPayment(OrderStatus.PAID, PaymentStatus.PAID);

        assertThatThrownBy(() -> paymentService.ready(orderId, 0))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("이미 결제가 완료된 주문입니다.");
        verify(restTemplate, never()).postForObject(anyString(), any(), eq(KakaoReadyResponse.class));
    }

    private Long saveOrderWithPayment(OrderStatus orderStatus, PaymentStatus paymentStatus) {
        Order order = new Order();
        order.setUserId(1L);
        order.setStoreId(1L);
        order.setStatus(orderStatus);
        order.setTotalPrice(10000);
        order = orderRepository.save(order);

        paymentRepository.save(Payment.builder()
                .order(order)
                .tid("test-tid")
                .status(paymentStatus)
                .amount(10000)
                .createdAt(LocalDateTime.now())
                .build());
        return order.getId();
    }

    private static KakaoApproveResponse approveResponse() {
        KakaoApproveResponse response = new KakaoApproveResponse();
        response.setTid("test-tid");
        return response;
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
