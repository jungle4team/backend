# 로그인 회원용 음성 중계

기준은 [AI #60](https://github.com/jungle4team/ai/pull/60)과 [프론트 #78](https://github.com/jungle4team/frontend/pull/78)이다. 백엔드는 세션 생성과 양방향 텍스트 이벤트를 중계한다. 마이크 오디오는 브라우저와 OpenAI 사이의 WebRTC에서 처리한다. 음성 중계가 매매 요청을 실행하거나 증권 계좌 접근 권한을 부여하지 않는다.

## 브라우저 계약

| 경로 | 요청 | 응답 |
|---|---|---|
| GET /__jay/voice | 세션 쿠키, X-Jay-Voice 값 1. Origin은 생략 가능 | AI JSON 원문. 예시 {"limit":120} |
| POST /__jay/voice | 세션 쿠키, 정확한 Origin, X-Jay-Voice 값 1, X-CSRF-TOKEN, Content-Type application/sdp. 본문은 SDP 원문 최대 65,536바이트 | AI JSON 원문. sdp와 limit 또는 기존 오류 상태와 error 필드 |
| WS /__jay/voice/events | 같은 세션과 허용 Origin. 연결당 독립된 AI 소켓 | 양방향 텍스트 메시지. 브라우저 입력은 메시지당 16,384 코드 포인트 이내 |

- 인증은 기존 가입·필수 동의 세션을 재사용한다. GET /api/auth/me의 data.csrfToken을 POST 직전에 사용한다. 로그인이 없으면 401, 필수 동의 또는 CSRF 오류는 403이다. CSRF_INVALID이면 회원 상태만 갱신하고 같은 SDP를 자동 재전송하지 않는다.
- 쿼리 문자열을 사용하지 않는다. 선택 헤더 X-Jay-Voice-Connection-Id는 POST에서 지정한 경우만 전달한다. 영문·숫자와 마침표, 밑줄, 물결표, 하이픈 1~256자를 허용한다. #60은 이 헤더 없이도 동작한다.
- 누락되거나 잘못된 Origin과 잘못된 X-Jay-Voice는 403이다. GET에서만 Origin을 생략할 수 있다. SDP가 비어 있으면 400, 너무 크면 413, 잘못된 미디어 타입은 415다. AI의 JSON 응답을 추가로 감싸지 않는다. 상위 응답 최대 크기는 256 KiB다. 리다이렉트나 JSON이 아닌 응답은 502, 상위 시간 초과는 504다.
- 유료 세션이 반복해서 열리지 않도록 POST를 제한한다. 회원당 동시에 1건이며 겹치면 409, 1시간에 10번을 넘으면 429다. AI가 오류로 답했거나 AI에 연결하지 못한 시도는 횟수에서 뺀다. 결과를 확인하지 못한 시도는 센다.
- AI가 멈춰도 시세·거래 요청이 밀리지 않도록 GET·POST와 이벤트 연결 준비를 서버 전체에서 동시에 20건까지만 처리한다. 넘으면 HTTP는 503, WebSocket은 1013으로 바로 끝낸다. GET의 상위 대기 시간은 5초, POST는 30초다.
- 이벤트 연결은 회원당 3개까지다. 네 번째 탭은 1013으로 닫고 기존 탭은 유지한다. 위 거절 응답에는 화면에 보여 줄 error 필드가 있다(HTTP만).
- 제한은 백엔드 메모리에서 센다. 재시작하면 초기화되고, 백엔드를 2개 이상으로 늘리면 인스턴스마다 따로 적용된다.
- WebSocket에서 로그아웃과 세션 무효화 시 양쪽 연결을 종료한다. 유휴 중에도 초 단위로 세션을 재확인한다. 이벤트 연결 상한은 180초다. AI #60의 준비 45초와 세션 120초가 그 안에 들어간다. 하나의 탭을 닫아도 다른 탭의 세션을 종료하지 않는다.
- 서버는 HTTP와 WebSocket에 공유 Bearer를 붙이고 목적지에서 Host를 결정한다. 브라우저의 Authorization, Cookie, CSRF 및 전달 헤더를 AI로 복사하지 않는다. URL이나 로그에 키, SDP, 음성 이벤트 본문을 기록하지 않는다.

## 구성

기본값은 VOICE_RELAY_ENABLED=false이며 중계 경로가 등록되지 않는다. 운영에서는 prod,google 프로필과 아래 값을 사용한다. 기능을 활성화한 채 목적지·Origin·토큰이 잘못되면 기동을 중단한다.

| 환경변수 | 값 |
|---|---|
| VOICE_RELAY_ENABLED | true |
| VOICE_AI_URL | http://ai.jay-load.svc.cluster.local:8000 또는 동일 주소의 HTTPS |
| VOICE_ALLOWED_ORIGIN | https://just-say.me |
| VOICE_BACKEND_TOKEN | AI와 동일한 Secret 값. Bearer 접두사 제외. URL-safe 무작위 32바이트 이상 권장 |

로컬 테스트에서는 local 프로필과 명시적인 포트를 포함한 localhost 또는 127.0.0.1 주소를 사용한다. AI #60에서 backend 모드의 허용 Host·Origin을 이 값에 맞춰야 한다. OPENAI_API_KEY는 AI 서버에서만 읽는다. 운영 Secret과 ALB는 인프라 저장소의 review/voice에서 별도로 검토한다.

## 검증 및 경계

VoiceRelayTest는 실제 루프백 Spring과 별도 Tomcat 모의 AI 서버를 연결한다. 설정 조회·SDP 바이트·오류·CSRF·쿠키 격리·이벤트 조각 재조립·동시 탭·로그아웃 전파를 검사한다. VoiceProductionTest는 운영 프로필의 미인증 접근과 Origin 차단을 검증한다. 실제 Google 인증, 공급자 호출, 마이크, 운영 DNS·ALB·EKS 연결은 포함하지 않는다.

#19 Sideband의 요청 간 동일 AI 프로세스 연결은 별도 과제다. 이 브랜치는 #60과 기존 ClusterIP 두 Pod를 기준으로 한다. 배포 전에는 개발 브랜치 외에 실제 릴리스 이미지에 음성 UI, CSRF 처리, AI 인증 코드와 Spring 경로가 각각 포함됐는지 확인한다.
