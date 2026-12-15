상태: 배포 전 최종 확인 완료 (실제 428 재인증·루프백 중계 상태 변화 검증), 격리 E2E 통과 (로컬 브랜치, 미커밋·미푸시). 리뷰 대기
# feat/agent-cli
- 변경 요약: 소유자 발급 단기·범위 제한·폐기 가능 에이전트 자격 증명, 읽기 전용 `/api/agent/v1` (별도 bearer 체인, 기본 OFF), JSON CLI `scripts/sm-agent`, ZIP 가져오기 dry-run.
  2차: 'AI 비서·에이전트' 화면의 발급·폐기 UI (패스키 재인증/CSRF/소유자, 실행기 진단 프리셋, 토큰 1회 표시), `runners list`에 배정 서버 상태·정제된 중계 진단(`relay`) 추가 (새 엔드포인트 없음), CLI `runners status <id>` (클라이언트 측 필터).
- 영향 파일: 신규 `agentcli/*`, `frontend/src/AgentCliSettings.tsx`, `frontend/agent-cli-tests/`, `frontend/playwright.agent-cli.config.ts`, `scripts/sm-agent`, `scripts/test-agent-cli-live.sh`, `docs/AGENT-CLI.md`, 테스트. 수정 `Security.kt`, `Application.kt`, `application.properties`, `DirectRelayManager.kt` (읽기 전용 `diagnostics()` 추가), `frontend/src/Auth.tsx` (패널 마운트).
- 테스트: AgentCliAccessTest 5, DirectRelayManagerTest 21, RunnerRelayModeTest 10, 보안 MockMvc 7종 통과. `scripts/test-agent-cli-live.sh` 격리 HTTPS E2E 통과 (가상 WebAuthn, 실제 runner 프로세스). 전체 스위트는 미실행.
- 최종 확인: `scripts/test-agent-cli-live.sh real-reauth` (가로채기 없음, 5분 경과 후 서버가 428 → 가상 패스키 재assertion(signCount 증가) → 재시도 200), DirectRelayManagerTest `agent diagnostics follow live loopback link state changes` (127.0.0.1 실제 hub/agent: CONNECTED → hub 종료 시 UNREACHABLE+사유 → 재시작 CONNECTED → 동의 철회 시 링크 철회).
- 미검증: 실제 Edward 기기·운영 배포·실제 소유자 패스키, 실제 runner 프로세스 사이의 중계 (relay 상태 변화는 같은 JVM 안의 루프백 hub/agent로만 검증), 리버스 프록시 경유.
- 릴리즈 노트: 진단 에이전트용 읽기 전용 CLI(sm-agent)와 소유자 발급 화면(실행기별 단기 토큰, 기본 꺼짐)을 추가했습니다.
