상태: 로컬 커밋 완료(푸시·릴리즈·배포 안 함) · Windows 미실행
# fix/host-endpoint-pid-reuse (기준: v0.7.0-beta.55 e2fe61d)

## 증상 (Edward 12/18)
HOST_UNREACHABLE_WITH_LIVE_GAME. host/endpoint.json의 포트는 닫혀 있고 PID 7052는 WidgetService가 재사용(시작 시각 다름), 라이브 게임 0.

## 원인 (재현 테스트로 확인)
HostLifecycle.preflight의 IOException 분기와 실제 시작 경로(RunnerAgent.initHost, 데스크톱 HostedLocalGamesService.attach,
macOS spawnDetached 사전 확인)가 endpoint PID의 "살아 있음"만 봤음. endpoint에는 호스트 시작 시각(startMillis)이 기록되는데
replaceIfIdle·waitForEndpoint만 사용. 수정 전 beta.55 코드: 재사용 PID 케이스 preflight가 (false, HOST_UNREACHABLE_WITH_LIVE_GAME),
실제 `server-manager.jar --runner`도 같은 이유로 시작 중단.

## 변경
- HostLifecycle.endpointHostMayBeAlive: PID가 살아 있고, (endpoint 시작 시각 없음 || OS 시작 시각 불명 || 둘이 같음)이면 보호.
  두 시작 시각이 모두 알려져 있고 다를 때만 재사용으로 판단.
- preflight, RunnerAgent.initHost, HostedLocalGamesService.attach, spawnDetached(macOS) 네 곳이 같은 판정 사용.
- liveGames 보호(게임 PID+시작 시각, 읽을 수 없는 state는 보호)는 그대로. 어떤 프로세스도 종료하지 않음.
  서명·준비 확인·롤백·실패 버전 기록·버전 번호·workflow 변경 없음.

## 테스트 (macOS)
- HostEndpointReuseTest(6), HostEndpointIdentityTest(1), RunnerEndpointReuseTest(1: 실제 bootJar --runner, 일회용 identity,
  관리 서버 127.0.0.1:9) + 기존 호스트·실행기·업데이트 스위트 14개 통과. test-update-rollback.py 통과.
- 미실행: Windows(실제 WidgetService·WMI 호스트), 전체 테스트, 실제 관리 서버.

## 릴리즈 노트 초안
- 오래된 상주 서비스 기록의 PID를 다른 프로그램이 재사용하면 실행기가 시작을 거부하던 문제를 수정했습니다.
