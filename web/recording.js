let datasetOptions, datasetTimer, datasetBusy=false, datasetQuiet=false, datasetActive=false, datasetSession=null;
const datasetEl=name=>document.getElementById('dataset-'+name);
const datasetPreviewUrls={};

async function datasetRequest(action,settings){
  const query=settings?'?settings='+encodeURIComponent(JSON.stringify(settings)):action==='stop'&&datasetSession?'?id='+encodeURIComponent(datasetSession):'';
  const r=await endpoint('/api/dataset/'+action+query,{method:['start','stop'].includes(action)?'POST':'GET'});
  const result=await r.json();
  if(!r.ok)throw Error(result.error||'収録サービスに接続できません');
  return result;
}
function datasetChoices(element,items,label){
  element.replaceChildren(...items.map(item=>new Option(label(item),item)));
}
function datasetRates(){
  for(const stream of ['rgb','depth']){
    const select=datasetEl(stream+'-fps');
    const values=datasetOptions.modes[stream][stream==='rgb'?datasetEl('size').value:'160x160']||[];
    datasetChoices(select,values,x=>x?x+' fps':'ネイティブ頻度');
    if(values.includes(10))select.value='10';
  }
}
async function datasetPreview(state){
  const box=datasetEl('preview-box');
  box.hidden=!state.active||!datasetEl('preview').checked||datasetEl('light').checked||view!=='recording';
  for(const kind of ['rgb','depth']){
    const image=datasetEl('preview-'+kind);
    image.hidden=box.hidden||!datasetEl(kind).checked;
    if(image.hidden)continue;
    const r=await endpoint('/api/camera/'+kind);
    if(r.status!==200)continue;
    const url=URL.createObjectURL(await r.blob());
    image.src=url;
    if(datasetPreviewUrls[kind])URL.revokeObjectURL(datasetPreviewUrls[kind]);
    datasetPreviewUrls[kind]=url;
  }
}
async function datasetPoll(){
  clearTimeout(datasetTimer);
  if(view!=='recording'&&!datasetActive)return;
  try{
    const s=await datasetRequest('status');
    datasetActive=!!s.active;
    datasetSession=s.session_id;
    const badge=datasetEl('badge');badge.hidden=!datasetActive;
    if(datasetActive)badge.textContent='● データセット収録中　'+Math.floor(s.duration_s||0)+' 秒';
    datasetQuiet=!!s.active && s.preview===false;
    datasetEl('settings').disabled=!!s.active;
    datasetEl('start').disabled=!!s.active||!datasetOptions||datasetBusy;
    datasetEl('stop').disabled=!s.active||datasetBusy;
    datasetEl('state').textContent=s.active?'● 収録中':s.error?'中断':s.session_id?'収録終了':'待機中';
    if(s.error || s.warnings?.length)datasetEl('error').textContent=[s.error,...(s.warnings||[])].filter(Boolean).join(' · ');
    datasetEl('path').textContent=s.path||'';
    const unit=(n,scale,suffix)=>Number.isFinite(n)?(n/scale).toFixed(1)+suffix:'—';
    const streams=s.streams||{};
    cells(datasetEl('metrics'),[['経過',unit(s.duration_s,1,' 秒')],['書き込み量',unit(s.payload_bytes_written,1048576,' MiB')],
      ['空き容量',unit(s.free_bytes,1073741824,' GiB')],['RGB',unit(streams.rgb?.fps,1,' fps')],['Depth',unit(streams.depth?.fps,1,' fps')],
      ['フレーム欠落',Object.values(streams).reduce((n,v)=>n+(v.selected_not_saved??v.queue_dropped??0)+(v.capture_failures||0)+(v.unmatched_capture_results_between_images||0),0)],
      ['センサー欠落',s.sensor_drops??'—'],['センサーチャンネル',Object.keys(s.counts||{}).filter(k=>k.includes('/')).length],
      ['6DoF',s.tracking||'—']]);
    if(view==='recording')await datasetPreview(s);
  }catch(e){datasetEl('error').textContent=e.message;}
  finally{if(view==='recording'||datasetActive)datasetTimer=setTimeout(datasetPoll,1000);}
}
async function openDatasetPage(){
  datasetEl('title').textContent=standalone?'Puckにデータセットを収録':'PCにデータセットを収録';
  try{
    if(!datasetOptions){
      datasetOptions=await datasetRequest('options');
      datasetEl('destination').placeholder=standalone?'datasets 内のフォルダ名':datasetOptions.root;
      const sizes=Object.keys(datasetOptions.modes.rgb);
      datasetChoices(datasetEl('size'),sizes,x=>x);
      if(sizes.includes('1920x1080'))datasetEl('size').value='1920x1080';
      for(const k of ['rgb','depth'])if(!Object.keys(datasetOptions.modes[k]).length||datasetOptions.cameras_enabled===false){
        datasetEl(k).checked=false;datasetEl(k).disabled=true;
      }
      datasetRates();datasetEl('size').onchange=datasetRates;
      datasetEl('light').onchange=()=>{datasetEl('preview').disabled=datasetEl('light').checked;};
      const inventory=channels.length?channels:(await (await endpoint('/api/status')).json()).sensors;
      datasetEl('channels').replaceChildren(...inventory.map(c=>{
        const label=document.createElement('label'),b=document.createElement('input');
        b.type='checkbox';b.checked=true;b.value=c.sensor;
        label.append(b,document.createTextNode(c.label||c.name||c.sensor));return label;
      }));
    }
    for(const [button,action] of [['start','start'],['stop','stop']]) datasetEl(button).onclick=async()=>{
      if(datasetBusy)return;
      datasetBusy=true;datasetEl(button).disabled=true;datasetEl('error').textContent='';
      try{
        const cfg={};
        for(const k of ['rgb','depth','imu','head','gps','preview'])cfg[k]=datasetEl(k).checked;
        Object.assign(cfg,{lightweight:datasetEl('light').checked,rgb_size:datasetEl('size').value,
          jpeg_quality:Number(datasetEl('quality').value),rgb_fps:Number(datasetEl('rgb-fps').value),
          depth_fps:Number(datasetEl('depth-fps').value),destination:datasetEl('destination').value,conditions:datasetEl('conditions').value,
          excluded_sensors:[...datasetEl('channels').querySelectorAll('input:not(:checked)')].map(b=>b.value)});
        await datasetRequest(action,action==='start'?cfg:null);
      }catch(e){datasetEl('error').textContent=e.message;}
      finally{datasetBusy=false;await datasetPoll();}
    };
    await datasetPoll();
  }catch(e){datasetEl('error').textContent=e.message;datasetOptions=null;}
}
