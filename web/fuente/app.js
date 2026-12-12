'use strict';
/* Sr. Plex Fotos (web). La sirve un pequeño nginx en el PC de Plex, junto a Immich.
   La clave API queda en una cookie de este equipo; nginx se la pasa a Immich. Solo lee: nunca borra nada. */

const $ = (etiqueta, clase, texto) => { const e = document.createElement(etiqueta); if (clase) e.className = clase; if (texto != null) e.textContent = texto; return e; };
const miniatura = id => `/api/assets/${id}/thumbnail?size=thumbnail`;
const grande = id => `/api/assets/${id}/thumbnail?size=preview`;
const video = id => `/api/assets/${id}/video/playback`;
const original = id => `/api/assets/${id}/original`;
const MESES = ['ene', 'feb', 'mar', 'abr', 'may', 'jun', 'jul', 'ago', 'sep', 'oct', 'nov', 'dic'];

// "IMAGE" = Fotos, "VIDEO" = Videos: la línea de tiempo, años, personas y lugares se ven por separado
let modo = localStorage.getItem('modo') || 'IMAGE';
const esVideo = () => modo === 'VIDEO';
const palabra = () => esVideo() ? 'videos' : 'fotos';
const conTipo = f => Object.assign({}, f, { type: modo });
const miles = n => Number(n).toLocaleString('es-CL');

const ajustes = {
  get radio() { return localStorage.getItem('radio') ?? 'https://stream.radioparadise.com/mellow-320'; },
  set radio(v) { localStorage.setItem('radio', v); },
  get segundos() { return +(localStorage.getItem('segundos') || 8); },
  set segundos(v) { localStorage.setItem('segundos', v); }
};
let radios = [
  ['🌙 Radio Paradise · Tranquila', 'https://stream.radioparadise.com/mellow-320'],
  ['🎸 Radio Paradise · Mezcla', 'https://stream.radioparadise.com/aac-320'],
  ['🌍 Radio Paradise · Global', 'https://stream.radioparadise.com/global-320'],
  ['🥗 SomaFM · Groove Salad', 'https://ice1.somafm.com/groovesalad-256-mp3']
];
fetch('https://raw.githubusercontent.com/cverrijzer-prog/chile-en-vivo/main/lista/camaras.json')
  .then(r => r.json()).then(d => {
    const l = (d.radios || []).filter(r => r.nombre && /^https?:/.test(r.url)).map(r => [r.nombre, r.url]);
    if (l.length) radios = l;
  }).catch(() => {});

// ---------------------------------------------------------------- Immich

class ErrorClave extends Error {}
async function api(ruta, cuerpo) {
  const r = await fetch('/api' + ruta, cuerpo === undefined ? {} :
    { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(cuerpo) });
  if (r.status === 401) throw new ErrorClave('clave');
  if (!r.ok) throw new Error('Immich respondió ' + r.status);
  return r.json();
}
const foto = o => ({
  id: o.id, video: o.type === 'VIDEO', fecha: o.localDateTime || o.fileCreatedAt || '',
  lugar: [o.exifInfo?.city, o.exifInfo?.country].filter(Boolean).join(', ')
});
async function buscar(filtro, pagina, tamano = 200) {
  const r = await api('/search/metadata', { ...filtro, page: pagina, size: tamano, order: 'desc', withExif: true });
  return { fotos: r.assets.items.map(foto), mas: !!r.assets.nextPage };
}
async function azar(n = 200) { return (await api('/search/random', { size: n, type: 'IMAGE', withExif: true })).map(foto); }
async function contar(filtro) {
  try { const r = await api('/search/statistics', filtro); return typeof r.total === 'number' ? r.total : null; }
  catch (e) { if (e instanceof ErrorClave) throw e; return null; }
}
const aniosCache = {};
async function anios() {
  const m = modo;
  if (aniosCache[m]) return aniosCache[m];
  const b = await api('/timeline/buckets');
  const cuenta = {};
  for (const x of b) { const a = +String(x.timeBucket).slice(0, 4); if (a) cuenta[a] = (cuenta[a] || 0) + (x.count || 0); }
  const lista = Object.keys(cuenta).map(Number).sort((a, b) => b - a);
  // cuántas fotos o cuántos videos tiene cada año (si Immich no sabe contar, queda la cuenta mezclada)
  const n = await Promise.all(lista.map(a => contar(Object.assign(filtroAnio(a), { type: m }))));
  return aniosCache[m] = lista.map((a, i) => ({ anio: a, n: n[i] == null ? cuenta[a] : n[i] })).filter(x => x.n > 0);
}
const filtroAnio = a => ({ takenAfter: `${a}-01-01T00:00:00.000Z`, takenBefore: `${a + 1}-01-01T00:00:00.000Z` });
const dos = n => String(n).padStart(2, '0');
async function unDiaComoHoy() {
  const hoy = new Date(), m = hoy.getMonth(), d = hoy.getDate();
  const lista = (await anios()).map(x => x.anio).filter(a => a < hoy.getFullYear());
  const partes = await Promise.all(lista.map(a => {
    const sig = new Date(Date.UTC(a, m, d + 1));
    return buscar(conTipo({ takenAfter: `${a}-${dos(m + 1)}-${dos(d)}T00:00:00.000Z`,
      takenBefore: `${sig.getUTCFullYear()}-${dos(sig.getUTCMonth() + 1)}-${dos(sig.getUTCDate())}T00:00:00.000Z` }), 1, 300)
      .then(r => r.fotos).catch(() => []);
  }));
  return partes.flat();
}
// ---- álbumes (los míos y los compartidos conmigo)
async function albumes() {
  const vistos = new Map();
  for (const ruta of ['/albums', '/albums?shared=true']) {
    try { (await api(ruta)).forEach(a => { if (!vistos.has(a.id)) vistos.set(a.id, a); }); }
    catch (e) { if (e instanceof ErrorClave) throw e; }
  }
  let yo = '';
  try { yo = (await api('/users/me')).id; } catch (e) {}
  return [...vistos.values()]
    .filter(a => a.albumName !== 'Para borrar' && a.assetCount > 0)
    .sort((a, b) => String(b.endDate || b.updatedAt).localeCompare(String(a.endDate || a.updatedAt)))
    .map(a => ({ id: a.id, nombre: a.albumName || 'Sin nombre', n: a.assetCount, portada: a.albumThumbnailAssetId,
      de: a.ownerId !== yo && a.owner && a.owner.name ? a.owner.name : '' }));
}
async function fotosAlbum(id) {
  const buckets = await api(`/timeline/buckets?albumId=${id}&order=desc`);
  const todas = [];
  for (const b of buckets) {
    const r = await api(`/timeline/bucket?albumId=${id}&timeBucket=${encodeURIComponent(b.timeBucket)}&order=desc`);
    if (Array.isArray(r)) { r.forEach(o => todas.push(foto(o))); continue; }
    // versiones nuevas de Immich: "por columnas", una lista por dato
    (r.id || []).forEach((x, i) => {
      let fecha = (r.fileCreatedAt || [])[i] || '';
      const h = (r.localOffsetHours || [])[i] || 0;
      const t = Date.parse(fecha);
      if (!isNaN(t)) fecha = new Date(t + h * 3600000).toISOString();
      todas.push({ id: x, video: (r.isImage || [])[i] === false, fecha,
        lugar: [(r.city || [])[i], (r.country || [])[i]].filter(Boolean).join(', ') });
    });
  }
  return todas;
}
async function abrirAlbum(a) {
  aviso(`Abriendo ${a.nombre}…`, 0);
  try {
    const l = await fotosAlbum(a.id);
    if (!l.length) return aviso('El álbum está vacío', 3000);
    aviso('', 1);
    abrirGrilla(a.nombre, null, l, { meses: true, total: l.length, mixto: true });
  } catch (e) { fallo(e); }
}
async function azarDeAlbumes(n) {
  const l = (await albumes()).sort(() => Math.random() - .5).slice(0, 4);
  const todas = [];
  for (const a of l) { try { todas.push(...await fotosAlbum(a.id)); } catch (e) {} }
  return todas.filter(f => !f.video).sort(() => Math.random() - .5).slice(0, n);
}

