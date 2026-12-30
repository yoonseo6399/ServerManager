상태: 구현·검증 완료, 사용자 검토 대기 (로컬 커밋만 있음 · 푸시·배포·릴리즈 없음)
# fix/program-health-20261227 — 프로그램 건강성 패치 노트

- 기준: 게시된 `v0.7.0-beta.59`(`42e61b4`). 제품 코드의 마지막 커밋은 `c219169`, 시험의 마지막 커밋은 `74f2999`다.
- 크기: 이 노트를 빼고 커밋 20개, 파일 160개, +3,718/−635줄. 이 중 제품 코드는 파일 85개, +1,325/−467줄이고 나머지는 시험이다.
- 운영 중인 관리웹·실행기·상주 서비스·게임 서버와 그 데이터는 읽기만 했고 바꾸지 않았다.
- 2026-12-31에 고친 판이다. 첫 판(`39dd105`)은 다른 브랜치와 합친 상태의 시험 결과 하나를 잘못 적었다(5.3절). 주로 2, 5.1, 5.3, 8, 9절이 바뀌었다.

이 문서에서 **관리웹**은 웹 화면을 제공하는 앱, **실행기**는 게임이 도는 컴퓨터에 설치한 프로그램, **상주 서비스**는 게임 프로세스를 소유하는 `--game-host` 프로그램이다. `Bootstrap`은 관리웹을, `RunnerBootstrap`은 실행기를 켜고 업데이트를 적용하는 감독 프로그램이다.

목차: 1 요약 · 2 적용하기 전에 알아야 할 것 · 3 고친 문제 · 4 동작·저장·복구 계약 · 5 시험 결과 · 6 확인하지 못한 것 · 7 한계와 바꾸지 않은 것 · 8 다른 작업과 맞물리는 점 · 9 결정이 필요한 것 · 10 다시 확인하는 방법 · 11 릴리즈 노트 후보 · 부록 커밋별 파일

## 1. 요약

프로그램 전체를 읽고 세 종류의 문제를 고쳤다. 새 기능은 없고, 저장 파일의 형식도 그대로다.

- **한 곳의 고장이 전체를 멈추는 문제.** 예를 들어 서버 하나의 설정 파일이 깨지면 관리웹 전체가 시작하지 않았다.
- **끊긴 뒤 스스로 돌아오지 못하는 문제.** 예를 들어 네트워크가 바뀌어 소리 없이 끊긴 실행기 연결은 그대로 남아 있었다.
- **파일이 계속 쌓이는 문제.** 업데이트할 때마다 약 90MB가 남아, 작업한 Mac의 실행기 폴더에는 5GB가 쌓여 있다.

실제 프로그램을 띄워 강제 종료, 연결 끊김, 파일 손상을 일으키는 시험 6개를 만들었다. beta.59는 이 중 5개를 통과하지 못했고, 이번 버전은 6개를 모두 통과했다. 자동 시험 955개와 브라우저 시험 134개도 모두 통과했다. 모드가 없는 진짜 마인크래프트 서버로도 시작부터 강제 종료, 재시작, 저장까지 확인했다. 정해야 할 것은 9절에 모았다.

## 2. 적용하기 전에 알아야 할 것

1. **이 버전의 실행기는 시작할 때 예전 파일을 지운다.** 작업한 Mac의 지금 상태로 계산하면 다음이 지워진다.
   - 실행기의 `updates` 폴더 56개 중 53개, 4.7GB. 남는 것은 beta.55, beta.56, beta.59다. 실제 정리 함수를 이름만 복사한 빈 폴더에 돌려 확인했다.
   - 게임 서버 한 대의 중단된 종료 복사본(`stopped-snapshots/.capturing-*`) 2개, 30.8GB. 11월 13일과 14일에 복사가 중간에 끊긴 것이다. 원본 서버 폴더와 완성된 복사본은 지우지 않는다. 남겨야 한다면 적용하기 전에 다른 곳으로 옮겨야 한다.
2. **`Bootstrap` 수정은 새 설치 패키지로만 적용된다.** JAR 업데이트로는 `Bootstrap`이 바뀌지 않는다. JAR만 업데이트하면 4.1절의 동작만 빠지고 나머지는 모두 적용된다.
3. **이 브랜치만 릴리즈하면 beta63의 Discord 기능이 빠진다.** beta63(`25ab632`)과 합쳐야 한다. 충돌 없이 합쳐지고, 합친 상태로도 시험을 통과한다(5.3절). 8절의 `fix/runner-suspend-recovery`에 이미 합쳐져 있다. beta63 뒤에 더해진 Discord 변경은 거기에도 없다(9절 1번).
4. **실행기가 꺼진 사이에 게임이 끝나면 그 서버를 다시 시작할 수 없다.** beta.59에도 있는 문제이고, 이 브랜치에는 그 해결이 없다. 필요한 것은 두 가지다.
   - `a18ee08`(`fix/host-exit-reconciliation-20261225`): 실행기가 돌아온 뒤 종료를 확인한다. 이것만 합치면 부족하다. 이 브랜치, beta63, `a18ee08`을 합친 프로그램에서 '정지됨'이 뜬 직후 시작을 누르면 5번 중 4번 `EXIT_UNACKED` 오류로 실패했다. 그중 2번은 15초쯤 뒤에 다시 눌러 봤지만 같은 오류였다.
   - `373802a`(`fix/runner-suspend-recovery`): 위 셋을 합치고 이 오류까지 고쳤다. 그 프로그램은 같은 시험을 3번 모두 통과했다.
5. **beta63에서 에이전트 토큰을 저장한 뒤 beta.59로 되돌리면 관리웹이 시작하지 않는다.** beta63은 토큰 파일에 `discord` 항목을 더 저장하는데, beta.59는 이 항목을 읽지 못하고 종료한다(실제 JAR로 확인). beta.55와 beta.56도 토큰 형식이 beta.59와 같아 그럴 것으로 보인다. 이 브랜치만 적용한 버전은 그런 파일을 `credentials.json.damaged`로 옮기고 시작하며, 토큰은 새로 발급해야 한다.

## 3. 고친 문제

Kotlin 파일은 `src/main/kotlin/local/servermanager/`, Kotlin 시험은 `src/test/kotlin/local/servermanager/`, 화면은 `frontend/src/` 아래에 있다. 커밋별 전체 파일 목록은 부록에 있다.

### 3.1 실행 중인 게임, 콘솔, 종료 처리 — `6a59f7e`

1. **로그를 쓸 수 없으면 서버 관리가 멈췄다.** 디스크가 가득 차거나 폴더 권한이 없으면 게임 출력을 읽는 작업이 끝나, 서버가 종료돼도 알 수 없고 파일 인계와 알림도 오지 않았다. 이제 계속 읽으면서 5초마다 다시 써 보고, 빠진 줄 수를 로그에 남긴다.
2. **상주 서비스와의 연결이 한 번 끊기면 콘솔과 종료가 보이지 않았다.** 관리웹이나 실행기를 다시 시작할 때까지 그랬다. 이제 2초마다 확인해 같은 게임에 다시 붙고, 마지막으로 받은 줄 다음부터 이어 간다.
3. **읽기를 멈춘 관리 프로그램이 게임까지 멈출 수 있었다.** 상주 서비스가 콘솔 줄을 다 보낼 때까지 기다렸기 때문이다. 이제 대기열이 차면 그 연결만 끊고 게임은 계속 돈다.
4. **Mac이 절전에서 깨어나면 상주 서비스가 정상 연결을 만료된 것으로 처리했다.** 이제 절전한 시간을 세지 않는 시계로 잰다.
5. **강제 종료가 통하지 않는 경우가 있었다.** 상주 서비스가 다시 시작됐거나 답하지 않을 때였다. 이제 PID와 시작 시각이 모두 같은 프로세스를 직접 종료한다.
6. **저장이 60초를 넘기면 재시작이 취소돼 서버가 꺼진 채로 남았다.** 이제 실제로 끝날 때까지 기다렸다가 시작한다. 도중에 강제 종료하거나 종료 제한 시간을 넘기면 다시 시작하지 않는다.
7. **종료가 두 번 처리되거나, 확인하지 못한 종료 때문에 다음 시작이 거절됐다.** 이제 종료는 한 번만 처리하고, 상주 서비스에 확인을 보낸 뒤에 서버를 '종료됨'으로 표시한다. 관리웹이 꺼진 사이에 끝난 로컬 서버도 다음에 켤 때 기록하고 확인한다.
8. **데이터를 받지 않는 플레이어 한 명이 같은 실행기의 다른 플레이어를 모두 멈췄다.** 이제 플레이어마다 대기열을 두고 밀린 연결만 끊는다. 한도는 관리웹이 플레이어당 32MiB에 전체 256MiB, 실행기가 플레이어당 16MiB에 전체 128MiB다.
9. **포트는 열려 있는데 아무도 접속을 받지 않는 상태가 될 수 있었다.** 접속을 받다가 일시적인 오류가 한 번 나면 받는 작업이 끝났다. 이제 계속 받는다.
10. **상주 서비스가 시작에 실패하면 macOS가 끝없이 다시 실행했다.** beta.59에서는 11초 동안 5번 실행됐다. 이제 실패한 실행은 launchd에서 지운다.
11. **설정 파일을 쓰는 도중 꺼지면 빈 파일이 남을 수 있었다.** `server.properties`, `instance.json`, 전송 표시 파일은 이제 임시 파일로 쓴 뒤 한 번에 바꾼다.
12. **폴더를 지울 때 링크로 연결된 바깥 폴더의 파일까지 지울 수 있었다.** 이제 링크만 지운다.

