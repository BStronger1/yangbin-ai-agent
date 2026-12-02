import { randomUUID } from 'node:crypto';
import { codingRequestInputReservation } from './coding-images.mjs';
const MAX_EVENT_CHARS=1024*1024, MAX_RESPONSE_BYTES=64*1024*1024;

// Admission covers every HTTP model request, including pi compaction calls.
// SDK cost=0 and zero-filled usage defaults are never treated as billing evidence.
export class ModelGate {
  constructor({ emit = () => {}, signal, required = false, timeoutMs = 10000, beforeRequest = () => {}, budget = null, identity = null } = {}) {
    this.beforeRequest=beforeRequest;this.budget=budget;this.identity=identity;this.reservations=new Map(); this.count=0; this.emit=emit; this.signal=signal; this.required=required; this.timeoutMs=timeoutMs; this.pending=new Map();
    signal?.addEventListener('abort',()=>this.close(),{once:true});
  }
  permission(command) { const pending=this.pending.get(command.requestId); if (pending) pending(command.approved===true); }
  close() { for (const resolve of this.pending.values()) resolve(false); this.pending.clear(); }
  async admit(init,{kind='model',maxCostMicros=null,requestId=randomUUID()}={}) {
    this.signal?.throwIfAborted();this.beforeRequest();
    if(++this.count>100)throw new Error('Model request limit reached (100 per turn, including compaction)');
    const body=typeof init?.body==='string'?init.body:'';
    let parsed; try { parsed=JSON.parse(body); } catch { throw new Error('Model request body must be JSON for quota accounting'); }
    const maxTokens=Number(parsed.max_tokens ?? parsed.max_completion_tokens ?? 8192);
    if(!Number.isFinite(maxTokens)||maxTokens<=0||maxTokens>384000)throw new Error('Invalid model output token limit');
    const reservedTokens=codingRequestInputReservation(body,parsed)+Math.ceil(maxTokens);
    if(this.budget)this.reservations.set(requestId,this.budget.reserve({identity:this.identity,kind,requestId,reservedTokens,maxCostMicros}));
    let parentApproved=false;
    try {
      if(this.required) {
        const approved=await new Promise(resolve=>{
          const settle=value=>{clearTimeout(timer);this.pending.delete(requestId);resolve(value);};
          const timer=setTimeout(()=>settle(false),this.timeoutMs);this.pending.set(requestId,settle);
          this.emit({type:'model_request',requestId,reservedTokens});
        });
        parentApproved=approved;
        if(!approved)throw new Error('Model request denied or admission timed out');
      }
      this.signal?.throwIfAborted(); return requestId;
    } catch(error) {
      const rid=this.reservations.get(requestId);
      if(rid){this.budget.settle({reservationId:rid,status:this.signal?.aborted?'CANCELLED':'FAILED',usage:{inputTokens:0,outputTokens:0,costMicros:0}});this.reservations.delete(requestId);}
      if(parentApproved)this.emit({type:'model_usage',requestId,inputTokens:0,outputTokens:0,status:'CANCELLED'});
      throw error;
    }
  }

