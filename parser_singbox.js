function P5(r){let a=JSON.parse(r);return(a.outbounds||a.proxies||[]).filter((o)=>o.server&&o.type&&!["direct","block","dns","selector","urltest"].includes(o.type)).map((o)=>{let t=o.tls||{},re=t.reality||{},tr=o.transport||{};
return yr({name:o.tag||o.server,proto:o.type,host:o.server,port:+o.server_port||0,raw:"",extra:{
uuid:o.uuid||"",password:o.password||"",method:o.method||"",network:tr.type||"",
sni:t.server_name||"",tls:t.enabled?"tls":"",security:re.enabled?"reality":(t.enabled?"tls":""),
flow:o.flow||"",pbk:re.public_key||"",sid:re.short_id||"",
fp:(t.utls&&t.utls.fingerprint)||"",path:tr.path||tr.service_name||"",
hostHeader:(tr.headers&&(tr.headers.Host||tr.headers.host))||"",
alpn:Array.isArray(t.alpn)?t.alpn.join(","):"",insecure:t.insecure?"1":"",
obfs:(o.obfs&&o.obfs.type)||"",obfsPassword:(o.obfs&&o.obfs.password)||"",
congestion:o.congestion_control||"",alterId:o.alter_id||""}})})}