- 파일: `app/ConsoleFiles.kt`(새), `app/SavedFiles.kt`(새), `network/NextConnection.kt`(새), `network/GameHost.kt`, `network/GameHostLink.kt`, `network/DirectRelay.kt`, `network/TcpRelayPeer.kt`, `runner/RunnerMain.kt`, `runner/RunnerGateway.kt`, `runner/StoppedSnapshots.kt`, `mods/ModManagement.kt`, `server/ServerManager.kt`
- 시험: `ConsoleFilesTest`, `HostReconnectTest`, `LocalServerExitTest`, `RunnerExitRecordTest`, `RunnerConnectionTest`, `RunnerGatewayTest`, `TcpRelayPeerTest`, `StoppedSnapshotsTest`, `GameHostTest`

### 3.2 관리웹과 실행기의 연결 — `6a59f7e`, `c84f219`, `3a92ce0`, `22169cc`

13. **소리 없이 끊긴 연결을 양쪽 모두 살아 있다고 믿었다.** 운영체제가 포기할 때까지 여러 분 동안 콘솔과 명령이 멈췄다. 이제 45초 동안 답이 없으면 끊고 다시 연결한다. (`6a59f7e`)
14. **메시지 하나를 처리하다 난 오류가 실행기 연결 전체를 끊었다.** 이미 지운 서버에 대한 보고가 그런 예다. 이제 로그만 남기고 연결은 유지한다. (`6a59f7e`)
15. **다시 연결된 실행기가 온라인으로 보이지만 아무 일도 하지 않았다.** 이전 연결이 메시지 중간에서 끊기면 그 조각이 새 연결의 첫 메시지에 붙어 준비가 실패했다. 이제 새 연결은 빈 상태로 시작한다. (`c84f219`)
16. **플레이어가 있던 서버를 끄고 바로 켜면 약 30초 동안 "공유 게임 포트를 열 수 없습니다"로 실패했다.** 플레이어가 관리웹을 거쳐 접속하는 서버에서 생겼다. macOS와 Linux가 방금 닫은 포트를 잠시 붙잡기 때문이다(실측 30.7초). 이제 다른 프로그램이 쓰지 않는 포트면 바로 연다. (`3a92ce0`)
17. **업로드 중 실행기 연결이 끊기면 업로드가 실패하고, 실행기에 남은 절반짜리 파일이 서버 시작을 최대 15분 막았다.** 이제 남은 파일을 바로 지우고, 다시 연결되면 처음부터 자동으로 보낸다. (`22169cc`)
18. **관리웹이 실패로 보고한 파일 작업을 실행기가 나중에 실행할 수 있었다.** 이제 관리웹이 더 기다리지 않는 요청은 실행하지 않는다. (`22169cc`)

- 파일: `runner/RunnerMain.kt`, `runner/RunnerGateway.kt`, `runner/RunnerWorkspace.kt`, `runner/RemoteFiles.kt`, `network/NextConnection.kt`, `transfer/FileUploads.kt`, `server/ServerManager.kt`, `FileUploadJobs.tsx`
- 시험: `RunnerConnectionTest`, `RunnerGatewayTest`, `RunnerWorkspaceTest`, `FileUploadsTest`, `LiveRunnerOperationsTest`, `cancellable-uploads.spec.ts`

### 3.3 서버 하나, 기능 하나의 손상 — `1dcb20b`, `f9caf7f`, `781334d`

19. **서버 하나의 `instance.json`이 깨지면 관리웹이 시작하지 않았다.** 이제 그 서버만 건너뛰고 폴더는 그대로 두며, 화면에 어느 서버인지 알린다. 이런 서버가 있는 동안에는 저장 위치 변경을 막고 그 서버의 DNS 기록도 지우지 않는다. (`1dcb20b`)
20. **Discord, 클라우드 복사, 게임 주소 같은 선택 기능의 설정 파일이 깨져도 관리웹 전체가 시작하지 않았다.** 이제 그 기능만 초기 상태로 시작하고 원본과 사본을 남긴다(4.8절). 음악, 중계, 프로젝트 에이전트, AI 키, 로그 필터까지 설정 파일 22개에 적용했다. (`f9caf7f`)
21. **서버를 만들거나 지우는 순간에 서버 목록 전체가 오류가 났다.** 이제 지워진 서버만 빠지고 나머지는 보인다. (`781334d`)
22. **서버 버전을 바꾸는 중에 실행기 연결이 끊기면 실패로 기록됐다.** 실행기는 새 버전을 설치했는데 관리웹 설정은 이전 버전으로 남았다. 이제 최대 10분 기다려 실제 결과를 확인한다. (`1dcb20b`)
23. **관리웹 재시작을 예약하면 긴 업로드가 끝날 때까지 서버 정지 같은 다른 요청도 기다려야 했다.** 이제 재시작 쪽이 기다리고 다른 요청은 바로 처리한다. (`1dcb20b`)
24. **감사 기록을 쓸 수 없으면 이미 끝난 작업이 실패로 표시됐다.** 이제 작업 결과는 그대로 알리고, 기록하지 못했다는 것만 로그에 남긴다. (`1dcb20b`)
25. **Cloudflare에서 서버 하나의 주소가 충돌하면 다른 서버의 주소도 반영되지 않았다.** 이제 서버마다 따로 처리한다. (`1dcb20b`)
26. **깨진 자동 재시작·무인 절전 설정이 서버 목록 전체를 막았다.** 이제 그 서버의 해당 기능만 꺼 두고 알린다. 무인 절전에서 바꾼 것은 이 처리뿐이다. (`1dcb20b`)

- 파일: `server/ServerManager.kt`, `server/AutoRestart.kt`, `server/PowerSaving.kt`, `server/RuntimeUpdate.kt`, `app/Api.kt`, `app/SavedFiles.kt`, `app/DesktopManagement.kt`, `app/RuntimeUpdates.kt`, `app/Security.kt`, `app/LogFilters.kt`, `network/GameNetwork.kt`, `network/DirectRelayManager.kt`, `agentcli/AgentApi.kt`, `main.tsx`, 그리고 `f9caf7f`의 설정 저장소들(부록)
- 시험: `DamagedServerFilesTest`, `DamagedSettingsTest`, `AuditLogTest`, `RuntimeUpdatesTest`, `ServiceRestartTest`, `GameNetworkTest`, `ServerManagerTest`

### 3.4 관리웹의 시작과 업데이트 — `8051a35`

27. **관리웹이 비정상 종료되면 아무도 다시 켜지 않았다.** 이제 10초 뒤 다시 켠다.
28. **받아 둔 업데이트가 손상됐거나 새 저장 폴더를 쓸 수 없으면 관리웹이 꺼진 채로 남았다.** 감독 프로그램까지 함께 끝났기 때문이다. 이제 요청만 취소하고 지금 버전과 지금 폴더로 계속한다.

- 파일: `packaging/bootstrap/Bootstrap.java`. 시험: `scripts/test-bootstrap.py`. 자세한 규칙은 4.1절에 있다.

### 3.5 쌓이는 파일 — `c462b0d`

29. **업데이트 패키지가 영원히 남았다.** 이제 다시 시작할 가능성이 없는 버전만 지운다(4.5절).
30. **중단된 종료 복사본이 서버 크기만큼 자리를 차지했다.** 이제 실행기가 시작할 때와 다음 복사를 만들기 전에 지운다.
31. **중단된 업로드의 임시 파일이 남았다.** 실행기의 `.remote-upload-*.tmp`와 읽을 수 없는 업로드 기록을 지운다.
32. **모드팩 업데이트의 작업 파일이 남았다.** 하루가 지나면 `pack.mrpack`, `stage`, `sources.json`을 지우고 `backup`은 남긴다. 복구가 필요한 업데이트는 건드리지 않는다.
33. **15분이 넘는 느린 업로드는 진행 중이어도 만료됐다.** 이제 데이터가 들어오는 동안은 유효하다.
34. **업로드 상태를 저장하지 못하면 업로드 자체가 실패하거나 멈췄다.** 이제 로그에 남기고 계속한다.

