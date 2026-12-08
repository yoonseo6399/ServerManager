상태: 구현·중계 관련 테스트 완료, 릴리즈 대상
# feat/remote-relay-consent
- 요청: 중계(공개 포트) 허용을 실행기에서 설정하지 않고 관리웹에서 관리자가 쉽게 켜고 끄기.
- 관리웹: 실행기별 접속 경로 표에 "중계 허용" 토글. `POST /api/admin/direct-relay/consent {runnerId,allowed}` — 소유자 계정(/api/admin/**) + 5분 내 패스키 재인증(freshDesktop), 요청 감사 기록.
- 실행기: `relay-consent-set` 수신 시 자기 consent 파일에 기록(source=manager:<계정>), 결과(relay-consent-result)와 상태(relay-consent)를 보고. 끄면 운영 중인 허브를 즉시 닫는다. 상주 게임호스트 경로도 같은 메시지로 처리.
- 소유자 잠금: 실행기 환경 변수 `RUNNER_RELAY_CONSENT_LOCAL_ONLY=true`이면 관리웹 변경을 실행기가 거부하고 표에 "로컬 전용으로 잠금" 표시. `RUNNER_TCP_RELAY_ENABLED=true`로 강제 허용된 실행기는 관리웹에서 끌 수 없다.
- 호환: 새 필드 localOnly는 false면 생략(이전 관리웹 파싱 유지). 이전 실행기는 명령을 모르므로 8초 뒤 업데이트 안내.
- 테스트: RelayConsentRemoteTest 2개, DirectRelayManagerTest 종단 2개(관리웹에서 켜면 허브가 열리고 끄면 즉시 닫힘, 로컬 전용 잠금 거부). 중계 관련 94개 통과.
- 보안 변화: 관리웹 소유자 계정이 등록된 실행기 컴퓨터의 공개 포트를 열 수 있게 된다. 이를 원치 않는 실행기 소유자는 로컬 전용 잠금을 쓴다.
