상태: 구현·관련 테스트 완료, 릴리즈 범위 결정 대기 (fix/relay-keepalive-latency 위에 쌓음)
# fix/relay-per-ip-limits

## 배경
- 허브의 핸드셰이크 슬롯(전역 64)과 터널당 스트림(200)에 IP별 제한이 없어, 한 주소가 유휴 연결을 반복해서 열면 모든 플레이어의 새 접속이 `TOO_MANY_HANDSHAKES`로 막힐 수 있었다.
- 게임 서버는 모든 플레이어를 127.0.0.1로 보고 relay 로그에도 원격 주소가 없어 공격 주소를 찾을 수 없었다.

## 변경
- `RelayIpGuard`: 주소별 동시 핸드셰이크(8), 동시 스트림(16), 연결 속도(10초 30회). 유휴 주소는 2분 뒤 정리.
- `DirectRelayHub`: 게임·터널 포트 모두 공유 슬롯보다 먼저 주소별 검사. 거부 사유 `IP_RATE_LIMITED`/`IP_TOO_MANY_HANDSHAKES`/`IP_TOO_MANY_STREAMS`.
- 새 이벤트 `relay_ip_limited`(주소당 분당 1회, `remote` 포함). `stream_opened`/`stream_closed`에 `remote` 추가.

## 테스트
- `RelayIpGuardTest` 3개, `DirectRelayIpGuardTest` 3개(127.0.0.1 공격자와 ::1 정상 플레이어를 듀얼스택 허브로 구분): 유휴 핸드셰이크 독점, 스트림 상한과 1회 로그, 연결 폭주 제한에서 다른 주소가 정상 접속하는지 확인.
- 중계 관련 기존 테스트 포함 72개 통과.
- 미실행: 실제 외부 공격 트래픽, 대형 NAT(학교·PC방) 환경에서 한도가 충분한지.

## 다른 작업과 맞물리는 점
- `DirectRelay.kt`의 accept 루프를 바꿨다. 같은 파일을 만지는 브랜치와 병합 시 확인 필요.
- 원격 IP가 로컬 relay 로그 파일에 남는다(게임 바이트는 기록하지 않음).

## 릴리즈 노트
- 직접 중계 허브에 접속 주소별 제한을 추가했습니다. 한 주소가 연결을 쏟아내도 다른 플레이어의 접속이 막히지 않으며, 제한에 걸린 주소는 relay 로그에 기록됩니다.