- 파일: `app/UpdateFolders.kt`(새), `app/AppUpdates.kt`, `app/DesktopManagement.kt`, `runner/RunnerUpdater.kt`, `runner/RunnerMain.kt`, `runner/RunnerWorkspace.kt`, `runner/StoppedSnapshots.kt`, `transfer/FileUploads.kt`, `mods/PackUpdates.kt`
- 시험: `UpdateFoldersTest`, `RunnerUpdateTest`, `RunnerExitRecordTest`, `RunnerWorkspaceTest`, `FileUploadsTest`, `PackUpdatesTest`

### 3.6 클라우드 복사(WebDAV) — `67d619a`, `6a59f7e`

35. **복사하는 동안 다시 요청된 복사가 버려져 클라우드에 예전 내용이 남았다.** 이제 진행 중인 복사가 끝나면 한 번 더 한다. (`67d619a`)
36. **로컬 서버를 재시작할 때 시작된 복사가 그 서버의 시작을 막았다.** 이제 재시작할 때는 복사하지 않고 실제로 끌 때 한다. (`6a59f7e`)
37. **관리웹을 끌 때 진행 중인 복사가 종료를 붙잡았다.** 이제 바로 멈춘다. 목록 파일을 마지막에 쓰므로 클라우드에는 이전 상태가 온전히 남는다. (`67d619a`)

- 파일: `transfer/WebDavSync.kt`. 시험: `WebDavSyncTest`

### 3.7 Discord — `9d5220e`

38. **권한이 없는 채널 하나가 다른 채널의 알림과 제어 패널까지 멈췄다.** 이제 채널마다 따로 실패하고 다시 시도하며, 같은 원인은 로그에 한 번만 남긴다.
39. **Discord 장애 동안 제어 패널이 계속 새로 만들어져 쌓였다.** 이제 메시지가 삭제된 것이 확인될 때만 새로 만든다.
40. **시작할 때 인터넷이 없으면 봇이 다시 연결하지 않았다.** 이제 10초 뒤부터 간격을 늘려 최대 5분마다 다시 시도한다. Discord가 토큰을 거부하면 시도하지 않는다.
41. **음성 연결이 스스로 복구된 뒤 음악 소리가 나지 않았다.** 이제 복구된 연결에 소리를 다시 붙인다.
42. **크래시 보고서를 읽지 못하면 알림도 가지 않았다.** 이제 첨부만 빠진다.

- 파일: `discord/DiscordBot.kt`, `discord/DiscordMinecraftModule.kt`, `discord/music/DiscordMusicPanel.kt`, `discord/music/DiscordMusicPlayback.kt`
- 시험: `DiscordOutageTest`, `DiscordMusicPlaybackTest`

### 3.8 웹 화면 — `fdb60ad`, `781334d`, `c219169`

43. **요청 한 번이 실패하면 화면이 멈췄다.** 원문 콘솔은 더 읽지 않았고 설정 화면은 잠긴 채로 남아 새로고침해야 했다. 이제 2초마다 다시 시도하고, 성공하면 오류 문구가 사라진다. (`fdb60ad`)
44. **브라우저에서 업로드하다 응답이 끊기면 실패했다.** 이제 관리웹에 어디까지 받았는지 먼저 묻고 그다음부터 보낸다. 같은 파일을 두 번 보내지 않으며, 약 1분 동안 다시 시도한다. (`fdb60ad`)
45. **예상하지 못한 값 하나가 페이지 전체를 비웠다.** 이제 그 부분만 안내 문구와 '다시 표시' 버튼으로 바뀐다. (`fdb60ad`)
46. **계정 하나를 저장하면 다른 계정에서 고치던 내용이 사라졌다.** 이제 저장할 때까지 화면에 남는다. (`fdb60ad`)
47. **폴더 가져오기, 서버 종료, 실행기 지정 뒤에 파일 목록이 예전 상태로 남았다.** 이제 스스로 다시 읽는다. (`fdb60ad`, `781334d`)
48. **로그 검색이 마지막 결과가 빠진 채 '완료'로 표시됐다.** 다음 확인까지 최대 3초 동안 그랬다. (`c219169`)
49. **필터를 켜 두기만 해도 규칙이 없는데 원문 콘솔이 첫 줄부터 전부 훑었다.** 이제 규칙이 있을 때만 훑는다. (`fdb60ad`)

- 파일: `connection.ts`(새), `Boundary.tsx`(새), `Console.tsx`, `FileUploadJobs.tsx`, `FileBrowser.tsx`, `Auth.tsx`, `main.tsx`와 설정 화면들(부록), `app/LogSearch.kt`
- 시험: `mods-ui-tests/recovery.spec.ts`(새, 23개), `LogSearchTest`

### 3.9 시험과 도구 — `ffec97b`, `063372d`, `08693e2`, `fdb60ad`, `686624c`, `217917c`, `822284b`, `74f2999`

50. 시험이 끝난 뒤에도 launchd에 남아 끝없이 다시 실행되던 상주 서비스를 시험이 스스로 지운다. Kotlin 시험은 `ffec97b`, 스크립트 다섯 개는 `08693e2`와 `822284b`다. 돌려 볼 수 없던 `test-update-protocol.py`와 `test-finder-launch.py`는 고치지 않았다. 이 둘을 돌리면 지금도 하나씩 남는다.
51. 실제 프로그램으로 복구를 확인하는 `scripts/test-recovery-live.sh`를 추가했다. 첫 판은 JAR에 종료 확인 기능이 있어도 그 기능을 쓰는 단계를 건너뛰었고, `74f2999`에서 고쳤다(5.3절).
52. 예전 화면 문구를 기준으로 하던 브라우저 시험 28개 파일과 `test-desktop.sh`, `test-logs.sh`, `test-log-filters.sh`의 시험을 지금 화면에 맞췄다.
53. 음성 중계 시험(`MultiServerHostTest`)이 가끔 실패하던 것을 고쳤다. macOS는 주소를 정하지 않은 소켓에 127.0.0.1에서 이미 쓰는 포트를 줄 수 있고, 그러면 답장이 다른 소켓으로 간다. 시험이 그런 소켓을 쓰고 있었다. 제품은 그렇게 답장을 받지 않아 영향이 없다. 붐비는 상태에서 50번 중 7번 실패하던 시험이 이제 60번 모두 통과한다. (`686624c`)

## 4. 동작·저장·복구 계약

### 4.1 Bootstrap (`packaging/bootstrap/Bootstrap.java`)

관리웹이 끝났을 때 종료 코드에 따라 이렇게 한다.

| 종료 코드 | 동작 |
|---|---|
| 0, 130, 143 | 사용자가 끈 것으로 보고 `Bootstrap`도 끝난다 |
| 75 | 업데이트, 저장 위치 변경, 재시작 요청을 처리하고 다시 켠다 |
| 그 밖의 값 | `logs/app.log`에 `[Bootstrap]`으로 시작하는 줄로 종료 코드를 남기고, 10초 뒤 같은 버전으로 다시 켠다 (새 동작) |

**업데이트를 적용하는 순서.** 서명·크기·해시 확인, `previous.txt`에 지금 버전 쓰기, `active.txt`에 새 버전 쓰기, `pending.txt`와 `rollback-approved.txt` 지우기. 파일은 임시 파일로 쓴 뒤 한 번에 바꾼다. 순서와 형식은 beta.59와 같다.

**업데이트에 실패하면** `pending.txt`를 지우고 `update-error.txt`에 이유를 쓴 뒤 지금 버전으로 계속한다. 요청을 지우는 이유는 남겨 두면 재시작할 때마다 같은 실패를 되풀이하기 때문이다. 다시 받으면 다시 시도한다.

**저장 위치 변경에 실패하면** `pending-data-location.txt`만 지우고 `data-location.txt`는 그대로 둔다. 관리웹은 이전 폴더로 계속한다.

**바꾸지 않은 규칙.** 60초 안에 준비 신호가 없으면 `previous.txt`의 버전으로 한 번 되돌리고 `failed-update-version.txt`에 적는다. 두 번째도 실패하거나, 설치 때 함께 들어온 버전이 실패하면 `Bootstrap`이 끝난다.

