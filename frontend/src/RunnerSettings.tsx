import {RunnerSupportSsh} from './RunnerSupportSsh';
import {ReleasePicker} from './ReleasePicker';
import {RunnerUpdateStatus} from './RunnerUpdateStatus';
import {memo,useEffect,useState} from 'react';
import {api,ApiError} from './http';
import {useAuth} from './Auth';

type Recovery={superseded?:boolean;rejection?:string|null;version:string;phase:string;reason:string;attempts:number;knownGood:string|null;blockedVersion:string|null;block:string|null;supported:boolean};
const recoveryLabels:Record<string,string>={
 START:'시작 확인 중',READY:'시작 확인',RECOVERED:'재시도 후 시작 확인',RETRY:'같은 버전 재시도 중',RETRY_LIMIT:'반복 실패 · 5분마다 다시 시도',
 HOST_UNAVAILABLE:'상주 게임 서비스 연결 대기',READY_TIMEOUT:'준비 신호 지연 · 실행 중인 프로세스 유지',EARLY_EXIT:'시작 확인 전 종료',
 PROCESS_EXIT:'제어 계층 종료',IO:'설치 상태 기록 오류',HANDOFF_LIMIT:'연속 인계 중단',CONTROLLER_ALIVE:'기존 제어 계층 실행 중',
 NO_RECORD:'감독 기록 없음',INVALID_RECORD:'감독 기록 확인 불가',LEGACY:'이전 설치판의 시작 실패 기록 · 원인 미확인',
 REJECTED:'패키지 검증 거부 · 재시도 차단',DEFERRED:'새 버전 시작 보류',HANDOFF_IO:'설치 상태 기록 실패로 적용 보류'
};
function RecoveryStatus({value:r}:{value:Recovery}){
 return <div><p>실행기 감독 · {r.version} · {recoveryLabels[r.reason]} · 연속 실패 {r.attempts}/3 · 시작 확인 버전 {r.knownGood||'미확인'}</p>
 {r.blockedVersion&&r.block&&<p>{r.superseded?'지난 기록':'적용 보류'} · {r.blockedVersion} · {recoveryLabels[r.block]}{r.rejection&&' · '+r.rejection}{r.superseded&&' · 지금은 업데이트를 막지 않습니다'}</p>}
 {!r.supported&&<p>이 설치판도 자동 업데이트를 받습니다. 다만 시작에 한 번 실패한 버전은 새 실행기 설치판을 적용해야 다시 시도할 수 있습니다.</p>}</div>;
}
type Runner={restartSupported?:boolean;restart?:{stage:string;message:string};id:string;name:string;platform:string;registeredBy:string;registeredByName?:string;canGrant?:boolean;createdAt:string;version:string;enabled:boolean;allowedInstanceIds:string[];online:boolean;lastSeen:string|null;remoteUpdateSupported?:boolean;releaseSelectionSupported?:boolean;rollbackSupported?:boolean;update?:{phase:string;latest:string|null;downloadedBytes:number;totalBytes:number;recovery?:Recovery|null}|null};
const updateLabels:Record<string,string>={IDLE:'확인 전',REQUESTED:'요청 전달 중',CHECKING:'새 버전 확인 중',VERIFYING:'게시자 서명·파일 무결성 검증 중',DOWNLOADING:'서명 업데이트 다운로드 중',READY:'다운로드·서명 검증 완료',WAITING:'서버 정상 종료 또는 전송 완료 대기',PAUSING:'받은 파일을 보존하고 전송 중지 중',RESTARTING:'실행기 재시작·재연결 중',CURRENT:'최신 버전',FAILED:'업데이트 실패 · 네트워크, 서명 또는 실행기 로그를 확인하세요',UNSUPPORTED:'자동 업데이트 설치판이 필요합니다'};
function supportsUpdate(version:string){const m=/^(\d+)\.(\d+)\.(\d+)(?:-beta\.(\d+))?$/.exec(version);if(!m)return false;const p=m.slice(1,4).map(Number);return p[0]>0||p[1]>4||p[1]===4&&(p[2]>4||p[2]===4&&!m[4]);}
type Instance={config:{id:string;name:string}};

