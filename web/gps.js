// The sky dome uses a unit sphere in the Puck's local east/north/up frame.
function createSatelliteDome(canvas, reset, satelliteName) {
  const radians = Math.PI / 180;
  const initialYaw = -24, initialTilt = 24;
  let yaw = initialYaw, tilt = initialTilt, drag = null, satellites = [];

  function draw() {
    const {ctx, width, height} = previewContext(canvas);
    if (!width || !height) return;
    const sinYaw = Math.sin(yaw * radians), cosYaw = Math.cos(yaw * radians);
    const sinTilt = Math.sin(tilt * radians), cosTilt = Math.cos(tilt * radians);
    const radius = Math.min((width - 70) / 2, (height - 62) / (1 + sinTilt));
    if (radius <= 0) return;
    const cx = width / 2, cy = (height + radius * (1 - sinTilt)) / 2;

    function project(azimuth, elevation) {
      const az = azimuth * radians, el = elevation * radians;
      const east = Math.sin(az) * Math.cos(el), north = Math.cos(az) * Math.cos(el);
      const up = Math.sin(el), away = east * sinYaw + north * cosYaw;
      return {x: cx + radius * (east * cosYaw - north * sinYaw),
              y: cy - radius * (up * cosTilt + away * sinTilt),
              depth: up * sinTilt - away * cosTilt};
    }
    function curve(points, color) {
      ctx.beginPath();
      points.forEach(({x,y}, i) => i ? ctx.lineTo(x,y) : ctx.moveTo(x,y));
      ctx.strokeStyle = color;
      ctx.stroke();
    }
    ctx.lineWidth = 1;
    ctx.fillStyle = '#1f312e';
    ctx.beginPath();
    ctx.ellipse(cx, cy, radius, radius * sinTilt, 0, 0, 2*Math.PI);
    ctx.fill();
    for (const elevation of [0,30,60]) {
      const ring = [];
      for (let az=0; az<=360; az+=4) ring.push(project(az,elevation));
      curve(ring, elevation ? '#364e48' : '#668579');
    }
    for (let az=0; az<360; az+=30) {
      const arc = [];
      for (let el=0; el<=90; el+=3) arc.push(project(az,el));
      curve(arc, az % 90 ? '#30463e' : '#526d60');
      if (az % 90 === 0) curve([{x:cx,y:cy}, arc[0]], '#41594f');
    }
    ctx.font = 'bold 12px system-ui';
    ctx.textBaseline = 'middle';
    ctx.textAlign = 'center';
    ['北','東','南','西'].forEach((name,i) => {
      const p = project(90*i,0);
      ctx.fillStyle = i ? '#b8c9bf' : '#f3ca82';
      ctx.fillText(name, cx + (p.x-cx)*(1+15/radius), cy + (p.y-cy)*(1+15/(radius*sinTilt)));
    });
    ctx.beginPath();
    ctx.arc(cx,cy,3,0,2*Math.PI);
    ctx.fillStyle = '#e0eae4';
    ctx.fill();

    const points = satellites.filter(s => Number.isFinite(s.azimuth_deg) &&
      Number.isFinite(s.elevation_deg) && s.elevation_deg >= 0 && s.elevation_deg <= 90)
      .map(s => ({...project(s.azimuth_deg, s.elevation_deg), s})).sort((a,b) => a.depth-b.depth);
    for (const {x,y,s} of points) {
      ctx.strokeStyle = s.used_in_fix ? '#183d33' : '#a6c9ff';
      ctx.fillStyle = s.used_in_fix ? '#9becbf' : '#182724';
      ctx.lineWidth = 2;
      ctx.beginPath();
      ctx.arc(x,y,s.used_in_fix ? 5 : 4,0,2*Math.PI);
      ctx.fill();
      ctx.stroke();
    }
    // Keep labels readable in dense clusters. The table contains every signal.
    const labels = [];
    ctx.textAlign = 'left';
    ctx.font = '11px system-ui';
    for (const {x,y,s} of points.sort((a,b) => Number(b.s.used_in_fix)-Number(a.s.used_in_fix))) {
      const name = satelliteName(s);
      const left = x+8, right = left+ctx.measureText(name).width;
      if (right > width-4 || labels.some(l => Math.abs(y-l.y)<13 && left<l.right+3 && l.left<right+3)) continue;
      labels.push({left,right,y});
      ctx.strokeStyle = '#141e1b';
      ctx.lineWidth = 3;
      ctx.strokeText(name,left,y);
      ctx.fillStyle = s.used_in_fix ? '#d5f6e1' : '#b0c6d8';
      ctx.fillText(name,left,y);
    }
  }
  function rotate(dx,dy) {
    yaw = (yaw + dx) % 360;
    tilt = Math.max(8,Math.min(80,tilt + dy));
    draw();
  }
  canvas.onpointerdown = e => {
    if (!e.isPrimary || e.button !== 0) return;
    canvas.setPointerCapture(e.pointerId);
    drag = {x:e.clientX, y:e.clientY};
  };
  canvas.onpointermove = e => {
    if (!drag || !canvas.hasPointerCapture(e.pointerId)) return;
    rotate((drag.x-e.clientX)*0.5,(e.clientY-drag.y)*0.4);
    drag = {x:e.clientX, y:e.clientY};
  };
  canvas.onlostpointercapture = () => { drag = null; };
  canvas.onkeydown = e => {
    const delta = {ArrowLeft:[-10,0],ArrowRight:[10,0],ArrowUp:[0,5],ArrowDown:[0,-5]}[e.key];
    if (delta) { e.preventDefault(); rotate(...delta); }
  };
  reset.onclick = () => { yaw=initialYaw; tilt=initialTilt; draw(); };
  return rows => { satellites=rows; draw(); };
}

