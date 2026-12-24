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

배포 시 `SPRING_PROFILES_ACTIVE=prod`를 지정하고 DB 변수 세 개를 모두 배포 환경에서 주입한다. 로컬 프로필을 함께 켜지 않는다. HTTPS에서 Secure 세션 쿠키를 사용한다. 구글 로그인 병합 후에는 필요에 따라 `local,google` 또는 `prod,google`을 사용하고 OAuth 자격 증명은 백엔드에만 주입한다.

## MVC 오류 응답

프론트는 HTTP 상태와 `code`로 분기한다. `message`는 화면 표시용이다.

```json
{
  "status": 400,
  "code": "BAD_REQUEST",
  "message": "요청 형식을 확인해 주세요."
}
```

| 상태 | code | 발생 예 |
| --- | --- | --- |
| 400 | BAD_REQUEST | 필수 파라미터 누락, 형식 오류 |
| 400 | VALIDATION_FAILED | 요청 DTO 검증 실패 시 MethodArgumentNotValidException |
| 404 | NOT_FOUND | 리소스 없음 |
| 405 | METHOD_NOT_ALLOWED | 허용되지 않은 HTTP 메서드 |
| 409 | CONFLICT | 같은 주문 요청 ID로 다른 주문 제출 |
| 415 | UNSUPPORTED_MEDIA_TYPE | 요청 Content-Type 오류 |
| 500 | INTERNAL_SERVER_ERROR | 처리하지 못한 서버 오류 |

컨트롤러에서 예상한 실패는 `throw new ResponseStatusException(HttpStatus.NOT_FOUND);`처럼 상태를 지정한다. 예외 메시지, SQL, 사용자 입력값은 응답에 포함하지 않는다. 이 형식은 Spring MVC에서 처리한 예외에 적용된다. 인증 필터에서 발생하는 401·403은 본문 없이 올 수 있으므로 HTTP 상태를 먼저 확인한다.
