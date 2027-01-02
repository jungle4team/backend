# 키움 10종목 KRX · NXT · 통합 시세 비교

이 폴더는 별도 Windows x86 시세 수집기다. 기존 KRX 프로그램이나 예약 실행 파일을 덮어쓰지 않는다. 주문·계좌 조회 함수가 없다. 백엔드에서 비교 데이터를 실시간 주문, 차트, 장 개시 판단에 사용하지 않는다.

## Windows 장중 실행

1. **예약 수집기와 별도인 Windows 환경, 동시 접속이 겹치지 않는 별도 허가된 키움 로그인**을 준비한다. 같은 Windows 로그인 세션에서는 기존 수집기와 같은 실행 잠금을 확인한다. 다른 PC의 동일 ID 사용까지 감지하지는 못한다. 잠금이 있으면 기존 수집기를 중단하지 말고 비교 실행을 미룬다.
2. 폴더를 별도 경로에 풀고 키움 OpenAPI+ OCX, Visual Studio Build Tools의 MSVC x86/x64, Windows SDK, ATL, CMake 및 Ninja를 준비한다. 보고서에는 Python 3.9 이상이 필요하다. Windows에서 앱을 빌드하며 OCX와 계정 정보는 패키지에 들어 있지 않다.
3. `symbols.txt`는 6자리 코드 10개를 한 줄에 하나씩 저장한다. 기본 후보는 삼성중공업, 삼성전자, SK하이닉스, 셀트리온, NAVER, 카카오, 현대차, 기아, KB금융, 한화에어로스페이스다. **당일 NXT 대상이라는 보장은 없다.** 로그인 후 GetCodeListByMarket("NXT")에 없는 코드가 있으면 전체 등록을 시작하기 전에 해당 코드를 표시하고 중단한다. 대상 10개가 확인되도록 파일을 수정한다.
4. `start-compare.cmd`를 실행한다. x86 프로그램과 테스트를 빌드하고 공통 로직 테스트가 성공하면 시세 전용 확인창을 표시한다. 직접 실전 로그인 후 세 화면의 registration 값이 모두 0인지, 각 행 수가 증가하는지 확인한다. 등록 성공만으로 수신이 확인된 것은 아니다.
5. 양 시장이 동시에 체결 중인 시간대를 골라 5~10분 기록한다. 콘솔에서 **Esc**로 종료한다. `captures/compare_<시작시각 마이크로초>/` 아래에 symbols.txt, events.csv, finish.txt가 있어야 한다. 세 숫자는 KRX, NXT, 통합 순서다. 오류나 중단으로 finish.txt가 없으면 정상 종료 자료로 사용하지 않는다. 연결이 끊기면 새 세션으로 다시 시작한다.
6. 완료된 `compare_...` 폴더를 `report.cmd` 위에 끌어 놓으면 Python 표준 라이브러리로 보고서를 만들고 브라우저에서 연다. 결과는 reports 아래에 남는다. DB까지 검증하려면 같은 폴더를 아래 Mac 검증 도구로 재생하거나 별도 WSS 서버에 전송한다.

## 어떤 것을 비교하는가

| 화면 | 구독 | 체결·호가 수신 시각 필터(KST) |
|---|---|---|
| 8101 | 기본 코드 KRX | 09:00:00~15:30:59 |
| 8102 | 코드_NX | 08:00:00~20:00:59 |
| 8103 | 코드_AL | 08:00:00~20:00:59 |

위 시간은 수집 필터다. 휴장·동시호가·특수 거래일 또는 주문 가능 시간을 결정하지 않는다. 한 번의 실행은 같은 한국 날짜에 한정되고 21시부터 종료한다. 10종목 × 3화면에 각 78개 FID를 등록한다. 체결 12개 및 FID 9081, 호가 65개를 종류별 콜백 안에서 읽는다. 콜백 원본 키로 GetCommRealData를 호출한다. 접미사에 따라 경로를 나누며, FID 9081은 개별 체결 원본 거래소로만 사용한다. OCX가 반환한 숫자형 구분값이나 공백을 임의로 특정 거래소에 할당하지 않는다.

- events.csv에는 헤더 없이 경로, T/B, 경로별 순번, 수신 UTC μs, KST 날짜, 기본 코드, 거래소 시각, 나머지 FID, 원본 키, 체결 9081 순서로 기록한다. 호가는 마지막 필드가 비어 있다. 상세 순서는 venues.hpp에 있다. 원본 부호와 빈 값을 보존한다.
- 체결은 종목, 거래소 시각(초), 절대가격, 절대수량별 발생 횟수를 비교한다. 동일 초 동일 가격의 복수 체결을 지우지 않는다. KRX와 NXT의 합계를 공식 통합과 비교한다. 개별 체결 고유 ID에 기반한 확정 판정은 아니다.
- 호가는 종목과 거래소 시각(초)별 마지막 양방향 스냅샷을 사용한다. 세 수신 시각의 차이가 500ms 이내일 때만 두 시장을 가격별로 합산하고 매도 오름차순·매수 내림차순 각 최대 10개 가격과 잔량을 비교한다. 한쪽이 비거나 비교할 시각이 없으면 제외 건수를 기록한다. 121·125 총잔량과 잔량 증감 필드는 원본에만 보관한다.
- 거래 시작·종료 경계, 시각 차이, 거래 정지, 유동성 부족도 차이를 만든다. 차이가 났다는 이유로 누락을 확정하거나 차이를 자동 보정하지 않는다.
- report.html은 종목별 결과, symbols.csv는 수량·건수, differences.csv는 불일치 후보, summary.json은 수신 원본 9081 분포와 서버 대조 결과다. MATCH는 비교 가능 표본의 일치, MISSING은 경로별 체결 또는 호가 미수신, DIFF는 차이 발견, INCONCLUSIVE는 비교 표본 부족 또는 출처 미확인이다. DB 대조는 경로별 저장 행 수, 종목별 체결 건수와 거래량 기준이다. DB가 같아도 시세가 일치한다는 의미는 아니다. 종료 코드 2는 보고서 확인이 필요함을 나타낸다.
- 샘플 보고서가 포함된 경우 sample-synthetic 폴더는 합성 데이터다. 실제 시장 수신과 구분한다.

