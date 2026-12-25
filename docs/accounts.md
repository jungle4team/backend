# 한투 모의 계좌 연결과 잔고 조회

`local` 프로필에서만 제공한다. `prod`가 함께 활성화되면 컨트롤러와 갱신 작업은 등록되지 않는다. 한투 호스트는 [공식 모의투자 서버](https://apiportal.koreainvestment.com/apiservice)로 고정한다. 실제 주문과 실전 계좌는 지원하지 않는다.

## 로컬 설정

1. PostgreSQL에 `V1__create_users.sql`과 [V2 계좌 테이블](../src/main/resources/db/migration/V2__create_broker_accounts.sql)을 순서대로 적용한다. 서버를 시작하면 Flyway가 처리한다.
2. 각자 개인 로컬 DB를 사용할 때는 JDK 21이 설치된 환경에서 `backend` 폴더로 이동해 [설정 스크립트](../scripts/SetupKisKeys.java)를 실행한다.

```sh
java scripts/SetupKisKeys.java
```

- 사용자 홈에 `stock-kis-keys.properties`를 만든다. 암호화 키와 중복 확인 키는 각각 32바이트 난수다. 새 파일은 소유자만 읽고 쓸 수 있게 설정한다.
- `backend/.env`가 없으면 생성하고 `KIS_KEYS_FILE`에 키 파일의 절대 경로를 기록한다. 이미 있는 다른 설정은 유지한다. 실행 중인 백엔드는 `local` 프로필로 다시 시작한다.
- 재실행하면 기존 키를 검사해 재사용한다. 지정된 키 파일이 사라졌거나 손상됐으면 새 키를 만들지 않는다. 경로를 확인하고 기존 키를 백업에서 복구한다. OS의 `KIS_KEYS_FILE`과 `.env` 경로가 다르면 두 설정을 먼저 맞춘다.
- 공유 DB를 쓰는 서버는 같은 키 세트를 사용해야 한다. 개인용 키를 별도로 생성하지 않는다. Docker에서 실행하는 경우 기존 키 파일을 읽기 전용으로 마운트하고 컨테이너 안의 경로를 환경변수로 지정한다.
- 키와 `.env`는 Git에 올리지 않는다. 키 경로가 없으면 다른 기능은 기동되지만 계좌 연결과 복호화는 실패한다. 파일을 지정했는데 값이 잘못됐으면 기동을 중단한다.

키 파일은 재시작 후에도 그대로 사용한다. DB와 별도로 보호하고 백업한다. 암호화 키를 교체할 때 새 `aes.2`를 추가하고 `activeVersion=2`로 바꾸면 신규 연결부터 적용된다. 이전 데이터와 백업이 해당 키를 사용하는 한 `aes.1`을 유지한다. 기존 행 일괄 재암호화와 중복 확인 키 교체 도구는 제공하지 않는다. `fingerprint`를 임의로 변경하면 기존 계좌 검증에 실패한다.

## 로그인 연동 조건

현재 브랜치에는 구글 로그인 성공 후 세션을 만드는 흐름이 없다. `auth`에서 로그인 검증과 필수 동의 확인을 마친 뒤 세션 ID를 교체하고 서버가 만든 `AccountSession(userId, consented)`을 `AccountSession.ATTRIBUTE`에 저장해야 한다. 로그인 응답에서 `csrfToken()`을 전달하고, 로그아웃 시 세션을 무효화한다. 향후 공통 인증 필터와 통합할 때 이 검사를 한 곳으로 모은다.

브라우저는 세션 쿠키를 전송하고 POST에는 `X-CSRF-TOKEN`도 보낸다. 사용자 ID는 요청에서 받지 않는다. 계좌 경로의 MVC 인터셉터에서 거부한 401·403은 [공통 오류](runtime.md) 본문이 있다. 계좌 응답은 `Cache-Control: no-store`를 사용한다.

## API

| 메서드·경로 | 성공 | 동작 |
|---|---|---|
| POST `/api/accounts` | 201 또는 200 | 토큰 발급과 전체 잔고 조회를 검증한다. 기존 계좌의 인증 정보는 덮어쓰지 않는다. |
| GET `/api/accounts` | 200 | 본인 활성 모의 계좌 목록을 반환한다. 없으면 `{"data":[]}`이다. |
| GET `/api/accounts/{accountId}/balance` | 200 | 본인 활성 계좌의 예수금과 보유 종목을 조회한다. |

가상 연결 요청과 성공 응답 예시다. 계좌번호와 상품코드는 문자열로 전달한다. HTS ID는 형식만 검사한다.

```json
{"environment":"MOCK","appKey":"example","appSecret":"example-secret","accountNumber":"00000000","productCode":"01","htsId":"example-id"}
```

```json
{"data":{"accountId":42,"broker":"KIS","environment":"MOCK","status":"CONNECTED"}}
```

잔고 조회에서는 [한투 주식잔고조회](https://github.com/koreainvestment/open-trading-api/blob/main/examples_llm/domestic_stock/inquire_balance/inquire_balance.py)의 첫 페이지 예수금과 각 페이지의 양수 보유 수량을 사용한다. 예수금과 주문 가능 금액은 다르다. 반복 커서·중복 종목·100페이지 초과·중간 실패 시 부분 응답을 버린다. `fetchedAt`은 조회 완료 시각이며 비율 5는 5%다.

```json
{"data":{"accountId":42,"environment":"MOCK","fetchedAt":"2026-12-25T06:30:00Z","depositKrw":1250000,"holdings":[{"symbol":"005930","name":"삼성전자","quantity":10,"averagePriceKrw":70000,"currentPriceKrw":73500,"dayChangePct":-0.4,"evaluationPnlKrw":35000,"returnPct":5.0}]}}
```

타인·미존재·해제 계좌는 같은 응답을 사용한다. 한투 원문은 반환하지 않는다.

```json
{"status":404,"code":"NOT_FOUND","message":"요청한 대상을 찾을 수 없습니다."}
```

```json
{"status":504,"code":"GATEWAY_TIMEOUT","message":"요청을 처리하지 못했습니다."}
```

## 저장과 갱신

- AES-256-GCM으로 앱키·시크릿·계좌번호·상품코드·HTS ID를 함께 암호화한다. 매번 12바이트 nonce를 생성하고 128비트 인증 태그를 암호문과 함께 저장한다. 회원 ID, 증권사, 환경, 계좌 UUID, 키 버전을 추가 인증 데이터로 사용한다. [Java Cipher 규격](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/javax/crypto/Cipher.html)과 [OWASP 키 관리 지침](https://cheatsheetseries.owasp.org/cheatsheets/Cryptographic_Storage_Cheat_Sheet.html)을 참고한다.
- 중복 확인은 별도 키로 회원·증권사·환경·계좌번호·상품코드의 HMAC-SHA-256을 계산한다. 외부 검증 후 회원 행을 잠가 동시 등록을 직렬화한다. 연결 해제는 내부 서비스에서 인증 정보 삭제와 캐시 무효화까지 처리한다. 공개 해제 API와 예약·감시 중단은 후속 연동 대상이다.
- 접근 토큰은 단일 서버 메모리에만 둔다. 앱키와 시크릿이 같아도 회원별로 분리한다. [한투 인증 응답](https://github.com/koreainvestment/open-trading-api/blob/main/examples_user/kis_auth.py)의 만료 시각을 한국 시간으로 읽는다. 재시작 후 첫 조회에서 다시 발급한다. 30초 간격으로 캐시를 검사해 만료 5분 전부터 갱신한다. 갱신 중 일시 장애가 발생하면 아직 유효한 토큰만 재사용한다.
- 한투가 명시한 토큰 만료 시 잔고만 처음부터 한 번 재시도한다. 호출 제한은 503으로 전달한다. 공통 호출량 제어와 주문 우선 처리는 별도 작업이다. HTTP 헤더·본문·URL, JDBC 바인딩 값에 대한 추적 로그는 사용하지 않는다.
- 전체 검증은 분리된 PostgreSQL을 지정하고 `./gradlew build`로 실행한다. `BrokerAccountTests`는 테스트 전용 세션과 루프백 HTTP 서버를 사용한다. 실제 한투 키와 구글 계정은 필요 없다.
