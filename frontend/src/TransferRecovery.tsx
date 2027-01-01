import {useEffect,useState} from 'react';
import {api,ApiError} from './http';
import {useAuth} from './Auth';
import {interrupted} from './connection';
type RunnerReport={receivedAt:number;report:{observedAt:number;phase:string;failure:string;httpStatus:number|null;gameObservation:string;dirtyMarker:boolean|null;stoppedCopies:number|null}};
type Recovery={transferId:string|null;runnerState:string;managerState:string;snapshotQueued:boolean;resetAllowed:boolean;reason:string;alert:string|null;observedAt:string;bytes:number|null;lastProgressAt:string|null;runnerReport:RunnerReport|null;hostExitIssue?:string|null;hostExitMissing?:string|null};
type Alert={instanceId:string;name:string;status:Recovery};
const labels:Record<string,string>={
 HOST_EXIT_LOCAL_PENDING:'상주 서비스 종료 승인 대기: 실행기에 미완료 인계 표시가 남아 있습니다. 원본 및 전송 기록을 보존하고 정상 인계를 기다립니다.',HOST_EXIT_MISSING_PROOF:'이전 게임이 끝났고 파일이 모두 인계됐는지 확인되지 않아 시작을 막아 두었습니다. 파일은 그대로 보존됩니다.',HOST_EXIT_MANAGER_UNCONFIRMED:'상주 서비스 종료 승인 대기: 동일 실행의 중앙 확정 복사본이 검증되지 않았습니다. 자동 복구를 재시도합니다.',HOST_EXIT_VERIFICATION_FAILED:'상주 서비스 종료 승인 대기: 실행기 또는 관리 서버 검증 실패. 지원되는 최신 상주 서비스와 연결을 확인하세요.',
 LEGACY_SNAPSHOT_CONFLICT:'기존 전송과 새 종료 복사본 충돌', RUNNER_OFFLINE:'실행기 통신 끊김 (절전·전원 종료·네트워크 등 실제 원인 미확인)',TRANSFER_ERROR:'파일 인계 오류 또는 재시도 대기',NO_PROGRESS:'미완료 파일의 수신 진전 없음',CORRUPT_TRANSFER_RECORD:'전송 기록 손상 또는 불일치',CORRUPT_SNAPSHOT_QUEUE:'종료 복사본 대기열 확인 필요',
 NO_PENDING_TRANSFER:'보존 및 재시도할 이전 전송 기록이 없습니다',TRANSFER_BUSY:'전송·반영 작업 실행 중',LEASE_ACTIVE:'종료 확인되지 않은 기존 실행 인계가 있습니다',SERVER_BUSY:'서버 또는 관련 작업 실행 중',IMPORT_ACTIVE:'가져오기 작업이 남아 있습니다',SNAPSHOT_NOT_CONFIRMED:'현재 종료 복사본을 확인하지 못했습니다',SNAPSHOT_ORDER_MISMATCH:'복사본 순서 불일치',RUNNER_MISMATCH:'실행기 불일치',DELTA_RECOVERY_REQUIRED:'이전 파일 반영 저널 복구 필요',RECENT_PROGRESS:'최근 전송 진전 또는 재시도 중',PRESERVE_AND_RETRY:'이전 전송 캐시를 보존하고 현재 복사본부터 다시 전송 가능',LOCAL_INSTANCE:'원격 실행기가 배정되지 않았습니다'
};
const label=(c:string)=>labels[c]||c;
const missing:Record<string,string>={
 NO_RECEIPT:'이전 실행의 파일을 관리 서버가 다 받았다는 영수증이 없습니다.',
 NO_EXIT_RECORD:'이전 실행이 끝났다는 기록이 관리 서버에 없습니다.',
 RUN_MISMATCH:'실행기에 남은 게임 기록과 관리 서버의 마지막 실행이 서로 다릅니다.',
 LEASE_OF_ANOTHER_RUN:'관리 서버가 다른 실행의 종료를 기다리고 있습니다.',
 TRANSFER_PENDING:'아직 끝나지 않은 파일 전송이 있습니다. 전송이 끝나면 다시 확인합니다.',
 BUSY:'서버에서 다른 작업이 진행 중입니다. 끝나면 다시 확인합니다.',
 PROCESS_UNCLEAR:'이전 게임 프로세스가 완전히 끝났는지 실행기가 확인하지 못했습니다. 실행기 컴퓨터를 다시 켜면 다시 확인합니다.',
 MANAGER_TOO_OLD:'관리 서버가 예전 버전이라 확인할 수 없습니다. 관리 서버를 업데이트하면 다시 확인합니다.'
};
export function TransferRecoveryAlerts({onOpen}:{onOpen:(id:string)=>void}){
 const [alerts,setAlerts]=useState<Alert[]>([]);
 useEffect(()=>{let closed=false,timer:ReturnType<typeof setTimeout>;async function poll(){try{const value=await api<Alert[]>('/admin/transfer-recovery-alerts');if(!closed)setAlerts(value);}catch(e){if(!closed&&!interrupted(e))setAlerts([]);}finally{if(!closed)timer=setTimeout(poll,15000);}}poll();return()=>{closed=true;clearTimeout(timer);};},[]);
 if(!alerts.length)return null;
 return <section aria-label="파일 인계 알림" className="alert error-banner" role="alert">{alerts.map(a=><div key={a.instanceId}><strong>{a.name}</strong> · {label(a.status.alert||'')} <button onClick={()=>onOpen(a.instanceId)}>파일 인계 확인</button></div>)}</section>;
}
export function TransferRecoveryPanel({id,onChanged}:{id:string;onChanged:()=>Promise<void>}){
 const auth=useAuth(),[status,setStatus]=useState<Recovery|null>(null),[error,setError]=useState(''),[pollError,setPollError]=useState(''),[notice,setNotice]=useState(''),[busy,setBusy]=useState(false),[confirming,setConfirming]=useState<string|null>(null);
 const path='/admin/instances/'+encodeURIComponent(id)+'/transfer-recovery';
 useEffect(()=>{let closed=false,timer:ReturnType<typeof setTimeout>;async function poll(){try{const value=await api<Recovery>(path);if(!closed){setStatus(value);setPollError('');}}catch(e){if(!closed){setStatus(null);setPollError((e as Error).message);}}finally{if(!closed)timer=setTimeout(poll,10000);}}poll();return()=>{closed=true;clearTimeout(timer);};},[path]);
 async function reset(){const expected=confirming;if(!expected||!status?.resetAllowed||status.transferId!==expected)return;setConfirming(null);
 setBusy(true);setError('');setNotice('');try{const body={transferId:expected,confirmed:true};try{await api(path,'POST',body);}catch(e){if(!(e instanceof ApiError)||e.status!==428)throw e;await auth.login(true);await api(path,'POST',body);}
 setNotice('전송 캐시 보존 완료 · 실행기 연결 후 재전송 결과를 확인하세요.');setStatus(await api<Recovery>(path));await onChanged();}catch(e){setError((e as Error).message);}finally{setBusy(false);}}
 return <section className="member" aria-label="파일 인계 복구" data-testid="transfer-recovery"><h3>파일 인계 복구</h3><p>전송 충돌이나 중단을 검사합니다. 초기화는 이전 임시 전송만 보존하고 접수된 원본 복사본의 재시도를 허용합니다. 게임 상태를 강제로 변경하지 않습니다.</p>
 {status?.alert&&<p role="alert" className="error-banner">{label(status.alert)}</p>}{status?.hostExitIssue&&status.hostExitIssue!==status.alert&&<p role="alert" className="error-banner">{label(status.hostExitIssue)}</p>}{status?.hostExitMissing&&missing[status.hostExitMissing]&&<p role="status">모자란 것: {missing[status.hostExitMissing]}</p>}
 {status&&<p className="muted">실행기: {status.runnerState==='ONLINE'?'온라인':status.runnerState==='OFFLINE_CAUSE_UNKNOWN'?'오프라인 (원인 미확인)':'상태 확인 중'} · 관리 상태: {status.managerState} · 종료 복사본: {status.snapshotQueued?'대기 중':'확인된 대기 없음'}{status.lastProgressAt?` · 최근 전송 진전: ${new Date(status.lastProgressAt).toLocaleString()}`:''}</p>}
 {status?.runnerReport&&<p className="muted">최근 실행기 진단 (관측: {new Date(status.runnerReport.report.observedAt).toLocaleString()}, 관리 서버 수신: {new Date(status.runnerReport.receivedAt).toLocaleString()}): {status.runnerReport.report.phase} · {status.runnerReport.report.failure}{status.runnerReport.report.httpStatus&&` · HTTP ${status.runnerReport.report.httpStatus}`} · 프로세스 관측 {status.runnerReport.report.gameObservation} · 미인계 표시 {String(status.runnerReport.report.dirtyMarker)} · 종료 복사본 {status.runnerReport.report.stoppedCopies??"확인 불가"}</p>}
 {(error||pollError)&&<p role="alert" className="error-banner">{error||pollError}</p>}{notice&&<p role="status">{notice}</p>}<p role="status">{status?label(status.reason):'전송 복구 조건 확인 중'}</p>
 <button disabled={busy||!status?.resetAllowed} onClick={()=>setConfirming(status?.transferId||null)}>전송 상태 초기화</button>
 {confirming&&<div className="member" aria-label="초기화 확인"><p>이전 전송 캐시만 복구 보관함에 보존합니다. 서버 월드, 원본 복사본 및 실행 기록은 삭제하지 않습니다.</p><button disabled={busy||!status?.resetAllowed||status.transferId!==confirming} onClick={()=>void reset()}>보존하고 재시도</button> <button onClick={()=>setConfirming(null)}>취소</button></div>}</section>;
}
