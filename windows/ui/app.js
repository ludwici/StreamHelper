const invoke = window.__TAURI__.core.invoke
const el = id => document.getElementById(id)
const canvas = document.querySelector('#screen canvas')
const side = document.querySelector('aside')
const fieldset = document.querySelector('fieldset')
let mode = null
let revision = 0
let epoch = 0
let available = 0
let pending = false
const controls = ['lens','size','rate','orientation'].map(el)
function hide() {
  epoch++
  canvas.hidden = true
  canvas.width = 0
  el('screen').classList.remove('showing')
  el('placeholder').hidden = false
  el('placeholder').textContent = 'Предпросмотр скрыт'
  el('show').checked = false
  invoke('preview', {enabled:false})
}
async function preview(id) {
  if (epoch !== id) return
  const pixels = await invoke('preview', {enabled:true})
  if (epoch !== id) return
  if (pixels.byteLength > 0) {
    try {
      const image = await createImageBitmap(new Blob([pixels], {type:'image/jpeg'}))
      if (epoch === id) {
        if (canvas.width !== image.width || canvas.height !== image.height) {
          canvas.width = image.width
          canvas.height = image.height
        }
        canvas.getContext('2d').drawImage(image,0,0)
        el('placeholder').hidden = true
        canvas.hidden = false
      }
      image.close()
    } catch (_) {
      // A malformed preview must not interrupt the video device or future polling.
    }
  }
  setTimeout(() => preview(id),100)
}
el('show').onchange = e => {
  if (e.target.checked) {
    el('screen').classList.add('showing')
    el('placeholder').textContent = 'Ожидаю кадр'
    preview(++epoch)
  } else hide()
}
function updateScale() {
  const value = el('scale').value
  el('screen').style.setProperty('--scale',value/100)
  el('scale-value').textContent = value + '%'
  try { localStorage.setItem('streamhelper.previewScale',value) } catch (_) {}
}
try {
  const saved = localStorage.getItem('streamhelper.previewScale')
  if (saved !== null && Number.isFinite(Number(saved))) el('scale').value = saved
} catch (_) {}
el('scale').oninput = updateScale
updateScale()
const valid = (mask, value) => (mask & (1 << (value % 18))) !== 0
function nearest(mask,target) {
  let best = -1, score = Infinity
  for (let i=0;i<18;i++) {
    if (!valid(mask,i)) continue
    const d = (i%2 !== target%2 ? 100 : 0) + Math.abs(Math.floor(i/6)-Math.floor(target%18/6))*10
        + Math.abs(Math.floor(i/2)%3-Math.floor(target/2)%3)*2 + (Math.floor(i/2)%3 > Math.floor(target/2)%3 ? 1 : 0)
    if (d<score) { best=i; score=d }
  }
  return best<0 ? -1 : best + (target>=18?18:0)
}
function readMode() {
  return el('lens').selectedIndex+6*el('size').selectedIndex+2*el('rate').selectedIndex+18*el('orientation').selectedIndex
}
function options() {
  for (let i=0;i<3;i++) {
    el('rate').options[i].disabled = !valid(available,6*el('size').selectedIndex+2*i+el('lens').selectedIndex)
    el('size').options[i].disabled = ![0,1,2].some(r => valid(available,6*i+2*r+el('lens').selectedIndex))
  }
  for (let i=0;i<2;i++) el('lens').options[i].disabled = !Array.from({length:9},(_,n)=>n*2+i).some(m=>valid(available,m))
  el('mode-hint').textContent = el('rate').options[2].disabled
    ? '60 FPS недоступны для этой камеры и разрешения.'
    : 'При слабом освещении фактический FPS может снижаться.'
}
function select(value) {
  el('lens').selectedIndex = value % 2
  el('rate').selectedIndex = Math.floor(value/2)%3
  el('size').selectedIndex = Math.floor(value%18/6)
  el('orientation').selectedIndex = Math.floor(value/18)
  options()
}
for (const control of controls) control.onchange = async () => {
  if (mode === null || pending) return
  const desired = nearest(available,readMode())
  if (desired < 0) return
  select(desired)
  if (desired === mode) return
  pending=true
  fieldset.disabled=true
  await invoke('apply',{mode:desired})
}
el('stop').onclick = () => { hide(); invoke('disconnect') }
let previousQR
function pairing(bits, present) {
  if (bits === previousQR) return
  previousQR = bits
  const qr = el('qr')
  qr.hidden = !bits
  qr.width = qr.height = 0
  if (!bits) {
    el('hint').textContent = present ? 'Подключение…' : 'Проверь подключение к домашней сети'
    return
  }
  const n = Math.sqrt(bits.length)
  qr.width = qr.height = (n + 8) * 6
  const ctx = qr.getContext('2d')
  ctx.fillStyle = 'white'
  ctx.fillRect(0, 0, qr.width, qr.height)
  ctx.fillStyle = 'black'
  for (let i=0;i<bits.length;i++) {
    if (bits[i] === '1') ctx.fillRect((4+i%n)*6,(4+Math.floor(i/n))*6,6,6)
  }
  el('hint').textContent = 'Отсканируй QR-код в приложении StreamHelper на телефоне.'
}
async function poll() {
  const s = await invoke('status')
  el('state').textContent = s.applying || pending ? 'Изменение параметров…' : s.message
  pairing(s.qr,s.ips.length>0)
  el('pair').hidden = s.mode !== null
  el('live').hidden = side.hidden = s.mode === null
  available = s.available
  if (s.mode !== mode || revision !== s.revision) {
    revision=s.revision
    mode=s.mode
    pending=false
    if (mode===null) hide()
    else select(mode)
  }
  fieldset.disabled = mode===null || s.applying || pending
  el('notice').textContent = s.notice
  el('forget-phone').hidden = !s.remembered || s.mode !== null
  if (mode!==null) {
    const [w,h]=[[640,480],[1280,720],[1920,1080]][Math.floor(mode%18/6)]
    el('stats').textContent = (mode>=18?h+' × '+w:w+' × '+h)+' · '+s.fps+' FPS'
  }
  setTimeout(poll,300)
}
el('forget-phone').onclick = async () => {
  if (confirm('Удалить доверенное подключение? При следующем подключении потребуется QR-код.')) {
    try { await invoke('forget_phone') } catch (e) { alert(String(e)) }
  }
}
poll()
const imageFields = ['brightness','contrast','saturation','gamma','temperature','tint']
let imagePending = false
let imageSending = false
let savedImage = {}
try { savedImage = JSON.parse(localStorage.getItem('streamhelper.image') || '{}') || {} } catch (_) {}
for (const name of imageFields) {
  const input = el(name)
  if (Number.isFinite(savedImage[name])) input.value = savedImage[name]
  input.oninput = updateImage
}
el('mirror').checked = savedImage.mirror === true
el('mirror').onchange = updateImage
function readImage() {
  const settings = Object.fromEntries(imageFields.map(name => [name, Number(el(name).value)]))
  settings.mirror = el('mirror').checked
  return settings
}
async function sendImage() {
  if (imageSending) return
  imageSending = true
  try {
    while (imagePending) {
      imagePending = false
      await invoke('set_image', {settings:readImage()})
    }
  } finally {
    imageSending = false
  }
}
function updateImage() {
  const settings = readImage()
  for (const name of imageFields) {
    el(name+'-value').textContent = settings[name] > 0 ? '+'+settings[name] : settings[name]
  }
  try { localStorage.setItem('streamhelper.image', JSON.stringify(settings)) } catch (_) {}
  imagePending = true
  void sendImage()
}
el('reset-image').onclick = () => {
  for (const name of imageFields) el(name).value = '0'
  el('mirror').checked = false
  updateImage()
}
try { el('compatibility').checked = localStorage.getItem('streamhelper.compatibility') === '1' } catch (_) {}
function updateCompatibility() {
  const enabled = el('compatibility').checked
  try { localStorage.setItem('streamhelper.compatibility', enabled ? '1' : '0') } catch (_) {}
  invoke('set_compatibility', {enabled})
}
el('compatibility').onchange = updateCompatibility
updateImage()
updateCompatibility()
