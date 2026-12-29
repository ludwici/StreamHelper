const invoke = window.__TAURI__.core.invoke
const el = id => document.getElementById(id)
const canvas = document.querySelector('canvas')
let mode = null
let revision = 0
let epoch = 0
function hide() {
  epoch++
  canvas.hidden = true
  canvas.width = 320
  el('placeholder').hidden = false
  el('show').checked = false
  invoke('preview', {enabled:false})
}
async function preview(id) {
  if (epoch !== id) return
  const pixels = await invoke('preview', {enabled:true})
  if (epoch !== id) return
  if (pixels.byteLength) {
    canvas.height = pixels.byteLength / 1280
    canvas.getContext('2d').putImageData(new ImageData(new Uint8ClampedArray(pixels),320),0,0)
    el('placeholder').hidden = true
    canvas.hidden = false
  }
  setTimeout(() => preview(id),100)
}
el('show').onchange = e => e.target.checked ? preview(++epoch) : hide()
el('apply').onclick = () => invoke('apply',{mode:6*el('size').selectedIndex+2*el('rate').selectedIndex+el('lens').selectedIndex})
el('stop').onclick = () => { hide(); invoke('disconnect') }
async function poll() {
  const s = await invoke('status')
  el('state').textContent = s.message
  el('ip').textContent = s.ips.join('  /  ') || 'Проверь сеть и перезапусти приложение'
  el('code').textContent = s.code
  el('pair').hidden = s.mode !== null
  el('live').hidden = document.querySelector('fieldset').disabled = s.mode === null
  if (s.mode !== mode || revision !== s.revision) {
    revision = s.revision
    mode = s.mode
    if (mode === null) hide()
    else {
      el('lens').selectedIndex = mode % 2
      el('rate').selectedIndex = Math.floor(mode/2) % 3
      el('size').selectedIndex = Math.floor(mode/6)
    }
  }
  if (mode !== null) el('stats').textContent = el('size').options[Math.floor(mode/6)].text + '    ·    ' + s.fps + ' FPS'
  setTimeout(poll,400)
}
poll()
