package com.babpul.orderservice.order.sequence;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;

/**
 * 가게별로 매일 1부터 시작하는 주문 번호를 발급한다.
 *
 * 기존 방식(MAX(daily_seq) + 1)은 두 주문이 동시에 MAX를 읽으면 같은 번호를 받았다.
 * 이제는 가게·날짜별 시퀀스 행에 쓰기 락을 건 뒤 증가시키므로, 뒤따른 주문은 앞선 주문 트랜잭션이
 * 끝날 때까지 기다렸다가 다음 번호를 받는다. 락은 주문 트랜잭션이 커밋될 때 풀린다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DailyOrderNumberGenerator {

    private final DailyOrderSequenceRepository sequenceRepository;
    private final DailyOrderSequenceInitializer initializer;

    /** 주문 트랜잭션 안에서 호출해야 한다. 락이 주문 저장까지 유지되어야 하기 때문이다. */
    @Transactional(propagation = Propagation.MANDATORY)
    public int next(Long storeId, LocalDate orderDate) {
        // 락 없는 조회로 먼저 확인한다. 없는 행에 바로 FOR UPDATE를 걸면 MySQL은 갭 락을 잡아
        // 새 트랜잭션의 INSERT를 막고, 두 트랜잭션이 서로를 기다리게 된다.
        if (!sequenceRepository.existsByStoreIdAndOrderDate(storeId, orderDate)) {
            try {
                initializer.createIfAbsent(storeId, orderDate);
            } catch (DataAccessException e) {
                // 다른 요청이 같은 행을 먼저 만들었다. 그 행을 그대로 쓴다.
                log.debug("주문 시퀀스 행이 이미 생성됨 storeId={}, date={}", storeId, orderDate);
            }
        }

        DailyOrderSequence sequence = sequenceRepository.findForUpdate(storeId, orderDate)
                .orElseThrow(() -> new IllegalStateException("주문 번호를 발급하지 못했습니다. 잠시 후 다시 시도해주세요."));
        return sequence.increment();
    }

    public static String format(Long storeId, int seq) {
        char storeChar = (char) ('A' + (storeId - 1) % 26);
        return storeChar + "-" + seq;
    }
}
