# backend

Java 21, Spring Boot 4.2, PostgreSQL

```bash
# infra 레포에서 docker compose up -d 를 먼저 한다
./gradlew bootRun     # http://localhost:8080
./gradlew build       # 테스트까지. PostgreSQL이 켜져 있어야 한다
```

| 패키지 | 담당 | 내용 |
| --- | --- | --- |
| `kis` | 민희 | 한국투자증권 API 호출만. 토큰, 실시간 접속키, 호출 제한. 한투 응답 이름은 이 폴더 밖으로 내보내지 않는다 |
| `market` | 민희 | 현재가, 봉, 호가, 수급. 종목 검색·관심 종목은 동연, 재무·기업 개요는 민서 |
| `order` | 민희 | 주문 검사, 제출, 취소, 예약. 주문 내역은 동연. AI 서버와 alert를 직접 부르지 않는다 |
| `alert` | 민희 | 체결·가격 알림, 알림함. 텔레그램·웹 푸시 발송은 동연 |
| `auth` | 동연 | 가입, 로그인, 앱키 저장 |
| `account` | 동연 | 잔고, 총자산 |
| `analysis` | 동연 | 내 분석, 구매 이유 점검 |
| `activity` | 동연 | 행동 로그 |
| `screener` | 동연 | 조건검색 |
| `briefing` | 민서 | 시장 지표, 순위, 이슈 카드 |
| `agent` | 민서 | 대화창 요청을 AI 서버로 넘기기 |
| `workspace` | 명준 | 내 탭 저장 |
| `common` | 공통 | 상태 확인, 공통 설정 |

지금은 폴더만 있다. 필요한 라이브러리와 안쪽 구조는 담당자가 넣는다.

## 규칙

- 한투 응답 이름(`stck_prpr` 등)은 `kis` 밖으로 내보내지 않는다. `currentPrice`처럼 바꿔서 넘긴다.
- 다른 패키지를 쓸 때는 서비스만 부른다. 남의 테이블은 직접 조회하지 않는다.
- `order`는 `account`를 부를 수 있지만 `account`는 `order`를 부르지 않는다.
- `order`는 `alert`를 부르지 않고 "체결됨" 이벤트를 내보낸다. AI 서버도 부르지 않는다.
- 테이블은 `db/migration`에 `V1__설명.sql`처럼 번호를 붙인 새 파일로 바꾼다. 이미 올린 파일은 고치지 않는다.