function fechaBonita(iso) {
  const a = iso.slice(0, 4), m = +iso.slice(5, 7), d = +iso.slice(8, 10);
  return m >= 1 && m <= 12 && d ? `${d} ${MESES[m - 1]} ${a}` : a;
}

// ---------------------------------------------------------------- pantallas (el botón Atrás del teléfono las cierra)

const pila = [];
function abrir(el, alCerrar) {
  document.body.appendChild(el);
  pila.push({ el, alCerrar });
  history.pushState({ n: pila.length }, '');
}
function cerrarArriba() {
  const t = pila.pop();
  if (!t) return;
  t.alCerrar?.();
  t.el.remove();
}
window.addEventListener('popstate', cerrarArriba);
const volver = () => history.back();

let toastT;
function aviso(texto, ms = 2500) {
  const t = document.getElementById('toast');
  t.textContent = texto; t.style.display = 'block';
  clearTimeout(toastT);
  if (ms) toastT = setTimeout(() => t.style.display = 'none', ms);
}

function barra(titulo, extra) {
  const b = $('div', 'barra');
  const atras = $('button', 'icono', '‹'); atras.style.fontSize = '28px'; atras.onclick = volver;
  const h = $('h1'); h.append(titulo);
  b.append(atras, h);
  if (extra) b.append(extra);
  return { barra: b, titulo: h };
}

function fallo(e) {
  if (e instanceof ErrorClave) { aviso('La sesión expiró. Entra de nuevo.', 5000); pedirClave(true); }
  else aviso('No se pudo cargar: ' + e.message, 5000);
}

// ---------------------------------------------------------------- inicio

