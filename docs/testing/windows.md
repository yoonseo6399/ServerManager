# Windows에서 시험하기

Windows에서 도는 것은 실행기, 게임 호스트, 설치기와 자동 업데이트다. 관리웹은 macOS에서만 돌린다.
팩 업데이트와 모드 관리의 판단은 관리웹이 하고, Windows 실행기는 그 결과로 파일을 바꾼다.

전체 Kotlin 시험은 Windows PC에서도 돌릴 수 있다. Mac 시험을 대신하지 않는다. 쉬고 있는 PC의 제한된 격리 안에서 돌기 때문에
아래 시험은 거기서 실패한다. **통과한 것으로 세지 않고, Windows라고 건너뛰게 하지도 않는다.**

## Windows에서 돌리지 않는 코드

| 까닭 | 시험 |
| --- | --- |
| 비밀 파일을 본인만 읽게 하는 Unix 권한을 쓴다. Windows에는 없어서 `UnsupportedOperationException`으로 멈춘다. 모두 관리웹의 저장소다. | 계정, 에이전트, Discord, 모델 키, Google, WebDAV, 실행기 등록, 웹 주소 권한 시험 |
| `git`, `python3`, `bash`, `sh`를 부른다. 시험용 PC에는 없다. | `CodeSubagentTest`, `LocalModelsTest`, `MainAgentCoordinatorTest`, `ProjectAgentReliabilityTest`, `ServerManagerTest` 1개 |
| 출력이 프로그램이 끝나기 전에 오는지 본다. 에이전트의 셸에 관한 것이다. | `ProjectAgentWorkflowTest` 1개 |

## 격리 때문에 확인할 수 없는 것

- **게임 호스트 띄우기**: `GameHostSpawnTest`, `RunnerEndpointReuseTest`, `RunnerHostIntegrationTest` 1개. WMI로 작업 개체 밖에 프로그램을
  띄우는데, 격리가 거절한다(0x80070005). 진짜 Windows 실행기에서는 업데이트 뒤 관리웹에 나오는 상주 서비스의 상태와 버전으로 본다.
- **바로가기(심볼릭 링크)를 거절하는지**: 링크를 만드는 데 권한이 필요하다. 그래서 링크를 보는 부분은 따로 된 시험에 두고,
  나머지는 Windows에서도 끝까지 돌게 한다.

## 시험을 쓸 때

- 이 프로그램의 Java는 `JavaRuntimes.own()`으로 적는다. Windows는 `java.exe`이고 `bin/java`는 없는 파일이다.
- Java는 Windows에서 파일 고유 번호(`fileKey`)를 주지 않는다. 같은 이름의 새 파일은 15초 동안 앞 파일의 만든 시각까지 물려받는다.
  `LogFilesTest`의 `windowsAttributes`가 같은 조건을 Mac에서 만든다.
- Windows는 누가 읽고 있는 파일의 교체를 거절한다. 내용을 쓰는 것은 된다.
- 바깥으로 나가거나 비교하는 경로는 `invariantSeparatorsPathString`으로 적는다.
