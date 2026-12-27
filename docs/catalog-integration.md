# 종목 마스터와 WTS 통합 검증

로컬 통합 브랜치 `test/mvp-catalog-compat`에서 회원, 계좌, 시세, 가상 주문, 주문 원장과 [종목 검색 PR #17](https://github.com/jungle4team/backend/pull/17)의 `60dd26b`를 함께 검증했다. 기존 DB 안에서 새 스키마 두 개를 사용했다. 운영 배포나 기존 스키마 업그레이드는 검증 범위에서 제외했다.

| 구분 | 통합 서버 | 녹화 시연 서버 |
| --- | --- | --- |
| 스키마 | `wts_mvp_17_1227` | `wts_mvp_17_replay_1227` |
| Flyway | `db/migration` V1~V8 | `db/replay` V1~V2 |
| 검증 대상 | 회원·계좌, 종목 검색, 분봉, 주문·체결 원장, 알림 | 녹화 체결·호가, 가상 계좌·주문, 알림 |
| 대표 API | `GET /api/stocks?query=0001A0` | `GET /api/demo/state` |

## 재현

백엔드 루트에서 실행한다. JDBC 연결의 `currentSchema`와 Flyway의 대상은 항상 같은 스키마로 지정한다. 기존 `public`의 V1 체크섬이 현재 파일과 다르므로 아래 설정을 생략한 채 기존 DB에 마이그레이션을 적용하지 않는다. 이번 검증에서는 이력을 수정하지 않았다.

아래 명령은 적재된 종목을 재사용한다. 빈 스키마를 새로 만들 때는 처음에만 `--stock.master.enabled=true`로 실행해 공개 마스터를 받는다.

```sh
./gradlew bootJar
java -jar build/libs/backend-0.0.1-SNAPSHOT.jar \
  --server.address=127.0.0.1 --server.port=18083 --spring.profiles.active=local \
  '--spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/stock?currentSchema=wts_mvp_17_1227' \
  --spring.flyway.schemas=wts_mvp_17_1227 --spring.flyway.locations=classpath:db/migration \
  --stock.master.enabled=false --market.websocket.enabled=false --kis.keys-file=
```

녹화는 별도 프로세스로 실행한다. 아래 녹화 파일은 로컬 검증용이다. 시연 프로필은 JPA 회원 테이블과 실계좌 인증, 종목 동기화 및 검색을 사용하지 않는다. 가상 잔액은 서버 재시작 시 초기화된다.

```sh
DEMO_TAPE="$PWD/../kis-market-probe/runs/legacy_20261224/demo-wts.jsonl" \
java -jar build/libs/backend-0.0.1-SNAPSHOT.jar \
  --server.address=127.0.0.1 --server.port=18081 --spring.profiles.active=local,demo,mock-orders \
  '--spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/stock?currentSchema=wts_mvp_17_replay_1227' \
  --spring.flyway.schemas=wts_mvp_17_replay_1227 --spring.flyway.locations=classpath:db/replay
```

## 확인 결과

- 공개 마스터에서 KOSPI 2,140건과 KOSDAQ 1,842건을 적재했다. 보통주, 우선주, ETF, 영문 포함 코드 검색과 잘못된 요청의 400, 미인증 계좌 접근의 401을 확인했다.
- 종목 검색 테스트는 연결된 스키마에서 구조를 복사한 임시 테이블을 쓴다. `0001A0`이 시세 키와 가상 주문 초안까지 유지되는지 확인했다.
- 트랜잭션 안에서 실계좌 소유자 일치, 타인 계좌·모의계좌·연결 해지 계좌 차단과 해지 후 기존 건의 결과 반영을 확인하고 롤백했다.
- 녹화 서버에서 계좌와 종목 검색 API가 노출되지 않는 것을 확인했다. 프론트 개발 서버의 프록시를 통해 [시연 검증](replay-wts.md)을 실행했다. 가상 매수·매도 각 1건 체결, 미체결 1건 취소, 중복 제출 방지, 잔액과 알림을 확인했다.
- 실제 한투 인증, 실전 주문 전송, 실시간 개인 체결 통보, 브라우저 조작과 지연 시간 측정은 이번 검증에 포함하지 않았다.
