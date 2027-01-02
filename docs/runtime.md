# 실행 환경과 오류 응답

## 로컬

기본 실행은 기존과 같이 `./gradlew bootRun`으로 가능하다. 값을 바꿀 때만 backend 폴더에서 아래 명령을 사용한다.

```bash
cp -n .env.example .env
./gradlew bootRun --args='--spring.profiles.active=local'
```

`local` 프로필에서만 작업 디렉터리의 .env를 Java properties 형식으로 읽는다. 따옴표나 export 없이 KEY=value 형태로 적는다. 같은 이름의 OS 환경변수가 우선한다. .env는 커밋하지 않는다.

| 변수 | 기본값 | 용도 |
| --- | --- | --- |
| DB_URL | jdbc:postgresql://localhost:5432/stock | PostgreSQL JDBC 주소 |
| DB_USER | stock | 로컬 DB 사용자 |
| DB_PASSWORD | stock | 로컬 개발용 비밀번호 |
| SERVER_PORT | 8080 | 변경하면 프론트 개발 프록시도 맞춘다 |
| KIS_KEYS_FILE | 미설정 | 로컬 한투 실전계좌 인증 정보 암호화용 [키 파일 경로](accounts.md). 키가 없으면 인증 정보를 저장·복원할 수 없다 |
| ASSET_SNAPSHOT_ENABLED | false | `true`로 설정하면 [장마감 자동 저장](accounts.md#장마감-자동-저장)을 위해 서버 시세 인증으로 개장일을 확인하고 개인 인증으로 실전 잔고를 조회한다 |
| TRADE_HISTORY_ENABLED | false | `true`로 설정하면 [과거 매매 이력 자동 저장](trading-history.md#과거-매매-이력-자동-저장)을 위해 5분마다 누락된 기간이 있는 계좌를 확인하고 개인 인증으로 한투 주문·매매손익을 조회한다 |
| TRADE_HISTORY_BACKFILL_DAYS | 366 | 계좌 연결 후 처음 수집할 달력 일수. 1 이상이며 줄여도 기존 기록은 삭제하지 않는다 |
| LOSS_LIMIT_OBSERVATION_ENABLED | false | [계좌 손실 한도 관측](accounts.md#계좌별-하루-손실-한도). `local` 전용이며 `prod`, `demo`, `order-mock`, `mock-orders`에서 동작하지 않는다. 활성화하면 등록된 정규장 시작부터 종료 5분 뒤까지 5분마다 개인 인증으로 한투 주문·매매손익을 조회한다 |

[운영 시세·거래 프로필](production-runtime.md)은 `SPRING_PROFILES_ACTIVE=prod,google`을 지정하고 DB 변수 세 개를 모두 배포 환경에서 주입한다. 로컬 프로필을 함께 켜지 않는다. HTTPS에서 Secure 세션 쿠키를 사용한다.

[구글 로그인](google-login.md)은 `local,google` 또는 `prod,google`에서 사용한다. `demo`와 함께 켜면 비활성화된다. 백엔드에만 `GOOGLE_CLIENT_ID`, `GOOGLE_CLIENT_SECRET`을 주입한다. `GOOGLE_REDIRECT_URI` 기본값은 `http://localhost:5173/login/oauth2/code/google`이며 prod에서는 HTTPS 주소를 명시한다. `prod,google`의 `TERMS_VERSION`은 필수다. `/api/auth/me`는 `data.termsVersion`으로 가입 약관 버전을 제공한다.

## 헬스 체크

- `GET /api/health/live`와 기존 `GET /api/health`는 DB나 증권사 호출 없이 200과 `data.status=ok`를 반환한다.
- `GET /api/health/ready`는 Spring이 요청을 받을 수 있고 DB 연결이 유효하면 200과 `data.status=READY`를 반환한다. 기동·종료 중이거나 DB 확인이 실패하면 503과 `data.status=NOT_READY`를 반환한다. DB 확인은 연결 풀 대기를 포함해 최대 3초 기다린다.
- DB 없이 시세만 재생하는 `demo`는 DB 검사를 생략한다. `demo,mock-orders`는 DB 연결이 필요하다. 거래 가능 여부와 외부 시세 연결 상태는 헬스 체크 대상에서 제외한다.

## REST 응답

브라우저가 Spring `/api/**`에서 받는 JSON에 적용한다. HTTP 상태 코드로 성공과 실패를 구분한다. WebSocket 프레임, FastAPI 내부 응답, OAuth 리디렉션, 파일 다운로드에는 이 형식을 적용하지 않는다.

| HTTP | 응답 본문 예시 | 프론트 처리 |
| --- | --- | --- |
| 200 조회 | `{"data":{"status":"ok"}}` | `GET /api/health`는 기존 `status`에서 `data.status`로 변경 |
| 200 목록 | `{"data":[]}` | 결과가 없으면 빈 배열 |
| 201 생성 | `{"data":{"id":42}}` | 생성된 리소스 정보 사용 |
| 204 완료 | 본문 없음 | JSON 파싱 생략 |
| 4xx, 5xx | `{"status":400,"code":"BAD_REQUEST","message":"요청 형식을 확인해 주세요."}` | HTTP 상태와 code로 분기 |

컨트롤러에서 구체적인 타입을 선언하면 Swagger도 같은 형식으로 표시한다. 공통 타입은 자동으로 덧씌워지지 않는다. 새 컨트롤러와 로그인 등 기존 작업 브랜치도 병합 전 반환 타입을 맞춘다.

```java
public ApiResponse<HealthResponse> health() {
    return new ApiResponse<>(new HealthResponse("ok"));
}
```

생성은 `ResponseEntity.status(201).body(new ApiResponse<>(dto))`, 본문 없는 성공은 `ResponseEntity.noContent().build()`로 반환한다. 목록은 `ApiResponse<List<Item>>`을 사용한다. 성공 본문에 null을 넣거나 오류를 HTTP 200으로 반환하지 않는다.

## MVC 오류 응답

프론트는 HTTP 상태와 `code`로 분기한다. `message`는 화면 표시용이다.

[매수 이유](buy-reasons.md)의 개인 계좌 경로에는 세션·필수 동의와 변경 시 CSRF 검사를 적용한다. 녹화 시연 인터셉터가 로컬 주소·호스트 또는 변경 요청의 `X-Demo-Request: 1` 검사를 거부하면 403만 응답하며 본문은 없다.

```json
{
  "status": 400,
  "code": "BAD_REQUEST",
  "message": "요청 형식을 확인해 주세요."
}
```

| 상태 | code | 발생 예 |
| --- | --- | --- |
| 400 | BAD_REQUEST | [장마감 스냅샷 조회](accounts.md#장마감-스냅샷-조회)의 날짜 누락·형식 오류, 미래 날짜·역순·366일 초과 기간 |
| 400 | BAD_REQUEST | 필수 파라미터 누락, 형식 오류, 가입 약관 버전 누락·불일치, 동의·프로필 오류, 잘못된 종목 검색어·필터·limit·offset, 주문 가능량 조회의 잘못된 종목 코드·지정가 |
| 400 | BAD_REQUEST | [기간별 주문·실현손익](trading-history.md)의 날짜 누락·역순·미래일·366일 초과, 잘못된 종목 코드·주문 상태·매매 방향 |
| 400 | BAD_REQUEST | [기록 관리](account-privacy.md)에서 선택 항목 오류, 삭제 확인 헤더 누락·불일치, 잘못된 `importPastYear` |
| 400 | BAD_REQUEST | [계좌 변동](accounts.md#계좌-변동)과 [성과 리포트](performance-reports.md) 조회의 계좌 ID 형식 오류, 날짜 누락·형식 오류·역순·미래일·366일 초과 |
| 400 | BAD_REQUEST | [하루 손실 한도](accounts.md#계좌별-하루-손실-한도)의 잘못된 계좌 ID 형식, 금액·버전 누락, 정수 범위 오류, 0 이하 금액·이력 커서 또는 음수 요청 버전 |
| 400 | BAD_REQUEST | [브리핑 뉴스·공시](briefing-news.md)의 잘못된 종류·기간·정렬·limit·version, 다른 조건에서 만든 커서 |
| 400 | VALIDATION_FAILED | 요청 DTO 검증 실패 시 MethodArgumentNotValidException. 계좌 연결 시 environment가 REAL이 아닌 경우 포함 |
| 400 | BAD_REQUEST | 매수 이유의 허용되지 않은 목적·태그, 태그와 본문이 모두 비어 있는 경우, 잘못된 종목·조회 범위·커서·삭제 버전 |
| 400 | VALIDATION_FAILED | 매수 이유 작성 시 주문 ID 누락, 수정 시 expectedVersion 누락·양수 아님, 본문 300 UTF-16 코드 단위 초과 |
| 401 | UNAUTHORIZED | 내 상태·가입·로그아웃·계좌 요청에서 세션이 없거나 회원이 삭제·탈퇴한 경우. 구글 세션의 동의 상태가 DB의 가입 상태와 다를 때도 해당 세션을 무효화하고 재로그인을 요구한다 |
| 403 | CONSENT_REQUIRED | 계좌·기록 관리·탈퇴 요청에 필요한 필수 약관 동의 누락 |
| 403 | HISTORY_CONSENT_REQUIRED | 기간별 주문·실현손익·성과 리포트·계좌 변동의 시작일이 연결일보다 이르며 과거 거래 동의가 없거나 허용한 1년 범위를 벗어남. 저장된 이력의 존재와 무관하게 요청 전체를 거부 |
| 403 | CSRF_INVALID | 가입·로그아웃·기록 관리·탈퇴 및 계좌 경로의 GET·HEAD·OPTIONS 외 요청에서 `X-CSRF-TOKEN`이 없거나 세션과 불일치 |
| 403 | KIS_AUTH_FAILED | 한투가 앱 인증 정보 또는 접근 권한을 거부함 |
| 403 | ORDER_LOCKED | 30분 이상 주문 활동이 없어 실전 주문 초안 생성·제출이 잠김. 다시 인증한 후 진행한다. 기존 주문 조회와 접수 대조는 가능하다 |
| 403 | FORBIDDEN | 별도 코드가 없는 일반 접근 거부 |
| 404 | NOT_FOUND | 장마감 스냅샷 상세 조회에서 해당 날짜의 기록이 없는 경우 |
| 404 | NOT_FOUND | 리소스 없음. 타인·미존재·해제·기존 모의계좌도 동일하게 처리 |
| 404 | NOT_FOUND | [브리핑 상세](briefing-news.md)에서 없는 문서 또는 지난 버전 |
| 404 | NOT_FOUND | 매수 이유의 대상 주문·기록이 없거나 다른 계좌·시연 방에 속함. 매도 또는 취소 요청 ID도 포함 |
| 404 | NOT_FOUND | 기간 조회가 끝나기 전에 계좌 연결이 해제되어 결과를 반환할 수 없음 |
| 405 | METHOD_NOT_ALLOWED | 허용되지 않은 HTTP 메서드 |
| 409 | CONFLICT | 이미 가입한 회원의 가입 재시도, 같은 주문 요청 ID로 다른 주문 제출 |
| 409 | CONFLICT | 매수 미체결·체결 미확정, 동일 원주문에 매수 이유 중복 작성, 수정·삭제 시 최신 버전 불일치 |
| 409 | CONFLICT | 해제·앱키 삭제·탈퇴 대상 계좌의 주문 또는 접수 취소가 `SUBMITTING`인 경우. 전체 요청을 롤백하고 전송 결과 확인 후 재시도 |
| 409 | CONFLICT | 하루 손실 한도 변경 시 `expectedVersion`과 상향 예약을 포함한 최종 요청 버전이 다름. 최신 상태 확인 후 다시 변경한다 |
| 409 | ORDER_UNAVAILABLE | 신규 지정가 초안에서 호가 단위가 맞지 않으면(예: 70,001원) 잔고 조회 전 `requireLimit()`에서 차단한다. 선택 필드 `reason`은 `INVALID_TICK`이다. 초안은 저장되지 않는다. 가격을 수정하고 다시 검토한다. |
| 409 | ORDER_UNAVAILABLE | 실전 주문 조건·상태 불일치 또는 [접수 대조](live-receipt-recovery.md) 불가. 대조 실패 시 주문을 재전송하지 않는다 |
| 409 | KRX_LIMIT, NXT_LIMIT | 지정가가 1원이거나 시장 검증에서 가격 범위·호가 단위를 벗어났다. 신규 초안의 호가 단위 사전 검사는 위의 ORDER_UNAVAILABLE을 참고한다. 가격을 수정하고 다시 검토한다 |
| 409 | KRX_CALENDAR, NXT_CALENDAR | 거래일 조회 실패, 날짜 불일치 또는 휴장으로 당일 개장을 확인하지 못했다 |
| 409 | NXT_TIME | 초안 검토 또는 전송 시 NXT 애프터마켓 지원 시간(한국 시각 15:40 이상 20:00 미만)을 벗어났거나 서버 시각을 확인할 수 없다 |
| 409 | KRX_TIME | 전송 직전 거래 시간이 끝났거나 서버 시각이 장 상태 조회 시각보다 이르다 |
| 409 | KRX_PRICE, NXT_PRICE | 현재가·가격 범위 조회 실패, 종목·거래소·거래일 불일치 또는 거래 정지 여부를 확인하지 못했다. 거래 정지 중에도 차단한다 |
| 409 | KRX_SESSION, NXT_SESSION | 장 상태 조회에 실패했거나 해당 거래소의 접속매매 상태와 조회 시각을 확인하지 못했다 |
| 409 | KRX_STALE, NXT_STALE | 전송 직전 REST 시세의 유효 시간이 지났다. 최신 시세로 주문 조건을 다시 검토한다 |
| 409 | KRX_DISCONNECTED, NXT_DISCONNECTED | 선택한 거래소의 시세 연결 또는 구독이 끊겼다. 연결과 재구독을 확인한다 |
| 409 | KRX_WRONG_VIEW, NXT_WRONG_VIEW | 본인 차트의 종목·거래소 선택이나 활성 호가 구독이 주문과 일치하지 않는다. 등록 거절·만료 시 다시 구독한다 |
| 409 | KRX_TRADE_UNSAFE, NXT_TRADE_UNSAFE | 체결 누계 복구 중이거나 거래 정지 등으로 체결 채널의 거래 가능 상태가 확인되지 않았다. 동기화와 거래 재개를 기다린다 |
| 409 | VI_ACTIVE | KRX 시장가 신규·정정의 초안 생성 또는 제출 시 VI 발동 중으로 확인돼 전송 차단 |
| 409 | VI_UNCONFIRMED | 같은 시장가 요청에서 당일 VI 이력이 비었거나(`output=[]`) 조회 실패·불완전한 응답 등으로 해제를 확인하지 못해 전송 차단. [주문 화면 처리](live-order-preview.md#프론트-연동-시-시장가-제한) |
| 415 | UNSUPPORTED_MEDIA_TYPE | 요청 Content-Type 오류 |
| 500 | INTERNAL_SERVER_ERROR | 처리하지 못한 서버 오류, 저장 키 누락·복호화 검증 실패 |
| 502 | BAD_GATEWAY | 한투 통신·업무 실패, 필수 응답 누락 또는 형식 오류(예수금·D+2 추정 예수금·총평가금액·매입금액 합계·종목별 매입금액 포함), 순자산금액 형식 오류(누락·null·공백 허용), 현재가 응답의 종목코드 누락·공백·불일치, 당일 주문 날짜 불일치·중복 주문번호, 매매 가능량 응답의 종목 불일치·잘못된 수량, 반복 커서, 무효·만료 토큰으로 재시도 후 재거부 |
| 502 | BAD_GATEWAY | 기간 조회에서 요청 범위를 벗어난 날짜·종목, 중복 행·반복 커서·불완전한 페이지, 금액 형식 오류·합계 불일치·정수 범위 초과 |
| 503 | SERVICE_UNAVAILABLE | 종목 검색의 최초 적재 전(활성 종목 없음), 한투 호출량 제한, 토큰 재시도 대기 중 유효 토큰 없음, 서비스 일시 중단 |
| 503 | SERVICE_UNAVAILABLE | [브리핑 뉴스·공시](briefing-news.md)에서 AI View가 없거나 조회할 수 없음 |
| 504 | GATEWAY_TIMEOUT | 한투 요청 시간 초과 |

보유 종목 조건검색·목표 평단·포트폴리오에 적용되는 추가 조건은 [내 계좌 분석 오류](#내-계좌-분석-오류)에서 확인한다.

오류 코드를 추가하거나 변경할 때는 같은 PR에서 해당 표에 HTTP 상태, 코드, 발생 조건을 반영하고 해당 API의 Swagger 응답과 테스트를 함께 갱신한다.

한투 응답 오류는 서버에서 `KIS tr_id=TTTC8434R msg_cd=APBK1234` 형식으로 확인한다(가상 예시). 거래 ID는 서버가 선택한 값이며 발급 요청은 `TOKEN`으로 표시한다. 오류 코드는 영문 대문자 2~5자와 숫자 3~5자 형식만 기록한다. 코드 누락·형식 오류는 `UNKNOWN`으로 처리한다. 외부 응답 원문과 메시지, 키, 토큰, 계좌번호, 요청 URL은 남기지 않는다.

컨트롤러에서 예상한 실패는 `throw new ResponseStatusException(HttpStatus.NOT_FOUND);`처럼 상태를 지정한다. 예외 메시지, SQL, 사용자 입력값은 응답에 포함하지 않는다. 이 형식은 Spring MVC에서 처리한 예외에 적용된다. 인증 필터에서 발생하는 401·403은 본문 없이 올 수 있으므로 HTTP 상태를 먼저 확인한다.

### 내 계좌 분석 오류

| 상태 | code | 발생 조건 |
| --- | --- | --- |
| 400 | BAD_REQUEST | [보유 종목 조건검색](holding-screen.md)의 잘못된 계좌 ID, 조건 누락, 알 수 없는 항목, 비교 방식·숫자·범위·다음 조회 기준 오류 |
| 502 | BAD_GATEWAY | [보유 종목 조건검색](holding-screen.md) 중 보유 코드 형식 오류, 시세 종목·시장·가격 기준 불일치, 시총 환산 범위 초과 또는 잘못된 현재가·누적 거래대금·시각 형식 |
| 400 | BAD_REQUEST | [목표 평단](accounts.md#목표-평단-계산) 조회 시 잘못된 계좌 ID·종목 코드, 목표 평단 누락, 양수가 아닌 단가, 허용 자릿수 초과, 소수 매수가 또는 빈 매수가 |
| 404 | NOT_FOUND | 목표 평단 계산 대상 종목을 해당 계좌에 보유하지 않음 |
| 502 | BAD_GATEWAY | 목표 평단 계산 대상의 잔고 평균 매입단가가 0 이하이거나 필수 잔고 값이 누락됨 |
| 400 | BAD_REQUEST | [포트폴리오](portfolio.md) 조회·가정 계산의 잘못된 계좌 ID나 업종 상한, 비어 있거나 중복된 요청 형식, 가정·종목 개수 초과, 같은 가정의 중복 종목, 종목 코드 또는 추가 주수 오류 |
