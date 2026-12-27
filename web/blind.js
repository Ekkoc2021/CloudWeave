'use strict';

// Loopback-only desk. No upload, network requests, analytics or persistent browser storage.
(()=>{
  if(!['127.0.0.1','localhost','[::1]'].includes(location.hostname))return;
  const node=id=>document.getElementById('blind'+id);
  const desk=node('Desk');
  let packet, groups, index, codes, labels, dirty;
  const message=body=>{node('Message').textContent=body;};
  const alias=value=>typeof value==='string' && /^[a-zA-Z0-9][a-zA-Z0-9_.-]{0,63}$/.test(value);
  const opaque=value=>typeof value==='string' && /^[a-f0-9]{32}$/.test(value);
  const exact=(item,names)=>item && typeof item==='object' && !Array.isArray(item) &&
    Object.keys(item).sort().join('|')===names;
  const validText=(value,max)=>typeof value==='string' && value.trim() && value.length<=max;

  function reset(){
    packet=null;
    groups=[];
    codes=new Set();
    labels=new Map();
    index=0;
    dirty=false;
    for(const id of ['File','Restore','Alias'])node(id).value='';
    node('Task').hidden=true;
    node('File').disabled=false;
    node('Choices').replaceChildren();
    node('Question').textContent='';
    message('');
  }
  function progress(){
    node('Count').textContent='第 '+(index+1)+' / '+groups.length+' 题 · 已标 '+labels.size+' / '+codes.size+' 条';
    node('Progress').max=codes.size;
    node('Progress').value=labels.size;
    node('Save').disabled=labels.size!==codes.size;
  }
  function draw(){
    const group=groups[index];
    node('Question').textContent=group.question;
    node('Prev').disabled=index===0;
    node('Next').disabled=index===groups.length-1;
    node('Choices').replaceChildren(...group.options.map((option,i)=>{
      const box=document.createElement('fieldset');
      const title=document.createElement('legend');
      title.textContent='材料 '+(i+1);
      const body=document.createElement('p');
      body.textContent=option.body;
      box.append(title,body);
      for(const [grade,caption] of ['0 不相关','1 线索','2 证据'].entries()){
        const label=document.createElement('label');
        const radio=document.createElement('input');
        radio.type='radio';
        radio.name=option.code;
        radio.value=String(grade);
        radio.checked=labels.get(option.code)===grade;
        radio.addEventListener('change',()=>{
          labels.set(option.code,grade);
          dirty=true;
          progress();
          message('');
        });
        label.append(radio,caption);
        box.append(label);
      }
      return box;
    }));
    progress();
    message('');
  }
  async function read(file){
    if(!file||file.size>32*1024*1024)throw Error();
    return JSON.parse(await file.text());
  }

  node('Open').hidden=false;
  node('Open').onclick=()=>{reset();desk.showModal();};
  node('Close').onclick=()=>{if(!dirty||confirm('还有未导出的更改，仍要关闭吗？'))desk.close();};
  desk.oncancel=event=>{if(dirty&&!confirm('还有未导出的更改，仍要关闭吗？'))event.preventDefault();};
  desk.onclose=reset;
  node('File').onchange=async()=>{
    const file=node('File').files[0];
    if(!file)return;
    try{
      const data=await read(file);
      if(!desk.open||node('File').files[0]!==file)return;
      if(!exact(data,'groups|packet')||!opaque(data.packet)||!Array.isArray(data.groups)
        ||!data.groups.length||data.groups.length>5000)throw Error();
      const unique=new Set();
      for(const group of data.groups){
        if(!exact(group,'options|question')||!validText(group.question,4096)||
          !Array.isArray(group.options)||!group.options.length||group.options.length>100)throw Error();
        for(const obj of group.options){
          if(!exact(obj,'body|code')||!opaque(obj.code)||unique.has(obj.code)||!validText(obj.body,32000))throw Error();
          unique.add(obj.code);
        }
      }
      packet=data.packet;
      groups=data.groups;
      codes=unique;
      node('File').disabled=true;
      node('Task').hidden=false;
      draw();
    }catch{
      reset();
      message('仅支持本机生成的盲评包，文件须小于等于 32 MiB。');
    }
  };
  node('Restore').onchange=async()=>{
    const file=node('Restore').files[0];
    if(!file)return;
    try{
      const state=await read(file);
      if(!desk.open||node('Restore').files[0]!==file)return;
      if(!exact(state,'labels|packet|reviewer')||state.packet!==packet||!alias(state.reviewer)
          ||!state.labels||typeof state.labels!=='object'||Array.isArray(state.labels))throw Error();
      const saved=new Map(Object.entries(state.labels));
      for(const [key,value] of saved)if(!codes.has(key)||![0,1,2].includes(value))throw Error();
      if(dirty&&!confirm('用已保存的进度替换当前评分吗？'))return;
      labels=saved;
      dirty=false;
      node('Alias').value=state.reviewer;
      index=Math.max(0,groups.findIndex(g=>g.options.some(o=>!labels.has(o.code))));
      draw();
    }catch{message('进度与当前评审包不匹配。');}
  };
  function download(final){
    const reviewer=node('Alias').value.trim();
    if(!alias(reviewer))return message('代号须以字母或数字开头，仅含英文、数字、点、横线和下划线。');
    if(final&&codes.size!==labels.size)return message('还有材料未评分。');
    const data=JSON.stringify({packet,reviewer,labels:Object.fromEntries(labels)});
    const link=document.createElement('a');
    const url=URL.createObjectURL(new Blob([data],{type:'application/json'}));
    link.href=url;
    link.download=(final?'votes-':'draft-')+packet.slice(0,8)+'.json';
    link.click();
    setTimeout(()=>URL.revokeObjectURL(url),1000);
    dirty=false;
    message('请确认本机已保存文件。');
  }
  node('Draft').onclick=()=>download(false);
  node('Save').onclick=()=>download(true);
  node('Next').onclick=()=>{if(index<groups.length-1){index++;draw();}};
  node('Prev').onclick=()=>{if(index>0){index--;draw();}};
})();
