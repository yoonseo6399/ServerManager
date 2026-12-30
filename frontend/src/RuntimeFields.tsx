import {useEffect,useState} from 'react';
import {api} from './http';
import {interrupted} from './connection';

export type JavaRuntime={path:string;major:number;version:string;vendor?:string|null;bundled:boolean};
export type RuntimeMemory={totalMb:number;freeMb:number;reservedMb:number;maxHeapMb:number;committedHeapMb:number;startableHeapMb:number;source?:string;reportedAt?:number|null};
/** Memory and Java of the machine that will actually run the server (this Mac, or the assigned runner's last report). */
export type InstanceRuntime={source:'LOCAL'|'RUNNER'|'UNKNOWN';runnerId:string|null;memory:RuntimeMemory;requiredJava:number|null;javas:JavaRuntime[];reportedAt:number|null;javaSelectionSupported:boolean;jvmArgsSupported:boolean};

export function useInstanceRuntime(id:string,runnerId:string|null,enabled:boolean){
 const [runtime,setRuntime]=useState<InstanceRuntime|null>(null);
 useEffect(()=>{
  if(!enabled||!id){setRuntime(null);return;}
  let alive=true;
  const load=()=>api<InstanceRuntime>(`/instances/${id}/runtime`).then(r=>{if(alive)setRuntime(r);}).catch(e=>{if(alive&&!interrupted(e))setRuntime(null);});
  load();const timer=setInterval(load,30000);
  return()=>{alive=false;clearInterval(timer);};
 },[id,runnerId,enabled]);
 return runtime;
}

const age=(at:number|null|undefined)=>{if(!at)return '';const s=Math.max(0,Math.round((Date.now()-at)/1000));return s<60?`${s}초 전`:`${Math.round(s/60)}분 전`;};

export function MemoryNote({runtime,local}:{runtime:InstanceRuntime|null;local:RuntimeMemory|null}){
 const remote=!!runtime&&runtime.source!=='LOCAL';
 if(remote&&runtime!.source==='UNKNOWN')return <p className="muted">실행기가 아직 메모리 정보를 보고하지 않았습니다. 실행기가 연결돼 있지 않거나 0.7.0-beta.38 이전 버전입니다. 상한은 서버 시작 때 실행기에서 확인합니다.</p>;
 const m=remote?runtime!.memory:local;
 if(!m)return null;
 return <p className="muted">{remote?`실행기 컴퓨터 기준 (${age(runtime!.reportedAt)} 보고)`:'이 Mac 기준'} · 물리 메모리 {m.totalMb.toLocaleString()} MiB · OS 여유 {m.reservedMb.toLocaleString()} MiB<br/>인스턴스 상한 {m.maxHeapMb.toLocaleString()} MiB · 추가 시작 가능 {m.startableHeapMb.toLocaleString()} MiB<br/>현재 여유 {m.freeMb.toLocaleString()} MiB (OS 캐시 등에 따라 변동)</p>;
}

export function JavaField({runtime,disabled,javaPath,runnerJava,onJavaPath,onRunnerJava}:{runtime:InstanceRuntime|null;disabled:boolean;javaPath:string;runnerJava:string|null|undefined;onJavaPath:(v:string)=>void;onRunnerJava:(v:string|null)=>void}){
 if(!runtime||runtime.source==='LOCAL')return <label className="wide">Java 실행 파일<input disabled={disabled} value={javaPath} onChange={e=>onJavaPath(e.target.value)}/></label>;
 const need=runtime.requiredJava;
 const label=(j:JavaRuntime)=>`Java ${j.major} (${j.version}${j.vendor?` · ${j.vendor}`:''})${j.bundled?' · 실행기 내장':''} · ${j.path}`;
 const missing=!!runnerJava&&!runtime.javas.some(j=>j.path===runnerJava);
 return <label className="wide">실행기 Java{need?` (Java ${need} 이상 필요)`:''}
  <select aria-label="실행기 Java" disabled={disabled||!runtime.javaSelectionSupported} value={runnerJava??''} onChange={e=>onRunnerJava(e.target.value||null)}>
   <option value="">자동 · 실행기 내장 Java 우선, 부족하면 조건에 맞는 가장 낮은 버전</option>
   {missing&&<option value={runnerJava!}>찾을 수 없음 · {runnerJava}</option>}
   {runtime.javas.map(j=><option key={j.path} value={j.path} disabled={!!need&&j.major<need}>{label(j)}{need&&j.major<need?' · 버전 부족':''}</option>)}
  </select>
  {!runtime.javaSelectionSupported&&<small className="muted">Java를 고르려면 실행기를 0.7.0-beta.38 이상으로 업데이트하고 연결하세요. 지금은 실행기 내장 Java로 실행합니다.</small>}
 </label>;
}

export function JvmArgsField({runtime,disabled,value,onChange}:{runtime:InstanceRuntime|null;disabled:boolean;value:string;onChange:(v:string)=>void}){
 const unsupported=!!runtime&&!runtime.jvmArgsSupported;
 return <label className="wide">추가 JVM 인수
  <input aria-label="추가 JVM 인수" disabled={disabled||(unsupported&&!value)} placeholder="예: -XX:+UseG1GC -XX:MaxGCPauseMillis=50 -Dfml.readTimeout=180" value={value} onChange={e=>onChange(e.target.value)}/>
  <small className="muted">공백으로 구분합니다. 힙 크기는 위의 최대 메모리로 지정하세요. 안전을 위해 -XX 플래그, -D 속성, -Xss/-Xmn, --add-opens 형태만 허용하며 경로·URL·에이전트·명령 실행 옵션은 거부합니다.{unsupported?' 이 실행기는 JVM 인수를 지원하지 않습니다. 0.7.0-beta.38 이상으로 업데이트하세요.':''}</small>
 </label>;
}

export const parseJvmArgs=(text:string)=>text.trim().split(/\s+/).filter(Boolean);