function createPositionMap() {
  const element = $('gps-map'), prompt = $('gps-map-prompt'), note = $('gps-map-note');
  const center = $('gps-map-center'), retry = $('gps-map-retry');
  const failedTiles = new Set();
  let enabled = false, map, tiles, marker, accuracyRing, position, accuracy, live, following = true;

  function showTileErrors() {
    retry.hidden = !failedTiles.size;
    $('gps-map-error').hidden = retry.hidden;
  }
  function init() {
    element.hidden = false;
    map = L.map(element,{attributionControl:false, preferCanvas:true, minZoom:2, maxZoom:19});
    L.control.attribution({prefix:false}).addTo(map);
    L.control.scale({imperial:false}).addTo(map);
    tiles = L.tileLayer('https://tile.openstreetmap.org/{z}/{x}/{y}.png',{
      maxZoom:19, referrerPolicy:'origin', updateWhenIdle:true,
      attribution:'&copy; <a href="https://www.openstreetmap.org/copyright">OpenStreetMap contributors</a>'
    });
    tiles.on('tileerror', e => { failedTiles.add(e.tile); showTileErrors(); });
    tiles.on('tileunload', e => { if (failedTiles.delete(e.tile)) showTileErrors(); });
    tiles.addTo(map);
    map.on('dragstart', () => { following=false; center.disabled=false; });
    new ResizeObserver(() => { if (element.clientWidth) map.invalidateSize({pan:false}); }).observe(element);
  }
  function render() {
    if (!enabled) return;
    if (!position || Math.abs(position[0]) > 85.05112878) {
      element.hidden = true;
      prompt.hidden = false;
      $('gps-map-open').hidden = true;
      center.hidden = true;
      $('gps-map-message').textContent = position ? 'この緯度は道路地図の表示範囲外です。' : 'Puckの最初の測位を待っています。';
      note.textContent = '';
      $('gps-map-error').hidden = true;
      if (marker) { marker.remove(); marker=null; }
      if (accuracyRing) { accuracyRing.remove(); accuracyRing=null; }
      following = true;
      return;
    }
    prompt.hidden = true;
    showTileErrors();
    element.hidden = false;
    center.hidden = false;
    center.disabled = following;
    if (!map) init();
    const point = L.latLng(position);
    if (!marker || (following && !marker.getLatLng().equals(point,0))) {
      map.setView(point,marker ? map.getZoom() : 16,{animate:false});
    }
    const color = live ? '#1477b7' : '#58646d';
    if (Number.isFinite(accuracy) && accuracy>=0) {
      if (!accuracyRing) accuracyRing = L.circle(point,{interactive:false,weight:1,fillOpacity:0.15}).addTo(map);
      accuracyRing.setLatLng(point).setRadius(accuracy).setStyle({color});
    } else if (accuracyRing) { accuracyRing.remove(); accuracyRing=null; }
    if (!marker) marker = L.circleMarker(point,{radius:7,stroke:true,color:'#fff',weight:2,fillOpacity:1,interactive:false}).addTo(map);
    marker.setLatLng(point).setStyle({fillColor:color}).bringToFront();
    note.textContent = (live ? '● 現在地' : '● 最終測位位置') +
      (Number.isFinite(accuracy) && accuracy>=0 ? '　円は水平精度 '+accuracy.toFixed(1)+' m' : '');
  }
  $('gps-map-open').onclick = () => { enabled=true; render(); };
  center.onclick = () => { following=true; center.disabled=true; map.setView(position,map.getZoom(),{animate:false}); };
  retry.onclick = () => { failedTiles.clear(); showTileErrors(); tiles.redraw(); };
  return (fix,isLive) => {
    const lat = fix?.latitude_deg, lon = fix?.longitude_deg;
    position = Number.isFinite(lat) && Math.abs(lat)<=90 && Number.isFinite(lon) && Math.abs(lon)<=180 ? [lat,lon] : null;
    accuracy = fix?.horizontal_accuracy_m;
    live = isLive;
    render();
  };
}
