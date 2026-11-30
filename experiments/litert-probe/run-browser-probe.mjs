import {writeFileSync} from 'node:fs';
// Connect only to a dedicated local headless browser; this script closes it.
const [url, output, port = '9223'] = process.argv.slice(2);
if (!url || !output) throw new Error('Usage: node run-browser-probe.mjs URL OUTPUT [PORT]');
const tabs=await(await fetch(`http://127.0.0.1:${port}/json`)).json();
const ws=new WebSocket(tabs.find(t=>t.type==='page').webSocketDebuggerUrl);
await new Promise(r=>ws.addEventListener('open',r,{once:true}));
let id=0;const pending=new Map();
ws.addEventListener('message',e=>{const m=JSON.parse(e.data);if(m.id){pending.get(m.id)(m);pending.delete(m.id);}});
const call=(method,params={})=>new Promise(r=>{const i=++id;pending.set(i,r);ws.send(JSON.stringify({id:i,method,params}));});
await call('Page.navigate',{url});
let result;
for(let i=0;i<120;i++){
 await new Promise(r=>setTimeout(r,500));
 const v=await call('Runtime.evaluate',{expression:'document.querySelector("#result")?.textContent',returnByValue:true});
 const text=v.result?.result?.value;
 if(text&&text!=='pending'){result=text;break;}
}
if(!result||result.startsWith('ERROR'))throw new Error(result||'Timeout');
writeFileSync(output,result);
console.log('Completed',JSON.parse(result).rows.length,'variants');
await call('Browser.close');ws.close();
