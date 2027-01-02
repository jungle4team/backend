# 운영 거래일과 주문 권한 관리

이 브랜치의 실행 JAR과 V1~V23, V30~V35를 적용한 PostgreSQL을 사용한다. 운영 도구는 웹 서버나 예약 작업을 시작하지 않으며 증권사에 접속하지 않는다. DB 계정에 따라 실전 주문 가능 여부가 바뀌는 관리 작업이므로 승인된 운영 환경에서만 사용한다. 실제 주문은 회원의 최종 확인과 서버의 권한·잔고·시세 검증을 모두 거친다.

## 시간표 확인

Java 21과 배포할 Spring Boot 실행 JAR을 사용한다. 아래 명령은 JAR 안의 [운영 도구](../src/main/java/com/stock/api/ops/LivePolicyTool.java)만 실행한다. `calendar`에는 DB 설정이 필요 없다.

```sh
JAR=build/libs/backend-0.0.1-SNAPSHOT.jar
jay_policy() {
    java -Dloader.main=com.stock.api.ops.LivePolicyTool -cp "$JAR" \
        org.springframework.boot.loader.launch.PropertiesLauncher "$@"
}
jay_policy calendar 2027-01-04
```

한국 날짜 기준 14일을 출력한다. `CLOSED`는 주말 또는 명시한 휴장일이고 `UNCONFIGURED`는 일정이 없는 평일이다. 운영 서버 시작 시 다음 14일에 빠진 평일이 있으면 경고한다. 기본 시간표에는 2027년 1월 마지막 거래 주간까지 넣었다. [KRX 정규장](https://global.krx.co.kr/contents/GLB/06/0602/0602010201/GLB0602010201T1.jsp)과 [연초 개장 공지](https://kind.krx.co.kr/external/2026/12/17/000119/20261216003059/99303.htm)를 기준으로 1월 4일은 10시에 시작한다. 실제 개장 확인은 별도로 유지된다.

기본값에 날짜를 추가하거나 특별 일정을 수정할 때는 운영 도구와 서버에 **같은** `KRX_CALENDAR_FILE` 절대 경로와 파일을 지정한다. 실제 공지 확인 후 배포하고 서버를 재시작한다. 환경별 별도 Spring 명령줄 설정은 운영 도구와 다르게 적용될 수 있으므로 이 파일을 공통으로 사용한다. 파일이 잘못되면 시작을 중단한다. 예시 형식은 다음과 같다.

```csv
date,open,close
2027-01-01,CLOSED,
2027-01-04,10:00,15:30
2027-01-07,09:00,15:30
```

UTF-8, 날짜 중복 금지, 서울 시각 `HH:mm` 기준이다. 휴장은 닫는 시각을 비운다. 명시적 휴장일은 시간표에서 제외한다. 장 상태나 KIS 개장 확인, 주문별 시세 유효성 검사는 유지된다. 브로커 응답이나 단순 평일 계산만으로 미등록일을 열지 않는다.

## 계좌·종목 권한

- 승인된 개인별 운영자 DB 접속 정보를 `POLICY_DB_URL`, `POLICY_DB_USER`, `POLICY_DB_PASSWORD`로 별도 주입한다. URL에는 계정·비밀번호를 넣지 않는다. 원격 연결에는 서버 인증서를 검증하는 PostgreSQL TLS 설정을 사용한다. 회원 앱키나 실계좌 번호는 입력하지 않는다.
- 운영 도구가 사용하는 인증 경계는 PostgreSQL이다. V35는 DB 역할 또는 권한을 생성하지 않는다. 운영자에게 필요한 조회·행 잠금, 한도·권한·종목 변경과 감사 이력 추가만 허용한다. 감사 이력 수정·삭제 권한과 인증정보 원문 읽기 권한을 부여하지 않는다. 운영 DB에 직접 DML을 실행하면 도구의 검증과 감사 이력을 우회하므로 별도로 통제한다.
- 요청에는 서비스 DB 내부 `userId`와 `accountId`, 거래일, 작업 티켓, 회원·거래일 기준 최신 `revision`을 넣는다. 최초 값은 0이다. 변경 시 최신 값이 다르면 거부한다. 티켓에는 개인정보를 넣지 않는다. 아래는 동작 설명용 가상 ID다.

```json
{
  "userId": 100001, "accountId": 200001, "day": "2027-01-07",
  "ticket": "OPS-example", "revision": 0, "action": "ISSUE",
  "perOrder": 20000, "dailyAmount": 40000, "dailyOrders": 2,
  "symbols": [{"symbol": "010140", "maxQuantity": 1, "nxtEnabled": false}]
}
```

```sh
jay_policy plan < approved-change.json
```

`plan`은 같은 DB 트랜잭션에서 변경 전후를 검사하고 롤백한다. 쓰기 권한과 짧은 잠금이 필요하다. 출력에는 내부 ID와 정책이 포함되므로 공개 로그로 남기지 않는다. 대상과 전후 차이를 확인하고 승인된 요청 파일에 한해 `jay_policy apply < approved-change.json`을 실행한다. 결과가 불분명하면 재시도 전에 이력을 조회한다.

| action | 추가 필드 | 동작 |
|---|---|---|
| ISSUE | perOrder, dailyAmount, dailyOrders, symbols | 해당 거래일의 권한을 잠금 상태로 발급한다. 기존 회원 공통 한도와 다르면 거부한다. |
| REPLACE | symbols | 해당 계좌의 종목 목록 전체를 교체한다. 제외한 종목의 신규 허용이 해제된다. |
| BUDGET | perOrder, dailyAmount, dailyOrders | 회원의 당일 전체 계좌에 적용할 매수 한도 총액과 건수를 변경한다. 기존 사용액·건수와 손실 잠금은 유지한다. |
| LOCK / UNLOCK | 없음 | 해당 계좌·거래일의 권한을 잠그거나 해제한다. |
| REVOKE | 없음 | 계좌·거래일의 종목 허용과 권한을 회수한다. 회원 공통 한도 및 주문 원장은 남긴다. |

매일 명시적으로 새 거래일에 발급한다. 발급·해제·교체·한도 변경은 서울 기준 오늘부터 31일 이내 등록된 거래일에만 가능하다. 회원의 필수 동의 두 건은 같은 버전으로 한 쌍만 있어야 한다. 여러 버전이 섞이면 발급과 잠금 해제를 거절한다. 비활성 회원, 필수 동의 누락, 연결되지 않은 계좌, 미지원 종목과 잘못된 수량은 허용하지 않는다. 긴급 잠금과 회수는 일정이 없어도 가능하다. `nxtEnabled`는 한투 시세 사용 시 별도 주문 조건에 쓰이며 키움 KRX 전용 제한을 해제하지 않는다.

잠금과 회수는 전송된 주문을 취소하지 않으며 서비스 내 취소까지 차단할 수 있다. 미결 주문을 먼저 확인한다. [기존 주문 대조](production-runtime.md#배포와-재시작)는 유지된다. 권한 이력은 계좌 삭제 시 함께 삭제된다.

```sql
SELECT revision, trading_day, account_id, actor, ticket, action, recorded_at
FROM live_permission_audit
WHERE user_id = :user_id AND trading_day = :'day'::date
ORDER BY revision DESC;
```

## 키움 내부 WSS

`prod,google`과 [키움 전송 계약](kiwoom-ingest.md)을 적용한다. TLS 전용 포트를 사용할 때의 설정은 아래와 같다.

| 설정 | 값 |
|---|---|
| MARKET_PROVIDER / MARKET_COLLECTOR_ENABLED | kiwoom / true |
| MARKET_COLLECTOR_TLS_ENABLED | true일 때 수집기 전용 Tomcat TLS 리스너를 추가한다. 기본 false |
| MARKET_COLLECTOR_TLS_ADDRESS | 기본 127.0.0.1. 별도 호스트에서 연결할 경우 서버의 사설망 인터페이스로 변경 |
| MARKET_COLLECTOR_TLS_PORT | 기본 8443 |
| MARKET_COLLECTOR_TLS_KEY_STORE | 서버 인증서 체인과 개인 키를 담은 PKCS12 파일의 절대 경로 |
| MARKET_COLLECTOR_TLS_PASSWORD | 비밀 저장소에서 주입한 PKCS12 암호 |
| MARKET_COLLECTOR_ID / MARKET_COLLECTOR_TOKEN | 송수신기 공통 식별자와 토큰 |
| MARKET_COLLECTOR_LIVE_TOKEN | 실전 송신기와 서버에만 주입하는 별도 두 번째 토큰 |

Windows 송신기의 `KIWOOM_WSS`에는 인증서 SAN과 일치하는 `wss://<private-host>:8443/internal/kiwoom/v1`을 지정한다. 사설 CA라면 `KIWOOM_CA_FILE`을 함께 구성한다. 방화벽이나 네트워크 정책으로 송신기만 허용하고 공개 ALB에는 해당 경로와 포트를 노출하지 않는다. 전용 리스너에서는 일반 API를 차단하고 주 리스너에서는 수집기 경로를 차단한다. 기존 단일 리스너 방식은 Spring이 직접 TLS를 받아야 한다. ALB의 전달 헤더만으로 수집기 접속을 허용하지 않는다.

## 한투 개인 체결통보 WSS

`KIS_WEBSOCKET_URI`는 서버에서 검증한 WSS 목적지로만 설정한다. [한투 개발자 포털](https://apiportal.koreainvestment.com/apiservice)에 안내된 평문 WS 주소의 스킴만 바꾸지 않는다. 운영에 사용할 보호된 상위 연결 또는 중계 구간의 목적지·인증·최종 구간 보호를 먼저 확인한다. 이 도구는 외부 중계 인프라를 만들지 않는다.

공인 CA는 JVM 기본 검증을 사용한다. 사설 CA가 필요한 경우 `KIS_WEBSOCKET_CA_FILE`에 X.509 CA 인증서 파일의 절대 경로를 설정한다. 설정 시 해당 신뢰 목록은 한투 WebSocket 클라이언트에만 적용된다. REST 및 승인키 HTTP 클라이언트의 신뢰 설정, 호스트명 검증과 리다이렉트 차단을 유지한다. API 키·승인키·계좌 정보는 접속 URL이나 로그에 남기지 않는다.

검증 순서는 서버 준비 → 수집기 HELLO/ACK → 장 상태와 시세 신선도 확인 → 본인 계좌의 개인 통보 구독 확인 → 기존 주문 대조다. 로컬 TLS 테스트는 외부 한투 구독 승인을 보장하지 않는다. `ORDERS_LIVE_ENABLED`는 기본 false로 유지한다.
