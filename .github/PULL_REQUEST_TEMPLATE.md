<!-- PR 제목 형식: [태그] 작업 내용
PR 생성 후 브랜치 접두사로 태그 자동 추가 (feat/login → [feat])
feature → feat · bugfix/hotfix → fix · 기존 태그 유지
접두사가 목록에 없으면 제목에 태그 직접 입력
예시: [feat] 구글 로그인 API 추가
feat 기능 · fix 버그 · refactor 구조 개선 · docs 문서 · test 테스트
style 코드 형식 · perf 성능 · ci 자동화 · chore 설정 및 기타
-->

## 관련 이슈
<!-- Closes #123 / Refs jungle4team/backend#123 -->

## 작업 내용
<!-- Spring Boot · PostgreSQL · 한투 API 변경점과 이유 -->

## 테스트
<!-- ./gradlew build · API 응답과 예외 케이스 -->
<!-- 한투 연동은 모의투자로 확인. 호출 한도와 주문 우선 처리, 중복 제출 차단, 응답 지연 시 접수 상태 조회. 인증 변경 시 다른 회원 데이터 접근 차단 확인. -->

## 리뷰 포인트
<!-- 중점적으로 볼 부분 · 선택 -->

## 체크리스트
<!-- 해당 없는 항목 삭제 -->
- [ ] 코드·로그·캡처에서 민감 정보 제외
- [ ] API 변경 시 Swagger와 공통 응답 형식 확인
- [ ] DB 변경 시 Flyway 마이그레이션 추가
- [ ] 다른 레포에 영향이 있으면 담당자에게 공유
