function JP(r){let a=r.split(/\r?\n/),o=a.findIndex((p)=>/^proxies\s*:/.test(p));if(o<0)return[];
function flow(s){let obj={},i=0;function ws(){while(i<s.length&&/[\s,]/.test(s[i]))i++}
function val(){ws();if(s[i]==="{"){i++;let o2={};while(i<s.length&&s[i]!=="}"){ws();let k="";while(i<s.length&&s[i]!==":"){k+=s[i++]}i++;o2[k.trim()]=val();ws()}i++;return o2}
if(s[i]==="["){i++;let arr=[];while(i<s.length&&s[i]!=="]"){arr.push(val());ws()}i++;return arr}
let v="";while(i<s.length&&s[i]!==","&&s[i]!=="}"&&s[i]!=="]"){v+=s[i++]}return Yy(v.trim())}
ws();if(s[i]==="{")return val();return obj}
let u=[],c=null,d=null,parent="";
for(let p=o+1;p<a.length;p++){let g=a[p];if(!/^\s/.test(g)&&g.trim()&&!/^#/.test(g))break;
let m=g.match(/^(\s*)-\s+(.*)$/);
if(m&&(d===null||m[1].length<=d)){d=m[1].length;c={};u.push(c);parent="";let y=m[2].trim();
if(y.startsWith("{"))Object.assign(c,flow(y));
else if(y){let w=y.indexOf(":");if(w>0)c[y.slice(0,w).trim()]=Yy(y.slice(w+1).trim())}continue}
if(c){let y=g.match(/^(\s+)([\w-]+)\s*:\s*(.*)$/);if(!y)continue;let indent=y[1].length,key=y[2],v=y[3].trim();
if(indent<=d+2){parent=v?"":key;if(v)c[key]=Yy(v);else c[key]={}}
else if(parent){let parts=parent.split("."),cur=c;for(let k of parts){if(typeof cur[k]!=="object"||cur[k]===null)cur[k]={};cur=cur[k]}if(v)cur[key]=Yy(v);else{cur[key]={};parent=parent+"."+key}}
else c[key]=Yy(v)}}
function dig(o,path){let cur=o;for(let k of path.split(".")){if(cur==null||typeof cur!=="object")return"";cur=cur[k]}return cur==null?"":cur}
return u.filter((p)=>p.server&&p.type).map((p)=>{let ro=p["reality-opts"]||{},wo=p["ws-opts"]||{},go=p["grpc-opts"]||{},ho=p["h2-opts"]||{};
let alpn=Array.isArray(p.alpn)?p.alpn.join(","):(p.alpn||"");
return yr({name:p.name||p.server,proto:String(p.type).toLowerCase(),host:p.server,port:+p.port||0,raw:"",extra:{
uuid:p.uuid||"",password:p.password||"",method:p.cipher||"",network:p.network||"",
sni:p.servername||p.sni||"",tls:(p.tls==="true"||p.tls===true)?"tls":"",
security:ro["public-key"]?"reality":((p.tls==="true"||p.tls===true)?"tls":""),
flow:p.flow||"",alterId:p.alterId||"",pbk:ro["public-key"]||"",sid:ro["short-id"]||"",
fp:p["client-fingerprint"]||"",path:wo.path||go["grpc-service-name"]||ho.path||"",
hostHeader:dig(wo,"headers.Host")||dig(wo,"headers.host")||"",alpn:alpn,
insecure:(p["skip-cert-verify"]==="true"||p["skip-cert-verify"]===true)?"1":"",
obfs:p.obfs||"",obfsPassword:p["obfs-password"]||"",congestion:p["congestion-controller"]||p.congestion||"",
up:p.up||"",down:p.down||"",auth:p.auth||p["auth-str"]||""}})})}
