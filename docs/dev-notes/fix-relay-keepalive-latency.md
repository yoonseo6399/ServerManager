상태: 수정·관련 테스트 완료, 0.7.0-beta.36 릴리즈 대상
# fix/relay-keepalive-latency

## 증상
- 직접 중계(DRP1)로 접속하면 spark 기준 플레이어 핑이 중앙값 74~103ms, 최대 330ms. 같은 서버에 직접 접속하거나 회선 RTT(TCP 20~28ms)로 보면 정상. MSPT 28로 서버 부하 아님.
- `relay-host.jsonl`에 `endpoint_slow_write`(32KiB 1~2초)가 여러 스트림에서 동시에 기록됨.

## 원인
- 허브가 받은 플레이어 소켓과 터널 소켓에 `TCP_NODELAY`가 없어 Nagle이 켜져 있었다. 청크 데이터가 ACK 대기 중이면 뒤따르는 작은 keepalive가 ACK(클라이언트 지연 ACK 포함)까지 보류된다. Minecraft(Netty)는 NODELAY를 켜므로 직접 접속은 영향이 없다. 에이전트 쪽은 이미 켜져 있었다.
- `SecureChannel.writeFrame`이 `synchronized` 안에서 블로킹 소켓 쓰기를 해 JDK 21 virtual thread의 carrier를 고정(pinning)했다.

## 변경
- `DirectRelayHub`: 플레이어 소켓·터널 소켓 `tcpNoDelay=true`.
- `SecureChannel.writeFrame`: `ReentrantLock`으로 교체.
- `TcpRelayPeer`(WSS 중계 경로) 수락·연결 소켓, `RunnerGateway.relayPlayer` 플레이어 소켓 `tcpNoDelay=true`.
- 테스트 `DirectRelayLatencyTest`: 대용량 스트리밍+이동 패킷 중 keepalive RTT, 허브 플레이어 소켓 NODELAY 확인.

## 테스트
- 수정 전: `DirectRelayLatencyTest`의 NODELAY 검사 실패 확인. 수정 후 통과.
- 관련 테스트: DirectRelay*(Test/Manager/Process/Latency), RelayIo, TcpRelayPeer, Sable, VoiceChat, RelayDiagnostics, RunnerGateway, RunnerTcpRelay 66개 통과.
- 미실행: 실제 원격 회선 지연 환경에서의 핑 재측정(루프백은 ACK가 즉시라 Nagle 지연이 재현되지 않음, dummynet은 root 필요). 배포 후 spark 핑으로 확인 필요.

## 릴리즈 노트
- 직접 중계 접속 시 게임 핑이 실제 회선보다 수십~수백 ms 높게 나오던 문제를 고쳤습니다. 중계 허브의 플레이어·터널 소켓에서 Nagle 지연을 끕니다.
