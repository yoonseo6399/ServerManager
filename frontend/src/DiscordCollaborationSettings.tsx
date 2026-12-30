import {useState} from 'react';
import {api,ApiError} from './http';
import {useAuth} from './Auth';
import {useFirstLoad} from './connection';
import './discord-collaboration.css';

type Channel={id:string;name:string;kind:'text'|'forum';read:boolean;send:boolean;reply:boolean};
type Grant={guildId:string;channelId:string;access:string[];threadIds:string[]};
type Credential={id:string;name:string;status:string;expiresAt:string|null;noExpiry?:boolean;discord:Grant[]};
type Overview={enabled:boolean;credentials:Credential[];events:{at:string;action:string;status:number;credential?:string}[]};
type Selection={read?:boolean;send?:boolean;threads?:string};
const base='/admin/discord/collaboration';
const accessLabel=(s:string)=>s==='send'?'전송':'조회';
const ids=(value:string)=>value.trim().split(/[,\s]+/).filter(Boolean);

export function DiscordCollaborationSettings({guilds}:{guilds:{id:string;name:string}[]}){
 const auth=useAuth();
 const [overview,setOverview]=useState<Overview>();
 const [guild,setGuild]=useState(''),[query,setQuery]=useState(''),[name,setName]=useState('윤서'),[ttl,setTtl]=useState(60);
 const [ack,setAck]=useState(false);
 const [channels,setChannels]=useState<Channel[]>([]),[selected,setSelected]=useState<Record<string,Selection>>({});
 const [issued,setIssued]=useState<{token:string;credential:Credential}>();
 const [busy,setBusy]=useState(false),[error,setError]=useState('');
 async function load(){setOverview(await api<Overview>(base));}
 useFirstLoad(load,setError);
 async function run(action:()=>Promise<void>){
  setBusy(true);setError('');
  try{try{await action();}catch(e){if(!(e instanceof ApiError)||e.status!==428)throw e;await auth.login(true);await action();}}
  catch(e){setError((e as Error).message);}finally{setBusy(false);}
 }
 function change(id:string,update:Selection){setSelected(prev=>({...prev,[id]:{...prev[id],...update}}));}
 const chosen=channels.filter(c=>selected[c.id]?.read||selected[c.id]?.send);
 const grants=chosen.map(c=>{
  const s=selected[c.id];
  return {guildId:guild,channelId:c.id,access:[...(s.read?['read']:[]),...(s.send?['send']:[])],threadIds:ids(s.threads||'')};
 });
 const invalid=chosen.some(c=>{
  const value=selected[c.id].threads||'';
  return value.trim()!=='' && (!ids(value).length||ids(value).some(id=>!/^\d{17,20}$/.test(id)));
 });
 function download(){
  if(!issued)return;
  const url=URL.createObjectURL(new Blob([issued.token+'\n'],{type:'application/octet-stream'}));
  const a=document.createElement('a');a.href=url;a.download='sm-discord-'+issued.credential.id.slice(0,8)+'.token';
  document.body.appendChild(a);a.click();a.remove();window.setTimeout(()=>URL.revokeObjectURL(url),2000);
 }
 async function issue(){
  const result=await api<{token:string;credential:Credential}>(base,'POST',{name:name.trim(),grants,...(ttl===0?{noExpiry:true,acknowledgeNoExpiry:ack}:{ttlMinutes:ttl})});
  setIssued(result);setSelected({});setTtl(60);setAck(false);await load();
 }
 return <section className="collab" aria-label="윤서 Discord 협업">
  <div className="actions"><h3>윤서 · Discord 협업</h3><button type="button" disabled={busy} onClick={()=>run(load)}>기록 새로고침</button></div>
  <p className="muted">기본 접근은 차단됩니다. 선택한 채널에서만 동작하며 전송은 미리보기 확인 후 실행됩니다. 서버 제어 권한은 포함되지 않습니다.</p>
  {error&&<p className="alert error-banner" role="alert">{error}</p>}
  {overview?.enabled===false&&<p>협업 자격 증명을 발급하려면 에이전트 API를 켜세요.</p>}
  {overview?.enabled&&<fieldset disabled={busy||!!issued} className="discord-fieldset">
   <div className="discord-rule">
    <label>협업 서버<select value={guild} onChange={e=>{setGuild(e.target.value);setSelected({});setChannels([]);setQuery('');}}>
     <option value="">서버 선택</option>{guilds.map(g=><option key={g.id} value={g.id}>{g.name} · {g.id}</option>)}
    </select></label>
    <button type="button" disabled={!guild} onClick={()=>run(async()=>{
     setChannels([]);setSelected({});const list=await api<Channel[]>(base+'/channels?guildId='+encodeURIComponent(guild));
     setChannels(list);if(!list.length)setError('접근할 수 있는 텍스트 채널이나 포럼이 없습니다.');
    })}>채널 불러오기</button>
   </div>
   {channels.length>0&&<>
    <label className="security-label">채널 검색<input type="search" placeholder="이름 또는 ID" value={query} onChange={e=>setQuery(e.target.value)}/></label>
    <p className="muted">포럼은 공개 글 전체를 포함합니다. 글 ID를 지정하면 해당 글에만 접근하며 새 글 작성은 차단됩니다. 회색 항목은 봇 권한이 부족합니다.</p>
    <div className="collab-list">{channels.filter(c=>(c.name+' '+c.id).toLowerCase().includes(query.trim().toLowerCase())).map(c=>{
     const s=selected[c.id]||{};
     return <div className="collab-row" key={c.id}>
      <span><strong>{c.kind==='forum'?'포럼':'채널'} · {c.name}</strong><small>{c.id}</small></span>
      <label className="check-label"><input aria-label={c.name+' 조회'} type="checkbox" disabled={!c.read} checked={!!s.read} onChange={e=>change(c.id,{read:e.target.checked})}/>조회</label>
      <label className="check-label"><input aria-label={c.name+' 전송'} type="checkbox" disabled={!c.send&&!c.reply} checked={!!s.send} onChange={e=>change(c.id,{send:e.target.checked})}/>{c.kind==='forum'?(c.reply?(c.send?'작성·답글':'답글'):'작성'):'전송'}</label>
      {c.kind==='forum'&&(s.read||s.send)&&<label className="collab-threads">허용할 글 ID (선택)<input placeholder="쉼표로 구분 · 비우면 전체 공개 글" value={s.threads||''} onChange={e=>change(c.id,{threads:e.target.value})}/></label>}
     </div>;
    })}</div>
    <div className="discord-rule">
     <label>자격 증명 이름<input value={name} maxLength={60} onChange={e=>setName(e.target.value)}/></label>
     <label>유효 기간<select value={ttl} onChange={e=>{setTtl(+e.target.value);setAck(false);}}>{[15,60,240,1440].map(t=><option key={t} value={t}>{t<60?t+'분':t/60+'시간'}</option>)}<option value={0}>만료 없음</option></select></label>
    </div>
    {ttl===0&&<label className="check-label"><input type="checkbox" checked={ack} onChange={e=>setAck(e.target.checked)}/>폐기 전까지 선택한 권한이 지속되며 전송 권한도 만료되지 않음을 확인합니다.</label>}
    {invalid&&<p role="alert">허용할 글 ID를 확인하세요.</p>}
    {chosen.map((c,i)=><p key={c.id}>{c.name} ({c.id}) · {grants[i].access.map(accessLabel).join(' · ')}{c.kind==='forum'?' · '+(grants[i].threadIds.join(', ')||'전체 공개 글'):''}</p>)}
    <button className="primary" type="button" disabled={!name.trim()||!chosen.length||chosen.length>25||invalid||(ttl===0&&!ack)} onClick={()=>run(issue)}>선택한 {chosen.length}개 채널에 발급</button>
   </>}
  </fieldset>}
  {issued&&<div role="status" className="notice alert"><p>협업 토큰을 저장하고 파일 권한을 600으로 변경하세요. 닫으면 다시 받을 수 없습니다.</p>
   <div className="actions"><button type="button" onClick={download}>토큰 파일 저장</button><button type="button" onClick={()=>setIssued(undefined)}>닫기</button></div></div>}
  {(overview?.credentials||[]).map(c=><div className="discord-rule" key={c.id}>
   <div><strong>{c.name} · {c.id.slice(0,8)} · {c.status}</strong><small>{c.noExpiry?'만료 없음':c.expiresAt?'만료 '+new Date(c.expiresAt).toLocaleString():'만료 정보 없음'}</small>
    {c.discord.map(g=><small key={g.channelId}>{g.guildId} / {g.channelId} · {g.access.map(accessLabel).join(' · ')} {g.threadIds.join(', ')}</small>)}</div>
   {c.status==='ACTIVE'&&<button type="button" disabled={busy} onClick={()=>{if(window.confirm(c.name+' 협업 토큰을 폐기할까요?'))run(async()=>{
    await api('/admin/agent-credentials/'+c.id,'DELETE');if(issued?.credential.id===c.id)setIssued(undefined);await load();
   });}}>폐기</button>}
  </div>)}
  <details><summary>최근 협업 기록 ({overview?.events?.length||0})</summary>
   {(overview?.events||[]).map((v,i)=><small key={i}>{new Date(v.at).toLocaleString()} · {v.credential} · {v.action} · {v.status}</small>)}
  </details>
 </section>;
}
