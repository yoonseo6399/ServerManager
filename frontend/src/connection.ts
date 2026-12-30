import {useEffect} from 'react';
import {ApiError} from './http';
/** Pause before a failed request is sent again. */
export const RETRY_PAUSE=2000;
const ATTEMPTS=30;
/** A proxy answers with these while the manager itself cannot be reached. */
const UNREACHABLE=[502,503,504,520,521,522,523,524,525,526,527,530];
/** True when the connection failed and the manager has not refused anything. An aborted request is not a failure. */
export const interrupted=(e:unknown)=>e instanceof ApiError?UNREACHABLE.includes(e.status):!(e instanceof DOMException&&e.name==='AbortError');
/**
 * Repeats a request for about a minute while the connection is interrupted. Only for requests that may arrive twice.
 * `waiting` runs around every pause and may throw to give up, e.g. after a cancel or a change of the account.
 */
export async function patient<T>(request:(repeated:boolean)=>Promise<T>,waiting:()=>void=()=>{}):Promise<T>{
 for(let attempt=1;;attempt++){
  try{return await request(attempt>1);}
  catch(e){if(!interrupted(e)||attempt>=ATTEMPTS)throw e;}
  waiting();await new Promise(resolve=>setTimeout(resolve,RETRY_PAUSE));waiting();
 }
}
/** Loads what a screen reads only once, when it opens. An interrupted connection delays that; the screen need not be opened again. */
export function useFirstLoad(load:()=>Promise<unknown>,setError:(message:string)=>void,key:unknown=''){
 useEffect(()=>{
  let closed=false,timer:ReturnType<typeof setTimeout>|undefined;
  const attempt=async(repeated:boolean)=>{
   try{await load();if(!closed&&repeated)setError('');}
   catch(e){if(closed)return;setError((e as Error).message);if(interrupted(e))timer=setTimeout(()=>void attempt(true),RETRY_PAUSE);}
  };
  void attempt(false);return()=>{closed=true;clearTimeout(timer);};
 },[key]);
}
