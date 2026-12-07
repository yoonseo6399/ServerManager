상태: beta41 서명·게시 완료, CI47791257419 성공(재실행 2회차)
# 0.7.0-beta.41
- 포함: fix/hub-self-and-remote-agent (a135667). release/0.7.0-beta.40 기반.
- 로컬: RunnerRelayModeTest 9개, 중계 관련 88개, frontend, bootJar 통과.
- workflow_dispatch(skip_full_tests). 1차 macOS 러너 미할당 취소, 2차 성공. 공개 자산 9개, prerelease.
- 운영 메모: Playground(Edward 노트북) 접속 불가는 설정 문제 — agentHost가 허브 내부 IP(192.168.45.110), 공유기 TCP 6400 포트포워딩 없음. iMac 관리웹과 맥미니 허브가 같은 공인 IP(1.236.169.2)를 써서 6700은 맥미니로 전달됨.
