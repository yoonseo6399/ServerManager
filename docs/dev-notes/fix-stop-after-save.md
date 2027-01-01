상태: 0.7.0-beta.68에 들어감. 시험 결과는 [candidate-after-beta.67.md](candidate-after-beta.67.md)
# 저장을 마친 뒤 끝나지 않는 서버에 정상 종료 신호 먼저 보내기

- 동작·조건·한계: [docs/STOP_AFTER_SAVE.md](../STOP_AFTER_SAVE.md)
- 배경: Distant Horizons 사전 생성 중 `stop`을 보내면 저장이 끝난 뒤에도 프로세스가 남는다. 외부 시험에서 SIGTERM으로 모두 종료되고 월드도 다시 열렸다. 기존 동작은 3분 뒤 강제 종료였다.

## 바뀐 파일
- `server/StopWatchdog.kt`: 저장 완료 판정(`StopSaveEvidence`), 유휴 판정(`ProcessActivity`, `WorldFolders`), 신호 1회(`StopMonitor`, `NormalTermination`).
- `server/ServerManager.kt`: 신호 연결, 코드 143 처리. 종료 기록(`finishExit`)과 재시작 대기(`restartAs`)는 beta.67에 있는 것을 쓴다.
- `server/ServerExit.kt`: 코드 143 설명.
- `runner/RunnerMain.kt`: 실행기에서 같은 규칙 적용. 종료 보고 형식은 그대로다.
- `network/GameHost.kt`: `terminate` 요청과 capability. 없는 상주 서비스에는 보내지 않는다.

## 시험
아래 결과는 모두 beta.67로 옮기기 전, beta.66 기준 코드에서 나온 것이다. 옮긴 뒤에는 아직 돌리지 않았다.

- 관련 테스트 33개 클래스, 149개 모두 통과(최종 코드). 새 테스트는 14개다.
  - `StopAfterSaveTest`(10): 실제 Java 프로세스로 정상 종료, 저장 뒤 멈춤, 신호 무시, 잠금 유지, 저장 미완료, `save-all flush`만 있음, 오류, CPU 사용, 자식 프로세스를 구분한다.
  - `StopAfterSavePathTest`(4): 관리 서버 직접 실행, 상주 서비스, 이전 상주 서비스, 실행기(종료 보고·업로드·재시작·서버 2개 동시 실행).
- `GameHostTest`의 콘솔 순서 검사는 가끔 실패한다. 60회씩 반복해 기준 코드 6회, 변경 코드 5회로 이번 변경과 무관하다.
- 실제 앱·실제 Forge(격리): loopback 관리 웹, 별도 데이터·홈·상주 서비스, Forge 1.20.1-47.4.29(모드 없음), Java 21. 저장 뒤 끝나지 않는 상황은 시험용 javaagent의 멈춘 스레드로 만들었다. 브라우저에서 버튼을 눌러 확인했다.
  - 종료: 36초 뒤 SIGTERM, 38.9초에 정지됨, 코드 143.
  - 재시작: 34.8초 뒤 새 프로세스, 같은 월드가 열리고 ERROR/FATAL 없음.
  - 정상 종료: 5.9초, 코드 0, 신호 없음.
  - 신호를 막은 경우: 3분 뒤 강제 종료, 코드 137.
- 기록된 실제 서버 로그 56개 재생(읽기 전용): 56개 모두 저장 완료로 인식, 저장 전에 인식한 것은 없음.

## 확인하지 못한 것
- Windows 실제 실행(신호 미지원으로 처리하는 분기만 단위 시험), Linux 실제 실행.
- Distant Horizons나 모드가 많은 팩에서 이 코드로 종료. 로그만 읽었다.
- 다른 컴퓨터에 페어링한 실행기. 실행기 경로는 실제 실행기 코드와 로컬 HTTP로 시험했다.
- 신호로 끝난 월드의 전체 지형 비교.
- 1.20.1 Forge 외의 로그 형식. 전체 테스트는 릴리즈 단계에서 돌린다.

## beta.67 위로 옮기며 고친 것
- `GameHost.kt` 2곳: beta.67의 첫 인사(전송 대기열로 보냄)와 `destroyForcibly()`를 남기고, `terminate()`를 더했다.
- `ServerManager.kt` 3곳: beta.67의 `watch`·`finishExit`·`ConsoleFiles` 읽기를 남기고, `terminated`/코드 143 판정과 `tracks(p)`를 더했다.
- 충돌로 표시되지 않은 두 곳: `RuntimeState.finishing` 중복 선언을 지웠다. capability 목록에는 `replace-drain`, `udp-port-reservations`, `exact-exit-ack`가 모두 있고, 정상 종료 신호를 쓸 수 있는 운영체제에서만 `terminate`가 더해진다.
- 재시작이 저장을 기다리는 부분은 beta.67에 이미 있어 바뀐 것이 없다.
- 알려진 한계: 신호를 보낸 직후 관리 웹이 꺼지고 그 사이 서버가 끝나면, 다시 켠 관리 웹은 코드 143을 실패로 기록한다. 서버 데이터에는 영향이 없다.

## 릴리즈 노트 후보
- 저장을 마쳤는데도 끝나지 않는 서버에 정상 종료 신호를 먼저 보냅니다. macOS·Linux에서 동작하며, 확인되지 않으면 기존 3분 규칙을 따릅니다.
