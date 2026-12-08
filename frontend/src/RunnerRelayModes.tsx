import {useState} from 'react';
import {api} from './http';

export type RunnerModeView={runnerId:string;name:string;mode:'MANAGER'|'HUB'|'DIRECT';configured?:string|null;connected:boolean;consentAllowed:boolean;publicHost:string;dnsTarget?:string|null;servers:number;problems:string[];isHub?:boolean;notes?:string[];consentSource?:string|null;consentLocalOnly?:boolean};

const LABEL:Record<string,string>={MANAGER:'관리웹 경유',HUB:'중앙 허브 경유',DIRECT:'직접 노출'};
const HELP:Record<string,string>={
 MANAGER:'플레이어 → 관리웹 공유 포트 → 관리웹 ↔ 실행기 연결. 음성 중계는 지원하지 않습니다.',
 HUB:'플레이어 → 중앙 허브 실행기 → 암호화 터널 → 이 실행기. Sable UDP·음성도 허브를 거칩니다.',
 DIRECT:'플레이어 → 이 실행기의 공개 포트. 이 컴퓨터 공유기에서 게임 포트(와 음성 포트) 포트포워딩과 실행기 로컬 허용이 필요합니다.',
};

/** One row per runner: the path players use to reach that runner's servers. Sable UDP and voice follow the same path. */
export function RunnerRelayModes({modes,hubName,enabled,busy,run}:{modes:RunnerModeView[];hubName:string|null;enabled:boolean;busy:boolean;run:(action:()=>Promise<unknown>,reset?:boolean)=>void}){
 const [hosts,setHosts]=useState<Record<string,string>>({});
 if(!modes.length)return null;
 const save=(m:RunnerModeView,mode:string)=>{
  const publicHost=hosts[m.runnerId]??m.publicHost;
  const warn=m.servers>0?`\n이 실행기의 서버 ${m.servers}개는 즉시 새 경로로 바뀝니다. 기존 경로로 접속 중인 플레이어는 끊길 수 있고, DNS 전환에는 시간이 걸릴 수 있습니다.`:'';
  if(mode!==m.mode&&!confirm(`${m.name}: ${LABEL[m.mode]} → ${LABEL[mode]}${warn}`))return;
  run(()=>api('/admin/direct-relay/runner-mode','POST',{runnerId:m.runnerId,mode,publicHost:mode==='DIRECT'?publicHost:undefined}));
 };
 return <div className="relay-modes">
  <h3>실행기별 접속 경로</h3>
  <p className="muted">실행기마다 플레이어가 어느 경로로 들어올지 정합니다. 선택한 경로만 열리며 다른 경로로는 접속되지 않습니다. 중앙 허브: {hubName||'미지정'}.{!enabled&&' 직접 중계가 꺼져 있어 지금은 모든 실행기가 관리웹을 경유합니다.'}</p>
  <table><thead><tr><th>실행기</th><th>서버</th><th>중계 허용</th><th>경로</th><th>공개 주소 (직접 노출)</th><th>DNS 대상</th><th>상태</th></tr></thead><tbody>
   {modes.map(m=><tr key={m.runnerId}>
    <td>{m.name}{m.isHub&&' · 중앙 허브'}{!m.connected&&' · 오프라인'}</td>
    <td>{m.servers}</td>
    <td><button aria-label={`${m.name} 중계 허용`} disabled={busy||!m.connected||!!m.consentLocalOnly} onClick={()=>{
      const next=!m.consentAllowed;
      const text=next?`${m.name}에서 중계(공개 포트)를 허용할까요?\n이 컴퓨터가 게임 포트와 실행기 연결 포트를 열어 플레이어·다른 실행기의 접속을 받을 수 있게 됩니다.`:`${m.name}의 중계 허용을 끌까요?\n이 실행기가 운영 중인 허브·직접 노출 접속이 즉시 끊깁니다.`;
      if(confirm(text))run(()=>api('/admin/direct-relay/consent','POST',{runnerId:m.runnerId,allowed:next}));
     }}>{m.consentAllowed?'켜짐 · 끄기':'꺼짐 · 켜기'}</button>
     <br/><small className="muted">{m.consentLocalOnly?'실행기 소유자가 로컬 전용으로 잠금':m.consentSource?.startsWith('manager:')?`관리웹에서 설정 (${m.consentSource.slice(8)})`:m.consentSource?`실행기에서 설정 (${m.consentSource})`:'보고 대기'}</small></td>
    <td><select aria-label={`${m.name} 접속 경로`} disabled={busy||!enabled} value={m.mode} onChange={e=>save(m,e.target.value)}>
     {(['MANAGER','HUB','DIRECT'] as const).map(k=><option key={k} value={k}>{LABEL[k]}</option>)}
    </select><br/><small className="muted">{HELP[m.mode]}</small></td>
    <td><input aria-label={`${m.name} 공개 주소`} disabled={busy||!enabled} placeholder="play.example.com 또는 공인 IP" value={hosts[m.runnerId]??m.publicHost} onChange={e=>setHosts({...hosts,[m.runnerId]:e.target.value})}/>
     {m.mode==='DIRECT'&&(hosts[m.runnerId]??m.publicHost)!==m.publicHost&&<button disabled={busy} onClick={()=>save(m,'DIRECT')}>주소 저장</button>}</td>
    <td>{m.mode==='MANAGER'?'게임 네트워크 대상 호스트':m.dnsTarget||'미설정'}</td>
    <td>{m.problems.length?<ul>{m.problems.map(p=><li key={p}>{p}</li>)}</ul>:'정상'}{!!m.notes?.length&&<ul className="muted">{m.notes.map(n=><li key={n}>{n}</li>)}</ul>}</td>
   </tr>)}
  </tbody></table>
  <p className="muted">직접 노출로 바꾸려면 아래 공개 주소를 먼저 입력한 뒤 경로를 선택하세요. Cloudflare 자동 DNS를 쓰면 서버마다 선택한 경로의 주소로 레코드를 갱신합니다.</p>
 </div>;
}