function pantallaInicio() {
  const p = $('div', 'pantalla'); p.id = 'inicio';
  const fondo = new Fundido(); fondo.el.className = 'fondo';
  const lugar = $('div'); lugar.id = 'lugarFondo';
  const c = $('div', 'contenido');
  c.append($('h2', null, 'Sr. Plex Fotos'), $('p', null, 'Tus fotos y videos del PC de Plex'));
  const pestanas = $('div', 'pestanas');
  const tabs = {};
  for (const [m, t] of [['IMAGE', '📷 Fotos'], ['VIDEO', '🎬 Videos']]) {
    const b = $('button', 'pestana', t);
    b.onclick = () => { modo = m; localStorage.setItem('modo', m); marcar(); aviso(esVideo() ? 'Viendo solo videos' : 'Viendo solo fotos', 1500); };
    tabs[m] = b; pestanas.append(b);
  }
  const menu = $('div', 'menu');
  const opciones = [
    ['▶', 'Presentación', () => abrirPresentacion(null, 0)],
    ['🎞', 'Línea de tiempo', () => abrirGrilla(esVideo() ? 'Videos' : 'Fotos', {}, null, { meses: true, anios: true })],
    ['📅', 'Un día como hoy', abrirUnDiaComoHoy],
    ['🗓', 'Años', () => abrirGrupos('Años')],
    ['👤', 'Personas', () => abrirGrupos('Personas')],
    ['📍', 'Lugares', () => abrirGrupos('Lugares')],
    ['📁', 'Álbumes', () => abrirGrupos('Álbumes')],
    ['⚙', 'Ajustes', abrirAjustes]
  ];
  let presB = null;
  for (const [i, t, f] of opciones) {
    const b = $('button'); b.append($('b', null, i), t); b.onclick = f; menu.append(b);
    if (t === 'Presentación') presB = b;
  }
  function marcar() {
    for (const m in tabs) tabs[m].classList.toggle('elegida', m === modo);
    presB.style.display = esVideo() ? 'none' : '';   // la presentación es para fotos
  }
  marcar();
  c.append(pestanas, menu);
  p.append(fondo.el, $('div', 'velo'), lugar, c);
  document.body.prepend(p);
  let fotos = [], i = 0;
  const pasar = () => {
    if (pila.length) return;           // no gasta datos si hay otra pantalla encima
    const f = fotos[i++ % (fotos.length || 1)];
    if (f) { fondo.mostrar(grande(f.id)); lugar.textContent = [fechaBonita(f.fecha), f.lugar].filter(Boolean).join(' · '); }
  };
  (async () => {
    try {
      fotos = await azar(60);
      if (!fotos.length) {
        // quien no tiene fotos propias (solo álbumes compartidos) parte directo en sus álbumes
        fotos = await azarDeAlbumes(60);
        if (!pila.length) abrirGrupos('Álbumes');
      }
      pasar(); setInterval(pasar, 10000);
    } catch (e) { fallo(e); }
  })();
  setTimeout(() => { if (!document.activeElement || document.activeElement === document.body) menu.querySelector('button').focus(); }, 300);
}

async function abrirUnDiaComoHoy() {
  aviso(`Buscando ${palabra()} de un día como hoy…`, 0);
  try {
    const l = await unDiaComoHoy();
    if (!l.length) return aviso(`No hay ${palabra()} de un día como hoy en años anteriores`, 4000);
    aviso('', 1);
    abrirGrilla('Un día como hoy', null, l);
  } catch (e) { fallo(e); }
}

// ---------------------------------------------------------------- años, personas y lugares

function abrirGrupos(tipo) {
  const p = $('div', 'pantalla');
  const esAlbum = tipo === 'Álbumes';
  const { barra: b, titulo } = barra(esAlbum ? tipo : `${esVideo() ? 'Videos' : 'Fotos'} · ${tipo}`);
  const g = $('div', 'grilla grupos');
  p.append(b, g);
  abrir(p);
  const portadas = new IntersectionObserver(entradas => {
    for (const e of entradas) if (e.isIntersecting) { portadas.unobserve(e.target); e.target._cargar(); }
  }, { root: p, rootMargin: '300px' });
  const ficha = (nombre, detalle, imagen, filtro, cara, alAbrir) => {
    const f = $('div', 'ficha' + (cara ? ' cara' : ''));
    f.tabIndex = 0;
    const img = $('img'); img.loading = 'lazy'; img.alt = '';
    const t = $('div', 'texto', nombre); if (detalle) t.append($('small', null, detalle));
    f.append(img, t);
    if (imagen) img.src = imagen;
    else { f._cargar = () => buscar(filtro, 1, 1).then(r => { if (r.fotos[0]) img.src = miniatura(r.fotos[0].id); }).catch(() => {}); portadas.observe(f); }
    f.onclick = alAbrir || (() => abrirGrilla(nombre, filtro, null, { total: f._total }));
    g.append(f);
    // cantidad real (fotos o videos) debajo del nombre
    if (filtro && !esAlbum && tipo !== 'Años') contar(filtro).then(n => {
      if (n == null) return;
      f._total = n;
      if (n === 0) { f.remove(); return; }
      const sm = t.querySelector('small') || t.appendChild($('small'));
      sm.textContent = [detalle, `${miles(n)} ${palabra()}`].filter(Boolean).join(' · ');
    }).catch(() => {});
    return f;
  };
  (async () => {
    try {
      if (esAlbum) {
        const l = await albumes();
        l.forEach(a => ficha(a.nombre, `${miles(a.n)} fotos y videos${a.de ? ' · de ' + a.de : ''}`,
          a.portada ? miniatura(a.portada) : null, null, false, () => abrirAlbum(a)));
        if (!l.length) g.replaceWith($('div', 'aviso', 'Todavía no hay álbumes (ni compartidos contigo).'));
        else titulo.append(' ', $('small', null, `· ${l.length}`));
      } else if (tipo === 'Años') {
        const l = await anios();
        l.forEach(x => { const f = ficha(String(x.anio), `${miles(x.n)} ${palabra()}`, null, conTipo(filtroAnio(x.anio))); f._total = x.n; });
        titulo.append(' ', $('small', null, `· ${l.length}`));
      } else if (tipo === 'Personas') {
        const r = await api('/people?withHidden=false&size=500');
        const l = (r.people || []).filter(x => x.name && !x.isHidden);
        l.forEach(x => ficha(x.name, '', `/api/people/${x.id}/thumbnail`, conTipo({ personIds: [x.id] }), true));
        if (!l.length) g.replaceWith($('div', 'aviso', 'Ponles nombre a las personas en Immich (Explorar → Personas) para verlas aquí.'));
        else titulo.append(' ', $('small', null, `· ${l.length}`));
      } else {
        // por región en el país con más lugares (Chile) y por país en el resto del mundo
        const r = await api('/search/cities');
        const sitios = r.map(a => a.exifInfo || {}).filter(e => e.country || e.state);
        const veces = {};
        sitios.forEach(e => veces[e.country] = (veces[e.country] || 0) + 1);
        const casa = Object.keys(veces).sort((a, b) => veces[b] - veces[a])[0];
        const grupos = new Map();
        for (const e of sitios) {
          const reg = e.country === casa && e.state;
          const k = reg ? 'R|' + e.state : 'P|' + e.country;
          if (!grupos.has(k)) grupos.set(k, { reg: !!reg, nombre: reg ? e.state : (e.country || 'Sin país'),
            filtro: reg ? { state: e.state, country: e.country } : { country: e.country }, comunas: new Set() });
          if (e.city) grupos.get(k).comunas.add(e.city);
        }
        const l = [...grupos.values()].sort((a, b) => (a.reg === b.reg ? a.nombre.localeCompare(b.nombre, 'es') : a.reg ? -1 : 1));
        l.forEach(g => ficha(g.nombre, g.comunas.size === 1 ? [...g.comunas][0] : `${g.comunas.size} ${g.reg ? 'comunas' : 'ciudades'}`, null, conTipo(g.filtro)));
        // al final, las que no se pudieron ubicar (sin GPS); si Immich no entiende "sin ciudad" no se muestra
        const sinF = conTipo({ city: null });
        Promise.all([contar(sinF), contar(conTipo({}))]).then(([sin, todo]) => {
          if (!sin || (todo != null && sin >= todo)) return;
          const f = ficha('Sin lugar', 'no se sabe dónde', null, sinF);
          f._total = sin;
        }).catch(() => {});
        titulo.append(' ', $('small', null, `· ${l.length}`));
      }
    } catch (e) { fallo(e); }
  })();
}

