import {useEffect,useState} from 'react';
import {api,ApiError} from './http';
import {useAuth} from './Auth';

type Credential={id:string;name:string;createdAt:string;expiresAt:string;scopes:string[];instanceIds:string[];runnerIds:string[];status:'ACTIVE'|'EXPIRED'|'REVOKED';revokedAt:string|null;lastUsedAt:string|null};
type Overview={enabled:boolean;scopes:string[];credentials:Credential[]};
type Runner={id:string;name:string;platform:string;enabled:boolean;online:boolean;allowedInstanceIds:string[]};
type Instance={config:{id:string;name:string;runnerId?:string|null}};

const scopeLabels:Record<string,string>={'instances:read':'서버 상태 조회','runners:read':'실행기 상태·중계 진단 조회','logs:read':'정제된 서버 로그 조회 (민감)','import:plan':'ZIP 가져오기 계획 (dry-run)'};
const ttlChoices=[[15,'15분'],[30,'30분'],[60,'1시간'],[240,'4시간'],[1440,'24시간 (최대)']] as const;
const statusLabels={ACTIVE:'사용 중',EXPIRED:'만료',REVOKED:'폐기'};

/**
 * Owner-only issuing/revoking of read-only agent CLI credentials. Issuing reuses the existing passkey re-check (428 → passkey → retry)
 * and CSRF. The token lives only in this component's state until the owner closes the one-time box.
 */
