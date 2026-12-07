상태: beta40 핫픽스 서명·게시 완료, CI47776433680 성공
# 0.7.0-beta.40
- 포함: fix/sable-status-recursion. release/0.7.0-beta.39 기반.
- 원인: beta.39 sableStatus → routes() → manager.list() → view() → sableStatus 무한 재귀. 운영 관리웹에서 요청·예약 작업 모두 StackOverflowError, 서버 목록·실행기 업데이트 요청 실패.
- 로컬: 회귀 테스트(이전 동작에서 실패 확인) 포함 중계·런타임 관련 94개, frontend, bootJar 통과.
- workflow_dispatch(skip_full_tests)로 게시, 공개 자산 9개, prerelease.