  async reserveOperation({kind='mcp',requestId,reservedTokens=0,maxCostMicros=null}) {
    const id=await this.admit({body:JSON.stringify({kind,operationId:requestId,max_tokens:Math.max(1,reservedTokens)})},{kind,maxCostMicros});
    return id;
  }
  settleOperation({reservationId,usage=null,status='UNKNOWN'}) {
    const rootId=this.reservations.get(reservationId);
    if(rootId){this.budget.settle({reservationId:rootId,usage,status});this.reservations.delete(reservationId);}
    this.emit({type:'model_usage',requestId:reservationId,inputTokens:usage?.inputTokens??null,outputTokens:usage?.outputTokens??null,status,kind:'external'});
  }
  wrap(fetch, validate) {
    return async (input,init) => {
      const requestId=randomUUID();
      const stage=(phase,fields={})=>{
        this.lastAttempt={type:'model_attempt',attemptId:requestId,phase,...fields};
        this.emit(this.lastAttempt);
      };
      stage('CREATED');
      try {
        if (this.unknownAttempt && this.allowedResumeAttempt!==this.unknownAttempt) throw new Error('Previous model request has unknown usage and no recovery authorization');
        this.allowedResumeAttempt=null;
        validate?.(input);
        await this.admit(init,{requestId});
        this.unknownAttempt=null;
      } catch(error) {
        const reason=/budget|quota|limit reached/i.test(error.message)?'BUDGET_LIMIT':'ADMISSION_DENIED';
        stage('LOCAL_REJECTED',{reason,sent:false,usageKnown:true});
        throw error;
      }
      let completed=false, headers=false;
      let inputTokens=null,outputTokens=null,ended=false,protocolError=false,buffer='',responseBytes=0;
      const finish=status=>{
        if(completed)return;
        completed=true;
        if(status!=='SUCCEEDED'||!ended||protocolError){inputTokens=null;outputTokens=null;}
        const usageKnown=inputTokens!==null && outputTokens!==null;
        if(status==='UNKNOWN')this.unknownAttempt=requestId;
        const reservationId=this.reservations.get(requestId);
        if(reservationId){this.budget.settle({reservationId,status,usage:usageKnown?{inputTokens,outputTokens}:null});this.reservations.delete(requestId);}
        stage(status==='UNKNOWN'?(headers?'STREAM_INTERRUPTED':'DELIVERY_UNKNOWN'):'SETTLED',{status,sent:true,usageKnown});
        this.emit({type:'model_usage',requestId,inputTokens,outputTokens,status});
      };
      const terminalStatus=()=>protocolError?'FAILED':ended?'SUCCEEDED':'UNKNOWN';
      const count=value=>Number.isSafeInteger(value)&&value>=0?value:null;
      const line=raw=>{
        if(raw.length>MAX_EVENT_CHARS)throw new Error('Model stream event exceeds limit');
        if(!raw.startsWith('data:'))return;const text=raw.slice(5).trim();if(text==='[DONE]'){ended=true;return;}
        let item;try{item=JSON.parse(text);}catch{return;}
        if(item.type==='error'||item.error)protocolError=true;
        const usage=item.usage??item.message?.usage;
        if(usage){
          if(count(usage.prompt_tokens)!==null)inputTokens=count(usage.prompt_tokens);
          if(count(usage.completion_tokens)!==null)outputTokens=count(usage.completion_tokens);
          if(count(usage.input_tokens)!==null)inputTokens=usage.input_tokens+(count(usage.cache_read_input_tokens)??0)+(count(usage.cache_creation_input_tokens)??0);
          if(count(usage.output_tokens)!==null)outputTokens=usage.output_tokens;
        }
        if(item.type==='message_stop')ended=true;
      };
      try {
        stage('DISPATCHED',{sent:true});
        const response=await fetch(input,init);
        headers=true; stage('RESPONSE_HEADERS',{httpStatus:response.status,sent:true});
        if(!response.ok||!response.body){finish('FAILED');return response;}
        const reader=response.body.getReader(),decoder=new TextDecoder();
        const body=new ReadableStream({
          async pull(controller){
            try{
              const item=await reader.read();
              if(item.done){buffer+=decoder.decode();if(buffer)line(buffer);finish(terminalStatus());if(!ended && !protocolError)throw new Error('Incomplete model stream');controller.close();return;}
              responseBytes+=item.value.byteLength;
              if(responseBytes>MAX_RESPONSE_BYTES)throw new Error('Model response exceeds 64 MiB limit');
              buffer+=decoder.decode(item.value,{stream:true});
              let index;while((index=buffer.indexOf('\n'))>=0){line(buffer.slice(0,index).replace(/\r$/,''));buffer=buffer.slice(index+1);}
              if(buffer.length>MAX_EVENT_CHARS)throw new Error('Model stream event exceeds limit');
              controller.enqueue(item.value);
            }catch(error){finish(terminalStatus());await reader.cancel().catch(()=>{});controller.error(error);}
          },
          // Provider SDKs cancel after consuming their terminal marker instead of reading EOF.
          // Execution completion is independent of whether the provider supplied usage.
          async cancel(reason){finish(terminalStatus());await reader.cancel(reason);},
        });
        return new Response(body,{status:response.status,statusText:response.statusText,headers:response.headers});
      }catch(error){finish('UNKNOWN');throw error;}
    };
  }
}
