상태: 격리된 개발 후보 검증 완료 · 운영 미적용 · Windows 실기 절전/복귀 및 설치판 전환 검증 필요

# Edward 실행기 절전 복귀 후 허위 롤백 방지

## 기준과 재현

- 작업 브랜치 `fix/runner-suspend-recovery`. health `39dd1053f4d90331afcf61f78071eb65bcf0a247`와 beta63 소스 `25ab632a5fdae2635a05d925027ac3c2d07f351f`를 `6326c808deab546f47b97451549c44e338d37b97`로 합쳤다. 호스트 종료 승인 `a18ee080fa5eeb06c490c29492305cc3f578df94`까지 합친 기준은 `f1d364c23fedde3ece164e0ef7ddbc1ae78f9d7b`다. 두 병합 모두 충돌 없이 완료했다.
- Edward용 beta54 소스 `59c4817`와 통합 기준의 RunnerBootstrap.java는 같은 Git blob `bbf7299594479960171c46ab9044d390012619f6`이다. 이 코드로 만든 감독기에서 합성 키로 서명한 beta59가 정상 시작한 뒤 다음 시작 때 한 번 종료 코드 3을 내자 beta54로 복귀하고 beta59에 영구 실패 표시가 남았다. 동일 조건에서 패치한 감독기는 beta59로 다시 시작했다.
- 현장 제공 증거는 beta59의 기존 정상 적용, 서명 및 해시 확인, 47,958,128ms 시계 보정, 이후 실패 표시와 재다운로드 차단이다. 최초 실패 로그가 없어 절전이 직접 원인이었다고 단정할 수 없다. 현장 기기나 실제 다운로드 파일은 이번 시험에서 열지 않았다.

## 동작과 안전 경계

- 준비 신호와 약 3초의 생존을 확인한 버전을 known-good으로 기록한다. 관리 서버 접속 지연만으로 실패를 확정하지 않는다. 감독기가 활성화 기록을 인수해 보관하고 이전 접속 시한이 지나도 연결 성공 시 벽시계만으로 되돌리지 않는다.
- 단조 시계와 벽시계를 대조해 2초를 넘는 관측 공백과 시계 역행을 시간 예산에서 뺀다. 90초 동안 준비되지 않아도 살아 있는 자식은 WAITING / READY_TIMEOUT으로 관찰한다. 같은 자식이 늦게 준비될 수 있다. 무기한 멈춘 프로세스는 강제 종료하지 않으므로 관리자가 확인해야 한다.
- 실제 종료 또는 시작 I/O 오류는 첫 실패 뒤 3초, 두 번째 뒤 10초를 기다린다. 3회 연속 실패한 새 trial은 보류하고 검증 가능한 기존 버전으로 복귀한다. 이미 사용한 정상 버전은 포인터와 원본을 유지하고 HELD로 멈춘다. 약 60초 안정 실행 후 실패 횟수를 초기화한다. 즉시 반복되는 인계에도 제한이 있다.
- 파일별 임시 쓰기·강제 반영·원자적 교체와 별도 trial 포인터를 사용한다. 기존 감독기 잠금에 자식의 controller.lock과 PID/시작 시각 확인을 추가했다. 감독기가 사라졌을 때도 살아 있는 제어 계층 위로 다른 실행기나 설치기를 띄우지 않는다. 여러 파일 전체가 하나의 디스크 트랜잭션이라는 보장은 없다.
- 다운로드 패키지의 서명, 매니페스트, 크기, 해시, 파일 누락 등은 REJECTED로 구분한다. 기존 파일을 덮어쓰거나 수동 동의로 거부를 지우지 않는다. 정리 작업은 정상·시험·보류·재시도·기존 실패 표시가 가리키는 패키지를 보호한다.
- 복구 시험에서 관리 서버의 복사본 반영과 실행기의 완료 응답 수신 사이에 웹 시작이 새 실행 기록을 선점하는 오류도 재현했다. 종료 증거가 있는 마지막 복사본 인계 직후 기존 검증을 다시 실행한다. 관리 웹은 해당 실행기의 HOST_EXIT_LOCAL_PENDING 동안 잠금을 잡지 않고 최대 8초 기다린다. 미확정이면 새 실행을 예약하지 않는다. 원래의 PID·시작 시각·종료 코드·실행 토큰·완료 세대 검증은 그대로다. 시험 스크립트는 pipefail에서 목록 읽기가 조기 종료해 시작 버튼 검사가 빠지던 문제를 바로잡았다.