## Mac에서 Spring과 일괄 재생

이 저장소의 전용 작업 트리 루트에서 최신 JAR를 빌드한 후 사용한다. replay_local.py는 이 프로젝트의 backend-verify, JDK 21, PostgreSQL 17, Python websockets 15.0.1을 사용한다. 작업 트리와 격리 DB 범위를 검증하고 임시 인증서, 합성 인증 정보, 루프백 포트를 만든다. 같은 임시 DB에서 Spring JAR를 재시작하고 재생 결과를 대조한 뒤 서버와 DB를 정리한다. 실제 계좌나 AWS 설정은 필요 없다.

```sh
python3 -B scripts/kiwoom-compare/replay_local.py /절대경로/compare_시작시각 --output build/venue/market-check
```

출력 폴더는 새 이름을 쓴다. first와 restart 하위의 report.html을 확인한다. 합성 캡처를 다시 만들려면 scripts/kiwoom-compare 폴더 안에서 다음을 실행한다.

```sh
mkdir -p ../../build/venue
clang++ -std=c++17 test_venues.cpp -o ../../build/venue/test
../../build/venue/test ../../build/venue/synthetic
python3 -B -m unittest discover
python3 -B relay.py ../../build/venue/synthetic/compare_1798592400000000 --output ../../build/venue/synthetic-report
```

## 선택 사항 · 장중 WSS 전송

시세 전송이 허용된 별도 서버에 이 브랜치의 JAR와 빈 검증 DB를 사용한다. 기존 DB에 연결하면 주문 설정을 꺼도 기존 주문 복구가 동작할 수 있다. 서버의 prod,google 운영 프로필 준비 후 다음을 설정한다.

```ini
MARKET_PROVIDER=kiwoom
MARKET_SERVER_SHARING_ENABLED=true
MARKET_COLLECTOR_ENABLED=false
MARKET_EXECUTIONS_ENABLED=false
ORDERS_LIVE_ENABLED=false
STOCK_MASTER_ENABLED=false
MARKET_COMPARE_ENABLED=true
MARKET_COMPARE_ADDRESS=127.0.0.1
MARKET_COMPARE_PORT=9443
```

- 서버에 MARKET_COMPARE_KEYSTORE(절대 경로 PKCS12)와 MARKET_COMPARE_PASSWORD를 주입한다. 다른 PC에서 보낼 때는 전용 사설망 주소와 해당 주소에 맞는 인증서를 지정하고 송신기만 접근을 허용한다. 공용 Ingress에는 열지 않는다.
- 서버와 송신기에 MARKET_COMPARE_ID(영문·숫자·밑줄·하이픈 1~48자), 서로 다른 신규 MARKET_COMPARE_TOKEN 및 MARKET_COMPARE_SECRET(각 URL-safe 43~128자)을 환경으로 주입한다. 예약 수집기 인증 정보를 재사용하지 않는다. 송신기에서 MARKET_COMPARE_WSS를 wss://전용호스트:9443/internal/kiwoom/compare/v1 로, MARKET_COMPARE_CA를 발급 CA PEM 경로로 지정한다. 파일이나 채팅에 토큰을 남기지 않는다.
- Windows 전용 Python 환경에서 아래 명령을 실행한다. 진행 중 폴더는 --follow, 종료된 폴더는 이 옵션을 뺀다. 보고서만 만들 때는 --send도 뺀다.

```bat
py -3 -m pip install -r requirements.txt
py -3 -B relay.py captures\compare_시작시각 --send --follow --output reports\run1
```

- HELLO는 세션과 10종목 목록을 전송한다. 서버는 거래소별 마지막 커밋 순번을 반환한다. BATCH는 경로별 최대 256행이다. 연결 장애 후에는 CSV 처음부터 순번을 검사하고 DB ACK 이후만 재전송한다. 완료 후 SUMMARY 응답으로 원본 집계와 대조한다. 송신기가 비정상 종료되면 같은 원본과 새 출력 폴더로 재실행한다. 원본을 수정하거나 과거 세션 ID를 재사용하지 않는다.
- V31에서 생성한 kiwoom_cursor와 kiwoom_minutes를 사용한다. kiwoom_batches에 원본을 저장하지 않는다. collector 값은 compare: 로 시작하며 세션·목록·경로별로 분리된다. 정규 실시간 피드와 기존 주문 경로에 발행하지 않는다. 장시간 녹화 시 DB와 로컬 디스크 여유를 먼저 확인한다. 비교는 S3 적재나 전 종목 서비스 배포와 별개다.
