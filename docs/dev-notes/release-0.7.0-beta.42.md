상태: beta42 서명·게시 완료, CI47971741410 성공, iMac 관리웹 적용 완료
# 0.7.0-beta.42
- 포함: fix/agent-target-update (c67054f + 관리웹 측 재생성). release/0.7.0-beta.41 기반.
- 로컬: 중계 관련 90개, frontend, bootJar 통과.
- workflow_dispatch(skip_full_tests), 1차 성공, 공개 자산 9개, prerelease.
- 운영 적용(2026-12-08 02:44 UTC): iMac 관리웹 자동 확인 주기(6시간) 전이라 서명 자산을 updates/0.7.0-beta.42에 받아 SHA256 확인 후 active=beta.42, previous=beta.41로 바꾸고 관리 앱만 재시작. 런처 서명 검증 통과, 상주 게임호스트 유지.
- 미확인: Edward 노트북 터널 연결(적용 후 4분간 허브에 Edward 접속 없음, 노트북 온라인 여부 확인 불가).
