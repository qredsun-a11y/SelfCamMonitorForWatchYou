package com.hpu.selfcammonitor.service

/**
 * Web 配置页 HTML 生成。
 *
 * 三个页面：登录、改密（首启强制）、配置主页。
 * 配置页由 JS 拉取 /api/config 后按字段元数据渲染，普通参数在上、高级参数 details 折叠。
 *
 * 注意：HTML 内 JS 一律用字符串 '+' 拼接，不使用模板字符串 ${}，
 * 避免与 Kotlin 三引号字符串的插值语法冲突。
 */
object ConfigPageHtml {

    private const val CSS = """
*{margin:0;padding:0;box-sizing:border-box}
body{font-family:-apple-system,BlinkMacSystemFont,"Segoe UI",sans-serif;background:#f5f6f8;color:#222;padding:16px;font-size:14px}
.wrap{max-width:760px;margin:0 auto}
h1{font-size:20px;margin:4px 0 16px}
h2{font-size:16px;margin:20px 0 10px;border-left:4px solid #3970d4;padding-left:8px}
.card{background:#fff;border-radius:10px;padding:16px;margin-bottom:14px;box-shadow:0 1px 3px rgba(0,0,0,.08)}
.row{display:flex;align-items:center;justify-content:space-between;gap:12px;padding:9px 0;border-bottom:1px solid #eee}
.row:last-child{border-bottom:none}
.row label{flex:1;color:#333}
.row .ctl{width:210px;flex-shrink:0}
input[type=text],input[type=password],input[type=number],select{width:100%;padding:7px 9px;border:1px solid #ccc;border-radius:6px;font-size:14px}
input[type=checkbox]{width:20px;height:20px;accent-color:#3970d4}
button{background:#3970d4;color:#fff;border:none;border-radius:7px;padding:10px 18px;font-size:14px;cursor:pointer;margin:6px 6px 0 0}
button.secondary{background:#6c757d}
button.danger{background:#c0392b}
button:disabled{opacity:.5;cursor:not-allowed}
details{margin:12px 0}
summary{cursor:pointer;font-weight:500;color:#3970d4;padding:8px 0}
.msg{margin:10px 0;padding:9px 12px;border-radius:6px;display:none}
.msg.ok{background:#e6f7ec;color:#1b7a35;display:block}
.msg.err{background:#fdeaea;color:#b42318;display:block}
.hint{color:#888;font-size:12px;margin-top:4px}
.badge{display:inline-block;padding:2px 8px;border-radius:10px;background:#eef3fc;color:#3970d4;font-size:12px}
.topbar{display:flex;align-items:center;justify-content:space-between;margin-bottom:12px}
"""

    private fun shell(title: String, body: String) = """
<!DOCTYPE html><html lang="zh-CN"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>$title</title><style>$CSS</style></head><body><div class="wrap">$body</div></body></html>
""".trimIndent()

    fun loginPage(): String = shell("SelfCam 登录", """
<h1>SelfCam 配置</h1>
<div class="card">
  <div class="row"><label>管理员密码</label><div class="ctl"><input type="password" id="pwd" placeholder="默认 admin123"></div></div>
  <div id="msg" class="msg"></div>
  <button onclick="doLogin()">登录</button>
</div>
<script>
function doLogin(){
  var p=document.getElementById('pwd').value;
  fetch('/api/login',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({password:p})})
  .then(function(r){return r.json()}).then(function(d){
    if(!d.ok){showMsg(d.msg||'密码错误',false);return;}
    if(d.needChangePassword){location.href='/setting?change=1';}
    else{location.href='/setting';}
  }).catch(function(){showMsg('请求失败',false)});
}
function showMsg(t,ok){var m=document.getElementById('msg');m.textContent=t;m.className='msg '+(ok?'ok':'err');}
</script>
""".trimIndent())

    fun changePasswordPage(): String = shell("设置管理员密码", """
<h1>首次设置管理员密码</h1>
<div class="card">
  <p class="hint">首次登录使用默认密码 admin123。请设置一个新密码，之后将使用新密码登录。</p>
  <div class="row"><label>新密码</label><div class="ctl"><input type="password" id="np" placeholder="至少 6 位"></div></div>
  <div class="row"><label>再次输入</label><div class="ctl"><input type="password" id="np2"></div></div>
  <div id="msg" class="msg"></div>
  <button onclick="doChange()">保存并进入</button>
</div>
<script>
function doChange(){
  var a=document.getElementById('np').value,b=document.getElementById('np2').value;
  if(a!==b){showMsg('两次输入不一致',false);return;}
  if(a.length<6){showMsg('密码至少 6 位',false);return;}
  fetch('/api/password',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({newPassword:a})})
  .then(function(r){return r.json()}).then(function(d){
    if(!d.ok){showMsg(d.msg||'设置失败',false);return;}
    location.href='/setting';
  }).catch(function(){showMsg('请求失败',false)});
}
function showMsg(t,ok){var m=document.getElementById('msg');m.textContent=t;m.className='msg '+(ok?'ok':'err');}
</script>
""".trimIndent())