**한계**
- 새 설치 패키지를 설치해야 적용된다.
- `Bootstrap` 자신이 강제 종료되면 관리웹은 감독 없이 계속 돈다. 로그인 항목은 로그인할 때 한 번만 실행된다(`RunAtLoad`).
- 비정상 종료 뒤에 다시 켤 때도 위의 준비 확인을 거친다. 예를 들어 다른 프로그램이 포트를 차지해 시작하지 못하면, 정상인 업데이트 버전도 실패로 표시되고 이전 버전으로 돌아갈 수 있다.
- 관리웹 프로세스에만 종료 신호(SIGTERM)를 보내도 사용자가 끈 것으로 보고 둘 다 끝난다.

**시험 근거.** `scripts/test-bootstrap.py`에 네 상황을 추가했다. 적용 직전에 손상된 업데이트, 사라진 저장 폴더, 비정상 종료, 정상 종료다. 앞의 세 상황은 beta.59의 `Bootstrap`에서 통과하지 못한다. `test-recovery-live.sh`는 실제 JAR로 띄운 관리웹을 강제 종료해, 열려 있던 페이지까지 이어지는 것을 확인한다.

### 4.2 RunnerBootstrap (`packaging/runner/RunnerBootstrap.java`) — 바꾸지 않음

"실행기 업데이트 실패" 패치의 대상이라 이 브랜치에서는 바꾸지 않고, 읽으면서 확인한 것만 적는다. `fix/runner-suspend-recovery`는 이 파일을 바꿨으므로 그쪽 동작은 그 노트를 따른다.

- 실행기가 비정상 종료되면 10초 뒤 다시 켜는 동작은 beta.59에도 있다.
- 설치 때 함께 들어온 버전이 60초 안에 준비되지 않거나 준비 후 3초 안에 끝나면 `RunnerBootstrap`도 끝난다. macOS에서는 launchd(`KeepAlive`)가 다시 켠다. Windows의 예약 작업은 로그인할 때만 실행되므로 다음 로그인까지 오프라인으로 남는다.
- 정상인 새 버전이라도 60초보다 늦게 시작하거나 그 3초 안에 종료되면 이전 버전으로 돌아가고 실패로 표시된다.

### 4.3 RunnerMain (`runner/RunnerMain.kt`)

**연결**
- 10초마다 관리웹에 신호를 보내고, 답이 오는지 5초마다 확인한다. 이 연결에서 한 번이라도 신호에 답한 관리웹이 45초 동안 아무것도 보내지 않으면 끊고 다시 연결한다. 신호에 답하지 않는 오래된 관리웹은 끊지 않는다.
- 다시 연결하기 전에 실패했으면 5초, 연결이 5초 안에 끝났으면 2초 쉰다.
- 새 연결은 빈 버퍼로 시작한다. 이전 연결에서 늦게 도착한 데이터는 버린다.
- 연결이 끝나면 플레이어 연결을 닫고, 절반만 온 업로드를 지우고, 답하지 못한 AI 요청을 취소한다. 게임은 계속 돈다.
- 파일 요청은 요청을 받은 연결이 그대로이고 40초가 지나지 않았을 때만 실행한다. 관리웹은 45초에 포기하므로, 실패로 보고된 작업이 나중에 실행되지 않는다. 업로드 취소(`WRITE_ABORT`)만 예외다.

**오류를 가두는 범위**
- 정기 작업은 하나씩 따로 실패한다. 같은 원인은 바뀔 때까지 로그에 한 번만 남긴다.
- 메시지 하나의 처리 오류는 로그에 남기고 연결을 유지한다. 연결을 준비하는 `session` 메시지가 실패했을 때만 다시 연결한다.

**저장**

| 파일 | 언제 쓰나 | 쓰지 못하면 |
|---|---|---|
| `dirty`, `exit.json` | 게임이 끝나고 서버를 '종료됨'으로 알리기 전 | 콘솔에 알리고 5초마다 다시 쓴다. 그동안 '종료됨'으로 알리지 않는다 |
| `instance.json`, `folder-import.pending`, `server.properties` | 서버 시작, 폴더 가져오기 | 이전 내용이 그대로 남고 그 작업은 실패한다 |
| `console.log`, `live.log` | 게임이 출력할 때 | 게임과 종료 처리는 계속하고, 5초마다 다시 써 보며 빠진 줄 수를 남긴다 |
| `console.seq` | 출력 중 약 1초마다 | 다시 붙을 때 이미 기록한 줄이 다시 나올 수 있다 |

상태를 저장하지 못하면 업데이트를 위한 재시작도 미룬다.

**시작할 때 하는 정리**
- 어떤 게임에도 붙기 전에 중단된 `.capturing-*` 폴더 목록을 만들고 뒤에서 지운다. 완성된 복사본은 건드리지 않는다.
- 관리웹과 연결이 확인된 뒤 한 번만 예전 업데이트를 정리한다. 관리웹에 연결하지 못하는 버전은 예전 업데이트를 지우지 않는다.

**한계**
- 실행기를 강제 종료하면 콘솔 마지막 약 1초가 `live.log`에 두 번 나올 수 있다. 빠지는 줄은 없다.
- 2초 쉬는 규칙에는 단위 시험이 없다.
- Sable 데이터 연결이 답하지 않으면 정기 작업이 5~6초 늦어질 수 있다.
- 실행기가 꺼진 사이에 게임이 끝나면 종료를 확인하지 못해 다음 시작이 막힌다(2절 4번).

**시험 근거.** `RunnerConnectionTest`의 새 시험 7개, `RunnerExitRecordTest`의 새 시험 3개, `RunnerHostIntegrationTest`, `RunnerEndpointReuseTest`, 그리고 실제 실행기를 강제 종료하거나 연결을 조용히 끊는 `test-recovery-live.sh`.

### 4.4 RunnerUpdater (`runner/RunnerUpdater.kt`)

바꾼 것은 정리 함수 `tidy()`와 잠금 하나뿐이다. 내려받는 방법, 검증, 파일 형식은 beta.59와 같다.

- 내려받기와 정리는 동시에 실행되지 않는다. 정리는 진행 중인 내려받기가 끝날 때까지 기다린다.
- 정리 중에 요청한 업데이트는 건너뛰지 않고 정리가 끝난 뒤 진행한다.
- **저장 순서:** JAR을 `.part` 파일로 받아 크기와 해시를 확인하고, 이름을 바꾸고, 호환성을 확인하고, `update.properties`와 `update.sig`를 쓴 뒤 마지막에 `pending.txt`를 쓴다. 그래서 `pending.txt`가 있으면 패키지는 완전하다.
- **실패하면** `pending.txt`를 쓰지 않고 상태를 `FAILED`로 알린다. 강제 종료로 남은 `.part`는 다음 정리 때 지운다.

**바꾸지 않은 것(실행기 업데이트 실패 패치에서 볼 것)**
- 릴리즈 목록 응답을 4MiB까지만 받는다.
- 업데이트 확인에 실패하면 6시간 뒤에야 자동으로 다시 확인한다.
- `failed-update-version.txt`에 적힌 버전은 자동으로도 다시 받지 않고, 화면에서 직접 골라도 설치할 수 없다.
- 작업한 Mac의 실행기 로그에는 `업데이트 확인 실패: IllegalStateException`과 `중앙 서버 연결 대기: … WebSocketHandshakeException`이 남아 있다. 원인은 조사하지 않았다.

**시험 근거.** `RunnerUpdateTest`의 새 시험 1개(정리가 내려받기를 기다리고, 요청한 업데이트를 건너뛰지 않음), `scripts/test-update-rollback.py`, `scripts/test-runner-handoff.py`.

### 4.5 UpdateFolders (`app/UpdateFolders.kt`, 새 파일)

관리웹과 실행기가 함께 쓰는 정리 규칙이다. 다음 버전은 지우지 않는다.

- 지금 실행 중인 버전과 상주 서비스가 쓰는 버전
- `active.txt`, `previous.txt`, `pending.txt`, `rollback-approved.txt`, `rollback-active.txt`에 적힌 버전
- 아직 확정되지 않은 업데이트 기록(`activation.json`)의 이전 버전과 새 버전
- 가장 새로운 세 버전
- 실행 중인 다른 프로그램의 명령줄에 경로가 나오는 버전
- 패키지 세 파일 말고 다른 파일이나 링크가 들어 있는 폴더

**언제 실행하나.** 실행기는 시작한 뒤 관리웹과 연결이 확인되면 한 번, 관리웹은 시작 10분 뒤와 그 뒤 하루마다 실행한다. 관리웹 쪽은 설치 앱으로 실행할 때만 동작한다.

