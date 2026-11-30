# 밥플 · Babpul

**공강이 겹치는 학생을 연결하고, 학식 주문부터 결제까지 지원하는 캠퍼스 앱**

학생은 시간표를 올려 함께 밥 먹을 사람을 찾고 학식을 미리 주문합니다. 학식당 운영자는 “아메리카노 가격을 5,500원으로 바꿔줘”처럼 대화로 가게를 관리합니다.

**이서영** · PM / 백엔드 개발　｜　**3성전자팀** · 교내 캡스톤디자인 경진대회 최우수상

[앱 시연](#앱-시연) · [백엔드 아키텍처](#백엔드-아키텍처) · [설계와 개선 사례](#설계와-개선-사례)

## 앱 시연

[![밥플 앱 기능 시연 영상 재생](https://i.ytimg.com/vi/plEzpADk9tQ/hqdefault.jpg)](https://youtu.be/plEzpADk9tQ)

[▶ 앱 화면으로 기능 보기](https://youtu.be/plEzpADk9tQ)　·　[▶ 학생과 운영자의 이용 시나리오 보기](https://youtu.be/hIyk-QpC4Eo)

## 백엔드 아키텍처

가게 정보는 `store-service`가 관리합니다. 주문 서비스는 가게 정보를 조회하고, 운영자 AI는 자연어 요청을 해석한 뒤 같은 가게 서비스에 변경을 요청합니다. 아래 그림은 주요 서버 간 호출과 외부 연동을 보여줍니다.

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

| 기능 | 코드 위치 |
| --- | --- |
| 시간표 OCR, 공강 매칭, 채팅 | [matching-service](./matching-service) |
| 장바구니, 카카오페이 결제, 주문 상태 실시간 전달 | [order-service](./order-service) |
| 메뉴·공지·영업 일정 관리, 운영자 AI | [store-service](./store-service) · [store-ai-service](./store-ai-service) |
| 회원 인증, OAuth2 로그인, 푸시 알림 | [user-service](./user-service) |

**기술 구성**　Java 17 · Spring Boot · MySQL · Redis · OpenFeign · Eureka · Docker Compose

## 설계와 개선 사례

### 같은 주문의 결제 승인 요청이 동시에 도착하면?

두 요청이 동시에 결제 대기 상태를 읽으면 카카오페이 승인 API를 중복 호출할 수 있습니다. 결제 레코드에 **비관적 쓰기 락을 획득한 뒤** 주문과 결제 상태를 확인하도록 순서를 정했습니다. 뒤따른 요청은 먼저 처리된 승인 결과를 확인하고 종료합니다.

**검증 조건**　같은 주문에 두 건을 동시에 요청했을 때 한 건만 성공하고, 다른 한 건은 이미 승인된 결제로 거절됩니다. [승인 로직과 동시성 테스트](https://github.com/leeseoyoung16/babpul-portfolio/commit/922c6cdf1241900603a7e589ca9f5444160c9788)

### 운영자가 “가격만 바꿔줘”라고 하면?

MVP 시연에서 운영자가 메뉴 하나를 수정하려고 여러 화면을 이동하는 모습을 보고 자연어 관리 기능을 구현했습니다. 대회 이후에는 AI가 선택한 메뉴와 변경 값을 서버가 어떤 기준으로 받아들일지 점검했습니다.

| 지켜야 할 조건 | 서버에서 처리한 방식 |
| --- | --- |
| 가격만 바꾸면 이름과 조리 시간은 유지 | 현재 메뉴에 요청된 필드만 병합합니다. 빈 요청이나 잘못된 값은 저장 전에 거절합니다. [부분 수정 테스트](./store-ai-service/src/test/java/com/babpul/storeaiservice/aiagent/PartialUpdateMergerTest.java) |
| 현재 가게의 메뉴·공지에만 접근 | 로그인 정보로 결정한 가게와 대상의 소속을 대조합니다. 변경 요청에는 운영자 ID도 전달합니다. [가게 소속 검증과 테스트](https://github.com/leeseoyoung16/babpul-portfolio/commit/53db8960ace5942c8796cc2ec402bb6f2647f37d) |

### 매칭 알림 뒤의 “수락”은 어느 제안을 가리킬까?

매칭은 대화 도중에도 성사됩니다. 앱에 알림만 보내면 학생은 제안을 보지만 AI의 대화 이력에는 제안 ID가 남지 않습니다.

매칭이 성사되면 **FCM은 푸시 알림을 보내고, SSE는 앱 화면을 갱신하며, 대화 이력에는 제안 ID를 담은 안내를 기록**합니다. 이미 AI가 도구 호출을 처리하는 중이면 안내를 잠시 보관했다가 처리 직후 추가합니다. 다음 발화가 “수락” 한마디여도 어느 제안에 대한 응답인지 연결할 수 있습니다. [대화 이력 처리 코드](./matching-service/src/main/java/com/babpul/matching/lunchmatch/agent/AgentHistoryService.java)

<details>
<summary><strong>개발 환경 설정 · FCM 푸시 알림</strong></summary>

Firebase 서비스 계정 키(JSON)는 저장소에 포함하지 않습니다. `user-service` 실행 시
`FIREBASE_CREDENTIALS_PATH` 환경변수로 키 파일의 실제 경로를 주입하세요.

```env
FIREBASE_CREDENTIALS_PATH=/path/to/firebaseKey.json
```

이 값을 비워두면 애플리케이션은 정상 기동하되 FCM 푸시 알림 기능만 비활성화됩니다.

</details>