// ---------------------------------------------------------------- grilla de fotos

// op: { meses: títulos por mes, anios: columna de años a la derecha, total, mixto: fotos y videos juntos }
// filtro: búsqueda en Immich ({} = toda la biblioteca); se le agrega el tipo (fotos o videos) salvo en "mixto".
function abrirGrilla(nombre, filtroBase, lista, op) {
  op = op || {};
  const unidad = op.mixto ? 'fotos y videos' : palabra();
  const filtroInicial = filtroBase ? (op.mixto ? filtroBase : conTipo(filtroBase)) : null;
  let filtro = filtroInicial;
  const fotos = lista ? [...lista] : [];
  let pagina = 0, mas = !!filtro, cargando = false, generacion = 0, total = op.total == null ? null : op.total;
  let ultimoMes = '', mesVisto = '';
  const p = $('div', 'pantalla');
  const pres = $('button', 'accion', '▶ Presentación');
  pres.onclick = () => fotos.length && abrirPresentacion(fotos, 0);
  const { barra: b, titulo } = barra(nombre, esVideo() && !op.mixto ? null : pres);
  const cuenta = $('small'); titulo.append(' ', cuenta);
  const cuerpo = $('div', 'cuerpo');
  const g = $('div', 'grilla');
  const fin = $('div'); fin.style.height = '1px';
  const zona = $('div', 'zona'); zona.append(g, fin);
  cuerpo.append(zona);
  p.append(b, cuerpo);
  abrir(p);
  const MES = ['Enero', 'Febrero', 'Marzo', 'Abril', 'Mayo', 'Junio', 'Julio', 'Agosto', 'Septiembre', 'Octubre', 'Noviembre', 'Diciembre'];
  const mesDe = f => { const m = +f.fecha.slice(5, 7); return m >= 1 && m <= 12 ? `${MES[m - 1]} ${f.fecha.slice(0, 4)}` : f.fecha.slice(0, 4); };
  const contarT = () => {
    cuenta.textContent = '· ' + (total != null ? `${miles(total)} ${unidad}` : mas ? `${miles(fotos.length)}+` : `${miles(fotos.length)} ${unidad}`)
      + (mesVisto ? ` · ${mesVisto}` : '');
  };
  // columna de años
  const botonesAnio = {};
  let anioMarcado = 0;
  const marcarAnio = a => {
    if (a === anioMarcado) return;
    if (botonesAnio[anioMarcado]) botonesAnio[anioMarcado].classList.remove('actual');
    anioMarcado = a;
    if (botonesAnio[a]) { botonesAnio[a].classList.add('actual'); }
  };
  if (op.anios) {
    const col = $('div', 'anios');
    cuerpo.append(col);
    anios().then(l => {
      l.forEach(x => {
        const bt = $('button', null, String(x.anio));
        bt.onclick = () => saltarA(x.anio);
        botonesAnio[x.anio] = bt; col.append(bt);
      });
      if (fotos[0]) { const a = anioMarcado; anioMarcado = 0; marcarAnio(a || +fotos[0].fecha.slice(0, 4)); }
    }).catch(() => {});
  }
  const verMes = f => {
    if (!op.meses) return;
    const m = mesDe(f);
    if (m !== mesVisto) { mesVisto = m; contarT(); }
    marcarAnio(+f.fecha.slice(0, 4));
  };
  const agregar = desde => {
    for (let i = desde; i < fotos.length; i++) {
      const f = fotos[i];
      if (op.meses) {
        const m = mesDe(f);
        if (m !== ultimoMes) { ultimoMes = m; const h = $('div', 'mes', m); h._foto = f; g.append(h); vigiaMes.observe(h); }
      }
      const d = $('div', 'ficha');
      d.tabIndex = 0;
      const img = $('img'); img.loading = 'lazy'; img.alt = ''; img.src = miniatura(f.id);
      d.append(img);
      if (f.video) d.append($('span', 'play', '▶'));
      d.onclick = () => abrirVisor(fotos, i);
      d.onfocus = () => verMes(f);
      g.append(d);
    }
    contarT();
  };
  // al hacer scroll, el título muestra el mes que va pasando
  const vigiaMes = new IntersectionObserver(e => {
    for (const x of e) if (x.isIntersecting && x.boundingClientRect.top < innerHeight / 2) verMes(x.target._foto);
  }, { root: p, rootMargin: '0px 0px -50% 0px' });
  const cargarMas = async () => {
    if (cargando || !mas) return;
    cargando = true;
    const gen = generacion;
    try {
      const r = await buscar(filtro, pagina + 1, op.meses ? 400 : 200);
      if (gen !== generacion) return;      // llegó tarde: ya se saltó a otro año
      pagina++; mas = r.mas && r.fotos.length > 0;
      const antes = fotos.length; fotos.push(...r.fotos); agregar(antes);
      if (!mas && total == null) total = fotos.length;
      if (antes === 0 && fotos[0]) { verMes(fotos[0]); const pr = g.querySelector('.ficha'); if (pr && modoTV) pr.focus(); }
      if (!fotos.length) g.append($('div', 'aviso', `No hay ${unidad} aquí.`));
      contarT();
    } catch (e) { mas = false; fallo(e); }
    finally { if (gen === generacion) cargando = false; }
    if (mas && fin.getBoundingClientRect().top < innerHeight + 1500) cargarMas();
  };
  // salta a un año: la grilla vuelve a partir en diciembre de ese año
  const saltarA = anio => {
    generacion++;
    filtro = Object.assign({}, filtroInicial, { takenBefore: `${anio + 1}-01-01T00:00:00.000Z` });
    fotos.length = 0; g.innerHTML = ''; ultimoMes = ''; mesVisto = '';
    pagina = 0; mas = true; cargando = false;
    marcarAnio(anio);
    cuenta.textContent = `· cargando ${anio}…`;
    p.scrollTop = 0;
    cargarMas();
  };
  agregar(0);
  if (fotos[0]) verMes(fotos[0]);
  if (filtro) {
    new IntersectionObserver(e => { if (e[0].isIntersecting) cargarMas(); }, { root: p, rootMargin: '1500px' }).observe(fin);
    cargarMas();
    if (total == null) contar(filtroInicial).then(n => { if (n != null) { total = n; contarT(); } });
  } else if (modoTV) { const pr = g.querySelector('.ficha'); if (pr) pr.focus(); }
}

