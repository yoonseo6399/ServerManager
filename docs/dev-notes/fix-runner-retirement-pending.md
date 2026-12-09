상태: RunnerRegistryTest 통과, TypeScript/Vite 빌드 통과; beta47 통합

배정 서버가 있으면 실행기 폐기를 거부한다. STOPPED여도 미완료 변경이 있을 수 있으므로 전송 및 재배정을 먼저 완료한다. 베타 실행기도 0.4.5 이상이면 동기화 지원으로 판별한다. Playground 현재 배정 실행기는 enabled=false, pending snapshot 없음, runner-edits.pending 잔존. 미전송 여부 미확인으로 마커 보존.

사용자 중앙 파일 사용 승인 후 Playground 상태 백업 및 잔존 runner-edits.pending 제거 완료. 최신 중앙 복사본은 2026-12-08T09:19:26Z. 기존 실행기 폐기 상태 유지.
