type LogLine={kind?:string;text:string};
/** What the manager answers for `/log-window` when a log file has these lines. */
export function logWindow(lines:LogLine[],url:URL){
 const from=Number(url.searchParams.get('from')||1),end=Math.min(lines.length,from-1+Number(url.searchParams.get('limit')||300));
 return {lines:lines.slice(from-1,end).map((line,n)=>({no:from+n,kind:line.kind||'output',text:line.text})),total:lines.length,first:from,last:end,next:end<lines.length?end+1:null};
}
/**
 * Empty but well-formed answers for everything a page reads besides the subject of a test. A page that reads something new needs
 * one line here, not one in every test.
 */
export function fallback(path:string):any{
 const p=path.replace(/^\/api/,'');
 if(p==='/runners'||p==='/admin/transfer-recovery-alerts'||/\/(file-uploads|files|log-files)$/.test(p))return [];
 if(p==='/minecraft-versions'||p==='/version-catalog')return {versions:[]};
 if(/^\/runners\/[^/]+\/update-status$/.test(p))return {available:false,components:[],log:[]};
 if(p==='/admin/assistant')return {policy:{roots:[],executables:[],engine:'native'},tasks:[],aider:{available:false}};
 if(p==='/admin/qwen')return {config:{runnerId:null,model:'14b'},models:[],runners:[]};
 if(p==='/admin/agent-credentials')return {enabled:true,scopes:[],credentials:[]};
 if(p==='/admin/discord/modules')return {revision:0,warning:'',modules:[]};
 if(p==='/admin/direct-relay')return {revision:0,phase:'OFF',message:'',modes:[],voicechatServers:[],config:{enabled:false,relayRunnerId:null,candidateRunnerId:null,securePort:6398,agentHost:'',publicHost:'',graceSeconds:60,retiring:{},relayHosts:{}},relays:[],agents:[]};
 if(p==='/admin/system-logs')return {events:[],nextCursor:0,oldestCursor:1,reset:false,sessionId:'fixture'};
 if(p.endsWith('/log-window'))return {lines:[],total:0,first:0,last:0,next:null};
 if(/^\/instances\/[^/]+\/runtime$/.test(p))return {source:'LOCAL',runnerId:null,memory:{totalMb:16000,freeMb:8000,reservedMb:1600,maxHeapMb:14400,committedHeapMb:0,startableHeapMb:14400},requiredJava:null,javas:[],reportedAt:null,javaSelectionSupported:false,jvmArgsSupported:true};
 return {};
}