export const RunnerSettings=memo(function RunnerSettings({instances}:{instances:Instance[]}){
 const auth=useAuth();
 const version=auth.session.appVersion;
 const release='https://github.com/yoonseo6399/ServerManager/releases';
 const validVersion=/^\d+\.\d+\.\d+(?:-beta\.\d+)?$/.test(version);
 const download=(platform:string,ui=false)=>validVersion?`${release}/download/v${version}/ServerManager-Runner-${ui?'UI-':''}${version}-${platform}.zip`:release;
 const [rows,setRows]=useState<Runner[]>([]),[name,setName]=useState(''),[code,setCode]=useState(''),[busy,setBusy]=useState(false),[error,setError]=useState(''),[pollError,setPollError]=useState(''),[notice,setNotice]=useState('');
 const registeredRunners=rows.filter(row=>row.enabled);
 const load=async()=>{const list=await api<Runner[]>('/runners');setRows(Array.isArray(list)?list:[]);};
 useEffect(()=>{let live=true;let timer:ReturnType<typeof setTimeout>;const poll=async()=>{try{if(!document.hidden){const list=await api<Runner[]>('/runners');if(live){setRows(Array.isArray(list)?list:[]);setPollError('');}}}catch(e){if(live)setPollError('실행기 목록을 불러오지 못했습니다. '+(e as Error).message);}finally{if(live)timer=setTimeout(poll,2000);}};poll();return()=>{live=false;clearTimeout(timer);};},[]);
 async function run(action:()=>Promise<void>,message:string){setBusy(true);setError('');setNotice('');try{try{await action();}catch(e){if(!(e instanceof ApiError)||e.status!==428)throw e;await auth.login(true);await action();}await load();setNotice(message);}catch(e){setError((e as Error).message);}finally{setBusy(false);}}
 return <section className="settings-panel runner-settings" aria-labelledby="runner-heading"><h2 id="runner-heading">서버 실행기</h2><p>Mac·Windows 컴퓨터를 등록해 두면 켜져 있는 실행기에 서버를 배정할 수 있습니다. 초대 사용자도 자기 컴퓨터를 등록할 수 있습니다.</p>
 {(error||pollError)&&<div role="alert" className="alert error-banner">{error||pollError}</div>}{notice&&<div role="status" className="notice alert">{notice}</div>}
 <h3>1. 실행할 컴퓨터에 설치</h3><p><strong>UI 설치판 · 친구에게 추천</strong> — 창에서 관리 주소와 등록 코드를 입력하고 설치합니다. Java가 포함되어 있고 로그인 자동 대기를 선택할 수 있습니다.</p><div className="actions"><a className="button-link" href={download('mac-universal',true)}>Mac UI 설치판</a><a className="button-link" href={download('windows-x64',true)}>Windows UI 설치판</a></div><p className="muted">ZIP 전체를 풀고 Mac은 Server Manager Runner Installer.app, Windows는 Setup.cmd를 여세요. 웹에서 패스키로 발급한 코드를 설치 창에 붙여넣으세요.</p>
 <details><summary>CLI 설치판 · 터미널 사용자</summary><div className="actions"><a className="button-link" href={download('mac-universal')}>Mac CLI 설치판</a><a className="button-link" href={download('windows-x64')}>Windows CLI 설치판</a></div><p className="muted">압축을 풀고 터미널에서 Mac은 ./install.command, Windows는 install.cmd를 실행하세요. --help로 옵션을 확인할 수 있습니다. --no-autostart는 로그인 자동 대기를 끕니다. 두 설치판은 같은 실행기와 등록 정보를 사용합니다.</p></details>
 <h3>2. 패스키로 등록 코드 발급</h3><label className="security-label">실행기에 입력할 관리 웹 주소<input readOnly value={auth.session.publicOrigin||window.location.origin} onFocus={e=>e.target.select()}/></label><p className="muted">아래 코드를 발급한 뒤 실행기에 관리 웹 주소와 코드를 입력하세요. 패스키 확인이 필요한 경우 인증창이 열립니다.</p>
 <label className="security-label">새 실행기 이름<input value={name} maxLength={80} onChange={e=>setName(e.target.value)}/></label>
 <button disabled={busy||!name.trim()} onClick={()=>run(async()=>{const result=await api<{code:string}>('/runners/enroll','POST',{name:name.trim()});setCode(result.code);},'5분 동안 유효한 등록 코드를 발급했습니다.')}>패스키로 실행기 등록 코드 발급</button>
 {code&&<label className="security-label">한 번만 표시되는 등록 코드<input readOnly value={code} onFocus={e=>e.target.select()}/></label>}
 <h3>3. 등록된 실행기에 서버 허용</h3><p>기기 등록자·전체 관리자·소유자가 서버별 사용을 허용하면 해당 서버의 관리자와 소유자가 서버 화면에서 실행 위치를 선택할 수 있습니다.</p>
 <details><summary>기존 마크 서버 폴더 연결하기</summary><p>웹에서 기존 파일과 같은 종류·Minecraft·로더 버전으로 서버를 생성하세요. 런처 설치는 생략하고 아래 서버 ID를 실행기 설치 창의 ‘기존 마크 서버 폴더’에 입력한 뒤 실제 폴더를 선택하세요. 폴더는 원래 위치에서 실행됩니다. 등록 후 이 서버의 사용을 허용하고 실행 위치를 배정하면 시작할 수 있습니다.</p>{instances.map(({config:i})=><label className="security-label" key={i.id}>{i.name} · 서버 ID<input readOnly value={i.id} onFocus={e=>e.target.select()}/></label>)}<p className="muted">첫 실행은 선택한 폴더를 원본으로 사용합니다. 이후 웹 파일 관리와 실행기 간 동기화가 적용되며 외부에서 폴더를 수정하면 덮어쓰기 대신 재등록을 안내합니다. 기존 서버를 별도 프로그램으로 동시에 실행하지 마세요.</p></details>
 {!registeredRunners.length&&<p className="notice">아직 등록된 실행기가 없습니다. 위 단계로 컴퓨터를 등록하면 연결 상태가 여기에 표시됩니다.</p>}
 {registeredRunners.map(row=><div className="member" key={row.id}><strong>{row.name} · {row.platform} · {row.online?'온라인':'오프라인'}</strong><p className="muted">버전 {row.version} · {row.version.includes('-beta.')?'BETA':'STABLE'} 채널 · 마지막 연결 {row.lastSeen?new Date(row.lastSeen).toLocaleString():'없음'}</p>
 {auth.session.user?.owner&&row.enabled&&<RunnerSupportSsh id={row.id} online={row.online}/>}
 <RunnerUpdateStatus id={row.id} online={row.online}/><div className="runner-update" aria-label={`${row.name} 업데이트`}>
 <p role="status">업데이트: {row.update?row.update.phase==='FAILED'&&row.update.recovery?.blockedVersion&&row.update.recovery.blockedVersion===row.update.latest?'선택한 버전 적용 보류':updateLabels[row.update.phase]||'상태 확인 중':supportsUpdate(row.version)?'연결 후 상태 확인':'최초 1회 실행기를 0.4.4 이상으로 업데이트하세요.'}{row.update?.latest&&` · 대상 ${row.update.latest}`}{!row.online&&' · 현재 오프라인'}</p>
 {row.update?.recovery&&<RecoveryStatus value={row.update.recovery}/>}
 {row.update?.phase==='DOWNLOADING'&&row.update.totalBytes>0&&<><progress aria-label={`${row.name} 업데이트 다운로드`} max={row.update.totalBytes} value={row.update.downloadedBytes}/><span> {Math.floor(row.update.downloadedBytes*100/row.update.totalBytes)}%</span></>}
 {(row.registeredBy===auth.session.user?.id||auth.session.user?.owner)&&<div className="actions">
 <button disabled={busy||!row.enabled||!row.online||!row.remoteUpdateSupported||['REQUESTED','CHECKING','DOWNLOADING','PAUSING','RESTARTING','UNSUPPORTED'].includes(row.update?.phase||'')} onClick={()=>run(()=>api(`/runners/${row.id}/update`,'POST',{pauseTransfer:false}),'서명 업데이트를 요청했습니다. 게임과 전송을 마치면 적용합니다.')}>원격 업데이트 요청</button>
 <button disabled={busy||!row.enabled||!row.online||!row.remoteUpdateSupported||['REQUESTED','PAUSING','RESTARTING','UNSUPPORTED'].includes(row.update?.phase||'')} onClick={()=>run(()=>api(`/runners/${row.id}/update`,'POST',{pauseTransfer:true}),'업데이트 준비 후 전송을 잠시 멈추고 재연결해 이어받습니다. 실행 중인 게임은 정상 종료까지 기다립니다.')}>전송 잠시 멈추고 업데이트</button>

 <button disabled={busy||!row.enabled||!row.online||!row.restartSupported||['REQUESTED','RESTARTING'].includes(row.restart?.stage||'')} onClick={()=>{if(window.confirm('실행기 프로그램을 재시작합니다. 실행 중인 게임은 상주 서비스가 유지하지만, 접속·전송·서버 준비 중이면 거부됩니다. 계속할까요?'))run(()=>api(`/runners/${row.id}/restart`,'POST',{}),'재시작을 요청했습니다. 잠시 후 다시 연결됩니다.');}}>실행기 재시작</button>
 </div>}
 {row.restart&&<p role="status" aria-label={`${row.name} 재시작 상태`}>{row.restart.stage} · {row.restart.message}</p>}
 {!row.restartSupported&&<p className="muted">재시작 지원 확인 중 · 온라인 상태의 설치판 실행기가 필요합니다.</p>}
 {(row.registeredBy===auth.session.user?.id||auth.session.user?.owner)&&<ReleasePicker heldVersion={row.update?.recovery?.blockedVersion}
 canRetry={!!auth.session.user?.owner&&!!row.update?.recovery?.supported&&row.update.recovery.block!=='REJECTED'}
 endpoint={`/runners/${row.id}/releases`} supported={!!row.releaseSelectionSupported&&row.online&&row.enabled} busy={busy||['REQUESTED','CHECKING','DOWNLOADING','VERIFYING','PAUSING','RESTARTING'].includes(row.update?.phase||'')} unsupportedMessage="먼저 위의 원격 업데이트 요청으로 실행기를 최신 안정판으로 업데이트하세요. 재연결 후 릴리즈 선택이 활성화됩니다." onInstall={(version,allowPrerelease,allowRollback,retry)=>run(()=>api(`/runners/${row.id}/update`,'POST',{pauseTransfer:false,version,allowPrerelease,allowRollback,...(retry?{retryFailed:true}:{})}),`${version} 설치를 요청했습니다. 진행 상태와 로그에서 적용 결과를 확인하세요.`)}/>}
 {!row.rollbackSupported&&<p className="muted">안정판 롤백은 새 실행기 설치판을 한 번 적용해야 지원됩니다. 등록 정보는 유지됩니다.</p>}
 <p className="muted">기기 등록자와 소유자만 요청할 수 있습니다. 서명을 검증하며 게임을 강제로 종료하지 않습니다. 구형 실행기는 기존 자동 업데이트를 기다리거나 최신 설치판을 한 번 적용해야 원격 요청을 받을 수 있습니다.</p>
 </div>
 <><p>기기 등록 계정: {row.registeredByName||row.registeredBy} · 서버별 사용 허용</p>{!(row.canGrant??(row.registeredBy===auth.session.user?.id))&&<p className="notice">현재 계정은 허용 상태를 조회할 수 있습니다. 기기 등록자·전체 관리자·소유자 계정에서 아래 서버를 허용하세요.</p>}<div className="permission-grid">{instances.map(({config:i})=><label key={i.id} className="check-label"><input type="checkbox" aria-label={row.name+' · '+i.name+' 사용 허용'} disabled={busy||!row.enabled||!(row.canGrant??(row.registeredBy===auth.session.user?.id))} checked={row.allowedInstanceIds.includes(i.id)} onChange={e=>{const allowed=e.target.checked;run(()=>api(`/runners/${row.id}/allow/${i.id}`,allowed?'PUT':'DELETE'),allowed?'이 서버의 실행을 허용했습니다.':'이 서버의 새 배정을 막았습니다.');}}/>{i.name}{!row.allowedInstanceIds.includes(i.id)&&' · 사용 허용 필요'}</label>)}</div></>
 {(row.registeredBy===auth.session.user?.id||auth.session.user?.owner)&&<button disabled={busy||!row.enabled} onClick={()=>{if(confirm(`${row.name} 실행기 등록을 폐기할까요?`))run(()=>api(`/runners/${row.id}`,'DELETE'),'실행기를 폐기했습니다.');}}>기기 등록 폐기</button>}
 </div>)}
 </section>;
});
