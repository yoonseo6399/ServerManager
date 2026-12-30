import {useCallback,useEffect,useRef,useState} from 'react';
import {parseLog,type ParsedLog,type RawLog} from './logParser';
type Job={events:RawLog[];resolve:(events:ParsedLog[])=>void;reject:(error:Error)=>void};
export function useLogParser(){
 const worker=useRef<Worker|null>(null),counter=useRef(0),pending=useRef(new Map<number,Job>()),unavailable=useRef(false);
 const [progress,setProgress]=useState('');
 useEffect(()=>{
  // The worker is a file of its own. When it cannot be loaded, e.g. after an update of the manager, the page parses the logs itself.
  const without=()=>{unavailable.current=true;worker.current=null;const jobs=[...pending.current.values()];pending.current.clear();setProgress('');for(const job of jobs)here(job);};
  let w:Worker;
  try{w=new Worker(new URL('./logParser.worker.ts',import.meta.url),{type:'module'});}catch{without();return;}
  unavailable.current=false;worker.current=w;
  w.onmessage=({data})=>{const job=pending.current.get(data.request);if(!job)return;if(data.progress){setProgress(`로그 파싱 중… ${data.progress.toLocaleString()} / ${data.total.toLocaleString()}줄`);return;}pending.current.delete(data.request);setProgress('');if(data.error)job.reject(new Error(data.error));else job.resolve(data.events);};
  w.onerror=()=>{w.terminate();without();};
  return()=>{w.terminate();worker.current=null;for(const job of pending.current.values())job.reject(new Error('로그 조회 취소'));pending.current.clear();};
 },[]);
 const parse=useCallback((events:RawLog[])=>new Promise<ParsedLog[]>((resolve,reject)=>{
  if(!events.length){resolve([]);return;}
  if(unavailable.current){here({events,resolve,reject});return;}
  if(!worker.current){reject(new Error('로그 파서가 준비되지 않았습니다'));return;}
  const request=++counter.current;pending.current.set(request,{events,resolve,reject});worker.current.postMessage({request,events});
 }),[]);
 return {parse,progress};
}
function here({events,resolve,reject}:Job){try{resolve(events.map(parseLog));}catch(error){reject(error as Error);}}