## 사용과 설치 전환

1. 이 디렉터리의 공통 시험 패키지는 서명·배포용이 아니다. 개발 브랜치의 VERSION은 통합 원본 그대로 0.7.0-beta.61이다. Windows 런타임, OS별 설치 스크립트와 릴리즈 서명이 없다. 실제 적용 전 별도 릴리즈 절차로 기존 배포판보다 높은 버전의 관리 앱과 실행기 설치판을 만들고 서명·해시와 설치 패키지 전체를 검증한다.
2. health 노트의 중단된 종료 복사본 약 30.8GB는 새 코드 실행 시 자동 정리될 수 있다. **첫 실행 전에** 보존 대상과 위치를 확인하고 중단된 복사본과 등록·업데이트·월드·관리 데이터를 별도로 안전하게 백업한다. beta63 토큰 저장 형식 때문에 관리 앱만 beta59로 내리면 안 된다. 복원은 호환되는 앱과 같은 시점 데이터로 계획한다.
3. beta54 설치 감독기는 앱 JAR 다운로드로 교체되지 않는다. 소유자가 승인한 점검 시간에 게임·전송·인계·고아 제어 프로세스가 없는지 확인한다. 구형 자식에는 독립 잠금이 없을 수 있다. 이전 설치 폴더를 보존하고 같은 Windows 계정과 원래 실행기 홈에서 검증된 새 CLI 설치판의 `install.cmd --install-only`를 사용한다. 자동 시작이 꺼져 있었다면 `--no-autostart`도 붙인다. 재등록하거나 실패 파일을 직접 지우지 않는다. 설치 실패 시 기존 설치 폴더와 호환 백업을 사용한다.
4. 별도 승인 후 새 설치판의 `run.cmd`로 시작한다. 등록, 감독기 버전, 호스트 연결, 기존 포인터와 게임 상태를 확인한다. 더 높은 번들로 전환되면 준비 확인 뒤 active를 갱신한다. 과거 beta59 표시는 남아도 더 낮은 베타로 내리지 않는다.
5. 조회는 같은 실행기 홈에서 `java -jar server-manager.jar --runner-status`, 관리 측은 기존 조회 권한으로 `scripts/sm-agent runners status <id>`의 `update.recovery`를 본다. 오프라인이면 웹과 원격 CLI가 마지막 보고만 표시하거나 기록이 없을 수 있다. HELD 상태에서는 원인을 제거하고 실행기와 감독기가 모두 멈췄음을 확인한 뒤 설치 폴더에서 로컬 소유자가 `runtime\bin\java.exe -jar runner-bootstrap.jar --resume`을 실행할 수 있다. 현재 버전의 비시험·비보류 상태만 허용하며 게임 시작 명령을 보내지 않는다.
6. LEGACY 등 재시도 가능한 보류 버전이 여전히 설치 자격을 갖춘 경우 관리 웹 → 서버 실행기 → 릴리즈 목록 새로고침 → 해당 버전 선택 → 필요한 동의 → **기존 패키지 검증 후 재시도**. 최근 패스키 인증을 한 활성 소유자만 가능하다. 자동 확인, 일반 설치, 등록자나 조회 토큰으로는 해제할 수 없다. 새로 받은 서명 메타데이터와 보존된 패키지가 모두 일치해야 하며 승인 한 번을 소비한다. 인계 오류가 나도 그 승인을 재사용하지 않는다. 게임·전송 중단이나 낮은 베타 설치 권한을 주지 않는다.