**안전 규칙**
- 위의 기록 파일을 하나라도 읽지 못하면 아무것도 지우지 않는다.
- JAR을 먼저 지운다. Windows는 사용 중인 JAR을 지우지 못하게 하므로, 그런 폴더는 온전히 남는다.
- 버전 폴더에 남은 `.part` 파일은 남기는 버전에서도 지운다.

**복구.** 지운 버전은 화면에서 선택하면 다시 받는다. 인터넷이 없거나 GitHub에서 그 릴리즈가 삭제됐으면 되돌릴 수 없다. 바로 이전 버전(`previous.txt`)은 항상 남는다.

**시험 근거.** `UpdateFoldersTest` 8개, `test-recovery-live.sh`의 남은 파일 확인, 작업한 Mac의 폴더 이름을 복사한 빈 폴더에서 실행한 결과(2절).

### 4.6 업로드 (`transfer/FileUploads.kt`, `runner/RunnerWorkspace.kt`)

- 실행기 연결이 끊기면 처음부터 다시 보낸다. 2초마다 확인하고, 처음 끊긴 때부터 15분이 지나면 이유를 적고 실패로 끝낸다. 기다리는 동안 취소할 수 있다.
- 파일을 반영하는 중(`APPLYING`)에 끊기면 다시 보내지 않고 결과를 확인하라고 알린다.
- `status.json`의 형식은 그대로다. 기다리는 목록은 메모리에만 있어, 관리웹을 다시 시작하면 끝나지 않은 업로드는 beta.59와 같이 실패로 끝난다.

### 4.7 상주 서비스 (`network/GameHost.kt`, `network/GameHostLink.kt`)

- 관리 프로그램이 15초 동안 답하지 않으면 그 연결만 끊는다. 게임은 계속 돈다.
- 다시 붙으면 보관된 최근 5,000줄 안에서 빠진 줄을 순서대로 보내고, 그다음에 새 줄과 종료를 알린다.
- 종료 확인은 여러 번 보내도 된다. 다음 시작 전에 한 번 더 보내므로 확인이 유실돼도 시작이 막히지 않는다.
- `host/state.json`의 형식과 통신 규약 버전은 그대로다.

### 4.8 손상된 설정 파일 (`app/SavedFiles.kt`)

- 내용이 깨진 파일은 그 자리에 두고 `<이름>.damaged` 사본을 만든다. 그 기능을 다시 저장할 때 새 파일로 바뀌고 사본은 남는다. 되돌리기 직후라면 새 버전의 정상 파일일 수 있어서 지우지 않는다.
- 에이전트 토큰 파일만 옆으로 옮긴다. 그동안 모든 토큰을 거부한다.
- 권한이나 디스크 오류로 읽지 못한 파일은 손상으로 보지 않는다. 이때는 예전처럼 시작을 멈춘다.
- 계정, 등록된 실행기(`devices.json`), Discord 권한 규칙은 손상되면 지금도 시작을 멈춘다. 빈 상태로 시작하면 보안이 약해지기 때문이다.
- `/api/health`는 모든 서버를 관리하는 계정에만 `unreadableServers`, `damagedSettings`, `dataDirectory`를 보여 준다. `dataDirectory`는 beta.59에서 로그인한 모두에게 보였다.

### 4.9 저장 형식과 버전이 섞일 때

저장 형식은 바뀌지 않았다. 새로 생기는 파일은 `.damaged` 사본뿐이다. 관리웹과 실행기의 버전을 섞은 두 조합은 실제 프로그램으로 확인했다(5.4절).

| 조합 | 결과 |
|---|---|
| 새 관리웹 + 이전 실행기 | 동작한다. 끊긴 업로드도 다시 보내지만, 실행기에 남은 절반짜리 파일이 서버 시작을 최대 15분 막을 수 있다. 13번, 15번, 29번은 실행기를 업데이트해야 적용된다 |
| 이전 관리웹 + 새 실행기 | 동작한다 |
| 새 JAR + 이전 설치 패키지 | 동작한다. 4.1절의 새 동작만 없다 |
| beta.59로 되돌리기 | 이 브랜치가 저장한 파일은 읽을 수 있다. beta63 기능을 합친 뒤에는 2절 5번을 따른다 |

## 5. 시험 결과

2026-12-29에 macOS(Apple Silicon), JDK 21, Node 22에서 실행했다. 실제 복구 시험은 12-31에 다시 돌렸다.

### 5.1 최종 커밋

제품 코드는 `c219169`가 마지막이고, 그 뒤의 커밋은 시험만 바꿨다. 아래 시험은 모두 그 제품 코드로 돌렸다.

| 시험 | 결과 | 거치는 길 |
|---|---|---|
| `scripts/test-recovery-live.sh` | 6개 통과. 2절 4번의 해결이 필요한 마지막 단계 하나는 이 브랜치에서 돌지 않는다 | 실제 `Bootstrap`·`RunnerBootstrap`으로 띄운 관리웹과 실행기, 실제 브라우저, 게임을 흉내 내는 프로그램 |
| Kotlin 전체 | 177개 클래스, 955개 통과, 실패 0, 건너뜀 4 | 건너뛴 것은 공개 API에 묻는 3개와 성능 측정 1개 |
| launchd 시험 4개 클래스 | 10개 통과 | macOS launchd로 띄운 실제 상주 서비스. 내장 디스크의 사본에서 실행 |
| 브라우저 시험 | 134개 통과 | 실제 Chromium. 관리웹의 응답은 모의 데이터 |
| `scripts/test-bootstrap.py` | 통과 | 실제 `Bootstrap` |
| `scripts/test-runner-handoff.py` | 7가지 상황 통과 | 실제 `RunnerBootstrap`. 두 상황은 실제 실행기 JAR |
| `scripts/test-update-rollback.py` | 관리웹·실행기 통과 | 시험용 키로 서명한 업데이트 |
| `scripts/test-runner-setup.py` | 통과 | 실행기 설치 프로그램 |
| `scripts/test-transfer-recovery-live.sh` | 통과 | 실제 관리웹과 실행기 사이의 파일 전송 |
| `scripts/test-logs.sh`, `scripts/test-log-filters.sh` | 통과 | 실제 관리웹에 로그인해 로그 읽기, 접근 권한, 비밀값 노출, 계정별 필터 저장을 확인 |
| 에이전트 CLI 실제 연결 시험 4개 | 통과 | 실제 관리웹, 실행기, CLI |
| 관리웹 설치 패키지 | `test-package-launch.py` 통과, `test-desktop.sh` 2회 통과 | 새 `Bootstrap`이 든 패키지를 임시 폴더에 만들어 실행. 설치하거나 공개하지 않음 |
| 실행기 설치 패키지 | `test-runner-package.py` 통과 | macOS 패키지를 임시 폴더에 만들어 실행. 등록 화면, 등록 실패, 등록 전 대기를 확인 |
| `scripts/test-runtime-security.py` | 11개 통과 | 패키지에 넣는 Java의 버전과 인증서 점검 |

Kotlin 전체 시험은 같은 컴파일 결과를 여러 JVM에 나눠 돌렸다. 공식 명령인 `./gradlew test`도 한 JVM에서 돌렸다. launchd 시험 4개 클래스를 뺀 988개 중 955개 통과, 실패 0, 건너뜀 33이다(꺼져 있는 클래스까지 세어 건너뜀이 더 많다). 처음 돌렸을 때는 음성 중계 시험 하나가 실패했고, 이 결과는 53번으로 고친 뒤 다시 돌린 것이다.

중간 커밋 9개도 하나씩 따로 컴파일해 모두 성공했다.

실제 복구 시험을 12-31에 다시 돌렸을 때 처음에는 "손상된 설정" 시험이 실패했다. 다른 작업이 컴퓨터를 심하게 쓰던 순간이었고(CPU 12개에 부하 89), 시험용 브라우저가 50초 동안 응답하지 않았다. 보낸 명령과 게임의 출력은 관리웹 기록에 제때 남아 있었다. 이 시험만 7번 더 돌려 6번 통과했다. 실패한 한 번은 브라우저가 관리웹의 답을 20초 늦게 받아 준비 단계에서 끝났다. 반복하는 동안 6.9초짜리 멈춤을 하나 기록했는데, 그동안 관리웹은 1.1초 안에 응답했고 브라우저는 아무 계산도 하지 않고 기다리고 있었다. 그래서 제품의 문제로 보지 않는다. 다만 브라우저가 멈춘 이유는 찾지 못했다. 표의 결과는 그 뒤에 6개를 모두 다시 돌린 것이다.

### 5.2 beta.59와 비교