// ---------------------------------------------------------------- visor

function abrirVisor(fotos, inicio) {
  let i = inicio, ocultarT, medio = null;
  const p = $('div', 'pantalla visor');
  const arriba = $('div', 'arriba'), abajo = $('div', 'abajo');
  const cerrarB = $('button', 'icono', '✕'); cerrarB.onclick = volver;
  const descarga = $('a', 'icono', '⬇'); descarga.title = 'Descargar original'; descarga.target = '_blank';
  const pres = $('button', 'accion', '▶ Presentación');
  pres.onclick = () => abrirPresentacion(fotos, i);
  arriba.append(cerrarB, $('div', 'espacio'), descarga, pres);
  const izq = $('button', 'flecha izq', '‹'), der = $('button', 'flecha der', '›');
  izq.onclick = e => { e.stopPropagation(); mover(-1); };
  der.onclick = e => { e.stopPropagation(); mover(1); };
  p.append(arriba, abajo, izq, der);

  const mostrarBarras = () => {
    p.classList.remove('oculto'); clearTimeout(ocultarT);
    ocultarT = setTimeout(() => p.classList.add('oculto'), 4000);
  };
  const mostrar = () => {
    const f = fotos[i];
    medio?.remove();
    if (f.video) {
      medio = $('video', 'medio'); medio.controls = true; medio.playsInline = true;
      medio.poster = grande(f.id); medio.src = video(f.id); medio.preload = 'auto'; medio.autoplay = true;
    } else {
      medio = $('img', 'medio'); medio.src = grande(f.id); medio.alt = '';
      for (const d of [1, -1]) if (fotos[i + d] && !fotos[i + d].video) new Image().src = grande(fotos[i + d].id);
    }
    p.prepend(medio);
    descarga.href = original(f.id);
    abajo.textContent = [fechaBonita(f.fecha), f.lugar, `${i + 1} de ${fotos.length}`].filter(Boolean).join('  ·  ');
    if (f.video) abajo.append($('div', null, '▶ Video'));
    mostrarBarras();
  };
  const mover = d => {
    const n = i + d;
    if (n < 0) return aviso('Es la primera', 1200);
    if (n >= fotos.length) return aviso('Es la última', 1200);
    i = n; mostrar();
  };
  // deslizar con el dedo
  let x0 = null, y0 = 0;
  p.addEventListener('touchstart', e => { if (e.touches.length === 1) { x0 = e.touches[0].clientX; y0 = e.touches[0].clientY; } }, { passive: true });
  p.addEventListener('touchend', e => {
    if (x0 === null) return;
    const dx = e.changedTouches[0].clientX - x0, dy = e.changedTouches[0].clientY - y0; x0 = null;
    if (Math.abs(dx) > 50 && Math.abs(dx) > Math.abs(dy) * 1.5) mover(dx < 0 ? 1 : -1);
    else if (Math.abs(dy) > 90 && dy > 0) volver();
  });
  p.addEventListener('click', e => {
    if (e.target === medio && medio.tagName === 'VIDEO') return;
    if (e.target.closest('.arriba')) return;
    p.classList.contains('oculto') ? mostrarBarras() : p.classList.add('oculto');
  });
  const tecla = e => {
    if (pila[pila.length - 1]?.el !== p) return;
    const v = medio && medio.tagName === 'VIDEO' ? medio : null;
    if (e.keyCode === 39) { if (v) v.currentTime += 10; else mover(1); }
    else if (e.keyCode === 37) { if (v) v.currentTime = Math.max(0, v.currentTime - 10); else mover(-1); }
    else if (e.keyCode === 38 || e.keyCode === 40) { if (v) mover(e.keyCode === 40 ? 1 : -1); else mostrarBarras(); }
    else if (e.keyCode === 13 || e.keyCode === 415 || e.keyCode === 19 || e.keyCode === 10252) {
      e.preventDefault();
      if (v) { v.paused ? v.play() : v.pause(); } else abrirPresentacion(fotos, i);
    }
  };
  addEventListener('keydown', tecla);
  abrir(p, () => { removeEventListener('keydown', tecla); clearTimeout(ocultarT); medio?.pause?.(); });
  mostrar();
}

