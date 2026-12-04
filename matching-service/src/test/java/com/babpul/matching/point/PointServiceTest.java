package com.babpul.matching.point;

import com.babpul.matching.client.UserServiceClient;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/** user-service 잔액 변경이 실패하면 matching-service의 포인트 내역도 남기지 않는지 검증한다. */
class PointServiceTest {

    private final PointHistoryRepository historyRepository = mock(PointHistoryRepository.class);
    private final UserServiceClient userServiceClient = mock(UserServiceClient.class);
    private final PointService pointService = new PointService(historyRepository, userServiceClient);

    @Test
    void 잔액_차감이_성공하면_차감_내역을_저장한다() {
        pointService.deductPoints(1L, 100, "매칭 성사");

        verify(userServiceClient).updatePoints(1L, -100);
        ArgumentCaptor<PointHistory> saved = ArgumentCaptor.forClass(PointHistory.class);
        verify(historyRepository).save(saved.capture());
        assertThat(saved.getValue().getType()).isEqualTo(PointType.DEDUCT);
        assertThat(saved.getValue().getAmount()).isEqualTo(100);
    }

    @Test
    void 잔액_차감이_실패하면_예외를_전달하고_내역을_저장하지_않는다() {
        doThrow(new IllegalStateException("포인트 잔액 갱신에 실패했습니다."))
                .when(userServiceClient).updatePoints(1L, -100);

        assertThatThrownBy(() -> pointService.deductPoints(1L, 100, "매칭 성사"))
                .isInstanceOf(IllegalStateException.class);
        verify(historyRepository, never()).save(any());
    }

    @Test
    void 잔액_적립이_실패하면_예외를_전달하고_내역을_저장하지_않는다() {
        doThrow(new IllegalStateException("포인트 잔액 갱신에 실패했습니다."))
                .when(userServiceClient).updatePoints(1L, 50);

        assertThatThrownBy(() -> pointService.earnPoints(1L, 50, "픽업 완료 포인트"))
                .isInstanceOf(IllegalStateException.class);
        verify(historyRepository, never()).save(any());
    }
}