실제 프로그램 복구 시험:

| 상황 | beta.59 | 이번 버전 |
|---|---|---|
| 실행기를 강제 종료해도 게임과 출력이 유지된다 | 통과 | 통과 |
| 플레이어가 있던 서버를 끄고 바로 켠다 | 실패 | 통과 |
| 실행기 연결이 소리 없이 끊긴다 | 100초 안에 돌아오지 않음 | 통과 |
| 가져오기와 업로드가 중간에 끊기고, 예전 업데이트 파일이 남아 있다 | 업로드가 실패하고 예전 파일이 남음 | 통과 |
| 관리웹을 강제 종료한다 | 다시 켜지지 않음 | 통과 |
| 기능 설정과 서버 하나의 파일이 손상됐다 | 시작하지 않음 | 통과 |

beta.59는 목록을 스스로 새로 읽지 않아 준비 단계에서 멈췄다. 그래서 비교할 때만 페이지를 다시 불러오게 했다.

새 Kotlin 시험도 beta.59에서 돌려 실제 문제를 재현하는지 봤다. 연결, 업로드 정리, 서버 목록, Discord, 클라우드 복사 시험은 beta.59에서 실패한다. 이 중 시험하려는 코드가 beta.59에 없어서 실패한 것은 재현으로 세지 않았다. 관리웹 쪽 업로드 재시도 3개, 포기한 요청 1개, Discord 2개가 그렇다.

화면 복구 시험은 비교할 때 있던 22개가 beta.59에서 모두 실패했다. 다른 브라우저 시험도 beta.59에서 많이 실패했지만, 대부분은 시험의 문구와 모의 데이터가 낡아서였다.

### 5.3 다른 브랜치와 합친 상태

따로 둔 사본에서 합쳐 보았다. 어느 브랜치도 바꾸지 않았다.

| 합친 것 | 충돌 | 결과 |
|---|---|---|
| 이 브랜치 + beta63 | 없음 | 빌드 성공. 실제 복구 시험 6개, Kotlin 971개 통과(건너뜀 4, 실패 0) |
| 이 브랜치 + beta63 + `a18ee08` | 없음 | 빌드 성공. 브라우저 135개, launchd 10개 통과. Kotlin은 973개 통과, 1개 실패. **실제 복구 시험은 5개 통과, 1개는 5번 중 4번 실패**(꺼진 사이에 끝난 게임을 다시 시작하는 단계) |
| `fix/runner-suspend-recovery`(`373802a`) | 이미 합쳐져 있음 | 그 작업이 만든 JAR(노트의 SHA-256과 같음)로 실제 복구 시험 6개 통과. 위의 실패한 단계는 3번 모두 통과. 다른 시험은 돌리지 않았다 |

**첫 판의 잘못된 기록.** 첫 판은 셋을 합친 상태가 실제 복구 시험 6개를 모두 통과했다고 적었다. 사실은 `test-recovery-live.sh`가 마지막 단계를 건너뛴 결과였다. 스크립트는 JAR에 종료 확인 기능이 있을 때만 그 단계를 돌리는데, 기능이 있는 JAR에서도 10번 중 10번 없다고 판단했다(`pipefail`에서 `unzip`과 `grep -q`를 이어 쓴 탓이다). 고친 스크립트로 그 단계를 돌리면 위 표처럼 실패한다. 실행기가 종료 확인을 끝내기 전에 웹이 다음 실행을 먼저 예약하는 것이 원인이고(`fix/runner-suspend-recovery`의 노트), 그 브랜치가 고쳤다.

Kotlin에서 실패한 하나는 48번의 로그 검색 문제였다. beta.59에도 있는 문제라 `c219169`에서 고쳤고, 고친 뒤 합친 두 상태에서 그 클래스를 3번씩 다시 돌려 모두 통과했다.

처음 두 합친 상태의 시험에는 마지막 다섯 커밋(`08693e2`, `686624c`, `217917c`, `822284b`, `74f2999`)이 들어 있지 않다. 모두 시험만 바꾼 커밋이다. 충돌 여부는 마지막 커밋으로 다시 확인했다.

### 5.4 관리웹과 실행기의 버전이 다른 상태

관리웹과 실행기를 한꺼번에 업데이트하지 않는 경우를 실제 프로그램으로 확인했다.

| 조합 | 통과 | 통과하지 못한 것 |
|---|---|---|
| 새 관리웹 + beta.59 실행기 | 실행기 강제 종료, 플레이어가 있던 서버를 끄고 바로 켜기, 관리웹 강제 종료, 손상된 설정, 업로드 중 브라우저 연결 끊김, 업로드 중 실행기 연결 끊김 | 소리 없이 끊긴 실행기 연결이 100초 안에 돌아오지 않는다. 예전 업데이트 폴더가 남는다 |
| beta.59 관리웹 + 새 실행기 | 실행기 강제 종료, 소리 없이 끊긴 실행기 연결 | 없음. 나머지 상황은 이 조합으로 돌리지 않았다 |

통과하지 못한 두 가지는 고친 코드가 실행기에 있어서 예상한 결과다. 실행기를 업데이트하면 해결된다.

### 5.5 진짜 마인크래프트 서버

위의 시험은 게임을 흉내 내는 프로그램을 쓴다. 그래서 Mojang이 배포하는 1.21.1 서버 파일을 받아 해시를 확인하고, 임시 폴더에서 한 번 더 돌렸다. 모두 통과했다. 저장소에는 넣지 않은 일회성 시험이다.

| 게임이 도는 곳 | 확인한 것 |
|---|---|
| 실행기 | 웹에서 시작, 콘솔 명령, 접속자 수 조회, 공유 주소로 서버 목록 응답, 실행기 강제 종료 뒤 같은 게임에 다시 연결, 재시작, 종료, 저장된 월드와 관리웹 복사본이 같은지, 다시 시작, 실행기가 꺼진 사이의 게임 종료 |
| 관리웹 컴퓨터 | 웹에서 시작, 콘솔 명령, 접속자 수 조회, 관리웹 강제 종료 뒤 같은 게임에 다시 연결, 관리웹이 꺼진 사이에 게임이 끝난 뒤 다시 시작, 재시작, 종료 |

## 6. 확인하지 못한 것

- **실제 외부 서비스:** Discord, Cloudflare, WebDAV 클라우드. 모의 서버와 모의 객체로만 확인했다.
- **Windows와 Linux:** 실행하지 않았다. 두 운영체제에서만 다르게 동작하는 부분(포트 다시 열기, 사용 중인 JAR 삭제)은 코드로만 확인했다.
- **NeoForge, 모드, 플레이어 접속:** 진짜 서버는 모드가 없는 1.21.1만 돌렸다. 플레이어 쪽은 서버 목록 조회까지만 확인했고, 게임에 접속해 보지는 않았다.
- **실제 절전과 네트워크 변경:** 중간에서 데이터를 전달하지 않는 방식으로 흉내 냈다.
- **실제 배포:** GitHub에서 받는 자동 업데이트, 운영 중인 관리웹에 적용하는 것, 설치된 로그인 항목, 인터넷을 사이에 둔 두 컴퓨터.
- **실행하지 않은 스크립트**
  - `test-update-protocol.py`: 실제 GitHub에서 내려받는다.
  - `test-finder-launch.py`: 작업한 Mac에 앱을 하나 더 등록한다.
  - `smoke-test.py`: 로그인이 생기기 전의 API를 쓰므로 지금 버전에서 돌지 않는다.
  - `test-runners-live.sh`, `test-security.sh`: 인터넷에서 실제 서버를 설치하고, 화면 문구도 낡아 지금 화면에서 돌지 않는다.
  - `test-agent-command-live.py`, `test-beta11-live.py`: 로컬 AI 모델(Ollama)이 필요하다.
- **꺼져 있는 Kotlin 21개 클래스:** 외부 서비스, 키, GPU가 필요하다.

## 7. 한계와 바꾸지 않은 것

4절에 적은 구성요소별 한계 말고 남는 것이다.

**알고 있는 한계**
- 원문 콘솔에 실제 필터 규칙이 있으면 지금도 첫 줄부터 훑는다. 큰 로그에서는 느리다.
- 실패한 클라우드 복사는 스스로 다시 시도하지 않는다. 다음에 서버를 끄거나 화면에서 직접 실행해야 한다.
- 관리웹이나 실행기가 꺼진 사이에 게임이 끝나면 게임의 마지막 출력은 웹 콘솔에 나오지 않는다. 서버 폴더의 `logs/latest.log`에는 남는다.
- 관리웹이 직접 실행하던 서버가 이렇게 끝나면 종료는 기록되지만 자동 재시작과 Discord 알림은 없다. 실행기에서 도는 서버는 실행기가 돌아와 종료를 보고할 때 알린다.
- 게임 주소 설정이 깨진 채 시작하면 새 설치로 취급된다. 전에 만든 DNS 기록을 자기 것으로 알아보지 못하므로 Cloudflare에서 직접 정리해야 한다.