// ---------------------------------------------------------------- presentación con música

class Fundido {
  constructor() {
    this.el = $('div');
    this.a = $('img', 'capa'); this.b = $('img', 'capa');
    this.el.append(this.a, this.b);
    this.visible = this.a; this.pedida = '';
  }
  mostrar(url) {
    this.pedida = url;
    const destino = this.visible === this.a ? this.b : this.a;
    const img = new Image();
    // se decodifica antes de mostrarla, así el fundido no se traba
    const cambiar = () => {
      if (this.pedida !== url) return;
      const viejo = this.visible;
      destino.src = url;
      // la nueva aparece encima; la anterior sigue entera debajo (sin oscurecerse a mitad del cambio)
      destino.style.zIndex = 2; viejo.style.zIndex = 1;
      destino.classList.add('ver');
      this.visible = destino;
      setTimeout(() => { if (this.visible !== viejo) viejo.classList.remove('ver'); }, 1600);
    };
    img.src = url;
    if (img.decode) img.decode().then(cambiar, cambiar); else img.onload = cambiar;
  }
}

let musica = null;
function iniciarMusica() {
  pararMusica();
  const u = ajustes.radio;
  if (!u || u === '-') return;
  musica = new Audio(u);
  musica.play().catch(() => aviso('Toca la pantalla para que suene la música', 3000));
}
function pararMusica() { if (musica) { musica.pause(); musica.src = ''; musica = null; } }

async function abrirPresentacion(lista, inicio) {
  const alAzar = !lista;
  const inicial = lista?.[inicio];
  const fotos = (lista || []).filter(f => !f.video);
  let i = inicial ? Math.max(0, fotos.findIndex(f => f.id === inicial.id)) : 0;
  let pausa = false, t = null, ocultarT, bloqueo = null, trayendo = false;

  const p = $('div', 'pantalla presenta oculto');
  const fondo = new Fundido(); fondo.el.className = 'fondo';
  const arriba = $('div', 'arriba'), abajo = $('div', 'abajo');
  const cerrarB = $('button', 'icono', '✕'); cerrarB.onclick = e => { e.stopPropagation(); volver(); };
  const pausaB = $('button', 'icono', '⏸'); pausaB.onclick = e => { e.stopPropagation(); alternar(); };
  const musicaB = $('button', 'icono', '🎵'); musicaB.onclick = e => {
    e.stopPropagation();
    if (musica) { pararMusica(); musicaB.style.opacity = .4; } else { iniciarMusica(); musicaB.style.opacity = 1; }
  };
  if (ajustes.radio === '-') musicaB.style.opacity = .4;
  arriba.append(cerrarB, $('div', 'espacio'), musicaB, pausaB);
  p.append(fondo.el, arriba, abajo);

  const traer = async () => {
    if (trayendo) return; trayendo = true;
    try { fotos.push(...await azar(200)); } catch (e) { fallo(e); }
    trayendo = false;
  };
  const mostrar = () => {
    clearTimeout(t);
    const f = fotos[i];
    if (!f) return;
    fondo.mostrar(grande(f.id));
    for (const d of [1, 2]) if (fotos[i + d]) new Image().src = grande(fotos[i + d].id);
    abajo.textContent = [fechaBonita(f.fecha), f.lugar].filter(Boolean).join('  ·  ');
    if (alAzar && i >= fotos.length - 10) traer();
    if (!pausa) t = setTimeout(() => mover(1), ajustes.segundos * 1000);
  };
  const mover = d => {
    if (!fotos.length) return;
    i = alAzar ? Math.min(Math.max(0, i + d), fotos.length - 1) : (i + d + fotos.length) % fotos.length;
    mostrar();
  };
  const alternar = () => {
    pausa = !pausa; pausaB.textContent = pausa ? '▶' : '⏸';
    aviso(pausa ? '⏸ En pausa' : '▶ Sigue', 1200);
    pausa ? clearTimeout(t) : mostrar();
  };
  const barras = () => {
    p.classList.remove('oculto'); clearTimeout(ocultarT);
    ocultarT = setTimeout(() => p.classList.add('oculto'), 3500);
  };
  let x0 = null;
  p.addEventListener('touchstart', e => { x0 = e.touches[0].clientX; }, { passive: true });
  p.addEventListener('touchend', e => {
    if (x0 === null) return;
    const dx = e.changedTouches[0].clientX - x0; x0 = null;
    if (Math.abs(dx) > 50) { e.preventDefault(); mover(dx < 0 ? 1 : -1); }
  });
  p.addEventListener('click', barras);
  const tecla = e => {
    if (pila[pila.length - 1]?.el !== p) return;
    if (e.keyCode === 39) mover(1);
    else if (e.keyCode === 37) mover(-1);
    else if (e.key === ' ' || e.keyCode === 13 || e.keyCode === 415 || e.keyCode === 19 || e.keyCode === 10252) { e.preventDefault(); alternar(); }
  };
  addEventListener('keydown', tecla);

  // la música parte aquí mismo, dentro del toque (el iPhone no deja que parta sola)
  iniciarMusica();
  abrir(p, () => {
    clearTimeout(t); clearTimeout(ocultarT); pararMusica();
    removeEventListener('keydown', tecla); bloqueo?.release?.().catch(() => {});
    if (document.fullscreenElement) document.exitFullscreen().catch(() => {});
  });
  try { bloqueo = await navigator.wakeLock?.request('screen'); } catch (e) {}
  if (matchMedia('(hover: hover)').matches) p.requestFullscreen?.().catch(() => {});
  aviso('Desliza para cambiar · toca para ver los botones', 3000);
  if (!fotos.length) { if (alAzar) await traer(); else return aviso('No hay fotos para mostrar', 3000); }
  mostrar();
}