    fun configPage(): String = shell("SelfCam 配置", """
<div class="topbar">
  <h1>SelfCam 配置</h1>
  <span class="badge" id="svc">服务状态加载中…</span>
</div>
<div class="card">
  <button onclick="loadConfig()">刷新</button>
  <button class="secondary" onclick="doService('start')">启动监控</button>
  <button class="secondary" onclick="doService('stop')">停止监控</button>
  <button class="secondary" onclick="doClean()">立即清理过期录像</button>
  <button class="danger" onclick="doLogout()">退出登录</button>
</div>
<div id="msg" class="msg"></div>
<h2>普通参数</h2>
<div class="card" id="normal"></div>
<details>
  <summary>高级参数（SMB / 认证 / 报警 / 相机）</summary>
  <div class="card" id="advanced"></div>
</details>
<div class="card"><button onclick="doSave()">保存设置</button></div>
<script>
var fields=[],values={};
function esc(s){return String(s==null?'':s).replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/"/g,'&quot;');}
function loadConfig(){
  fetch('/api/config',{cache:'no-store'}).then(function(r){
    if(r.status===401){location.href='/setting';return null;}
    return r.json();
  }).then(function(d){
    if(!d)return;
    fields=d.fields;values=d.values;
    document.getElementById('svc').textContent=d.serviceRunning?'监控运行中':'监控未运行';
    render('normal','NORMAL');render('advanced','ADVANCED');
  }).catch(function(){showMsg('加载失败',false)});
}
function render(divId,group){
  var box=document.getElementById(divId),html='';
  fields.filter(function(f){return f.group===group}).forEach(function(f){
    var v=values[f.key];
    html+='<div class="row"><label>'+esc(f.label)+'</label><div class="ctl">';
    if(f.type==='BOOL'){
      html+='<input type="checkbox" data-key="'+f.key+'" '+(v?'checked':'')+'>';
    }else if(f.type==='CHOICE'){
      html+='<select data-key="'+f.key+'">';
      f.choices.forEach(function(c){
        var sel=(String(c)===String(v))?' selected':'';
        var txt=(f.choiceLabels&&f.choiceLabels[c])?f.choiceLabels[c]:c;
        html+='<option value="'+esc(c)+'"'+sel+'>'+esc(txt)+'</option>';
      });
      html+='</select>';
    }else if(f.sensitive){
      html+='<input type="password" data-key="'+f.key+'" placeholder="'+(values[f.key+'_set']?'已设置，留空不改':'未设置')+'">';
    }else{
      var t=(f.type==='INT'||f.type==='FLOAT')?'number':'text';
      html+='<input type="'+t+'" data-key="'+f.key+'" value="'+esc(v)+'"'+
            (f.min!=null?' min="'+f.min+'"':'')+(f.max!=null?' max="'+f.max+'"':'')+'>';
    }
    html+='</div></div>';
  });
  box.innerHTML=html;
}
function collect(){
  var patch={};
  document.querySelectorAll('[data-key]').forEach(function(el){
    var k=el.getAttribute('data-key'),f=fields.filter(function(x){return x.key===k})[0];
    if(!f)return;
    if(f.type==='BOOL'){patch[k]=el.checked;}
    else if(f.type==='INT'){var n=parseInt(el.value);if(!isNaN(n))patch[k]=n;}
    else if(f.type==='FLOAT'){var n=parseFloat(el.value);if(!isNaN(n))patch[k]=n;}
    else if(f.sensitive){if(el.value!=='')patch[k]=el.value;}
    else if(el.value!==''){patch[k]=el.value;}
  });
  return patch;
}
function post(url,body,cb){
  fetch(url,{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(body||{})})
  .then(function(r){return r.json()}).then(function(d){cb(d)}).catch(function(){showMsg('请求失败',false)});
}
function doSave(){
  post('/api/config',collect(),function(d){
    if(d.ok){showMsg('已保存并生效',true);loadConfig();}
    else{showMsg('保存失败：'+JSON.stringify(d.errors||{}),false);}
  });
}
function doService(action){
  post('/api/service/'+action,{},function(d){
    if(d.ok){showMsg(action==='start'?'监控已启动':'监控已发出停止指令',true);setTimeout(loadConfig,800);}
    else{showMsg(d.msg||'操作失败',false);}
  });
}
function doClean(){post('/api/retention/clean',{},function(d){
  showMsg(d.ok?('清理完成：'+d.msg):(d.msg||'清理失败'),d.ok);
});}
function doLogout(){post('/api/logout',{},function(){location.href='/setting'});}
function showMsg(t,ok){var m=document.getElementById('msg');m.textContent=t;m.className='msg '+(ok?'ok':'err');}
loadConfig();
</script>
""".trimIndent())
}
