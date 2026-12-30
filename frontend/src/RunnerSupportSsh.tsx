import {useEffect,useState} from 'react';
import {api,ApiError} from './http';
import {useAuth} from './Auth';

type StandingStatus={stage:string;enabled:boolean;consentFingerprint?:string;grantFingerprint?:string;port?:number;hostPublicKey?:string;fingerprint?:string};
type Status={stage:string;port?:number;expiresAt?:number;hostPublicKey?:string;fingerprint?:string;runnerHome?:string};
export function RunnerSupportSsh({id,online}:{id:string;online:boolean}){
 const auth=useAuth();const [key,setKey]=useState(''),[minutes,setMinutes]=useState(30),[status,setStatus]=useState<Status>({stage:'OFF'}),[busy,setBusy]=useState(false),[error,setError]=useState('');
 const [standing,setStanding]=useState<StandingStatus>({stage:"OFF",enabled:false}),[standingKey,setStandingKey]=useState(""),[standingConfirm,setStandingConfirm]=useState(false),[standingError,setStandingError]=useState(""),[pollError,setPollError]=useState("");
 const endpoint=`/admin/runners/${id}/support-ssh`;
 useEffect(()=>{let alive=true;const poll=async()=>{try{const s=await api<Status>(endpoint);if(alive)setStatus(s);const allowed=await api<StandingStatus>(endpoint+"/standing");if(alive){setStanding(allowed);setPollError('');}}catch(e){if(alive)setPollError((e as Error).message);}};void poll();const timer=setInterval(()=>void poll(),3000);return()=>{alive=false;clearInterval(timer);};},[endpoint]);
 async function change(start:boolean){setBusy(true);setError('');try{if(start){const action=()=>api<Status>(endpoint,'POST',{publicKey:key.trim(),minutes});let result:Status;try{result=await action();}catch(e){if(!(e instanceof ApiError)||e.status!==428)throw e;await auth.login(true);result=await action();}setStatus(result);}else{await api(endpoint,'DELETE');setStatus(await api<Status>(endpoint));}}catch(e){setError((e as Error).message);}finally{setBusy(false);}}
 async function changeStanding(enable:boolean){
 setBusy(true);setStandingError("");try{
   if(enable){const action=()=>api<StandingStatus>(endpoint+"/standing","PUT",{publicKey:standingKey.trim(),confirmed:true});
    try{setStanding(await action());}catch(e){if(!(e instanceof ApiError)||e.status!==428)throw e;await auth.login(true);setStanding(await action());}
   }else{await api(endpoint+"/standing","DELETE");setStanding(await api<StandingStatus>(endpoint+"/standing"));}
   setStandingConfirm(false);
 }catch(e){setStandingError((e as Error).message);}finally{setBusy(false);}
 }
 const active=['REQUESTED','READY','CONNECTED','RECONNECTING'].includes(status.stage);
 return <><details><summary>임시 SSH 진단 연결</summary><p>소유자 전용 · 패스키 재인증 · 지정한 공개키로만 접속 · 최대 30분 · 허용 시간 중 재접속 가능.</p><p>접속자는 실행기 계정 권한으로 PowerShell 또는 셸을 실행하며, 그 계정이 읽거나 수정할 수 있는 파일에 접근할 수 있습니다. 게임을 종료하지 않고 연결할 수 있습니다. 실행기에서 RUNNER_SUPPORT_SSH_DISABLED=true를 설정하면 차단됩니다.</p><label>접속자의 OpenSSH 공개키<input aria-label="SSH 진단 공개키" value={key} onChange={e=>setKey(e.target.value)} placeholder="ssh-ed25519 AAAA…" maxLength={8192} disabled={busy||active}/></label><label>허용 시간 (분)<input aria-label="SSH 진단 시간" type="number" min={1} max={30} value={minutes} onChange={e=>setMinutes(Number(e.target.value))} disabled={busy||active}/></label><div className="actions"><button disabled={busy||active||standing.enabled||!online||!key.trim()||minutes<1||minutes>30} onClick={()=>void change(true)}>SSH 진단 허용</button><button disabled={busy||!active} onClick={()=>void change(false)}>SSH 진단 종료</button></div><p role="status">상태: {({OFF:'꺼짐',REQUESTED:'실행기 연결 준비 중',READY:'접속 대기',RECONNECTING:'중계 재연결 중',CONNECTED:'접속 중',CLOSED:'종료됨',FAILED:'연결 실패'} as Record<string,string>)[status.stage]||status.stage}{status.expiresAt&&active?` · 만료 ${new Date(status.expiresAt).toLocaleString()}`:''}</p>{status.runnerHome&&<p>실제 실행기 데이터 위치: <code>{status.runnerHome}</code></p>}{status.hostPublicKey&&active&&<><p>관리 서버의 루프백 전용 접속: <code>ssh -p {status.port} support@127.0.0.1</code></p><p>외부에서는 관리 서버에 기존 SSH로 로그인하거나 로컬 포워딩을 사용하세요. 실행기 공유기의 추가 포트포워딩은 필요 없습니다. 접속 전 아래 호스트 키를 확인하세요.</p><pre>{status.fingerprint}{'\n'}{status.hostPublicKey}</pre></>}{(error||pollError)&&<p role="alert">{error||pollError}</p>}</details><details aria-label="상시 내부 SSH"><summary>상시 내부 SSH 연결</summary>
 <p>실행기 설치자가 지정 공개키로 일회 동의하고 관리 웹 소유자가 패스키 확인 후 활성화합니다. 이후 연결 상태에서는 수동 발급 없이 관리 서버 루프백에서 접속할 수 있습니다. 공개 포트나 추가 관리자 권한을 만들지 않습니다.</p>
 <p>설치자 동의 명령: 설치판에 포함된 <code>standing-ssh-consent.command allow 접속자.pub</code> (Mac) 또는 <code>standing-ssh-consent.cmd allow 접속자.pub</code> (Windows). 같은 스크립트에 <code>revoke</code>를 전달하면 철회됩니다.</p>
 <p>실행기 동의 공개키: {standing.consentFingerprint||"미확인 / 미동의"}</p>
 <p role="status">상시 SSH: {({OFF:"꺼짐",OFFLINE:"실행기 오프라인",CONSENT_REQUIRED:"설치자 동의 필요",OWNER_REAPPROVAL_REQUIRED:"소유자 권한 재확인 필요",WAITING:"연결 준비 대기",REQUESTED:"연결 준비 중",READY:"접속 대기",CONNECTED:"접속 중",RECONNECTING:"중계 재연결 중"} as Record<string,string>)[standing.stage]||standing.stage}</p>
 {standing.grantFingerprint&&<p>허용 공개키: {standing.grantFingerprint}</p>}
 {!standing.enabled&&<><label>상시 SSH 접속자 공개키<input aria-label="상시 SSH 공개키" value={standingKey} onChange={e=>{setStandingKey(e.target.value);setStandingConfirm(false)}} maxLength={8192}/></label><label><input type="checkbox" checked={standingConfirm} onChange={e=>setStandingConfirm(e.target.checked)}/> 이 공개키의 소유자가 실행기 계정으로 지속적인 셸 접속을 할 수 있음을 확인합니다.</label><button disabled={busy||!online||!standing.consentFingerprint||!standingKey.trim()||!standingConfirm} onClick={()=>void changeStanding(true)}>상시 SSH 허용</button></>}
 {standing.enabled&&<button disabled={busy} onClick={()=>void changeStanding(false)}>상시 SSH 철회</button>}
 {standing.hostPublicKey&&standing.port&&<><p>관리 서버 내부 접속: <code>ssh -p {standing.port} support@127.0.0.1</code></p><p>아래 호스트 키를 정확히 확인한 후 연결하세요. 새 연결 준비 시 키와 포트가 변경될 수 있습니다.</p><pre>{standing.fingerprint}{"\n"}{standing.hostPublicKey}</pre><p>관리 서버 로컬 CLI: <code>java -jar server-manager.jar --manager-standing-ssh-info={id}</code></p></>}
 {standingError&&<p role="alert">{standingError}</p>}</details></>;
}
