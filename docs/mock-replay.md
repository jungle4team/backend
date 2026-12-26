# 휴장일 가상 주문 서버

`MockReplayMain`은 별도 JVM에서 실행하는 로컬 시연용 서버다. 파일 하나와 가상 계좌 하나만 사용한다. 실제 시세·주문 접속 경로와 운영 데이터베이스를 사용하지 않는다. 플레이어와 주문 엔진이 같은 시계를 공유한다.

## 실행

Java 21에서 로컬 녹화 파일을 준비한다. 아래 명령은 전용 테스트 토큰과 가상 계좌 UUID를 새로 만든다. 같은 테스트 세션의 호출 측에만 두 값을 전달한다. 한투 접속키나 실제 계좌번호는 사용하지 않는다.

```sh
./gradlew --offline bootJar
export MOCK_ORDER_TOKEN="$(uuidgen)"
export MOCK_ACCOUNT_ID="$(uuidgen)"
java -Dloader.main=com.stock.api.order.mock.MockReplayMain \
  -cp build/libs/backend-0.0.1-SNAPSHOT.jar org.springframework.boot.loader.launch.PropertiesLauncher \
  ../kis-market-probe/runs/legacy_20261224/demo.jsonl 18081 "$MOCK_ACCOUNT_ID" 1000000
```

서버는 127.0.0.1에서 일시 정지 상태로 시작한다. 표준 입력에 `1`, `2`, `5`를 입력해 배속을 설정하고 `pause`로 정지한다. `quit` 또는 입력 종료 시 서버를 닫는다. 초기화하려면 프로세스를 종료하고 새 UUID와 토큰으로 시작한다. 잔고와 주문은 메모리에만 남는다.

## 호출과 검증

백엔드는 `MockOrderClient(port, token)`을 `OrderGateway`와 `VirtualBalanceReader`로 사용한다. 주문 거래일은 녹화 파일의 한국 거래일과 같아야 한다. 주문이 열린 동안 서버가 해당 종목의 체결·호가 구독을 유지한다. 화면에서 같은 데이터를 보고 주문하려면 같은 재생 공급자를 받는 `MockOrderServer` 생성자를 사용하고, 해당 세션의 호가를 `onBook`에 전달한다. 별도 프로세스의 콘솔과 브라우저 재생 제어를 동기화하는 작업은 C 연동 범위다.

```sh
env -u KIS_LIVE_QUOTE_FILE KIS_DEMO_TAPE="$PWD/../kis-market-probe/runs/legacy_20261224/demo.jsonl" \
  ./gradlew --offline test --tests 'com.stock.api.order.*'
```

12월 24일 녹화 시작 시 삼성전자 1주를 183,400원에 매수하면 첫 유효 매도호가 183,300원에 체결되고 100만원 중 816,700원이 남는다. 표시 잔량에 따른 부분 체결과 수수료는 이 시연에서 생략한다.
