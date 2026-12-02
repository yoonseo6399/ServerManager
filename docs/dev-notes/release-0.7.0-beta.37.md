상태: beta37 서명·게시 완료, CI46924110503 성공
# 0.7.0-beta.37
- 포함: fix/relay-per-ip-limits (15f3604, fix/relay-keepalive-latency 위). 다른 미출시 브랜치 제외.
- release/0.7.0-beta.36 기반. stable latest/main 및 기존 릴리즈 보존.
- 로컬: 중계 관련 72개(새 IP 제한 6개 포함), frontend, bootJar 통과. 로컬 전체 suite 827개 중 launchd 4개 실패(beta35와 동일한 개발 Mac 환경 문제).
- workflow_dispatch(skip_full_tests)로 게시, 태그는 CI가 생성. 공개 자산 9개, prerelease.
- 미실행: 실제 외부 공격 트래픽, 대형 NAT 환경의 한도 적정성, 운영 러너 업데이트 후 확인.
