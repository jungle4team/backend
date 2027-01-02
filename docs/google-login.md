# 구글 로그인과 세션

[선택 동의·계좌 삭제·탈퇴 안내](account-privacy.md)에서 삭제 전 확인과 재가입 흐름을 설명한다. 기존 `WITHDRAWN` 행은 로그인 거부를 유지한다. 새 탈퇴 API는 회원과 소셜 연결을 삭제하므로 이후 로그인은 새 가입으로 시작한다.

[백엔드 #6](https://github.com/jungle4team/backend/issues/6) · [프론트 #10](https://github.com/jungle4team/frontend/pull/10)

## 로컬에서 시작하기

1. [마이그레이션 순서](../README.md#flyway-마이그레이션-순서)를 확인한다. 회원가입에는 V13·V14가 필요하다. 선행 PR 병합 전에는 별도 PostgreSQL DB나 빈 전용 스키마에서 검증한다.
2. Google Cloud에서 웹 애플리케이션용 OAuth 클라이언트를 만들고 승인된 리디렉션 URI에 `http://localhost:5173/login/oauth2/code/google`을 등록한다. [Google OIDC 설정](https://developers.google.com/identity/openid-connect/openid-connect)과 [Spring Security 로그인 설정](https://docs.spring.io/spring-security/reference/servlet/oauth2/login/core.html)을 참고한다.
3. 백엔드 루트의 무시된 `.env`에 아래 항목을 설정한다. DB 이름은 미리 만든 로그인 개발용 DB에 맞춘다. 자격 증명은 프론트 환경변수, 저장소, 로그, 캡처에 넣지 않는다.

```properties
DB_URL=jdbc:postgresql://localhost:5432/stock_login
GOOGLE_CLIENT_ID=
GOOGLE_CLIENT_SECRET=
GOOGLE_REDIRECT_URI=http://localhost:5173/login/oauth2/code/google
```

4. 백엔드에서 `./gradlew bootRun --args='--spring.profiles.active=local,google'`로 실행한다. Windows에서는 `.\gradlew.bat`을 사용한다. 한투 연결 검증에만 별도 [저장 키](accounts.md)가 필요하다.
5. 실제 브라우저에서 확인하려면 프론트를 5173 포트에서 실행하고 `http://localhost:5173/#login`에 접속한다. Vite에서 `/oauth2`, `/login/oauth2`, `/api`를 같은 백엔드(기본 8080)로 전달해야 한다. 로그인 시작과 콜백 모두 같은 브라우저 호스트를 사용한다. `localhost`와 `127.0.0.1`을 섞으면 세션이 이어지지 않는다.

## 운영 가입과 약관 버전

- `prod,google`에서 DB와 구글 환경변수, HTTPS `GOOGLE_REDIRECT_URI`, 게시한 약관의 `TERMS_VERSION`을 서버에 설정한다. 세션 쿠키에는 Secure가 적용된다. `google`이 꺼져 있거나 `demo`가 켜져 있으면 가입할 수 없다. 계좌·주문과 [기록 관리](account-privacy.md)에는 [운영 프로필 설정](production-runtime.md)이 필요하다.
- 최초 운영 버전은 `TERMS_VERSION=v1.0`이다. `GET /api/auth/me`에서 `data.termsVersion`이 `v1.0`이면 해당 약관을 보여 주고, 동의 후 `POST /api/auth/signup` 본문에 `"termsVersion":"v1.0"`을 포함한다. 프론트는 사용자가 확인한 버전을 보낸다.
- 버전은 영문자나 숫자로 시작하는 1~32자의 영문자·숫자·마침표·밑줄·하이픈 조합이다. `local,google`의 기본값은 `local-v1`이다. `prod,google`에서 버전을 생략하거나 로컬 기본값을 쓰면 서버 시작을 거부한다.
- 프론트는 현재 버전에 해당하는 약관을 보여 주고 사용자가 확인한 버전을 전송한다. 가입 도중 버전이 바뀌면 서버는 400 `BAD_REQUEST`를 반환한다. `/api/auth/me`를 다시 읽고 새 약관에 대한 동의를 받은 후 재시도한다. 버전만 바꿔 자동 재전송하지 않는다.
- 버전 변경 시 모든 서버 인스턴스와 프론트의 약관 문서를 함께 갱신한다. 기존 가입 상태와 과거 동의 기록은 유지한다. 새 버전으로 선택 동의를 자동 이전하지 않는다. 기존 회원의 필수 약관 재동의 절차는 이번 변경에 포함하지 않는다.

## 프론트 연동

이 백엔드 변경에는 화면 코드가 포함되지 않는다. 프론트에서는 아래 경로를 연결하고, 페이지를 새로 열 때마다 `GET /api/auth/me`로 로그인 상태를 확인한다. 401이면 로그인, 가입 대기면 약관, 가입 완료면 서비스 화면을 표시한다. URL 해시만으로 가입 완료를 판단하지 않는다.

| 요청 | 처리 |
| --- | --- |
| `GET /oauth2/authorization/google` | 브라우저 전체 페이지를 이동한다. Spring Security가 state, nonce, PKCE를 포함한 인증 요청을 시작한다. |
| `GET /login/oauth2/code/google` | 서버에서 코드를 교환하고 ID 토큰을 검증한다. 가입 대기는 `/#signup`, 가입 완료는 홈(`/#home`), 취소·실패·탈퇴 계정은 `/#login`으로 이동한다. |
| `GET /api/auth/me` | 로그인 직후와 새로고침 시 쿠키로 현재 상태, 가입 약관 버전(`data.termsVersion`)과 CSRF 토큰을 조회한다. 세션이 없으면 401이다. |
| `POST /api/auth/signup` | `local,google`과 `prod,google`에서 제공한다. 세션 쿠키와 `X-CSRF-TOKEN`으로 필수 동의와 프로필을 저장한다. 성공 시 204와 새 세션 쿠키를 받고 `/api/auth/me`로 CSRF 토큰을 다시 읽는다. |
| `POST /api/auth/logout` | 세션 쿠키와 `X-CSRF-TOKEN`을 보낸다. 성공하면 세션을 무효화하고 본문 없이 204를 반환한다. 토큰 누락·불일치는 403 `CSRF_INVALID`다. |

가입 대기 상태의 응답 예시

```json
{"data":{"userId":42,"registered":false,"nextStep":"AGREEMENTS","kisConnected":false,"orderLocked":true,"csrfToken":"<session-token>","termsVersion":"local-v1","profile":null}}
```

가입 요청 예시

```json
{"termsVersion":"local-v1","agreed":{"svc":true,"risk":true,"views":false,"acts":false,"asks":false},"nickname":"제이","style":"스윙","interests":["AI","금융"]}
```

- 예시는 로컬 기본 버전이다. 서비스 이용약관(`svc`)과 투자 위험 안내(`risk`)는 모두 true여야 한다. 종목 열람(`views`), 주문 관련 행동(`acts`), AI 질문(`asks`)은 생략 시 false로 기록한다. 동의는 JSON boolean만 허용한다. 활동 수집은 시작하지 않는다.
- 닉네임은 앞뒤 공백 제거 후 1~12자, 투자 스타일은 단타·스윙·장투 중 하나다. 관심 분야는 반도체·AI·바이오·이차전지·자동차·금융·소비재·콘텐츠 중 중복 없이 선택한다. 선택하지 않으면 빈 배열을 보낸다.
- 신규 회원과 V1에서 옮긴 회원은 `PENDING`이다. 세션 회원의 가입 상태 변경과 프로필 1건, 항목별 결정 5건은 한 트랜잭션으로 저장한다. 잘못된 버전·동의·프로필은 400, 이미 완료한 회원의 중복 제출은 409다. CSRF 오류는 403이다. 응답이 불확실하면 상태부터 다시 조회한다.
- 가입 후 `/api/auth/me`는 `registered=true`, `nextStep=STOCK`, `profile={"nickname":"제이","style":"스윙","interests":["AI","금융"]}`을 반환한다. `STOCK`은 기존 API의 가입 완료 단계 값이다. 가입 직후에는 이 값을 홈(`/#home`)으로 매핑한다. 단계 값을 소문자로 바꿔 URL을 만들면 종목 상세 창이 열린다.
- 프론트 설정 화면에는 프로필과 로그아웃 동작을 연결한다. 로그아웃은 서비스 세션만 종료한다. 서버 재시작 시 재로그인이 필요하고 같은 구글 계정의 가입 정보는 유지된다.
- 동의 전에도 내 상태와 로그아웃을 사용할 수 있다. 계좌 접근은 403 `CONSENT_REQUIRED`로 제한한다. `kisConnected`는 활성 실전계좌 연결 표시다. 이 응답의 `orderLocked`는 항상 true다. 주문 화면에서는 [실전 주문 상태](trading-status.md)를 사용한다.
- 같은 회원이 두 브라우저에서 가입을 시작하고 A에서 완료하면 A는 교체된 세션으로 계속 사용한다. B의 가입 전 세션은 다음 인증 또는 계좌 API 요청에서 무효화되고 401 `UNAUTHORIZED`를 받는다. B는 이전 CSRF 토큰을 버리고 다시 로그인한다. 같은 구글 계정으로 로그인하면 홈(`/#home`)으로 이동한다.
- `csrfToken`은 브라우저 메모리에 유지해 변경 요청의 `X-CSRF-TOKEN`으로 보낸다. 401 또는 로그아웃 후 버린다. 응답에는 `Cache-Control: no-store`를 적용한다. 서버 세션 쿠키는 HttpOnly, SameSite=Lax이며 유휴 만료는 30분이다.
- 검증된 구글 `sub`만 사용하고 이메일로 연결하지 않는다. 로그인 성공 시 임시 세션을 폐기하고 새 세션에 내부 회원 정보와 CSRF 토큰을 저장한다. Google 토큰은 서비스 세션과 DB에 보관하지 않는다. 콜백 URL의 쿼리 문자열도 접근 로그에서 제외한다.

## 검증

프론트와 구글 자격 증명 없이 인증 흐름만 확인하려면 JDK 21과 빈 PostgreSQL 17 DB를 준비한다. `DB_URL`, `DB_USER`, `DB_PASSWORD`를 테스트 DB에 맞춘 후 백엔드 루트에서 실행한다. Windows에서는 `./gradlew` 대신 `.\gradlew.bat`을 사용한다.

```sh
./gradlew test --tests 'com.stock.api.auth.*'
```

격리된 PostgreSQL에서 `./gradlew build`를 실행한다. `GoogleLoginTests`는 로컬 서버의 서명된 테스트 ID 토큰으로 로그인 필터, 콜백 실패, 필수 동의 검증, 중복 제출 차단, 세션·CSRF 교체, 계좌 연결·조회, 로그아웃 및 재로그인 후 프로필 복원을 검사한다. `SocialUserServiceTests`는 동시 최초 로그인을, `SocialAccountMigrationTests`는 일회용 스키마의 기존 회원과 계좌 연결 보존을 검사한다. 실제 구글 계정과 한투 키를 사용하지 않는다.
