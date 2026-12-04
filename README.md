<p align="center">
  <img src="./assets/babpul-banner.webp" alt="밥플 · Babpul - 간편한 학식 주문 플랫폼" width="400">
</p>

<p align="center">
  <a href="https://leeseoyoung16.github.io/">🙋 개발자 포트폴리오</a>　·　<a href="https://leeseoyoung16.github.io/#/projects/babpul">밥플 프로젝트 소개</a>
</p>

**공강이 겹치는 학생을 연결하고, 학식 주문부터 결제까지 지원하는 캠퍼스 앱**

- **학생**: 시간표를 올려 공강이 겹치는 밥 친구를 찾고, 학식을 미리 주문·결제
- **운영자**: “돈가스 가격 5,500원으로 바꿔줘”처럼 대화로 메뉴·공지 관리

| 역할 | 팀 | 기간 | 성과 |
| --- | --- | --- | --- |
| PM · 백엔드 개발 | 3성전자팀 | 2025.09 ~ 2026.09 | 교내 캡스톤디자인 경진대회 **최우수상** · 실서비스 배포 |

> **담당**: PM · 백엔드 리드 (원본 저장소 211커밋 중 141개, 약 67%)<br>
> 모놀리식 → MSA 전환과 배포, 운영자 AI 에이전트, Redis·SSE 기반 공강 매칭, 카카오페이 결제와 주문, 소셜 로그인
>
> 원본 팀 저장소는 비공개이며, 요청 시 열람 권한을 드릴 수 있습니다.

