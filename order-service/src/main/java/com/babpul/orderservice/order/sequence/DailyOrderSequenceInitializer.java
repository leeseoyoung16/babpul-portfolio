package com.babpul.orderservice.order.sequence;

import com.babpul.orderservice.order.OrderRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;

/**
 * 그날 그 가게의 첫 주문일 때 시퀀스 행을 만든다.
 *
 * 별도 트랜잭션(REQUIRES_NEW)으로 바로 커밋해야 다른 주문 트랜잭션이 이 행을 보고 락을 걸 수 있다.
 * 두 요청이 동시에 만들면 유니크 제약 때문에 하나는 실패하고, 호출하는 쪽에서 그 예외를 무시한다.
 */
@Component
@RequiredArgsConstructor
class DailyOrderSequenceInitializer {

    private final DailyOrderSequenceRepository sequenceRepository;
    private final OrderRepository orderRepository;

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void createIfAbsent(Long storeId, LocalDate orderDate) {
        if (sequenceRepository.existsByStoreIdAndOrderDate(storeId, orderDate)) {
            return;
        }
        // 배포 전에 이미 들어온 오늘 주문이 있으면 그 다음 번호부터 이어서 발급한다
        int lastSeq = orderRepository.findMaxDailySeq(storeId, orderDate);
        sequenceRepository.saveAndFlush(new DailyOrderSequence(storeId, orderDate, lastSeq));
    }
}