// ---------------------------------------------------------------- ajustes y clave

function abrirAjustes() {
  const p = $('div', 'pantalla');
  const { barra: b } = barra('Ajustes');
  const f = $('div', 'formulario');
  const radio = $('select');
  [['🔇 Sin música', '-'], ...radios].forEach(([n, u]) => { const o = $('option', null, n); o.value = u; radio.append(o); });
  radio.value = ajustes.radio; if (radio.selectedIndex < 0) radio.value = '-';
  radio.onchange = () => ajustes.radio = radio.value;
  const seg = $('select');
  [5, 8, 10, 15, 20, 30, 60].forEach(s => { const o = $('option', null, `${s} segundos`); o.value = s; seg.append(o); });
  seg.value = ajustes.segundos;
  seg.onchange = () => ajustes.segundos = seg.value;
  const clave = $('button', 'grande gris', '🔑 Entrar con otra cuenta');
  clave.onclick = () => pedirClave(false);
  const salir = $('button', 'grande gris', '🚪 Cerrar sesión en este equipo');
  salir.onclick = () => { borrarCookies(); location.reload(); };
  f.append($('label', null, 'Música de la presentación'), radio, $('label', null, 'Cada foto dura'), seg, clave, salir,
    $('p', null, 'Para instalarla como app en el iPhone: en Safari toca Compartir → «Agregar a pantalla de inicio».'));
  p.append(b, f);
  abrir(p);
}

// La sesión queda en cookies de este equipo y nginx se las pasa a Immich:
// srplex_token (entrar con correo y contraseña) o srplex_clave (clave API).
const cookie = n => (document.cookie.match(new RegExp('(?:^|; )' + n + '=([^;]*)')) || [])[1] || '';
const ponerCookie = (n, v) => document.cookie = `${n}=${v.replace(/[^A-Za-z0-9._~+\/=-]/g, '')}; max-age=315360000; path=/; SameSite=Strict`;
const quitarCookie = n => document.cookie = `${n}=; max-age=0; path=/`;
const haySesion = () => !!(cookie('srplex_token') || cookie('srplex_clave'));
function borrarCookies() { quitarCookie('srplex_token'); quitarCookie('srplex_clave'); }

function pedirClave(obligatorio) {
  const p = $('div', 'pantalla');
  const f = $('div', 'formulario');
  f.style.paddingTop = 'calc(var(--sup) + 30px)';
  const correo = $('input'); correo.type = 'email'; correo.placeholder = 'Correo de Immich';
  correo.autocomplete = 'username'; correo.autocapitalize = 'off';
  const clave = $('input'); clave.type = 'password'; clave.placeholder = 'Contraseña de Immich';
  clave.autocomplete = 'current-password';
  const msg = $('p');
  const ok = $('button', 'grande', 'Entrar');
  const anteriores = { t: cookie('srplex_token'), c: cookie('srplex_clave') };
  const restaurar = () => { borrarCookies(); if (anteriores.t) ponerCookie('srplex_token', anteriores.t); if (anteriores.c) ponerCookie('srplex_clave', anteriores.c); };
  const probar = async () => {
    try { await api('/users/me'); location.replace(location.pathname); }
    catch (e) {
      restaurar();
      msg.className = 'error';
      msg.textContent = e instanceof ErrorClave ? 'No me dejó entrar. Revisa los datos.' : 'No se pudo conectar con Immich: ' + e.message;
    }
  };
  ok.onclick = async () => {
    const c = correo.value.trim(), pw = clave.value;
    if (!c || !pw) return;
    msg.className = ''; msg.textContent = 'Entrando…';
    try {
      const r = await fetch('/api/auth/login', { method: 'POST', headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ email: c, password: pw }) });
      if (r.status === 401 || r.status === 400) throw new ErrorClave('datos');
      if (!r.ok) throw new Error('Immich respondió ' + r.status);
      const d = await r.json();
      borrarCookies(); ponerCookie('srplex_token', d.accessToken);
      await probar();
    } catch (e) {
      restaurar();
      msg.className = 'error';
      msg.textContent = e instanceof ErrorClave ? 'Correo o contraseña incorrectos.' : 'No se pudo conectar con Immich: ' + e.message;
    }
  };
  clave.onkeydown = e => { if (e.key === 'Enter') ok.click(); };
  // alternativa: clave API
  const conClave = $('button', 'grande gris', 'Usar una clave API');
  const apiKey = $('input'); apiKey.placeholder = 'Clave API de Immich'; apiKey.autocapitalize = 'off'; apiKey.spellcheck = false;
  const okClave = $('button', 'grande', 'Entrar con la clave');
  apiKey.style.display = okClave.style.display = 'none';
  conClave.onclick = () => { conClave.style.display = 'none'; apiKey.style.display = okClave.style.display = ''; apiKey.focus(); };
  okClave.onclick = async () => {
    const k = apiKey.value.trim(); if (!k) return;
    borrarCookies(); ponerCookie('srplex_clave', k);
    msg.className = ''; msg.textContent = 'Probando…';
    await probar();
  };
  f.append($('h2', null, '📷 Sr. Plex Fotos'),
    $('p', null, 'Entra con el mismo correo y contraseña que usas en Immich. La sesión queda guardada en este equipo.'),
    correo, clave, ok, msg, conClave, apiKey, okClave);
  if (!obligatorio) { const c = $('button', 'grande gris', 'Cancelar'); c.onclick = volver; f.append(c); }
  p.append(f);
  if (obligatorio) { pila.splice(0).forEach(x => x.el.remove()); document.body.append(p); }
  else abrir(p);
}

