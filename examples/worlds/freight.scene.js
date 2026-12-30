// The model computes both peaks on the same day. The scene only draws the public view.
export default function freight(world) {
  const page = document.createElement('main');
  document.body.append(page);
  page.innerHTML = `
    <style>
      body { background:#102330; color:#f3f8fc; font:15px/1.5 system-ui; margin:0 }
      main { max-width:42rem; margin:auto; padding:1rem }
      small { color:#9ec5d7 } h1 { margin:.25em 0; font-size:1.45em }
      #controls { display:flex; flex-wrap:wrap; gap:1rem }
      select,input { display:block; padding:.4rem; font:inherit; border-radius:.4rem }
      #chart { margin:1.2rem 0 } .track { position:relative; background:#28404f; margin-bottom:.6rem }
      .track i { display:block; height:1rem; background:#60d3c3 }
      .track b { position:absolute; top:-.18rem; height:1.36rem; border-left:2px solid #ffd078 }
      #decision { color:#ffd078 }
    </style>
    <small>Vancouver · synthetic warehouse day</small>
    <h1>Will all the pallets fit?</h1>
    <div id="controls"><label>Inbound truck<select id="arrival" disabled>
      <option value="before">Before dispatch</option><option value="after">After dispatch</option>
      <option value="sample">Sample from model</option>
    </select></label><label>Pallet positions<input type="number" id="capacity" disabled></label></div>
    <div id="chart"></div><strong id="decision"></strong>
    <p>Six pallets arrive and six leave. The daily estimate checks only opening and closing.
    The event estimate also checks the intermediate load. Gold marks capacity.</p>
    <small id="sampling"></small>`;
  const el = id => page.querySelector('#' + id);
  el('arrival').onchange = e => world.send({type:'arrival', value:e.target.value});
  el('capacity').onchange = e => {
    if (e.target.checkValidity() && e.target.value !== '')
      world.send({type:'capacity', value:e.target.valueAsNumber});
  };
  let previous;
  world.onFrame(({state:s, live, interface:description}) => {
    if (!s?.positions) return;
    const capacity = description?.inputs?.find(field => field.id === 'capacity');
    const key = JSON.stringify([live, capacity, s]);
    if (key === previous) return;
    previous = key;
    el('arrival').disabled = live === false;
    el('capacity').disabled = live === false || !capacity;
    if (capacity) {
      el('capacity').min = capacity.min;
      el('capacity').max = capacity.max;
    }
    el('arrival').value = s.arrival;
    el('capacity').value = s.capacity;
    const names = ['Opening', s.early ? 'After receiving' : 'After dispatch', 'Closing'];
    const scale = 98 / Math.max(16, s.capacity);
    el('chart').innerHTML = s.positions.map((p,i) =>
      `<div>${names[i]} · ${p} pallets</div><div class="track"><i style="width:${p*scale}%"></i><b style="left:${s.capacity*scale}%"></b></div>`).join('');
    el('decision').textContent = 'Daily estimate · ' + (s.metrics.daily ? 'overflow' : 'fits') +
      '   /   Event estimate · ' + (s.metrics.extra ? s.metrics.extra + ' extra positions needed' : 'fits');
    el('sampling').textContent = 'Each seed draws one day. Chance of receiving first under this assumption is ' +
      (100 * s.probability).toFixed(1) + '%.';
  });
}
