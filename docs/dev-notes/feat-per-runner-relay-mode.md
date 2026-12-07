상태: 구현·중계 관련 테스트 완료, 전체 suite 확인 중 (release/0.7.0-beta.38 기반)
# feat/per-runner-relay-mode

## 목표 (사용자 결정)
- 중앙 허브는 하나(기존 relayRunnerId, 준비·전환 절차 유지).
- 실행기마다 접속 경로를 관리웹에서 선택: MANAGER(관리웹 경유) / HUB(중앙 허브 경유) / DIRECT(실행기 본인이 공개 포트로 직접).
- Sable UDP와 음성은 게임 경로를 따라간다(Sable은 같은 경로의 TCP 연결에 묶여 인증되므로 분리 불가).
- 채널 완전 분리: 선택한 경로만 열리고 다른 경로로는 접속되지 않는다.

## 변경
- `DirectRelayConfig.runnerModes` + `RelayMode`. 저장은 음성·UDP와 같이 revision에 묶인 `runner-modes.json`. settings.json은 예전 스키마 유지(롤백 가능). 이전 버전이 저장하면 기본값(모두 HUB, 꺼짐이면 MANAGER)으로 돌아간다.
- `modeOf`: 직접 중계 꺼짐 → 모두 MANAGER. 중앙 허브 자신은 DIRECT 지정 시 HUB로 취급(같은 컴퓨터).
- 경로 분리:
  - 중앙 허브 정책에는 HUB 실행기 서버만, DIRECT 실행기는 역할 "SELF" 허브를 직접 운영하며 자기 서버만 싣는다. 티켓도 같은 규칙(다른 경로의 허브 티켓 거부).
  - 에이전트 대상: HUB → 중앙 허브(활성·준비·퇴역), DIRECT → 자기 허브(relayHosts[id].agentHost, 기본 127.0.0.1), MANAGER → 빈 설정을 한 번 보내 터널을 멈춘다.
  - 관리웹 공유 포트(`openRelay`)와 관리웹 경유 Sable은 MANAGER 실행기만. 모드 변경 시 `applyRunnerModes`가 실행 중 서버를 즉시 재배치(관리웹 경유 기존 연결은 유지, 새 연결만 막음).
  - Sable 상태는 서버가 실제로 쓰는 경로에서 조회. DIRECT 실행기의 허브 포트를 예약 포트로 처리.
- 음성: MANAGER 실행기 서버의 음성 중계는 거부(관리웹 경로에 음성 중계 없음). DIRECT는 자기 공개 주소를 음성 클라이언트에 안내.
- DNS(Cloudflare 자동): 서버별 대상 = MANAGER → 게임 네트워크 targetHost, HUB → 허브 공개 주소, DIRECT → 실행기 공개 주소. 조회 실패 대상은 기존 레코드 유지 후 메시지로 알림.
- API `POST /api/admin/direct-relay/runner-mode {runnerId,mode,publicHost?}`(새 인증 필요), `view().modes`.
- UI: 직접 중계 설정에 "실행기별 접속 경로" 표(경로 선택, 공개 주소, DNS 대상, 문제 진단).

## 테스트
- RunnerRelayModeTest 7개: 기본 동작 호환, 경로별 정책·에이전트·DNS·티켓 분리, 허브 자신 처리, DIRECT 요건, 음성 제약, 재시작 유지·롤백 폴백, 꺼짐 시 MANAGER.
- DirectRelayManagerTest 종단 1개: DIRECT 서버는 자기 포트로만 접속되고 중앙 허브는 거부, HUB 서버는 허브로만.
- 중계·네트워크 관련 88개 통과. frontend 빌드 통과.
- 미실행: 실제 두 컴퓨터(맥미니 DIRECT·에드워드 MANAGER) 운영 시험, Cloudflare 실 DNS 갱신, Playwright UI.

## 주의
- MANAGER 서버의 DNS는 GameNetwork.targetHost를 가리킨다. 지금 targetHost가 허브 주소로 설정돼 있다면 관리웹 공인 주소로 바꿔야 한다.
- 모드 변경은 즉시 적용: 이전 경로(허브 터널) 접속은 끊길 수 있고 DNS 전환에 시간이 걸린다.

## 릴리즈 노트
- 실행기마다 플레이어 접속 경로를 관리웹 경유 / 중앙 허브 경유 / 직접 노출 중에서 고를 수 있습니다. 선택한 경로만 열리며, Sable UDP와 음성도 같은 경로를 따릅니다.
- Cloudflare 자동 DNS가 서버마다 선택한 경로의 주소로 레코드를 맞춥니다.