**일부러 바꾸지 않은 것**
- 실행기 절전 패치와 실행기 업데이트 실패 패치는 이 브랜치에 없다. `fix/runner-suspend-recovery`에 있다.
- `console.log`와 `file-history`는 설계대로 계속 커진다. 작업한 Mac에서는 `console.log`가 서버별로 1.9GB와 938MB, `file-history`가 한 서버에서 566MB다. 지우는 기준은 사용자가 정할 일이라 그대로 뒀다.
- macOS에서 launchd로 띄운 상주 서비스는 짧은 대기가 느려진다. `Thread.sleep(50)`이 57ms 대신 179~187ms 걸렸다. launchd 설정에 `ProcessType=Interactive`를 넣으면 정상으로 돌아온다. 게임 TPS에 주는 영향은 재지 않았다. 측정값만 남긴다. `fix/runner-suspend-recovery`도 이 설정은 바꾸지 않았다.
- 우선순위가 낮아 남긴 것: `agent/PiRuntime.kt`가 남기는 중단된 설치 폴더, 만료된 초대와 물러난 중계 기록, 한 번에 바꾸지 않는 저장 세 곳(`GoogleSecretStore.save`, `installed.ok`, `folder-import.completed`), `DirectRelayManager`가 서버 목록을 여러 번 읽는 것.

## 8. 다른 작업과 맞물리는 점

- **`fix/runner-suspend-recovery`(`373802a`).** 이 노트의 첫 판 뒤에 다른 작업에서 만든 다음 단계 브랜치다. 이 브랜치(`39dd105`까지), beta63, `a18ee08`을 이미 합쳤고, 그 위에서 실행기의 절전 복귀와 업데이트 실패를 고쳤다. 여기서는 그 변경을 검토하지 않았고 실제 복구 시험만 돌렸다. 그 뒤 이 브랜치에 더한 것은 시험 스크립트 한 줄(그쪽과 같은 내용)과 이 노트뿐이라 다시 합쳐도 충돌이 없다. 제품 코드는 달라지지 않는다.
- **beta63 뒤의 Discord 변경.** beta.64 소스(`fix/discord-text-receive`, `e15ef3c`)와 beta.66 후보(`fix/discord-forum-cap`, `4f59759`)는 beta63에서 이어졌고 이 브랜치와 `fix/runner-suspend-recovery` 어느 쪽에도 없다. 두 쪽 모두와 충돌 없이 합쳐지는 것만 확인했고, 합친 상태로 시험하지는 않았다.
- **beta63(`25ab632`, `feat/discord-dm-inbox`).** 같은 파일 네 개를 고쳤고 자동으로 합쳐진다: `DiscordSettings.tsx`, `AgentApi.kt`, `AppUpdates.kt`, `DiscordBot.kt`. 이 커밋의 `VERSION`은 `0.7.0-beta.61`이다.
- **beta63에는 게시된 beta.59의 커밋 네 개가 없다.** 그중 `4669fdf`는 중계를 끌 때 포트가 닫힌 것을 확인하는 제품 수정이고, `145df3c`, `aee8e9c`, `42e61b4`는 시험과 CI다. 이 브랜치를 합치면 함께 들어간다.
- **`a18ee08`(`fix/host-exit-reconciliation-20261225`).** 같은 파일 여덟 개를 고쳤고 자동으로 합쳐진다: `TransferRecovery.tsx`, `GameHost.kt`, `GameHostLink.kt`, `RunnerGateway.kt`, `RunnerMain.kt`, `StoppedSnapshots.kt`, `ServerManager.kt`, `LiveRunnerOperationsTest.kt`. 같은 문제를 이 브랜치에서 따로 고치지 않았다. 합친 JAR에서는 `test-recovery-live.sh`가 그 기능까지 자동으로 시험한다(`74f2999`부터).
- `VERSION`, `docs/releases/*`, `docs/DEVELOPMENT.md`는 바꾸지 않았다.

## 9. 결정이 필요한 것

1. **릴리즈에 넣을 범위.** 이 브랜치만 따로 내지 말고 `fix/runner-suspend-recovery`를 기준으로 하는 것을 권한다. 이 브랜치, beta63, `a18ee08`이 모두 들어 있고 2절 4번의 문제까지 고쳤다. 여기에 그때 운영 중인 버전의 Discord 변경을 더해야 한다. 빼면 beta63 뒤에 생긴 기능이 사라진다. 합친 뒤에는 전체 시험을 다시 돌려야 한다. 그쪽 노트에는 Windows 실기 확인도 남았다고 적혀 있다.
2. **새 설치 패키지.** 관리웹 자동 복구(27, 28번)를 쓰려면 관리웹 컴퓨터에 새 패키지를 설치해야 한다. `fix/runner-suspend-recovery`는 실행기의 감독 프로그램도 바꿨으므로 그 기능은 실행기 컴퓨터에도 새 패키지가 필요하다.
3. **중단된 종료 복사본 30.8GB.** 적용하면 자동으로 지워진다. 남길 이유가 있으면 먼저 알려 줘야 한다.
4. **작업한 Mac에 남은 시험용 launchd 작업 10개.** 예전 시험이 남긴 것으로, 각각 16만~22만 번 다시 실행됐다. 2026-12-27 01:01부터는 다시 시작하지 않고 계속 켜져 있으며 CPU는 거의 쓰지 않고 메모리는 모두 합쳐 약 50MB다. 이미 있던 것이라 허락 없이 지우지 않았다.

## 10. 다시 확인하는 방법

```bash
npm ci --prefix frontend && npm run build --prefix frontend
./gradlew test bootJar                     # JDK 21
scripts/test-recovery-live.sh              # 실제 프로그램 복구 시험, 약 2분
python3 scripts/test-bootstrap.py
python3 scripts/test-runner-handoff.py
python3 scripts/test-update-rollback.py
```

`GameHostSpawnTest`, `HostReadinessTest`, `RunnerHostIntegrationTest`, `RunnerEndpointReuseTest`는 launchd로 Java를 실행한다. 저장소가 외장 디스크에 있으면 macOS가 막을 수 있으므로 내장 디스크의 사본에서 돌린다.

## 11. 릴리즈 노트 후보

- 서버 하나나 기능 하나의 설정 파일이 손상돼도 관리웹이 시작되고, 연결이 끊기거나 프로그램이 강제로 종료된 뒤에도 콘솔·업로드·재시작이 스스로 이어집니다.
- 예전 업데이트 파일과 중단된 작업이 남긴 파일을 자동으로 정리합니다. 관리웹이 비정상 종료된 뒤 스스로 다시 켜지는 기능은 새 설치 패키지부터 적용됩니다.

## 부록. 커밋별 변경 파일

`M`은 `src/main/kotlin/local/servermanager`, `T`는 `src/test/kotlin/local/servermanager`, `F`는 `frontend`를 줄인 것이다. 줄 수까지 보려면 `git show --stat <커밋>`을 쓴다.

**`6a59f7e`** Keep running games, their output and their exits when a connection or a log fails (파일 23개)

- `M/app/`: `ConsoleFiles.kt`, `SavedFiles.kt`
- `M/mods/`: `ModManagement.kt`
- `M/network/`: `DirectRelay.kt`, `GameHost.kt`, `GameHostLink.kt`, `NextConnection.kt`, `TcpRelayPeer.kt`
- `M/runner/`: `RunnerGateway.kt`, `RunnerMain.kt`, `StoppedSnapshots.kt`
- `M/server/`: `ServerManager.kt`
- `M/transfer/`: `WebDavSync.kt`
- `T/app/`: `ConsoleFilesTest.kt`
- `T/network/`: `GameHostTest.kt`, `HostReconnectTest.kt`, `TcpRelayPeerTest.kt`
- `T/runner/`: `RunnerConnectionTest.kt`, `RunnerExitRecordTest.kt`, `RunnerGatewayTest.kt`, `StoppedSnapshotsTest.kt`
- `T/server/`: `LocalServerExitTest.kt`
- `T/transfer/`: `WebDavSyncTest.kt`

**`1dcb20b`** Keep every other server working when the files of one server are damaged (파일 14개)

