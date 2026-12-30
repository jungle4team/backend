# 로컬 웹에서 공통 백엔드 실행

브라우저 시연은 서비스의 `BackendApplication`과 동일한 Spring Boot JAR을 실행한다. 별도 실행 클래스, 로그인 대행, 주문 경로 목록, 특정 종목·수량·거래일 검사는 두지 않는다. `local,google` 프로필로 실제 인증과 권한 검사를 거친다. 녹화 재생용 `demo` 프로필은 이 실행 경로에 포함하지 않는다.

## 실행 환경

`scripts/local_web.py`는 macOS와 Linux의 POSIX 파일 권한을 검사한다. Windows에서는 WSL의 Linux 홈 디렉터리 아래에 저장소와 설정·키 파일을 두고 Linux용 Java 21과 Python 3으로 실행한다. 설정·키 파일 모두 `chmod 600`을 적용한다. Windows 드라이브 마운트 경로와 네이티브 Windows Python은 지원 범위에서 제외한다. Windows ACL 검사를 생략하고 실행하는 옵션은 없다.

## 최초 설정

1. Java 21로 `./gradlew bootJar`를 실행한다. `build/libs`의 실행 가능 JAR 하나를 사용한다. 소스 변경 후에도 같은 방식으로 빌드한다.
2. 별도 로컬 PostgreSQL에 전용 데이터베이스와 사용자 계정을 준비한다. 데이터베이스 이름은 `stock_web`으로 시작해야 한다. 운영·수집기·일회성 시연 DB를 재사용하지 않는다. 최초 실행 때 공통 Flyway가 스키마를 관리한다.
3. [설정 예시](../scripts/local-web.env.example)를 저장소 밖에 복사해 소유자만 읽고 쓸 수 있게 한다. 값은 따옴표 없이 한 줄에 하나씩 기록한다. `KIS_KEYS_FILE`에는 이 DB 전용으로 준비한 영구 암호화 키 파일의 절대 경로를 넣는다. 키 파일을 실행할 때마다 바꾸면 저장된 계좌 정보를 읽을 수 없다.
4. Google OAuth에 브라우저 주소 기준 리디렉션 URI를 등록한다. 기본값은 `http://127.0.0.1:5174/login/oauth2/code/google`이다. 임시 로그인 세션과 다른 계좌의 주문 기록은 자동으로 연결하지 않는다.
5. 서버 시세 키와 개인 거래용 키는 각각 독립적으로 발급된 키를 사용한다. 수집기 앱키의 SHA-256 소문자 64자리 지문을 `MARKET_COLLECTOR_KEY_SHA256`에 넣는다. 원본 수집 키와 시크릿은 시연 서버에 전달하지 않는다. 수집기 키가 바뀌면 지문도 갱신한다. 개인 거래용 인증정보는 로그인 후 계좌 연결 화면에만 입력한다.

## 실행

아래에서 `CONFIG`는 설정 파일의 절대 경로, `WEB`은 프론트 Vite 프로젝트의 절대 경로다. 각각 다른 터미널에서 동일한 설정 파일을 사용한다.

```sh
python3 -B scripts/local_web.py check --config "$CONFIG"
python3 -B scripts/local_web.py backend --config "$CONFIG"
python3 -B scripts/local_web.py frontend --config "$CONFIG" --frontend "$WEB"
```

`check`는 필요한 설정과 실행 파일을 검사한다. 네트워크 접속, DB 변경, 주문 제출은 하지 않는다. 기본 웹 포트는 5174, API는 8081, AI는 8000이다. 프론트 프로세스에는 프록시 주소만 전달한다.

## 주문과 검증

- 예시 설정은 실전 주문을 끈다. 실전 주문이 필요한 경우에만 `ORDERS_LIVE_ENABLED=true`로 바꾸고 허용된 REST 예산을 확인한다. 실제 거래 가능 여부는 [공통 주문 정책](live-order-guard.md)을 따른다. 설정 파일이나 실행기가 거래 권한을 부여하거나 한도를 초기화하지 않는다.
- 일반 매수·매도는 서버의 종목 마스터, 거래일별 계좌·종목 권한, 매수 가능 금액과 매도 가능 수량에 따른다. 전량 매도는 선택 종목의 보유량과 매도 가능량이 일치할 때만 검토한다. 취소는 원주문의 거래소와 남은 수량으로 검토한다. SOR 신규 주문은 지원하지 않는다.
- 공통 빌드 후 `python3 -B scripts/test_local_web.py`로 실행 설정과 JAR 구성을 검사한다. 회귀 테스트는 임시 PostgreSQL과 모의 한투를 사용한다.
