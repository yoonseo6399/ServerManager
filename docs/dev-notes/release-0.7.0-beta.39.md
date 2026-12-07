상태: beta39 서명·게시 완료, CI47773603082 성공
# 0.7.0-beta.39
- 포함: feat/per-runner-relay-mode (c3a53eb). 다른 미출시 브랜치 제외.
- release/0.7.0-beta.38 기반. stable latest/main 및 기존 릴리즈 보존.
- 로컬: 중계·네트워크 88개(새 8개 포함), frontend, bootJar 통과. 전체 852개 중 launchd 4개 실패(기존 환경 문제).
- workflow_dispatch(skip_full_tests)로 게시, 태그는 CI가 생성. 공개 자산 9개, prerelease. 1차 시도에 러너 할당.
- 미실행: 두 컴퓨터 실제 운영, Cloudflare 실 DNS 갱신, Playwright UI, 운영 관리웹·실행기 업데이트.
