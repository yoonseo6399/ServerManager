상태: 구현·범위 테스트 완료, 전체 suite 확인 중 (release/0.7.0-beta.37 기반)
# feat/runner-java-selection

## 변경
- 실행기 Java 선택: 실행기가 표준 설치 위치(macOS JavaVirtualMachines·Homebrew, Windows Program Files 공급사 폴더, Linux /usr/lib/jvm, SDKMAN, JAVA_HOME)에서 Java를 찾아 `-XshowSettings:properties -version`으로 버전·공급사를 확인한다(5분 캐시).
  - `Instance.runnerJava`(null=자동). 자동은 내장 Java가 충분하면 그대로(이전 동작), 부족하면 조건을 만족하는 가장 낮은 버전.
  - 직접 선택한 경로는 실행기가 스스로 찾은 목록에 있어야만 실행한다. 관리웹이 보낸 임의 경로는 실행하지 않는다.
  - 시작 로그에 선택된 Java 버전·공급사·경로를 남긴다. 설치기도 선택한 Java를 쓴다.
- 실행기 메모리 보고: 실행기가 30초마다(세션 시작 시 즉시) 물리·여유·예약·상한·실행 중 예약 메모리를 `runtime-capability`(JAVA_SELECT_V1, features 목록)로 보낸다. 관리웹은 원격 서버의 메모리 범위를 이 보고로 검사·표시하고, 보고가 없으면 실행기가 시작 시 검사하도록 하한만 확인한다.
- JVM 인수: `Instance.jvmArgs`. 허용 목록(`JvmArgs.validate`) — -XX 플래그/옵션(OnError·VMOptionsFile·HeapDumpPath 등 제외), -D 속성(경로·URL 문자·코드 로딩 속성 제외), -Xss/-Xmn, --add-opens/exports/reads, 몇 개의 단순 옵션. 힙 크기 옵션은 메모리 설정으로 일원화. 로컬·원격 실행 인수 생성 시점에 항상 다시 검사한다.
- 호환성:
  - 새 필드는 null이면 JSON에서 생략되어 이전 실행기도 그대로 파싱한다. 값이 있으면 지원하지 않는 실행기로는 시작·설치를 명확한 메시지로 거부한다.
  - 관리웹·실행기의 메시지 파서를 알 수 없는 필드 허용으로 바꿔, 한쪽이 더 새 버전이어도 메시지 전체가 버려지지 않는다.
  - 원격 서버 저장 시 관리웹 컴퓨터에 `javaPath`가 없어도 저장된다(이전에는 관리 Mac에 같은 경로가 없으면 거부).
  - 실행기를 바꾸면 Java 선택을 자동으로 되돌리고, 새 실행기 상한보다 메모리가 크면 알린다.
  - 폴더·ZIP 가져오기의 필요 Java 선택지를 8/11/16/17/21/25로 넓혔다(`Launchers.supportedJava`).
- API: `GET /api/instances/{id}/runtime`(권한 검사). 설정 화면: 원격 서버는 Java 드롭다운·실행기 기준 메모리, JVM 인수 입력.

## 테스트
- 새 17개: JvmArgsTest 4, JavaRuntimesTest 5, RunnerRuntimeCompatibilityTest 3, RemoteRuntimeSettingsTest 4, RunnerRuntimeReportGatewayTest 1. 통과.
- frontend `tsc -b && vite build` 통과.
- 미실행: 실제 원격 실행기에서 다른 Java로 Minecraft 시작(이 Mac에는 Java 21만 3개), Windows 탐색 경로 실기, Playwright UI.

## 릴리즈 노트
- 원격 실행기에서도 서버별 Java를 고를 수 있습니다. 실행기가 찾은 Java 목록에서 선택하며, 자동이면 이전처럼 내장 Java를 우선합니다.
- 서버 설정의 메모리 상한을 실제 실행 컴퓨터(실행기) 기준으로 표시·검사합니다.
- 서버 설정에서 추가 JVM 인수를 지정할 수 있습니다. 명령 실행·에이전트·경로 옵션은 안전을 위해 거부합니다.
- 관리웹과 실행기 버전이 달라도 새 메시지 필드 때문에 명령이 무시되지 않습니다.
