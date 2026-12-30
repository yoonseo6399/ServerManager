import {useEffect,useState} from 'react';
import {api,ApiError} from './http';
import {useAuth} from './Auth';
import {useFirstLoad} from './connection';

type Credential={id:string;name:string;createdAt:string;expiresAt:string|null;noExpiry?:boolean;scopes:string[];instanceIds:string[];runnerIds:string[];status:'ACTIVE'|'EXPIRED'|'REVOKED';revokedAt:string|null;lastUsedAt:string|null};
type Overview={enabled:boolean;scopes:string[];noExpiryScopes?:string[];credentials:Credential[]};
/** The one-time issuing result. Kept only in component state; never written to storage, the URL or the console. */
type Issued={token:string;name:string;noExpiry:boolean};
type Runner={id:string;name:string;platform:string;enabled:boolean;online:boolean;allowedInstanceIds:string[]};
type Instance={config:{id:string;name:string;runnerId?:string|null}};

const scopeLabels:Record<string,string>={'instances:read':'서버 상태 조회','runners:read':'실행기 상태·중계 진단 조회','logs:read':'정제된 서버 로그 조회 (민감)','import:plan':'ZIP 가져오기 계획 (dry-run)'};
const ttlChoices=[[15,'15분'],[30,'30분'],[60,'1시간'],[240,'4시간'],[1440,'24시간 (최대)']] as const;
/** Select value for the explicit no-expiry choice. Never sent as a number: the request uses noExpiry=true instead of a sentinel TTL. */
const NO_EXPIRY='none';
const statusLabels={ACTIVE:'사용 중',EXPIRED:'만료',REVOKED:'폐기'};

/** ASCII [A-Za-z0-9_-] only, so it is safe both as a download name and inside the suggested shell commands. */
function tokenSlug(name:string){return name.normalize('NFKC').replace(/[^A-Za-z0-9_-]+/g,'-').replace(/-+/g,'-').replace(/^[-_]+|[-_]+$/g,'').slice(0,40).replace(/[-_]+$/,'')||'agent';}
/** Download name, e.g. "Edward 진단" -> "sm-agent-Edward.token". No path separators, dots or control characters. */
export function tokenFileName(name:string){return `sm-agent-${tokenSlug(name)}.token`;}
/** Per-credential destination on the agent computer, e.g. "edward.token", so a second credential never replaces the first. */
export function tokenDestName(name:string){return `${tokenSlug(name).toLowerCase()}.token`;}
/**
 * One fail-closed command for the agent computer. Both names come from tokenSlug ([A-Za-z0-9_-] only), so they are safe inside
 * the quotes. The guarded block refuses a missing/non-regular/symlinked download, an existing (or dangling-symlink) destination
 * and a symlinked or foreign-owned directory; any chmod/mv failure stops it (sh -e). whoami runs only after it succeeded, so a
 * conflict never authenticates with an older file.
 */
export function tokenSteps(fileName:string,destName:string){
 return `sh -eu -c '
src="$HOME/Downloads/${fileName}"; dir="$HOME/.config/sm-agent"; dst="$dir/${destName}"
if [ ! -f "$src" ] || [ -L "$src" ]; then echo "받은 토큰 파일이 없거나 일반 파일이 아닙니다: $src" >&2; exit 1; fi
if [ -e "$dst" ] || [ -L "$dst" ]; then echo "이미 있습니다. 덮어쓰지 않고 중단합니다: $dst" >&2; exit 1; fi
mkdir -p "$dir"
if [ -L "$dir" ] || [ ! -d "$dir" ] || [ ! -O "$dir" ]; then echo "보관 폴더가 안전하지 않습니다: $dir" >&2; exit 1; fi
chmod 700 "$dir"; chmod 600 "$src"; mv -n "$src" "$dst"
if [ -e "$src" ] || [ -L "$dst" ] || [ ! -f "$dst" ]; then echo "이동을 확인하지 못했습니다" >&2; exit 1; fi
' && SM_AGENT_TOKEN_FILE="$HOME/.config/sm-agent/${destName}" scripts/sm-agent whoami`;
}

/**
 * Owner-only issuing/revoking of read-only agent CLI credentials. Issuing reuses the existing passkey re-check (428 → passkey → retry)
 * and CSRF. The token lives only in this component's state until the owner closes the one-time box.
 */
