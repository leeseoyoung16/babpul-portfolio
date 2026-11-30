# 밥플 (Babpul)

밥플은 대학생이 시간표에서 겹치는 공강을 찾아 함께 식사할 상대를 만나고, 학식을 미리 주문·결제할 수 있는 서비스입니다. 학식당 운영자는 “아메리카노 가격을 5,500원으로 바꿔줘”처럼 자연어로 메뉴와 영업 정보를 관리할 수 있습니다.

**이서영 · PM / 백엔드 개발**  
3성전자팀 · 교내 캡스톤디자인 경진대회 최우수상

[앱 기능 시연](https://youtu.be/plEzpADk9tQ) · [학생과 학식당 운영자의 이용 시나리오](https://youtu.be/hIyk-QpC4Eo)

## 주요 기능과 서비스 구성

| 서비스 | 담당 기능 |
| --- | --- |
| [matching-service](./matching-service) | 시간표 이미지에서 수업 시간 추출(OCR), 공강 기반 식사 매칭, 매칭 제안 수락 및 채팅 |
| [order-service](./order-service) | 장바구니, 학식 주문, 카카오페이 결제 및 취소, 주문 상태 실시간 전달 |
| [store-service](./store-service) | 가게 메뉴, 공지, 영업 일정 및 영업 상태 관리 |
| [store-ai-service](./store-ai-service) | 운영자의 자연어 요청을 Gemini Function Calling으로 해석하고 가게 관리 API 호출 |
| [user-service](./user-service) | 회원 인증, OAuth2 로그인, JWT 발급, FCM 푸시 알림 |

백엔드는 Java 17과 Spring Boot로 구현했습니다. 주문·가게 정보는 MySQL에 저장하고, 만료 시간이 있는 매칭 대기열과 제안은 Redis에서 관리합니다. 서비스 간 호출에는 Eureka와 OpenFeign을 사용합니다.

## 백엔드 설계와 개선 사례

### 1. 동일 주문에 대한 결제 승인 요청 처리

한 주문의 승인 요청 두 건이 거의 동시에 도착하면 두 요청 모두 결제 대기 상태를 읽을 수 있습니다. 결제 레코드를 조회할 때 비관적 쓰기 락을 획득하고, **락을 얻은 뒤 주문과 결제가 모두 대기 상태인지 확인**하도록 승인 흐름을 수정했습니다. 먼저 도착한 요청이 승인을 완료하면 뒤따른 요청은 카카오페이 승인 API를 다시 호출하기 전에 종료됩니다.

동시성 테스트에는 같은 주문에 승인 요청 두 건을 보내 한 건만 성공하고 나머지 한 건은 이미 승인된 결제로 거절되는 조건을 담았습니다. [결제 승인 로직과 동시성 테스트](https://github.com/leeseoyoung16/babpul-portfolio/commit/922c6cdf1241900603a7e589ca9f5444160c9788)

### 2. AI로 메뉴를 수정할 때 기존 값과 가게 권한 보호

MVP 시연에서 운영자가 메뉴나 영업시간 하나를 바꾸려고 여러 화면을 오가는 불편을 발견했습니다. 운영자의 요청을 Gemini가 도구 호출로 변환하면 `store-ai-service`가 해당 작업을 실행하도록 구현했습니다. 대회 이후에는 모델이 전달한 인자가 실제 가게 데이터에 미치는 영향을 점검하고 다음 두 동작을 보완했습니다.

| 운영자의 요청 | 서버 처리와 회귀 테스트 |
| --- | --- |
| 메뉴 가격만 변경 | 현재 메뉴를 조회한 뒤 전달받은 변경 필드를 병합합니다. 가격만 바꿨을 때 이름과 조리 시간이 유지되는지, 잘못된 값이면 저장 호출을 건너뛰는지 검사합니다. [부분 수정 테스트](./store-ai-service/src/test/java/com/babpul/storeaiservice/aiagent/PartialUpdateMergerTest.java) |
| 내 가게의 메뉴·공지 관리 | 로그인 정보로 정한 가게와 대상 데이터의 소속을 대조하고, 변경 요청 시 운영자 ID를 가게 서비스에 전달합니다. 다른 가게 메뉴와 소속을 확인할 수 없는 메뉴는 거절합니다. [가게 범위 검증 구현과 테스트](https://github.com/leeseoyoung16/babpul-portfolio/commit/53db8960ace5942c8796cc2ec402bb6f2647f37d) |

### 3. 매칭 알림 뒤에 오는 “수락”을 대화와 연결

매칭은 백그라운드에서 성사됩니다. 앱에 알림만 보내면 사용자가 채팅에서 “수락”이라고 답해도 AI의 대화 이력에는 어떤 제안을 받았는지 남지 않습니다.

매칭 성사 시 FCM으로 알림을 보내고 SSE로 화면을 갱신하면서, **제안 ID가 담긴 안내를 모델 발화로 대화 이력에 추가**했습니다. 덕분에 알림 문구를 생성하기 위한 별도 모델 호출 없이 다음 요청에서 제안을 식별할 수 있습니다. 도구 호출을 처리하는 중에 도착한 안내는 임시 보관했다가 처리가 끝난 후 추가해, 도구 호출과 결과 사이에 다른 메시지가 끼어들지 않도록 했습니다. [대화 이력 처리 코드](./matching-service/src/main/java/com/babpul/matching/lunchmatch/agent/AgentHistoryService.java)

## Firebase(FCM) 키 설정

Firebase 서비스 계정 키(JSON)는 저장소에 포함하지 않습니다. `user-service` 실행 시
`FIREBASE_CREDENTIALS_PATH` 환경변수로 키 파일의 실제 경로를 주입하세요.

```env
FIREBASE_CREDENTIALS_PATH=/path/to/firebaseKey.json
```

이 값을 비워두면 애플리케이션은 정상 기동하되 FCM 푸시 알림 기능만 비활성화됩니다.
