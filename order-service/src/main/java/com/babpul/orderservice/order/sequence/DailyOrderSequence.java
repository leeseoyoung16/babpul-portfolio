package com.babpul.orderservice.order.sequence;

import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.LocalDate;

/**
 * 가게별·날짜별 마지막 주문 번호.
 * 주문 번호를 발급할 때 이 행에 쓰기 락을 걸고 1 증가시키므로, 같은 가게의 주문이 동시에 들어와도 번호가 겹치지 않는다.
 */
@Entity
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@Table(name = "daily_order_sequence",
        uniqueConstraints = @UniqueConstraint(name = "uk_daily_order_sequence_store_date",
                columnNames = {"store_id", "order_date"}))
public class DailyOrderSequence {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "store_id", nullable = false)
    private Long storeId;

    @Column(name = "order_date", nullable = false)
    private LocalDate orderDate;

    @Column(name = "last_seq", nullable = false)
    private int lastSeq;

    public DailyOrderSequence(Long storeId, LocalDate orderDate, int lastSeq) {
        this.storeId = storeId;
        this.orderDate = orderDate;
        this.lastSeq = lastSeq;
    }

    int increment() {
        return ++lastSeq;
    }
}