export function AgentCliSettings({instances}:{instances:Instance[]}){
 const auth=useAuth();
 const [overview,setOverview]=useState<Overview|null>(null),[runners,setRunners]=useState<Runner[]>([]);
 const [name,setName]=useState(''),[ttl,setTtl]=useState<number|typeof NO_EXPIRY>(30),[scopes,setScopes]=useState<string[]>(['instances:read']);
 const [ackNoExpiry,setAckNoExpiry]=useState(false);
 const [runnerIds,setRunnerIds]=useState<string[]>([]),[instanceIds,setInstanceIds]=useState<string[]>([]);
 const [issued,setIssued]=useState<Issued|null>(null),[requested,setRequested]=useState(false),[busy,setBusy]=useState(false),[error,setError]=useState(''),[message,setMessage]=useState('');
 async function load(){setOverview(await api<Overview>('/admin/agent-credentials'));setRunners((await api<Runner[]>('/runners')).filter(r=>r.enabled));}
 useFirstLoad(load,setError);
 useEffect(()=>()=>setIssued(null),[]);
 const toggle=(list:string[],set:(v:string[])=>void,value:string)=>set(list.includes(value)?list.filter(v=>v!==value):[...list,value]);
 const runnerName=(id:string)=>runners.find(r=>r.id===id)?.name||id.slice(0,8);
 const instanceName=(id:string)=>instances.find(i=>i.config.id===id)?.config.name||id.slice(0,8);
 /** Diagnostic preset: one runner plus the servers assigned to or allowed on it, status reads only. */
 function preset(runnerId:string){
  const runner=runners.find(r=>r.id===runnerId);if(!runner)return;
  const ids=instances.filter(i=>i.config.runnerId===runnerId||runner.allowedInstanceIds.includes(i.config.id)).map(i=>i.config.id);
  setRunnerIds([runnerId]);setInstanceIds(ids);setScopes(['instances:read','runners:read']);setTtl(30);setAckNoExpiry(false);if(!name.trim())setName(`${runner.name} 진단`);
 }
 const noExpiry=ttl===NO_EXPIRY;
 const noExpiryScopes=overview?.noExpiryScopes||[];
 function chooseTtl(value:string){
  if(value===NO_EXPIRY){setTtl(NO_EXPIRY);setScopes(s=>s.filter(x=>noExpiryScopes.includes(x)));}else setTtl(+value);
  setAckNoExpiry(false);
 }
 /**
  * Requests a local file download from an in-memory blob. Nothing is fetched from the server. The anchor lives on document.body
  * and the revoke timer is independent of this component, so closing the box (or leaving the page section) right after the
  * click does not cancel the download; a synchronous revoke can cancel it in some browsers. A click is only a request: the
  * owner confirms the file was saved with the close button.
  */
 function download(){
  if(!issued)return;
  const url=URL.createObjectURL(new Blob([issued.token+'\n'],{type:'application/octet-stream'}));
  const a=document.createElement('a');a.href=url;a.download=tokenFileName(issued.name);a.rel='noopener';a.style.display='none';
  document.body.appendChild(a);a.click();a.remove();
  window.setTimeout(()=>URL.revokeObjectURL(url),2000);
  setRequested(true);setMessage(`${tokenFileName(issued.name)} 다운로드를 요청했습니다. 파일이 저장됐는지 확인한 뒤 아래 안내대로 옮기세요.`);
 }
 async function issue(){
  setBusy(true);setError('');setMessage('');
  const body=noExpiry?{name:name.trim(),noExpiry:true,acknowledgeNoExpiry:ackNoExpiry,scopes,instanceIds,runnerIds}:{name:name.trim(),ttlMinutes:ttl,scopes,instanceIds,runnerIds};
  try{
   let result:{token:string;credential:Credential};
   try{result=await api('/admin/agent-credentials','POST',body);}
   catch(e){if(!(e instanceof ApiError)||e.status!==428)throw e;await auth.login(true);result=await api('/admin/agent-credentials','POST',body);}
   setIssued({token:result.token,name:result.credential.name,noExpiry:!!result.credential.noExpiry});setRequested(false);setName('');setAckNoExpiry(false);if(noExpiry)setTtl(30);await load();
  }catch(e){setError((e as Error).message);}finally{setBusy(false);}
 }
 async function revoke(c:Credential){
  if(!confirm(`'${c.name}' 에이전트 자격 증명을 폐기할까요? 즉시 사용할 수 없게 됩니다.`))return;
  setBusy(true);setError('');try{await api('/admin/agent-credentials/'+encodeURIComponent(c.id),'DELETE');await load();setMessage(`'${c.name}'을(를) 폐기했습니다.`);}catch(e){setError((e as Error).message);}finally{setBusy(false);}
 }
 async function revokeAll(){
  if(!confirm('사용 중인 모든 에이전트 자격 증명을 폐기할까요?'))return;
  setBusy(true);setError('');try{const r=await api<{revoked:number}>('/admin/agent-credentials/revoke-all','POST',{confirm:true});await load();setMessage(`${r.revoked}개를 폐기했습니다.`);}catch(e){setError((e as Error).message);}finally{setBusy(false);}
 }
 const needsInstances=scopes.some(s=>s==='instances:read'||s==='logs:read'),needsRunners=scopes.includes('runners:read');
 const scopesOk=!noExpiry||scopes.every(s=>noExpiryScopes.includes(s));
 const valid=name.trim().length>0&&scopes.length>0&&(!needsInstances||instanceIds.length>0)&&(!needsRunners||runnerIds.length>0)&&scopesOk&&(!noExpiry||ackNoExpiry);
 const noExpiryBlocked=scopes.some(s=>!noExpiryScopes.includes(s));
 const tokenName=issued?tokenFileName(issued.name):'',destName=issued?tokenDestName(issued.name):'';
 const active=overview?.credentials.filter(c=>c.status==='ACTIVE')||[];
 return <section className="member" data-testid="agent-cli-settings"><h2 className="spaced">에이전트 CLI 자격 증명</h2>
  <p>진단 에이전트가 <code>sm-agent</code> CLI로 지정한 실행기·서버의 상태만 읽을 수 있게 하는 토큰입니다. 기본은 단기이며, 조회 권한만 줄 때는 <b>만료 없음</b>도 고를 수 있습니다. 시작·정지·콘솔·파일·설치·셸 권한은 없습니다. 발급할 때 패스키로 다시 인증하고, 토큰은 한 번만 표시되며 파일로 저장할 수 있습니다.</p>
  {error&&<div role="alert" className="alert error-banner">{error}</div>}{message&&<div role="status" className="notice alert">{message}</div>}
  {overview&&!overview.enabled&&<p role="status" className="notice">에이전트 API가 꺼져 있습니다. 관리 앱을 <code>SERVER_MANAGER_AGENT_API_ENABLED=true</code>로 실행해야 발급·사용할 수 있습니다. 폐기는 언제든 가능합니다.</p>}
  {issued&&<div className="notice" role="region" aria-label="새 에이전트 토큰">
   <strong>이 토큰은 지금 한 번만 표시됩니다.</strong>{issued.noExpiry&&<strong> 만료되지 않는 토큰입니다. 필요 없어지면 반드시 폐기하세요.</strong>}
   <p>채팅·로그·명령 인수·URL에 붙여넣지 마세요. 에이전트 컴퓨터(예: Mac mini)의 브라우저에서 이 화면을 열었다면 <b>파일로 저장</b>을 누르고, 터미널에서 본인만 읽을 수 있게 옮깁니다:</p>
   <pre data-testid="agent-token-file-steps">{tokenSteps(tokenName,destName)}</pre>
   <p className="muted">ServerManager 폴더에서 한 번에 붙여넣어 실행합니다. 받은 파일이 없거나 일반 파일이 아니거나, <code>~/.config/sm-agent/{destName}</code>이(가) 이미 있으면 아무것도 바꾸지 않고 실패하며 CLI도 실행하지 않습니다(기존 토큰 파일을 덮어쓰거나 대신 쓰지 않음). 브라우저가 다른 폴더나 다른 이름으로 저장했다면 첫 줄의 경로를 고치세요. 성공한 뒤에만 에이전트 환경에 <code>SM_AGENT_TOKEN_FILE=~/.config/sm-agent/{destName}</code>을 지정합니다. 파일은 이 브라우저 안에서만 만들어지며 서버에서 다시 받을 수 없습니다. cat·echo로 토큰을 화면에 출력하지 마세요.</p>
   <textarea aria-label="한 번만 표시되는 토큰" readOnly value={issued.token} rows={2} autoComplete="off" spellCheck={false} style={{width:"100%",fontFamily:"monospace",wordBreak:"break-all"}} onFocus={e=>e.currentTarget.select()}/>
   <div className="actions"><button className="primary" onClick={download}>파일로 저장 ({tokenName})</button><button onClick={()=>{navigator.clipboard?.writeText(issued.token).then(()=>setMessage('복사했습니다. 붙여넣은 뒤 클립보드를 비우세요.'),()=>setError('복사하지 못했습니다. 직접 선택해 복사하세요.'));}}>복사</button><button onClick={()=>{setIssued(null);setMessage(requested?'토큰 표시를 닫았습니다. 다운로드한 파일을 권한 600 위치로 옮겼는지 확인하세요. 다시 볼 수 없습니다.':'토큰 표시를 닫았습니다. 다시 볼 수 없습니다.');}}>저장했습니다 · 닫기</button></div>
  </div>}
  {overview?.enabled&&<>
   <h3>새로 발급</h3>
   <label className="security-label">진단 프리셋 (실행기 1대 + 그 서버, 조회만)<select aria-label="진단 프리셋 실행기" value="" disabled={busy} onChange={e=>preset(e.target.value)}><option value="">실행기 선택…</option>{runners.map(r=><option key={r.id} value={r.id}>{r.name} · {r.platform}{r.online?' · 온라인':' · 오프라인'}</option>)}</select></label>
   <label className="security-label">이름<input aria-label="자격 증명 이름" maxLength={60} value={name} onChange={e=>setName(e.target.value)} placeholder="예: 실행기 진단"/></label>
   <label className="security-label">유효 기간<select aria-label="유효 기간" value={String(ttl)} onChange={e=>chooseTtl(e.target.value)}>{ttlChoices.map(([v,l])=><option key={v} value={v}>{l}</option>)}<option value={NO_EXPIRY} disabled={noExpiryScopes.length===0||noExpiryBlocked}>만료 없음 (조회 전용){noExpiryBlocked?' · ZIP 가져오기 계획 해제 필요':''}</option></select></label>
   {noExpiry&&<div className="notice" role="alert" data-testid="agent-no-expiry-warning">
    <strong>만료 없는 토큰</strong>
    <p>직접 폐기하거나, 소유자 권한·세션이 바뀌기 전까지 계속 사용할 수 있습니다. 조회 권한({noExpiryScopes.map(s=>scopeLabels[s]||s).join(', ')})과 아래에서 고른 실행기·서버만 허용되며 시작·정지·콘솔·파일 변경 권한은 없습니다. 토큰 파일이 유출되면 즉시 폐기하세요.</p>
    <label className="check-label"><input type="checkbox" aria-label="만료 없는 토큰의 위험을 이해했습니다" checked={ackNoExpiry} onChange={e=>setAckNoExpiry(e.target.checked)}/>위험을 이해했고, 권한 600 파일로만 보관하며 필요 없어지면 폐기하겠습니다</label>
   </div>}
   <fieldset className="permission-grid"><legend>권한 범위</legend>{(overview.scopes||[]).map(s=>{const off=noExpiry&&!noExpiryScopes.includes(s);return <label key={s} className="check-label"><input type="checkbox" aria-label={scopeLabels[s]||s} checked={scopes.includes(s)} disabled={off} onChange={()=>toggle(scopes,setScopes,s)}/>{scopeLabels[s]||s}{off?' (만료 없음에서는 사용할 수 없음)':''}</label>;})}</fieldset>
   <fieldset className="permission-grid"><legend>허용 실행기 {needsRunners?'(필수)':''}</legend>{runners.length===0&&<p className="muted">등록된 실행기가 없습니다.</p>}{runners.map(r=><label key={r.id} className="check-label"><input type="checkbox" aria-label={'실행기 '+r.name} checked={runnerIds.includes(r.id)} onChange={()=>toggle(runnerIds,setRunnerIds,r.id)}/>{r.name}</label>)}</fieldset>
   <fieldset className="permission-grid"><legend>허용 서버 {needsInstances?'(필수)':''}</legend>{instances.map(({config:i})=><label key={i.id} className="check-label"><input type="checkbox" aria-label={'서버 '+i.name} checked={instanceIds.includes(i.id)} onChange={()=>toggle(instanceIds,setInstanceIds,i.id)}/>{i.name}</label>)}</fieldset>
   <div className="actions"><button className="primary" disabled={busy||!valid} onClick={issue}>패스키 확인 후 발급</button></div>
  </>}
  <h3 className="spaced">발급 내역</h3>
  {active.length>0&&<div className="actions"><button className="danger-text" disabled={busy} onClick={revokeAll}>사용 중인 자격 증명 모두 폐기</button></div>}
  {(overview?.credentials||[]).length===0&&<p className="muted">발급한 자격 증명이 없습니다.</p>}
  <div className="key-list">{(overview?.credentials||[]).map(c=><div key={c.id} data-testid={'agent-credential-'+c.name}>
   <span><strong>{c.name}</strong> · {statusLabels[c.status]}<small>{c.scopes.map(s=>scopeLabels[s]||s).join(', ')}</small>
    <small>실행기: {c.runnerIds.map(runnerName).join(', ')||'없음'} · 서버: {c.instanceIds.map(instanceName).join(', ')||'없음'}</small>
    <small>{c.noExpiry||c.expiresAt===null?'만료 없음':`만료 ${new Date(c.expiresAt).toLocaleString()}`}{c.lastUsedAt?` · 마지막 사용 ${new Date(c.lastUsedAt).toLocaleString()}`:''}{c.revokedAt?` · 폐기 ${new Date(c.revokedAt).toLocaleString()}`:''}</small></span>
   {c.status==='ACTIVE'&&<button disabled={busy} aria-label={c.name+' 폐기'} onClick={()=>revoke(c)}>폐기</button>}
  </div>)}</div>
 </section>;
}