## 검증 기록 · macOS arm64, JDK 21

| 경로 | 결과와 확인 범위 |
| --- | --- |
| 오프라인 Gradle bootJar 및 지정 Kotlin 시험 | 87건 통과, 실패·건너뜀 0. 아래 클래스별 집계 참조 |
| DiscordCollaborationApiTest | 별도 1건 통과. 기존 보안 체인·패키지 CLI·가짜 Discord를 사용했다 |
| TypeScript 및 Vite 빌드, runner-release-picker.spec.ts | 빌드 성공, 브라우저 5건 통과. 모의 릴리즈 API에서 베타·안정판 동의, 구형 차단, 소유자 재시도, REJECTED 비활성 확인 |
| scripts/test-runner-recovery.py | 패키지 감독기 12건 통과. 알려진 정상 버전, 합성 시계 점프·역행·정지와 PID 재사용, 실제 90초 대기 후 같은 자식 복귀, 동시 잠금, 시험판 3회 실패와 복귀, 한도·resume, beta54 포인터 이행, 포인터 쓰기 오류, legacy·수동 동의, 해시·서명·누락 거부 |
| scripts/test-runner-handoff.py --candidate | 7가지 시나리오 통과. 실제 앱 JAR의 종료 코드 75 인계, 감독기 강제 종료 뒤 고아 자식과 오래된 PID에서 독립 잠금 확인 포함. 인계 대상은 임시 키로 서명한 시험용 자식 |
| scripts/test-runner-setup.py 및 scripts/test-update-rollback.py | 설치기 잠금·임시 교체·복구·등록 보존 시험 통과. 관리 앱과 실행기 각각 승인된 안정판 복귀·유지, 변조와 비승인 다운그레이드 거부, 시작 실패 복구 통과 |
| scripts/test-recovery-live.sh | 실제 웹·가상 패스키·격리된 관리 앱/실행기/상주 호스트와 모의 게임 2건 통과. 실행기 손실 뒤 같은 PID·출력·명령 복귀, 부재 중 종료와 파일 인계 뒤 시작·종료 버튼, 무응답 연결 교체 확인 |
| 패키지 명령 | 합성 beta54 상태와 beta59 LEGACY를 로컬 상태 명령으로 확인했다. sm-agent는 루프백 모의 API를 통해 지정된 실행기 한 건만 표시했다. Discord 이벤트·받은편지함 도움말도 확인했다 |

초기에 웹 시작이 EXIT_UNACKED로 실패했다. 인계 직후 재검사만 추가한 상태에서도 완료 응답 대기 중 같은 오류가 났다. 최종 시험은 위의 웹 대기 조건까지 포함하고, 누락되던 시작·종료 버튼 단계를 활성화해 통과했다. 시험 성공을 위해 종료 증명을 건너뛰거나 테스트에 지연 시간을 넣지 않았다.

Kotlin 집계는 AgentCliAccessTest 5, LiveRunnerOperationsTest 중 host 및 old completion 5, LocalAdminTest 3, RunnerConnectionTest 7, RunnerExitRecordTest 3, RunnerGatewayTest 14, RunnerReleaseApiTest 2, RunnerReleaseSelectionTest 6, RunnerServiceRestartTest 2, RunnerUpdateTest 12, StoppedSnapshotsTest 2, UpdateCoordinatorTest 17, UpdateFoldersTest 9다. 별도 Discord 1건을 합치면 88건이다. Gradle은 `--offline -x sableBridgeBuild`로 실행했고 기존 Sable 빌드 산출물을 사용했다. 전체 시험이나 Sable 재빌드는 하지 않았다.

### 로컬 재확인

소스 워크트리에서 실행한다. 아래 common은 설치용이 아니며 격리된 시험 스크립트에만 사용한다.

