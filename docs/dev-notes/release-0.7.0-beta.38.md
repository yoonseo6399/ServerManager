상태: beta38 서명·게시 완료, CI47655840257 성공
# 0.7.0-beta.38
- 포함: feat/runner-java-selection (a5da3f1). 다른 미출시 브랜치 제외.
- release/0.7.0-beta.37 기반. stable latest/main 및 기존 릴리즈 보존.
- 로컬: 새 테스트 17개, frontend, bootJar 통과. 전체 844개 중 launchd 4개(기존 환경 문제)와 DirectRelayTest 1개(단독 5/5 통과, 부하 간헐) 실패.
- workflow_dispatch(skip_full_tests)로 게시, 태그는 CI가 생성. 공개 자산 9개, prerelease. 1차 시도에 러너 할당.
- 미실행: 다른 Java로 실제 Minecraft 실행, Windows 탐색 경로 실기, Playwright UI, 운영 관리웹·실행기 업데이트.
