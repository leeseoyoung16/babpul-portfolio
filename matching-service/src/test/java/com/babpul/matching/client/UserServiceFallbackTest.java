package com.babpul.matching.client;

import com.babpul.matching.client.dto.FcmRequestDto;
import com.babpul.matching.client.dto.UserInfoDto;
import com.sun.net.httpserver.HttpServer;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.timelimiter.TimeLimiterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.http.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cloud.circuitbreaker.resilience4j.Resilience4JAutoConfiguration;
import org.springframework.cloud.openfeign.EnableFeignClients;
import org.springframework.cloud.openfeign.FeignAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * user-service가 실패할 때 실제 Feign 클라이언트가 fallback으로 넘어가고,
 * 포인트 변경(쓰기) 실패는 성공처럼 삼키지 않고 예외로 알리는지 검증한다.
 *
 * 수정 전에는 updatePoints fallback이 로그만 남기고 정상 반환해, 잔액은 그대로인데
 * 포인트 내역과 매칭 성사는 저장되는 불일치가 생길 수 있었다.
 */
@SpringBootTest(
        classes = {UserServiceFallbackTest.TestConfig.class, UserServiceFallback.class},
        properties = "spring.cloud.openfeign.circuitbreaker.enabled=true")
class UserServiceFallbackTest {

    private static final AtomicInteger responseStatus = new AtomicInteger(500);
    private static final AtomicInteger pointRequests = new AtomicInteger();
    private static HttpServer server;

    @Autowired
    UserServiceClient userServiceClient;

    @DynamicPropertySource
    static void userServiceUrl(DynamicPropertyRegistry registry) throws IOException {
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/", exchange -> {
            if (exchange.getRequestURI().getPath().endsWith("/points")) {
                pointRequests.incrementAndGet();
            }
            byte[] body = "{\"id\":1,\"points\":500}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(responseStatus.get(), body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        registry.add("spring.cloud.openfeign.client.config.matchingUserServiceClient.url",
                () -> "http://localhost:" + server.getAddress().getPort());
    }

    @AfterAll
    static void stopServer() {
        server.stop(0);
    }

    @BeforeEach
    void reset() {
        responseStatus.set(500);
        pointRequests.set(0);
    }

    @Test
    void user_service가_정상이면_fallback_없이_포인트를_변경한다() {
        responseStatus.set(200);

        assertThatCode(() -> userServiceClient.updatePoints(1L, -100)).doesNotThrowAnyException();
        assertThat(pointRequests.get()).isEqualTo(1);
    }

    @Test
    void 포인트_변경이_실패하면_성공으로_삼키지_않고_예외를_던진다() {
        assertThatThrownBy(() -> userServiceClient.updatePoints(1L, -100))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("포인트 잔액 갱신에 실패했습니다");
        assertThat(pointRequests.get()).isEqualTo(1);
    }

    @Test
    void 사용자_조회가_실패하면_확인_불가_상태로_표시해_매칭을_막는다() {
        UserInfoDto user = userServiceClient.getUserById(1L);

        // MatchService.enqueue()는 available=false이면 매칭 신청을 거절한다
        assertThat(user.isAvailable()).isFalse();
        assertThat(user.getPoints()).isZero();
    }

    @Test
    void 알림_전송_실패는_부가_기능이라_예외_없이_넘어간다() {
        assertThatCode(() -> userServiceClient.sendFcm(new FcmRequestDto("token", "title", "body")))
                .doesNotThrowAnyException();
    }

    @Configuration
    @EnableFeignClients(clients = UserServiceClient.class)
    @ImportAutoConfiguration({
            FeignAutoConfiguration.class,
            Resilience4JAutoConfiguration.class,
            JacksonAutoConfiguration.class,
            HttpMessageConvertersAutoConfiguration.class})
    static class TestConfig {

        // 실제 앱에서는 resilience4j 스프링 부트 설정이 만들어 주는 기본 레지스트리
        @Bean
        CircuitBreakerRegistry circuitBreakerRegistry() {
            return CircuitBreakerRegistry.ofDefaults();
        }

        @Bean
        TimeLimiterRegistry timeLimiterRegistry() {
            return TimeLimiterRegistry.ofDefaults();
        }
    }
}
