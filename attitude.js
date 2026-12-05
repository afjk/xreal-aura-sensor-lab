'use strict';

// The device meshes use the same forward/left/up frame as the fusion code.
const AuraModels = (() => {
  const dot = (a,b) => a.reduce((sum,value,i)=>sum+value*b[i],0);
  const cross = (a,b) => [a[1]*b[2]-a[2]*b[1],a[2]*b[0]-a[0]*b[2],a[0]*b[1]-a[1]*b[0]];
  const normalized = v => {const n=Math.hypot(...v)||1;return v.map(x=>x/n);};
  const view = normalized([3.4,-4.8,2.7]);
  const right = normalized(cross([0,0,1],view));
  const up = cross(view,right);
  const identity = [1,0,0,0];
  const mesh = {glasses:[],puck:[]};
  const face = (type, points, fill, edge) => mesh[type].push({points,fill,edge});

  function prism(type, corners, lower, upper, map, paint) {
    const front=corners.map(p=>map(p,upper)), back=corners.map(p=>map(p,lower));
    face(type,back,paint.side);
    for(let i=0;i<front.length;i++){
      const next=(i+1)%front.length;
      face(type,[back[i],back[next],front[next],front[i]],i%2 ? paint.side : paint.accent);
    }
    face(type,front,paint.top,paint.edge);
  }

  function rounded(x,y,w,h,r) {
    return [[x-w+r,y-h],[x+w-r,y-h],[x+w,y-h+r],[x+w,y+h-r],
      [x+w-r,y+h],[x-w+r,y+h],[x-w,y+h-r],[x-w,y-h+r]];
  }

  const frame={side:'#253133',accent:'#415052',top:'#657779',edge:'#8b9c9b'};
  for(const offset of [-.56,.56]){
    const rim=rounded(offset,.015,.49,.35,.145);
    const lens=rounded(offset,.015,.414,.273,.115);
    for(let i=0;i<rim.length;i++){
      const n=(i+1)%rim.length;
      prism('glasses',[rim[i],rim[n],lens[n],lens[i]],.19,.35,([y,z],x)=>[x,y,z],frame);
    }
    face('glasses',lens.map(([y,z])=>[.355,y,z]),'#37686d','#74a4a1');
    face('glasses',[[.36,offset-.32,.17],[.36,offset+.25,.185],[.36,offset+.15,.125],[.36,offset-.37,.105]],'#579298');
    prism('glasses',rounded(-.54,offset*1.8,.78,.071,.045),.15,.25,([x,y],z)=>[x,y,z],frame);
    prism('glasses',rounded(-1.25,offset*1.8,.16,.068,.035),.095,.225,([x,y],z)=>[x,y,z],frame);
  }
  prism('glasses',rounded(0,.19,.133,.051,.027),.175,.347,([y,z],x)=>[x,y,z],frame);
  prism('glasses',rounded(0,.34,.047,.038,.018),.33,.377,([y,z],x)=>[x,y,z],
    {side:'#354444',accent:'#465759',top:'#142021',edge:'#899b98'});

  const shell={side:'#2d383e',accent:'#53646a',top:'#869693',edge:'#a7b7b2'};
  prism('puck',rounded(0,0,1.12,.622,.17),-.125,.108,([x,y],z)=>[x,y,z],shell);
  prism('puck',rounded(.063,0,.78,.487,.145),.107,.125,([x,y],z)=>[x,y,z],
    {side:'#576765',accent:'#5f716e',top:'#697e77',edge:'#a8c2b3'});
  prism('puck',rounded(-.91,0,.153,.20,.065),.107,.141,([x,y],z)=>[x,y,z],
    {side:'#283237',accent:'#39454b',top:'#45565b',edge:'#738983'});
  prism('puck',rounded(.115,.618,.2,.033,.01),-.025,.035,([x,y],z)=>[x,y,z],shell);
  prism('puck',rounded(.72,-.618,.1,.034,.011),-.033,.034,([x,y],z)=>[x,y,z],shell);
  face('puck',[[.91,-.12,.11],[.98,-.05,.11],[.91,.02,.11],[.87,-.05,.11]],'#bbecbe');

  function rotate(q,v) {
    const u=q.slice(1);
    const a=cross(u,v).map(x=>2*x), b=cross(u,a);
    return v.map((x,i)=>x+q[0]*a[i]+b[i]);
  }

  function drawDevice(ctx,type,quaternion,project,depth,offset=[0,0,0],size=1) {
    const projected=mesh[type].map(part=>{
      const points=part.points.map(p=>rotate(quaternion,p).map((value,i)=>offset[i]+value*size));
      return {...part,points,depth:points.reduce((sum,p)=>sum+dot(depth,p),0)/points.length};
    }).sort((a,b)=>a.depth-b.depth);
    for(const part of projected){
      ctx.beginPath();ctx.moveTo(...project(part.points[0]));
      part.points.slice(1).forEach(p=>ctx.lineTo(...project(p)));
      ctx.closePath();ctx.fillStyle=part.fill;ctx.fill();
      if(part.edge){ctx.strokeStyle=part.edge;ctx.lineWidth=.55;ctx.stroke();}
    }
  }

  function draw(canvas,type,q,active,labelPlane=true) {
    const width=canvas.clientWidth,height=canvas.clientHeight;
    if(!width||!height)return;
    const density=Math.min(devicePixelRatio||1,2);
    if(canvas.width!==Math.round(density*width)||canvas.height!==Math.round(density*height)){
      canvas.width=Math.round(density*width);canvas.height=Math.round(density*height);
    }
    const ctx=canvas.getContext('2d');
    ctx.setTransform(density,0,0,density,0,0);
    ctx.clearRect(0,0,width,height);
    const pixels=Math.min(width/3.48,height/2.7);
    const origin=[width*.5,height*.51];
    const project=p=>[origin[0]+dot(right,p)*pixels,origin[1]-dot(up,p)*pixels];
    function line(a,b,stroke,weight=1) {
      const p=project(a),r=project(b);
      ctx.beginPath();ctx.moveTo(...p);ctx.lineTo(...r);ctx.strokeStyle=stroke;ctx.lineWidth=weight;ctx.stroke();
    }
    for(let i=-3;i<=3;i++){
      const j=i*.43;
      line([j,-1.29,-.78],[j,1.29,-.78],i===0?'#526257':'#2c3a32');
      line([-1.29,j,-.78],[1.29,j,-.78],i===0?'#526257':'#2c3a32');
    }
    ctx.globalAlpha=active?1:.5;
    drawDevice(ctx,type,q,project,view);
    ctx.globalAlpha=1;
    if(active){
      const front=rotate(q,[1.3,0,.04]), tip=rotate(q,[1.66,0,.04]);
      line(front,tip,'#b9efbc',2);
      line(tip,rotate(q,[1.53,.095,.04]),'#b9efbc',2);
      line(tip,rotate(q,[1.53,-.095,.04]),'#b9efbc',2);
    }
    if(labelPlane){
      ctx.fillStyle='#94a69a';ctx.font='11px system-ui';
      ctx.fillText('水平面',10,height-11);
    }
  }

  function drawPose(canvas,type,pose) {
    const active=Boolean(pose?.quaternion&&pose.age_s<2.5);
    draw(canvas,type,active?pose.quaternion:identity,active,false);
  }

  function viewModel(canvas,type) {
    let q=identity, target=identity, active=false, job=0;
    function tick() {
      const sign=dot(q,target)<0?-1:1;
      q=normalized(q.map((x,i)=>x*.69+target[i]*sign*.31));
      draw(canvas,type,q,active);
      job=requestAnimationFrame(tick);
    }
    return {
      set(pose) {
        active=Boolean(pose?.quaternion&&pose.age_s<2.5);
        if(active)target=pose.quaternion;
      },
      begin() { if(!job) job=requestAnimationFrame(tick); },
      end() { if(job)cancelAnimationFrame(job);job=0; }
    };
  }
  function drawSpatial(canvas,trace,pose,azimuth) {
    const width=canvas.clientWidth,height=canvas.clientHeight;
    if(!width||!height)return;
    const density=Math.min(devicePixelRatio||1,2);
    if(canvas.width!==Math.round(density*width)||canvas.height!==Math.round(density*height)){
      canvas.width=Math.round(density*width);canvas.height=Math.round(density*height);
    }
    const ctx=canvas.getContext('2d');
    ctx.setTransform(density,0,0,density,0,0);ctx.clearRect(0,0,width,height);
    const angle=azimuth*Math.PI/180;
    const camera=normalized([Math.cos(angle),Math.sin(angle),.67]);
    const horizontal=normalized(cross([0,0,1],camera));
    const vertical=cross(camera,horizontal);
    const nwu=([x,y,z])=>[-z,-x,y];
    const points=trace.map(point=>point&&nwu(point));
    const extent=Math.max(.5,...points.flatMap(p=>p?p.map(Math.abs):[]));
    const step=.125*2**Math.ceil(Math.log2(extent/.5));
    const edge=4*step, pixels=Math.min(width,height)*.29/edge;
    const project=p=>[width*.5+dot(horizontal,p)*pixels,height*.53-dot(vertical,p)*pixels];
    function line(a,b,color,weight=1) {
      ctx.beginPath();ctx.moveTo(...project(a));ctx.lineTo(...project(b));
      ctx.strokeStyle=color;ctx.lineWidth=weight;ctx.stroke();
    }
    for(let i=-4;i<=4;i++){
      const j=i*step, color=i===0?'#56685b':'#2b3b31';
      line([j,-edge,0],[j,edge,0],color);
      line([-edge,j,0],[edge,j,0],color);
    }
    ctx.font='12px system-ui';
    ctx.fillStyle='#a9b8ad';
    ctx.fillText('1マス '+Number(step.toPrecision(3))+' m',12,height-14);
    for(const [axis,p,color] of [['X',[0,-edge,0],'#ed9d98'],['Y',[0,0,edge],'#a0e6b3'],['Z',[-edge,0,0],'#acc5fa']]){
      line([0,0,0],p,color,1.5);
      const [x,y]=project(p);ctx.fillStyle=color;ctx.fillText('+'+axis,x+5,y-4);
    }
    for(let i=1;i<points.length;i++){
      if(points[i-1]&&points[i])line(points[i-1],points[i],'#8ee0c6',2);
    }
    if(pose){
      const [x,y,z,w]=pose.rotation;
      const q=normalized([w,-z,-x,y]);
      const position=nwu(pose.position), size=Math.min(.12,edge*.21);
      const [gx,gy]=position;
      line([gx,gy,0],position,'#819289');
      drawDevice(ctx,'glasses',q,project,camera,position,size);
      const forward=point=>rotate(q,point).map((value,i)=>position[i]+value*size);
      const tip=forward([1.85,0,0]);
      line(forward([.35,0,0]),tip,'#e8cc91',2);
      line(tip,forward([1.53,.13,0]),'#e8cc91',2);
      line(tip,forward([1.53,-.13,0]),'#e8cc91',2);
    }
  }

  return {viewModel,drawPose,drawSpatial};
})();