```sh
python3 -B scripts/test-runner-recovery.py ../candidate/common/runner-bootstrap.jar
python3 -B scripts/test-runner-handoff.py --candidate --bootstrap-jar ../candidate/common/runner-bootstrap.jar --runner-jar ../candidate/common/server-manager.jar
python3 -B scripts/test-runner-setup.py
python3 -B scripts/test-update-rollback.py
(cd frontend && node node_modules/@playwright/test/cli.js test -c playwright.settings.config.ts runner-release-picker.spec.ts)
SM_RECOVERY_PORT=14720 scripts/test-recovery-live.sh -g 'the runner is killed|the connection of the runner goes silent'
```

공통 패키지는 scripts/package-runner.py의 copy_common으로 만들고 최종 bootJar를 반영했다. 감독기 2개와 설치기 10개 클래스 및 진입점은 별도 javac 재컴파일과 대조했다. 앱은 최종 bootJar, 실행기·호스트 종료 관련 클래스, 빌드된 정적 웹 리소스와 일치한다.

| 파일 | SHA-256 |
| --- | --- |
| runner-bootstrap.jar | `5a8a35a79c6c16a7ce1492fb68191bdda0de8a51b680450cbf3f0040fb301e0d` |
| runner-setup.jar | `c7f9670bcbdd0ce97de19f25accb6895d6864eccd55c94b13eda107b3611637f` |
| server-manager.jar | `18a80de79b8d40c52fe5b6ea9b566c8920028c70a2e5d21212a44cdfd4bba0f5` |

Windows 물리 절전·최대 절전·재부팅, NTFS 잠금과 정전, 실제 beta54 설치판 전환, 인터넷 업데이트·서명 배포, 실제 Minecraft와 Discord 전송은 검증하지 않았다. 원격 배포, 운영 서비스 재시작, 현장 데이터 변경, 브리지 변경, 공개 게시와 푸시는 하지 않았다.

## 변경 파일 (통합 기준 이후)

- `docs/dev-notes/fix-runner-suspend-recovery.md`
- `frontend/settings-tests/runner-release-picker.spec.ts`
- `frontend/src/ReleasePicker.tsx`
- `frontend/src/RunnerSettings.tsx`
- `packaging/runner/RunnerBootstrap.java`
- `packaging/runner/RunnerSetup.java`
- `packaging/runner/RunnerSetupTest.java`
- `scripts/test-recovery-live.sh`
- `scripts/test-runner-handoff.py`
- `scripts/test-runner-recovery.py`
- `scripts/test-update-rollback.py`
- `src/main/kotlin/local/servermanager/agentcli/AgentApi.kt`
- `src/main/kotlin/local/servermanager/agentcli/LocalAdminCommands.kt`
- `src/main/kotlin/local/servermanager/app/UpdateFolders.kt`
- `src/main/kotlin/local/servermanager/runner/RunnerGateway.kt`
- `src/main/kotlin/local/servermanager/runner/RunnerMain.kt`
- `src/main/kotlin/local/servermanager/runner/RunnerRecovery.kt`
- `src/main/kotlin/local/servermanager/runner/RunnerRegistry.kt`
- `src/main/kotlin/local/servermanager/runner/RunnerUpdater.kt`
- `src/main/kotlin/local/servermanager/runner/RunnerUpdates.kt`
- `src/main/kotlin/local/servermanager/server/ServerManager.kt`
- `src/test/kotlin/local/servermanager/agentcli/AgentCliAccessTest.kt`
- `src/test/kotlin/local/servermanager/app/UpdateFoldersTest.kt`
- `src/test/kotlin/local/servermanager/runner/LiveRunnerOperationsTest.kt`
- `src/test/kotlin/local/servermanager/runner/RunnerGatewayTest.kt`
- `src/test/kotlin/local/servermanager/runner/RunnerReleaseApiTest.kt`
- `src/test/kotlin/local/servermanager/runner/RunnerReleaseSelectionTest.kt`
- `src/test/kotlin/local/servermanager/runner/RunnerUpdateTest.kt`