[시연](#-시연) · [주요 기능](#-주요-기능) · [아키텍처](#-아키텍처) · [기술 스택](#-기술-스택) · [설계와 개선 사례](#-설계와-개선-사례)

<br>

## 🎬 시연

[![밥플 앱 기능 시연 영상 재생](https://i.ytimg.com/vi/plEzpADk9tQ/hqdefault.jpg)](https://youtu.be/plEzpADk9tQ)

[▶ 앱 화면으로 기능 보기](https://youtu.be/plEzpADk9tQ)　·　[▶ 학생과 운영자의 이용 시나리오 보기](https://youtu.be/hIyk-QpC4Eo)

<br>

## ✨ 주요 기능

| 사용자 | 기능 | 담당 서비스 |
| --- | --- | --- |
| 학생 | 시간표 사진을 올리면 OCR로 공강 시간을 추출 | [matching-service](./matching-service) |
| 학생 | 공강이 겹치는 학생과 매칭, AI와 대화하며 매칭 요청·수락 | [matching-service](./matching-service) |
| 학생 | 매칭된 상대와 실시간 채팅 | [matching-service](./matching-service) |
| 학생 | 장바구니 · 카카오페이 결제 · 주문 상태 실시간 확인 | [order-service](./order-service) |
| 운영자 | 메뉴 · 공지 · 영업 일정 관리, 주문 접수와 상태 변경 | [store-service](./store-service) · [order-service](./order-service) |
| 운영자 | “가격만 바꿔줘”처럼 자연어로 가게 관리 | [store-ai-service](./store-ai-service) |
| 공통 | 카카오 · 구글 · 네이버 소셜 로그인, 매칭·주문 푸시 알림 | [user-service](./user-service) |

<br>

## 🏗 아키텍처

서비스 6개(회원 · 가게 · 주문 · 운영자 AI · 매칭 + Eureka)를 Docker Compose로 묶어 AWS EC2에 배포했습니다. 서비스끼리는 OpenFeign으로 호출하고, 내부 API는 서비스 간 키로 인증합니다.

```mermaid
flowchart TD
    Order["order-service · 주문"] -->|가게 정보 조회| Store["store-service · 가게 관리"]
    Order -->|결제 승인·취소| Pay["카카오페이"]
    StoreAI["store-ai-service · 운영자 AI"] -->|메뉴·공지 변경| Store
    StoreAI -->|도구 호출 해석| Gemini["Gemini API"]
    Match["matching-service · 공강 매칭"] -->|대화형 매칭| Gemini
    Match -->|대기열·제안 만료| Redis["Redis"]
    Match -->|회원·포인트 조회| User["user-service · 회원"]
    User -->|매칭 알림| FCM["Firebase Cloud Messaging"]
```

<br>

## 🛠 기술 스택

| 분류 | 기술 | 쓰인 곳 |
| --- | --- | --- |
| Backend | Java 17 · Spring Boot 3.4 · Spring Security · Spring Data JPA | 전 서비스 |
| MSA | Spring Cloud Eureka · OpenFeign · Resilience4j | 서비스 등록, 서비스 간 호출, 서킷브레이커와 fallback |
| 실시간 | WebSocket(STOMP) · SSE | 주문 상태 · 채팅 / 매칭 상태 갱신 |
| Data | MySQL 8.0 · Redis 7 | 서비스 데이터 / 매칭 대기열과 제안 만료 |
| 외부 연동 | 카카오페이 · OAuth2(카카오·구글·네이버) · FCM · Gemini API · Tesseract OCR | 결제, 로그인, 푸시, AI 에이전트, 시간표 인식 |
| Infra | Docker Compose · AWS EC2 | 배포 |

<br>

## 💡 설계와 개선 사례

### 1. 같은 주문의 결제 승인 요청이 동시에 도착하면?

**문제**　두 요청이 동시에 결제 대기 상태를 읽으면 카카오페이 승인 API를 중복 호출할 수 있습니다.

**해결**　결제 레코드에 **비관적 쓰기 락을 획득한 뒤** 주문과 결제 상태를 확인하도록 순서를 정했습니다. 뒤따른 요청은 먼저 처리된 승인 결과를 확인하고 종료합니다.

**검증**　같은 주문에 두 건을 동시에 요청했을 때 한 건만 성공하고, 다른 한 건은 이미 승인된 결제로 거절됩니다. → [승인 로직과 동시성 테스트](https://github.com/leeseoyoung16/babpul-portfolio/commit/922c6cdf1241900603a7e589ca9f5444160c9788)

### 2. 운영자가 “가격만 바꿔줘”라고 하면?

**배경**　MVP 시연에서 운영자가 메뉴 하나를 수정하려고 여러 화면을 이동하는 모습을 보고 자연어 관리 기능을 구현했습니다. 대회 이후에는 AI가 선택한 메뉴와 변경 값을 서버가 어떤 기준으로 받아들일지 점검했습니다.

| 지켜야 할 조건 | 서버에서 처리한 방식 |
| --- | --- |
| 가격만 바꾸면 이름과 조리 시간은 유지 | 현재 메뉴에 요청된 필드만 병합합니다. 빈 요청이나 잘못된 값은 저장 전에 거절합니다. → [부분 수정 테스트](./store-ai-service/src/test/java/com/babpul/storeaiservice/aiagent/PartialUpdateMergerTest.java) |
| 현재 가게의 메뉴·공지에만 접근 | 로그인 정보로 결정한 가게와 대상의 소속을 대조합니다. 변경 요청에는 운영자 ID도 전달합니다. → [가게 소속 검증과 테스트](https://github.com/leeseoyoung16/babpul-portfolio/commit/53db8960ace5942c8796cc2ec402bb6f2647f37d) |

### 3. 매칭 알림 뒤의 “수락”은 어느 제안을 가리킬까?

**문제**　매칭은 대화 도중에도 성사됩니다. 앱에 알림만 보내면 학생은 제안을 보지만, AI의 대화 이력에는 제안 ID가 남지 않습니다.

**해결**　매칭이 성사되면 **FCM은 푸시 알림을 보내고, SSE는 앱 화면을 갱신하며, 대화 이력에는 제안 ID를 담은 안내를 기록**합니다. 이미 AI가 도구 호출을 처리하는 중이면 안내를 잠시 보관했다가 처리 직후 추가합니다.

**결과**　다음 발화가 “수락” 한마디여도 어느 제안에 대한 응답인지 연결할 수 있습니다. → [대화 이력 처리 코드](./matching-service/src/main/java/com/babpul/matching/lunchmatch/agent/AgentHistoryService.java)

### 4. 점심시간에 같은 가게로 주문이 몰리면 주문 번호가 겹칠까?

**문제**　주문 번호(A-12)는 가게별로 매일 1번부터 매깁니다. 기존에는 `MAX(번호) + 1`로 정해서, 두 주문이 저장 전에 같은 MAX를 읽으면 둘 다 같은 번호를 받았습니다. 테스트로 재현하자 두 주문이 모두 A-1을 받았습니다.

**해결**　가게·날짜별로 마지막 번호를 저장하는 행을 두고, **이 행에 쓰기 락을 건 뒤 1씩 올리도록** 바꿨습니다. 주문 저장과 같은 트랜잭션에서 처리되고, 다른 가게 주문끼리는 서로 기다리지 않습니다.

| 고려한 점 | 처리 방식 |
| --- | --- |
| 그날 첫 주문은 번호 행이 아직 없음 | 없는 행에 바로 락을 걸면 MySQL 갭 락 때문에 서로 기다릴 수 있어, 락 없이 먼저 확인하고 행은 별도 트랜잭션으로 만듭니다. |
| 영업 중 배포 | 이미 들어온 오늘 주문의 최대 번호부터 이어서 발급합니다. |
| 혹시 모를 중복 저장 | (가게, 날짜, 번호) 유니크 제약을 추가했습니다. |

**검증**　그날 첫 주문 10건을 동시에 보내면 1~10번, 주문이 있는 날 20건을 동시에 보내면 2~21번이 겹치지 않고 발급됩니다. → [주문 번호 동시성 테스트](./order-service/src/test/java/com/babpul/orderservice/order/sequence/DailyOrderNumberConcurrencyTest.java)

### 5. 결제 콜백 주소만 알면 남의 주문을 환불시킬 수 있다면?

**문제**　카카오페이가 다시 호출하는 콜백 주소(`/payment/cancel`, `/payment/fail`)는 로그인 없이 열려 있습니다. 그런데 결제 화면 취소용 콜백이 실제 환불까지 처리해서, 주문 ID만 알면 **결제 완료된 남의 주문을 환불**시킬 수 있었습니다. 실패 콜백은 결제 완료 주문을 미결제로 되돌려 다시 결제할 수 있게 만들었습니다.

**해결**　콜백 처리와 환불을 분리했습니다. 콜백은 **아직 승인되지 않은 결제만** 정리하고, 실제 환불은 서버 내부의 `refund()`에서만 처리합니다.

**검증**　결제 완료 주문에 취소·실패 콜백이 와도 결제 상태가 바뀌지 않고 카카오페이 취소 API도 호출되지 않습니다. 외부 API 실패, 중복·동시 환불 요청에서도 상태가 어긋나지 않는지 확인했습니다. → [결제 실패·콜백 테스트](./order-service/src/test/java/com/babpul/orderservice/payment/PaymentServiceFailureTest.java)

### 6. 결제한 주문을 취소하면 돈도 돌려받을까?

**문제**　사용자나 운영자가 결제 완료 주문을 취소해도 주문 상태만 바뀌고 환불은 되지 않았습니다.

**해결**　취소할 때 환불을 함께 처리하고, **환불이 실패하면 취소도 롤백**해 주문을 결제 완료 상태로 남깁니다. 사용자 취소와 운영자 수락이 동시에 오면 “환불됐는데 조리 중”인 주문이 생길 수 있어, 주문 행에 쓰기 락을 걸어 먼저 처리된 요청만 반영합니다.

**검증**　수정 전 코드에서 실패하던 테스트 6건이 통과합니다. 취소와 수락을 동시에 보내도 항상 “취소+환불” 또는 “수락+결제 유지” 중 하나로 끝납니다. → [주문 취소·환불 테스트](./order-service/src/test/java/com/babpul/orderservice/order/OrderCancelRefundTest.java)

<br>

## ⚙️ 개발 환경 설정

Firebase 서비스 계정 키(JSON)는 저장소에 포함하지 않습니다. `user-service` 실행 시
`FIREBASE_CREDENTIALS_PATH` 환경변수로 키 파일의 실제 경로를 주입하세요.

```env
FIREBASE_CREDENTIALS_PATH=/path/to/firebaseKey.json
```

이 값을 비워두면 애플리케이션은 정상 기동하되 FCM 푸시 알림 기능만 비활성화됩니다.