const AuraHands = (() => {
  const radius = Math.PI / 180;
  const chains = ['THUMB','INDEX','MIDDLE','RING','LITTLE'].map(finger => [
    'WRIST', finger+'_METACARPAL', finger+'_PROXIMAL',
    ...(finger==='THUMB' ? [] : [finger+'_INTERMEDIATE']), finger+'_DISTAL', finger+'_TIP'
  ]);
  const links = chains.flatMap(chain=>chain.slice(1).map((point,i)=>[chain[i],point]));
  links.push(['WRIST','PALM'],['THUMB_METACARPAL','PALM'],['INDEX_METACARPAL','MIDDLE_METACARPAL'],
    ['MIDDLE_METACARPAL','RING_METACARPAL'],['RING_METACARPAL','LITTLE_METACARPAL']);
  const palette={left:'#8ad8c1',right:'#f0c483'};

  function draw(canvas, hands, azimuth, head, compact=false) {
    const w=canvas.clientWidth,h=canvas.clientHeight;
    if(!w||!h)return;
    const d=Math.min(devicePixelRatio||1,2);
    if(canvas.width!==Math.round(w*d)||canvas.height!==Math.round(h*d)){
      canvas.width=Math.round(w*d);canvas.height=Math.round(h*d);
    }
    const ctx=canvas.getContext('2d');ctx.setTransform(d,0,0,d,0,0);ctx.clearRect(0,0,w,h);
    const heading=azimuth*radius, tilt=-15*radius, cos=Math.cos(heading),sin=Math.sin(heading);
    const headPosition=head?.position;
    const headRotation=head?.rotation;
    const cross=(a,b)=>[a[1]*b[2]-a[2]*b[1],a[2]*b[0]-a[0]*b[2],a[0]*b[1]-a[1]*b[0]];
    function local(position) {
      if(!headPosition||!headRotation)return position;
      const vector=position.map((value,i)=>value-headPosition[i]);
      const axis=headRotation.slice(0,3).map(value=>-value);
      const t=cross(axis,vector).map(value=>2*value);
      const u=cross(axis,t);
      return vector.map((value,i)=>value+headRotation[3]*t[i]+u[i]);
    }
    const rotate=position=>{
      const [x,y,z]=local(position);
      const side=x*cos-z*sin, depth=x*sin+z*cos;
      return [side,y*Math.cos(tilt)-depth*Math.sin(tilt),y*Math.sin(tilt)+depth*Math.cos(tilt)];
    };
    ctx.font='12px system-ui';ctx.fillStyle='#a9b8ad';
    const panels=Object.entries(hands).map(([name,hand])=>({name, points:Object.fromEntries(
      Object.entries(hand?.joints||{}).filter(([,joint])=>joint.position?.length===3&&joint.position.every(Number.isFinite))
        .map(([joint,value])=>[joint,rotate(value.position)]))}));
    const points=panels.flatMap(panel=>Object.values(panel.points));
    if(!points.length){
      if(!compact){ctx.textAlign='center';ctx.fillText('手をグラスの前に向けると関節が表示されます',w/2,h/2);}
      return;
    }
    const bounds=[0,1].map(axis=>[Math.min(...points.map(p=>p[axis])),Math.max(...points.map(p=>p[axis]))]);
    const [mx,my]=bounds.map(([min,max])=>(min+max)/2);
    const scale=Math.min((w-(compact?30:85))/Math.max(.28,bounds[0][1]-bounds[0][0]),
      (h-(compact?24:70))/Math.max(.28,bounds[1][1]-bounds[1][0]));
    const project=p=>[w*.5+(p[0]-mx)*scale,h*.5-(p[1]-my)*scale];
    const primitives=[];
    for(const {name,points} of panels){
      for(const [a,b] of links){
        if(points[a]&&points[b]) primitives.push({a:points[a],b:points[b],color:palette[name],z:(points[a][2]+points[b][2])/2});
      }
      for(const [joint,p] of Object.entries(points))primitives.push({a:p,color:palette[name],z:p[2],size:joint.endsWith('_TIP')?5:joint==='PALM'?6:3.5});
    }
    primitives.sort((a,b)=>a.z-b.z);
    for(const primitive of primitives){
      const p=project(primitive.a);ctx.beginPath();ctx.strokeStyle=primitive.color;ctx.fillStyle=primitive.color;
      if(primitive.b){ctx.moveTo(...p);ctx.lineTo(...project(primitive.b));ctx.lineWidth=2;ctx.stroke();}
      else{ctx.arc(...p,primitive.size,0,2*Math.PI);ctx.fill();}
    }
    ctx.textAlign='left';
    for(const {name,points} of panels) if(points.WRIST){
      const [x,y]=project(points.WRIST);ctx.fillStyle=palette[name];ctx.fillText(name==='left'?'左':'右',x+8,y+13);
    }
  }
  return {draw};
})();