// ---------------------------------------------------------------- control remoto
// Para televisores con navegador (por ejemplo el Hisense VIDAA): flechas para moverse, OK para abrir,
// Atrás para volver. En el teléfono no cambia nada.
let modoTV = false;
const TECLAS_ATRAS = [8, 27, 461, 10009];
const DIRECCION = { 37: 'izq', 38: 'arr', 39: 'der', 40: 'aba' };
addEventListener('keydown', e => {
  const enCampo = document.activeElement && /INPUT|SELECT|TEXTAREA/.test(document.activeElement.tagName);
  if (TECLAS_ATRAS.indexOf(e.keyCode) >= 0 && !(enCampo && e.keyCode === 8)) {
    e.preventDefault();
    if (pila.length) volver();
    return;
  }
  const arriba = pila.length ? pila[pila.length - 1].el : (document.getElementById('inicio') || [...document.querySelectorAll('.pantalla')].pop());
  if (!arriba || arriba.classList.contains('visor') || arriba.classList.contains('presenta')) return;   // esas tienen sus teclas
  const act = document.activeElement;
  if (e.keyCode === 13 && act && act.classList.contains('ficha')) { e.preventDefault(); act.click(); return; }
  const dir = DIRECCION[e.keyCode];
  if (!dir || (enCampo && (dir === 'izq' || dir === 'der'))) return;
  e.preventDefault();
  if (!modoTV) { modoTV = true; document.body.classList.add('tv'); }
  moverFoco(arriba, dir);
});
function moverFoco(raiz, dir) {
  const act = document.activeElement;
  const visible = x => x.offsetParent !== null;
  let candidatos = [...raiz.querySelectorAll('button, a.icono, select, input')].filter(visible);
  if (act && act.classList.contains('ficha')) {
    // en grillas grandes solo se miran las fichas cercanas (miles de fotos harían lento el control)
    const hermanos = [...act.parentElement.children];
    const i = hermanos.indexOf(act);
    candidatos = candidatos.concat(hermanos.slice(Math.max(0, i - 80), i + 80).filter(x => x.tabIndex === 0));
  } else candidatos = candidatos.concat([...raiz.querySelectorAll('.ficha')].slice(0, 300));
  if (!act || !raiz.contains(act) || act === document.body) { if (candidatos[0]) enfocar(candidatos[0]); return; }
  const r = act.getBoundingClientRect(), cx = r.left + r.width / 2, cy = r.top + r.height / 2;
  let mejor = null, md = Infinity;
  for (const x of candidatos) {
    if (x === act) continue;
    const q = x.getBoundingClientRect(), dx = q.left + q.width / 2 - cx, dy = q.top + q.height / 2 - cy;
    let principal, lateral;
    if (dir === 'der') { if (q.left < r.right - 4) continue; principal = dx; lateral = Math.abs(dy); }
    else if (dir === 'izq') { if (q.right > r.left + 4) continue; principal = -dx; lateral = Math.abs(dy); }
    else if (dir === 'aba') { if (q.top < r.bottom - 4) continue; principal = dy; lateral = Math.abs(dx); }
    else { if (q.bottom > r.top + 4) continue; principal = -dy; lateral = Math.abs(dx); }
    const d = principal + lateral * 3;
    if (d < md) { md = d; mejor = x; }
  }
  if (mejor) enfocar(mejor);
}
function enfocar(x) {
  try { x.focus({ preventScroll: true }); } catch (e) { x.focus(); }
  x.scrollIntoView({ block: 'nearest', inline: 'nearest' });
}

// ---------------------------------------------------------------- arranque

(async () => {
  if (!haySesion()) return pedirClave(true);
  try { await api('/users/me'); pantallaInicio(); }
  catch (e) {
    if (e instanceof ErrorClave) pedirClave(true);
    else { document.body.append($('div', 'aviso', 'No encuentro Immich. ¿Está encendido el PC de Plex? Fuera de casa, ¿está activo Tailscale? (' + e.message + ')')); }
  }
})();