- `F/src/`: `main.tsx`
- `M/app/`: `Api.kt`, `DesktopManagement.kt`, `RuntimeUpdates.kt`, `Security.kt`
- `M/network/`: `GameNetwork.kt`
- `M/server/`: `AutoRestart.kt`, `PowerSaving.kt`, `RuntimeUpdate.kt`
- `T/app/`: `AuditLogTest.kt`, `RuntimeUpdatesTest.kt`, `ServiceRestartTest.kt`
- `T/network/`: `GameNetworkTest.kt`
- `T/server/`: `DamagedServerFilesTest.kt`

**`c462b0d`** Remove files that updates, uploads and cut-off copies leave behind (파일 15개)

- `M/app/`: `AppUpdates.kt`, `DesktopManagement.kt`, `UpdateFolders.kt`
- `M/mods/`: `PackUpdates.kt`
- `M/runner/`: `RunnerMain.kt`, `RunnerUpdater.kt`, `RunnerWorkspace.kt`, `StoppedSnapshots.kt`
- `M/transfer/`: `FileUploads.kt`
- `T/app/`: `UpdateFoldersTest.kt`
- `T/mods/`: `PackUpdatesTest.kt`
- `T/runner/`: `RunnerExitRecordTest.kt`, `RunnerUpdateTest.kt`, `RunnerWorkspaceTest.kt`
- `T/transfer/`: `FileUploadsTest.kt`

**`9d5220e`** Bring Discord alerts, panels and music back after an outage or a missing permission (파일 6개)

- `M/discord/`: `DiscordBot.kt`, `DiscordMinecraftModule.kt`
- `M/discord/music/`: `DiscordMusicPanel.kt`, `DiscordMusicPlayback.kt`
- `T/discord/`: `DiscordOutageTest.kt`
- `T/discord/music/`: `DiscordMusicPlaybackTest.kt`

**`f9caf7f`** Start the manager even when the saved settings of one feature are damaged (파일 21개)

- `F/src/`: `main.tsx`
- `M/agent/`: `PiHumanIntent.kt`, `ProjectAgentHistory.kt`, `ProjectAgentRouting.kt`, `ProjectAgentSchedules.kt`, `ProjectAgentStore.kt`
- `M/agentcli/`: `AgentApi.kt`
- `M/ai/`: `GeminiKeyPool.kt`, `OpenAIMainAgent.kt`
- `M/app/`: `Api.kt`, `LogFilters.kt`, `SavedFiles.kt`
- `M/assistant/`: `AssistantHarness.kt`
- `M/discord/`: `DiscordPanelStore.kt`, `DiscordSettings.kt`
- `M/discord/music/`: `DiscordMusicChannelStore.kt`, `DiscordMusicLibraryStore.kt`
- `M/network/`: `DirectRelayManager.kt`, `GameNetwork.kt`
- `M/transfer/`: `WebDavSettings.kt`
- `T/app/`: `DamagedSettingsTest.kt`

**`67d619a`** Carry out a cloud copy that is requested while another one runs (파일 2개)

- `M/transfer/`: `WebDavSync.kt`
- `T/transfer/`: `WebDavSyncTest.kt`

**`fdb60ad`** Let the web pages go on by themselves after an interruption (파일 65개)

- `F/mods-ui-tests/`: `force-disable.spec.ts`, `force-enable.spec.ts`, `live-crash.spec.ts`, `mixin-dialog.spec.ts`, `mods.spec.ts`, `operations-controls.spec.ts`, `qwen-settings.spec.ts`, `recovery.spec.ts`, `roles-sync.spec.ts`, `runner-updates.spec.ts`, `runtime-update.spec.ts`, `save-bar.spec.ts`, `uploads-pack-update.spec.ts`, `view-only.spec.ts`
- `F/nav-tests/`: `nav.spec.ts`
- `F/performance-tests/`: `console-chat.spec.ts`, `discord.spec.ts`, `folder-import.spec.ts`, `input.spec.ts`, `log-filters.spec.ts`, `logs.spec.ts`, `network-and-loaders.spec.ts`, `runners.spec.ts`, `tcp-relay.spec.ts`
- `F/settings-tests/`: `assistant.spec.ts`, `direct-relay.spec.ts`, `multi-server-ports.spec.ts`, `relay-first-selection.spec.ts`, `server-archive.spec.ts`
- `F/src/`: `AgentCliSettings.tsx`, `AgentKeySettings.tsx`, `AssistantPanel.tsx`, `Auth.tsx`, `Boundary.tsx`, `Console.tsx`, `DesktopSettings.tsx`, `DirectRelaySettings.tsx`, `DiscordModulesSettings.tsx`, `DiscordSettings.tsx`, `FileBrowser.tsx`, `FileUploadJobs.tsx`, `FolderDownloadButton.tsx`, `GameNetworkSettings.tsx`, `GoogleConnectionSettings.tsx`, `GroupedConsole.tsx`, `LogFilters.tsx`, `LogSearchResults.tsx`, `MainAgentSettings.tsx`, `Mods.tsx`, `PackUpdateDialog.tsx`, `QwenSettings.tsx`, `RunnerAssignment.tsx`, `RunnerSettings.tsx`, `RunnerSupportSsh.tsx`, `RuntimeFields.tsx`, `RuntimeUpdatePanel.tsx`, `ServerUpdateNotice.tsx`, `ServiceRestartPanel.tsx`, `TransferRecovery.tsx`, `WebDavSettings.tsx`, `connection.ts`, `main.tsx`, `nav.ts`, `useLogParser.ts`
- `F/`: `test-fallback.ts`

**`ffec97b`** Let no test leave a background host behind (파일 4개)

- `T/network/`: `GameHostSpawnTest.kt`, `TestHosts.kt`
- `T/runner/`: `RunnerEndpointReuseTest.kt`, `RunnerHostIntegrationTest.kt`

**`8051a35`** Start the manager again after a crash and keep it when an update cannot be used (파일 2개)

- `packaging/bootstrap/`: `Bootstrap.java`
- `scripts/`: `test-bootstrap.py`

**`c84f219`** Set up the runner's session even if the last connection ended inside a message (파일 2개)

- `M/runner/`: `RunnerMain.kt`
- `T/runner/`: `RunnerConnectionTest.kt`

**`3a92ce0`** Start a server again right after its players were disconnected (파일 3개)

- `M/network/`: `NextConnection.kt`
- `M/runner/`: `RunnerGateway.kt`
- `T/runner/`: `RunnerGatewayTest.kt`

**`22169cc`** Send an upload again when the connection to its runner was lost (파일 13개)

- `F/mods-ui-tests/`: `cancellable-uploads.spec.ts`
- `F/src/`: `FileUploadJobs.tsx`
- `M/runner/`: `RemoteFiles.kt`, `RunnerGateway.kt`, `RunnerMain.kt`, `RunnerWorkspace.kt`
- `M/server/`: `ServerManager.kt`
- `M/transfer/`: `FileUploads.kt`
- `T/runner/`: `LiveRunnerOperationsTest.kt`, `RunnerConnectionTest.kt`, `RunnerGatewayTest.kt`, `RunnerWorkspaceTest.kt`
- `T/transfer/`: `FileUploadsTest.kt`

**`781334d`** Keep the server list and the file list readable while servers change (파일 4개)

- `F/performance-tests/`: `folder-import.spec.ts`
- `F/src/`: `FileBrowser.tsx`
- `M/server/`: `ServerManager.kt`
- `T/server/`: `ServerManagerTest.kt`

**`063372d`** Check with the real programs that everything comes back by itself (파일 5개)

- `F/`: `playwright.recovery-live.config.ts`
- `F/recovery-live-tests/`: `StandInGame.java`, `recovery.spec.ts`, `world.ts`
- `scripts/`: `test-recovery-live.sh`

**`c219169`** Do not call a log search complete before its last rows are in the answer (파일 1개)

- `M/app/`: `LogSearch.kt`

**`08693e2`** Let the packaged app test run on the current page and end its hosts (파일 2개)

- `F/desktop-tests/`: `storage.spec.ts`
- `scripts/`: `test-desktop.sh`

**`686624c`** Pick ports for the voice test that nothing else can get (파일 1개)

- `T/network/`: `MultiServerHostTest.kt`

**`217917c`** Let the log and filter tests run on the current page (파일 2개)

- `F/filter-live-tests/`: `preferences.spec.ts`
- `F/log-tests/`: `server.spec.ts`

**`822284b`** Let four more test scripts end the hosts they started (파일 4개)

- `scripts/`: `test-log-filters.sh`, `test-logs.sh`, `test-runners-live.sh`, `test-security.sh`

**`74f2999`** Do not skip the last step of the recovery test when the program has it (파일 1개)

- `scripts/`: `test-recovery-live.sh`