export function AgentCliSettings({instances}:{instances:Instance[]}){
 const auth=useAuth();
 const [overview,setOverview]=useState<Overview|null>(null),[runners,setRunners]=useState<Runner[]>([]);
 const [name,setName]=useState(''),[ttl,setTtl]=useState(30),[scopes,setScopes]=useState<string[]>(['instances:read']);
 const [runnerIds,setRunnerIds]=useState<string[]>([]),[instanceIds,setInstanceIds]=useState<string[]>([]);
 const [token,setToken]=useState(''),[busy,setBusy]=useState(false),[error,setError]=useState(''),[message,setMessage]=useState('');
 async function load(){setOverview(await api<Overview>('/admin/agent-credentials'));setRunners((await api<Runner[]>('/runners')).filter(r=>r.enabled));}
 useEffect(()=>{load().catch(e=>setError(e.message));return()=>setToken('');},[]);
 const toggle=(list:string[],set:(v:string[])=>void,value:string)=>set(list.includes(value)?list.filter(v=>v!==value):[...list,value]);
 const runnerName=(id:string)=>runners.find(r=>r.id===id)?.name||id.slice(0,8);
 const instanceName=(id:string)=>instances.find(i=>i.config.id===id)?.config.name||id.slice(0,8);
 /** Diagnostic preset: one runner plus the servers assigned to or allowed on it, status reads only. */
 function preset(runnerId:string){
  const runner=runners.find(r=>r.id===runnerId);if(!runner)return;
  const ids=instances.filter(i=>i.config.runnerId===runnerId||runner.allowedInstanceIds.includes(i.config.id)).map(i=>i.config.id);
  setRunnerIds([runnerId]);setInstanceIds(ids);setScopes(['instances:read','runners:read']);setTtl(30);if(!name.trim())setName(`${runner.name} 진단`);
 }
 async function issue(){
  setBusy(true);setError('');setMessage('');
  const body={name:name.trim(),ttlMinutes:ttl,scopes,instanceIds,runnerIds};
  try{
   let result:{token:string};
   try{result=await api('/admin/agent-credentials','POST',body);}
   catch(e){if(!(e instanceof ApiError)||e.status!==428)throw e;await auth.login(true);result=await api('/admin/agent-credentials','POST',body);}
   setToken(result.token);setName('');await load();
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
 const valid=name.trim().length>0&&scopes.length>0&&(!needsInstances||instanceIds.length>0)&&(!needsRunners||runnerIds.length>0);
 const active=overview?.credentials.filter(c=>c.status==='ACTIVE')||[];
 return <section className="member" data-testid="agent-cli-settings"><h2 className="spaced">에이전트 CLI 자격 증명</h2>
  <p>진단 에이전트가 <code>sm-agent</code> CLI로 지정한 실행기·서버의 상태만 읽을 수 있게 하는 단기 토큰입니다. 시작·정지·콘솔·파일·설치·셸 권한은 없습니다. 발급할 때 패스키로 다시 인증합니다.</p>
  {error&&<div role="alert" className="alert error-banner">{error}</div>}{message&&<div role="status" className="notice alert">{message}</div>}
  {overview&&!overview.enabled&&<p role="status" className="notice">에이전트 API가 꺼져 있습니다. 관리 앱을 <code>SERVER_MANAGER_AGENT_API_ENABLED=true</code>로 실행해야 발급·사용할 수 있습니다. 폐기는 언제든 가능합니다.</p>}
  {token&&<div className="notice" role="region" aria-label="새 에이전트 토큰">
   <strong>이 토큰은 지금 한 번만 표시됩니다.</strong>
   <p>채팅·로그·명령 인수·URL에 붙여넣지 마세요. 에이전트 컴퓨터에서 본인만 읽을 수 있는 파일로 저장합니다:</p>
   <pre>{'mkdir -p ~/.config/sm-agent && umask 077\ncat > ~/.config/sm-agent/token   # 붙여넣고 Enter, Ctrl-D\nchmod 600 ~/.config/sm-agent/token'}</pre>
   <textarea aria-label="한 번만 표시되는 토큰" readOnly value={token} rows={2} autoComplete="off" spellCheck={false} style={{width:"100%",fontFamily:"monospace",wordBreak:"break-all"}} onFocus={e=>e.currentTarget.select()}/>
   <div className="actions"><button onClick={()=>{navigator.clipboard?.writeText(token).then(()=>setMessage('복사했습니다. 붙여넣은 뒤 클립보드를 비우세요.'),()=>setError('복사하지 못했습니다. 직접 선택해 복사하세요.'));}}>복사</button><button className="primary" onClick={()=>{setToken('');setMessage('토큰 표시를 닫았습니다. 다시 볼 수 없습니다.');}}>저장했습니다 · 닫기</button></div>
  </div>}
  {overview?.enabled&&<>
   <h3>새로 발급</h3>
   <label className="security-label">진단 프리셋 (실행기 1대 + 그 서버, 조회만)<select aria-label="진단 프리셋 실행기" value="" disabled={busy} onChange={e=>preset(e.target.value)}><option value="">실행기 선택…</option>{runners.map(r=><option key={r.id} value={r.id}>{r.name} · {r.platform}{r.online?' · 온라인':' · 오프라인'}</option>)}</select></label>
   <label className="security-label">이름<input aria-label="자격 증명 이름" maxLength={60} value={name} onChange={e=>setName(e.target.value)} placeholder="예: 실행기 진단"/></label>
   <label className="security-label">유효 기간<select aria-label="유효 기간" value={ttl} onChange={e=>setTtl(+e.target.value)}>{ttlChoices.map(([v,l])=><option key={v} value={v}>{l}</option>)}</select></label>
   <fieldset className="permission-grid"><legend>권한 범위</legend>{(overview.scopes||[]).map(s=><label key={s} className="check-label"><input type="checkbox" aria-label={scopeLabels[s]||s} checked={scopes.includes(s)} onChange={()=>toggle(scopes,setScopes,s)}/>{scopeLabels[s]||s}</label>)}</fieldset>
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
    <small>만료 {new Date(c.expiresAt).toLocaleString()}{c.lastUsedAt?` · 마지막 사용 ${new Date(c.lastUsedAt).toLocaleString()}`:''}{c.revokedAt?` · 폐기 ${new Date(c.revokedAt).toLocaleString()}`:''}</small></span>
   {c.status==='ACTIVE'&&<button disabled={busy} aria-label={c.name+' 폐기'} onClick={()=>revoke(c)}>폐기</button>}
  </div>)}</div>
 </section>;
}
