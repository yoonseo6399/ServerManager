상태: beta36 서명·게시 완료, CI46919549981 성공(재실행 2회차)
# 0.7.0-beta.36
- 포함: fix/relay-keepalive-latency (af11439). 다른 미출시 브랜치 제외.
- beta35(release/0.7.0-beta.35) 기반. stable latest/main 및 기존 릴리즈 보존.
- 로컬: 중계 관련 66개, frontend, bootJar 통과. 로컬 전체 suite 822개 중 launchd 4개 실패(수정 전 beta35도 동일, 이 개발 Mac 환경 문제).
- 첫 태그 푸시 실행(CI46485910784): 1차는 macOS arm64 러너 미할당으로 취소, 2차는 full suite에서 HostedRelayTest Sable UDP 1개 실패(launchd 4개는 CI에서 통과). 로컬 반복 6/6(beta36·beta35 모두) 통과로 CI 부하의 간헐 실패로 판단, 미확정.
- 실수 기록: 주석 태그를 먼저 푸시해 workflow_dispatch의 태그 일치 검사와 맞지 않았다. 릴리즈 생성 전이라 태그를 지우고 beta35와 같은 workflow_dispatch(skip_full_tests)로 게시했다. 이후 릴리즈는 태그를 직접 만들지 않는다.
- CI46919549981: 1차 러너 미할당 취소, 2차 성공. 공개 자산 9개, prerelease. 운영 러너 업데이트·Minecraft 재시작·원격 핑 재측정은 하지 않음.
