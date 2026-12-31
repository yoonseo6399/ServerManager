import {useEffect,useRef,useState} from 'react';
import {Dialog} from './Dialog';
import {api,ApiError} from './http';
import {uploadBatch} from './UploadProgress';
type PackError={code:string;step:string;title:string;detail:string;file?:string|null;hint?:string|null;rollback:'NOT_STARTED'|'RESTORED'|'FAILED'|string;unrestored:string[];correlationId:string;at:string};
type Conflict={modId:string;existing:string;incoming:string;existingIds?:string[]};
type Plan={pack:{name:string;version:string;minecraft:string;loader:string;loaderVersion:string};currentMods:string[];incomingMods:string[];configFiles:string[];excludedClientMods:string[];ignoredFiles:string[];warnings:string[];supersededMods?:Conflict[];unidentifiedMods?:string[];server?:string|null;applyBlocker?:PackError|null;heldBackMods?:string[]};
type Status={token:string;phase:string;message:string;plan?:Plan;completed:number;total:number;step?:string|null;error?:PackError|null;correlationId?:string|null;updatedAt?:string|null;backup?:string|null};
const STEPS:Record<string,string>={UPLOAD:'업로드',INSPECT:'팩 형식 확인',COMPATIBILITY:'버전 호환 확인',DOWNLOAD:'모드 다운로드·해시 검증',STAGE:'팩 내부 파일 확인',SCAN:'서버 파일 확인',IDENTIFY:'모드 ID 확인',PRECHECK:'적용 전 상태 확인',BACKUP:'원본 백업',APPLY:'파일 반영',REFRESH:'모드 목록 새로고침'};
const ROLLBACK:Record<string,string>={NOT_STARTED:'서버 파일은 변경되지 않았습니다',RESTORED:'변경한 파일을 모두 원래대로 복구했습니다',FAILED:'일부 파일을 복구하지 못했습니다 · 서버 시작을 막았습니다'};
const short=(value:string,limit=600)=>value.length>limit?value.slice(0,limit-1)+'…':value;
const time=(value?:string|null)=>{if(!value)return '';const d=new Date(value);return isNaN(d.getTime())?'':d.toLocaleString();};
/** Text only (React escapes it); the server already removes credentials, URL queries and absolute paths and bounds the length. */
function PackErrorPanel({error,refused}:{error:PackError;refused?:boolean}){
 return <div role="alert" className={'alert pack-error'+(error.rollback==='FAILED'?' severe':'')} aria-label="mrpack 업데이트 오류 상세">
  <strong>{refused?'적용하지 않았습니다 · ':''}{short(error.title,120)}</strong>
  <dl className="pack-error-facts">
   <div><dt>단계</dt><dd>{STEPS[error.step]||error.step}</dd></div>
   <div><dt>원인</dt><dd>{short(error.detail)}</dd></div>
   {error.file&&<div><dt>파일</dt><dd><code>{short(error.file,200)}</code></dd></div>}
   <div><dt>복구 상태</dt><dd>{ROLLBACK[error.rollback]||error.rollback}</dd></div>
   {error.unrestored.length>0&&<div><dt>복구하지 못한 파일</dt><dd><ul>{error.unrestored.slice(0,20).map(p=><li key={p}><code>{short(p,200)}</code></li>)}</ul></dd></div>}
   {error.hint&&<div><dt>다음 조치</dt><dd>{short(error.hint)}</dd></div>}
   <div><dt>오류 ID</dt><dd><code>{error.correlationId}</code> · {error.code}{time(error.at)&&<> · {time(error.at)}</>}</dd></div>
  </dl>
 </div>;
}
export function PackUpdateDialog({id,onClose,onChanged}:{id:string;onClose:()=>void;onChanged:()=>Promise<unknown>}){
 const [status,setStatus]=useState<Status|null>(null),[error,setError]=useState(''),[pollError,setPollError]=useState(''),[uploading,setUploading]=useState(false);
 const [mode,setMode]=useState('merge'),[config,setConfig]=useState(false),[exclude,setExclude]=useState(true),[superseded,setSuperseded]=useState(true),[file,setFile]=useState<File|null>(null);
 const alive=useRef(true),uploadLock=useRef(false),lastPhase=useRef<string|null>(null);const endpoint=`/instances/${id}/pack-update`;
 const running=status?.phase==='PREPARING'||status?.phase==='APPLYING',busy=uploading||running;
 useEffect(()=>{let timer:ReturnType<typeof setTimeout>;alive.current=true;let stopped=false;
  const poll=async()=>{try{const next=await api<Status|null>(endpoint);if(alive.current&&!uploadLock.current)setStatus(next);if(alive.current)setPollError('');}catch(e){if(alive.current)setPollError(describe(e));}finally{if(!stopped)timer=setTimeout(poll,1000);}};
  void poll();return()=>{stopped=true;alive.current=false;clearTimeout(timer);};
 },[id]);
 // Refresh the mod list when an apply really finishes, not when it is merely accepted.
 useEffect(()=>{const phase=status?.phase??null;if(lastPhase.current==='APPLYING'&&(phase==='COMPLETE'||phase==='FAILED'))void onChanged();lastPhase.current=phase;},[status?.phase]);
 function describe(e:unknown){const err=e as ApiError;return short(`${err.message||'요청 실패'}${err.status?` (HTTP ${err.status}${err.code?` · ${err.code}`:''})`:''}`);}
 async function inspect(selected:File){
  if(busy||uploadLock.current)return;if(!selected.name.toLowerCase().endsWith('.mrpack')){setError('.mrpack 파일을 선택하세요.');return;}
  uploadLock.current=true;setUploading(true);setStatus(null);setError('');setFile(selected);
  try{const result=await uploadBatch('mrpack 업데이트 준비',[{file:selected,relative:selected.name}],()=>endpoint+'/preview');if(result.errors.length)throw Error(result.errors[0]);}
  catch(e){if(alive.current)setError((e as Error).message);}
  finally{uploadLock.current=false;try{const next=await api<Status|null>(endpoint);if(alive.current)setStatus(next);}catch{}if(alive.current)setUploading(false);}
 }
 const plan=status?.plan,held=mode==='merge'?(plan?.heldBackMods||[]).filter(path=>!exclude||!plan?.excludedClientMods.includes(path)):[];
 const incoming=(plan?.incomingMods||[]).filter(path=>!held.includes(path)&&(!exclude||!plan?.excludedClientMods.includes(path)));
 const configs=(plan?.configFiles||[]).filter(path=>!exclude||!plan?.excludedClientMods.includes(path));
 const added=incoming.filter(path=>!plan?.currentMods.includes(path)),replaced=incoming.filter(path=>plan?.currentMods.includes(path));
 const conflicts=(plan?.supersededMods||[]).filter(c=>incoming.includes(c.incoming)&&!incoming.includes(c.existing));
 // An older file is replaced only when the installed files provide every mod ID it has (same rule as the server).
 const replaceable=[...new Set(conflicts.map(c=>c.existing))].filter(path=>{const rows=conflicts.filter(c=>c.existing===path);return rows.every(row=>(row.existingIds||[row.modId]).every(id=>rows.some(c=>c.modId===id)));});
 const removed=mode==='replace'?(plan?.currentMods||[]).filter(path=>!incoming.includes(path)):superseded?replaceable:[];
 async function apply(){if(!status||busy)return;setError('');setUploading(true);try{const next=await api<Status>(endpoint,'POST',{token:status.token,mode,overwriteConfig:config,excludeClientOnly:exclude,replaceSuperseded:superseded});lastPhase.current=next.phase;setStatus(next);}catch(e){setError(describe(e));try{const next=await api<Status|null>(endpoint);if(alive.current)setStatus(next);}catch{}}finally{setUploading(false);}}
 const shownError=error||pollError,failure=status?.error,refused=status?.phase==='READY'&&!!failure;
 return <Dialog label="기존 서버 mrpack 업데이트" busy={uploading} onClose={onClose} className="pack-modal"><h2>기존 서버 mrpack 업데이트</h2><p>월드·플레이어 데이터·server.properties는 보존합니다. mods와 선택한 config만 반영합니다. 서버와 같은 Minecraft 버전·로더 종류의 팩만 적용하며, Minecraft와 로더 자체는 교체하지 않습니다.</p><p className="notice">적용하려면 서버와 파일 전송을 종료하세요. 변경 전 원본을 백업하며 실패하면 복구합니다.</p>
 {failure?<PackErrorPanel error={failure} refused={refused}/>:shownError&&<div role="alert" className="alert">{shownError}</div>}
 {failure&&shownError&&!shownError.includes(failure.detail.slice(0,40))&&<p className="muted">요청 응답: {shownError}</p>}
 <label className="pack-drop" onDragOver={e=>e.preventDefault()} onDrop={e=>{e.preventDefault();const f=e.dataTransfer.files[0];if(f)void inspect(f);}}><strong>{uploading?'팩 업로드 중…':file?.name||'업데이트할 mrpack을 놓거나 선택하세요'}</strong><input aria-label="업데이트 mrpack 파일" type="file" accept=".mrpack" disabled={busy} onChange={e=>{if(e.target.files?.[0])void inspect(e.target.files[0]);e.target.value='';}}/></label>
 {status&&!(status.phase==='FAILED'&&failure)&&<p role="status">{status.step&&running?`[${STEPS[status.step]||status.step}] `:''}{status.message}{status.total>0&&` · ${status.completed}/${status.total}`}{status.correlationId&&<span className="muted"> · {status.correlationId}</span>}</p>}
 {plan&&<><div className="pack-summary"><strong>{plan.pack.name} · {plan.pack.version}</strong><p>팩: Minecraft {plan.pack.minecraft} / {plan.pack.loader} {plan.pack.loaderVersion}{plan.server&&<><br/>현재 서버: {plan.server}</>}</p></div>
 {plan.applyBlocker&&!refused&&<div className="eula-note" role="note"><strong>지금 상태로는 적용할 수 없습니다: {plan.applyBlocker.title}</strong><p>{short(plan.applyBlocker.detail)}</p></div>}
 <fieldset disabled={busy||status?.phase!=='READY'} className="pack-update-options"><label>모드 업데이트 방식<select aria-label="모드 업데이트 방식" value={mode} onChange={e=>setMode(e.target.value)}><option value="merge">기존 모드 유지 · 팩 파일 추가/같은 모드 이전 버전 교체</option><option value="replace">팩 모드 목록으로 교체 · 팩에 없는 모드 삭제</option></select></label>
 <label className="check-label"><input type="checkbox" checked={exclude} onChange={e=>setExclude(e.target.checked)}/> 클라이언트 전용 모드 제외 ({plan.excludedClientMods.length}개)</label>
 <label className="check-label"><input type="checkbox" checked={config} onChange={e=>setConfig(e.target.checked)}/> config 파일 추가·덮어쓰기 ({configs.length}개) · 체크하지 않으면 모두 보존</label>
 {mode==='merge'&&<label className="check-label"><input type="checkbox" checked={superseded} onChange={e=>setSuperseded(e.target.checked)}/> 같은 모드 ID의 이전 버전 파일 교체 ({replaceable.length}개 · JAR 메타데이터로 확인, 백업 후 삭제)</label>}</fieldset>
 {mode==='merge'&&<p className="muted">모드 ID를 확인할 수 없는 파일과 비활성화(.disabled) 파일은 유지합니다.{!superseded&&conflicts.length>0&&' 이전 버전을 남기면 같은 모드 ID가 중복되어 서버가 시작하지 않을 수 있습니다.'}</p>}
 <div className="pack-update-changes" aria-label="팩 업데이트 변경 내역">{[['추가 모드',added],['덮어쓸 모드',replaced],[mode==='merge'?'교체할 이전 버전 (삭제)':'삭제 모드',removed],['제외할 클라이언트 모드',exclude?plan.excludedClientMods:[]],['config '+(config?'추가·덮어쓰기':'보존'),configs],['모드 ID 미확인 · 유지',mode==='merge'?(plan.unidentifiedMods||[]).filter(path=>!incoming.includes(path)):[]],['보존을 위해 반영하지 않는 팩 파일',[...plan.ignoredFiles,...held]]].map(([label,paths])=><div key={label as string}><h4>{label as string} · {(paths as string[]).length}개</h4>{(paths as string[]).length>0&&<ul>{(paths as string[]).map(path=><li key={path}>{path}{mode==='merge'&&label==='교체할 이전 버전 (삭제)'&&<span className="muted"> → {conflicts.filter(c=>c.existing===path).map(c=>`${c.incoming.replace('mods/','')} (${c.modId})`).join(', ')}</span>}</li>)}</ul>}</div>)}</div>
 {!!plan.warnings.length&&<div className="eula-note">{plan.warnings.map((warning,i)=><p key={i}>{warning}</p>)}</div>}</>}
 {status?.phase==='COMPLETE'&&status.backup&&<p className="muted">원본 백업 위치: <code>{status.backup}</code> (관리 서버 데이터 폴더 기준)</p>}
 <div className="modal-actions"><button disabled={uploading} onClick={onClose}>{running?'백그라운드 진행 · 닫기':'닫기'}</button><button className="primary" disabled={busy||status?.phase!=='READY'||!(incoming.length||removed.length||config&&configs.length)} onClick={()=>void apply()}>{refused?'상태 확인 후 다시 적용':'이 방법으로 업데이트'}</button></div></Dialog>;
}
