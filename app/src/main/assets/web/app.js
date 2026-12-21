/* Nata Archivos: la página. Habla con Kotlin por el puente «Arc»; lo que tarda contesta por window.alNativo. */
"use strict";

// ---------------- zoom de la letra (como Recordatorios) ----------------
function ponerZoom() {
  let z = 1;
  try { const e = Math.min(1.3, Number(Arc.escala()) || 1); if (e > 1.01) z = e; } catch (e) {}
  z = Math.min(1.6, z * Aspecto.letra());
  const ancho = window.innerWidth || 0;
  if (z > 1 && ancho) z = Math.max(1, Math.min(z, ancho / 300));
  if (Math.abs(z - 1) <= .01) z = 1;
  document.querySelectorAll("main, .dlg, #aviso, #ajustes .acaja, #acercadlg .acerca-caja, #preg .acaja, .abajo > div, #fab, #visor .vcab, #vtexto")
    .forEach(el => { el.style.zoom = z === 1 ? "" : z; });
  document.documentElement.classList.toggle("estrecho", !!ancho && ancho / z < 360);
}
ponerZoom();
window.addEventListener("resize", () => { ponerZoom(); if (V.abierto) vAjustar(true); });
Aspecto.alCambiar(ponerZoom);

const $ = id => document.getElementById(id);
const esc = s => String(s).replace(/[&<>"']/g, c => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]));
const LS = {
  get(k, d) { try { const v = localStorage.getItem(k); return v === null ? d : JSON.parse(v); } catch (e) { return d; } },
  set(k, v) { try { localStorage.setItem(k, JSON.stringify(v)); } catch (e) {} },
};
const cfg = {
  orden: LS.get("orden", { por: "nombre", inv: false }),
  vista: LS.get("vista", "lista"),
  ocultos: LS.get("ocultos", false),
  carpetasPrimero: LS.get("carpetasPrimero", true),
  miniSamba: LS.get("miniSamba", true),
};
function guardarCfg() { for (const k in cfg) LS.set(k, cfg[k]); try { Arc.ponerMiniSamba(cfg.miniSamba); } catch (e) {} }
try { Arc.ponerMiniSamba(cfg.miniSamba); } catch (e) {}

// ---------------- estado ----------------
const S = {
  vista: "inicio",      // inicio | carpeta | buscar (en todo) | recientes | papelera
  ruta: "",
  lista: [], vis: [],   // lo que llegó / lo que se ve (ordenado y filtrado)
  cargando: false, error: "", espacio: null, conectando: "",
  sel: new Set(),
  porta: null,          // {modo: "copiar"|"mover", rutas, nombres}
  recibir: null,        // [entradas] que otra app nos ha compartido
  busca: null,          // {texto, p, res: [], fin, vistas}
  inicio: null, conexiones: [],
  trab: [], pregId: 0,
  scroll: {},
  subirA: "",
  despertando: null,    // {id, fin (hora en ms), abrir}
  filtro: "",           // tipo elegido (fotos, vídeos…): se queda puesto al ir de carpeta en carpeta
  filtrosX: 0,          // dónde estaba desplazada la fila de filtros
  alcance: ["movil"],   // dónde busca «Buscar en todo»: el móvil y/o servidores (por su id)
  pap: null,            // papelera: {raices, datos: {raiz: {cargando | lista | error}}}
  sincros: [], discos: {},
};
const pend = {};
let np = 1;
/** Pide algo que contesta por alNativo con el mismo número p. */
function pedir(f, cb) { const p = np++; pend[p] = cb; try { f(p); } catch (e) { delete pend[p]; cb({ ok: false, error: "error" }); } return p; }

window.alNativo = o => {
  if (o.p && pend[o.p]) {
    const cb = pend[o.p];
    if (!o.fase || o.fase === "fin") delete pend[o.p];
    cb(o);
    return;
  }
  switch (o.tipo) {
    case "trabajos": cargarTrabajos(); break;
    case "vuelta": alVolver(); break;
    case "subir": if (o.rutas && o.rutas.length && S.subirA) { if (trabajo("copiar", o.rutas, S.subirA)) aviso(tr("subiendo", o.rutas.length)); } break;
    case "recibidos": leerRecibidos(); break;
    case "sinApp": aviso(tr("sin_app")); break;
  }
};

// ---------------- formatos ----------------
const NUM = new Intl.NumberFormat(IDIOMA, { maximumFractionDigits: 1 });
function tam(b) {
  if (b == null || b < 0) return "?";
  if (b < 1024) return b + " B";
  const u = ["KB", "MB", "GB", "TB"]; let v = b / 1024, i = 0;
  while (v >= 1024 && i < 3) { v /= 1024; i++; }
  return NUM.format(v >= 100 ? Math.round(v) : v) + " " + u[i];
}
function fecha(ms, larga) {
  if (!ms) return "";
  const d = new Date(ms), hoy = new Date();
  const hora = d.toLocaleTimeString(IDIOMA, { hour: "2-digit", minute: "2-digit" });
  if (larga) return d.toLocaleDateString(IDIOMA, { day: "numeric", month: "long", year: "numeric" }) + ", " + hora;
  if (d.toDateString() === hoy.toDateString()) return tr("hoy") + " " + hora;
  if (d.getFullYear() === hoy.getFullYear()) return d.toLocaleDateString(IDIOMA, { day: "numeric", month: "short" });
  return d.toLocaleDateString(IDIOMA, { day: "numeric", month: "short", year: "numeric" });
}
const ext = n => { const i = n.lastIndexOf("."); return i > 0 ? n.slice(i + 1).toLowerCase() : ""; };
const TIPOS = {
  imagen: "jpg jpeg png webp gif bmp heic heif avif svg ico tif tiff",
  video: "mp4 mkv webm mov avi 3gp m4v ts wmv mpg mpeg flv",
  audio: "mp3 m4a flac ogg opus wav aac wma mid midi amr",
  texto: "txt md log conf ini cfg csv srt nfo properties toml yml yaml",
  codigo: "json xml html htm css js kt kts java py sh bash c h cpp rs go php sql gradle",
  pdf: "pdf",
  zip: "zip",
  comprimido: "rar 7z tar gz tgz bz2 xz zst",
  apk: "apk",
  doc: "doc docx odt rtf epub",
  hoja: "xls xlsx ods",
  pres: "ppt pptx odp",
};
const TIPO_DE = {};
for (const t in TIPOS) for (const x of TIPOS[t].split(" ")) TIPO_DE[x] = t;
const tipoDe = e => e.d ? "carpeta" : (TIPO_DE[ext(e.n)] || "otro");
const verEnVisor = e => !e.d && ["jpg", "jpeg", "png", "webp", "gif", "bmp", "avif", "svg", "ico"].includes(ext(e.n));
const verComoTexto = e => !e.d && (tipoDe(e) === "texto" || tipoDe(e) === "codigo" || e.n.startsWith(".") && !ext(e.n.slice(1)));
const conMini = e => !e.d && ["imagen", "video", "audio", "apk"].includes(tipoDe(e)) && (e.r.startsWith("local:") || cfg.miniSamba) && !(tipoDe(e) === "apk" && !e.r.startsWith("local:"));
const COL = new Intl.Collator(IDIOMA, { numeric: true, sensitivity: "base" });
/** Filtros por tipo: qué tipos de arriba entran en cada uno. */
const FILTROS = { fotos: ["imagen"], videos: ["video"], musica: ["audio"], docs: ["pdf", "doc", "hoja", "pres", "texto"], comprimidos: ["zip", "comprimido"], apk: ["apk"] };
const extsFiltro = f => f ? FILTROS[f].flatMap(x => TIPOS[x].split(" ")) : [];
const pasaFiltro = e => !S.filtro || e.d || FILTROS[S.filtro].includes(tipoDe(e));
const MAXRES = 600;     // resultados de búsqueda que se pintan como mucho
const RT = (() => { try { return new Intl.RelativeTimeFormat(IDIOMA, { numeric: "auto" }); } catch (e) { return null; } })();
/** «hace 3 horas», «ayer»… */
function hace(ms) {
  const s = (Date.now() - ms) / 1000;
  if (s < 60 || !RT) return tr("ahora_mismo");
  if (s < 3600) return RT.format(-Math.round(s / 60), "minute");
  if (s < 86400) return RT.format(-Math.round(s / 3600), "hour");
  return RT.format(-Math.round(s / 86400), "day");
}

// ---------------- iconos ----------------
const G = "#78858F", CL = "#81D4FA", AZ = "#29B6F6";
const ICO = {
  atras: '<svg viewBox="0 0 48 48" class="l" style="stroke-width:4"><path d="M37,24 H12 M23,13 L12,24 L23,35"/></svg>',
  cerrar: '<svg viewBox="0 0 24 24" class="l" style="stroke-width:2.4"><path d="M6 6l12 12M18 6L6 18"/></svg>',
  buscar: '<svg viewBox="0 0 48 48" aria-hidden="true"><line x1="29" y1="29" x2="39" y2="39" stroke="#78858F" stroke-width="5" stroke-linecap="round"/><circle cx="21" cy="21" r="11" fill="#FFFFFF" stroke="#78858F" stroke-width="3.4"/><path d="M15.5,19 a6,6 0 0 1 5,-4.5" fill="none" stroke="#81D4FA" stroke-width="2.8" stroke-linecap="round"/></svg>',
  mas: '<svg viewBox="0 0 24 24"><circle cx="12" cy="5" r="2" fill="currentColor"/><circle cx="12" cy="12" r="2" fill="currentColor"/><circle cx="12" cy="19" r="2" fill="currentColor"/></svg>',
  ajustes: '<svg viewBox="0 0 48 48" aria-hidden="true"><path d="M38.6,20.4 L43.3,21.3 L43.3,26.7 L38.6,27.6 L36.9,31.7 L39.6,35.7 L35.7,39.6 L31.7,36.9 L27.6,38.6 L26.7,43.3 L21.3,43.3 L20.4,38.6 L16.3,36.9 L12.3,39.6 L8.4,35.7 L11.1,31.7 L9.4,27.6 L4.7,26.7 L4.7,21.3 L9.4,20.4 L11.1,16.3 L8.4,12.3 L12.3,8.4 L16.3,11.1 L20.4,9.4 L21.3,4.7 L26.7,4.7 L27.6,9.4 L31.7,11.1 L35.7,8.4 L39.6,12.3 L36.9,16.3 Z" fill="#FFFFFF" stroke="#78858F" stroke-width="3.2" stroke-linejoin="round"/><circle cx="24" cy="24" r="6" fill="none" stroke="#81D4FA" stroke-width="3.2"/></svg>',
  copiar: '<svg viewBox="0 0 24 24" class="l"><rect x="8" y="8" width="12" height="13" rx="2"/><path d="M16 8V5a2 2 0 0 0-2-2H6a2 2 0 0 0-2 2v10a2 2 0 0 0 2 2h2"/></svg>',
  mover: '<svg viewBox="0 0 24 24" class="l"><path d="M3 7.5A1.5 1.5 0 0 1 4.5 6H9l2 2h8.5A1.5 1.5 0 0 1 21 9.5v8a1.5 1.5 0 0 1-1.5 1.5h-15A1.5 1.5 0 0 1 3 17.5z"/><path d="M9 13.5h6M12.5 11l2.5 2.5-2.5 2.5"/></svg>',
  compartir: '<svg viewBox="0 0 24 24" class="l"><circle cx="18" cy="5.5" r="2.5"/><circle cx="6" cy="12" r="2.5"/><circle cx="18" cy="18.5" r="2.5"/><path d="M8.2 10.8l7.6-4.1M8.2 13.2l7.6 4.1"/></svg>',
  borrar: '<svg viewBox="0 0 24 24" class="l"><path d="M4 7h16M10 11v6M14 11v6M6 7l1 12a2 2 0 0 0 2 2h6a2 2 0 0 0 2-2l1-12M9 7V4h6v3"/></svg>',
  renombrar: '<svg viewBox="0 0 24 24" class="l"><path d="M4 20h4L19 9l-4-4L4 16z"/><path d="M13.5 6.5l4 4"/></svg>',
  info: '<svg viewBox="0 0 24 24" class="l"><circle cx="12" cy="12" r="9"/><path d="M12 11v6M12 7.5h.01"/></svg>',
  comprimir: '<svg viewBox="0 0 24 24" class="l"><rect x="5" y="3" width="14" height="18" rx="2"/><path d="M11 3v2h2v2h-2v2h2v2h-2v2"/><rect x="10" y="15" width="4" height="3" rx="1"/></svg>',
  extraer: '<svg viewBox="0 0 24 24" class="l"><path d="M3 7.5A1.5 1.5 0 0 1 4.5 6H9l2 2h8.5A1.5 1.5 0 0 1 21 9.5v8a1.5 1.5 0 0 1-1.5 1.5h-15A1.5 1.5 0 0 1 3 17.5z"/><path d="M12 11v5M9.5 13.5L12 16l2.5-2.5"/></svg>',
  abrirCon: '<svg viewBox="0 0 24 24" class="l"><path d="M14 4h6v6M20 4l-9 9"/><path d="M18 14v4a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2V8a2 2 0 0 1 2-2h4"/></svg>',
  abrir: '<svg viewBox="0 0 24 24" class="l"><path d="M5 12h14M13 6l6 6-6 6"/></svg>',
  fav: '<svg viewBox="0 0 24 24" class="l"><path d="M12 3.5l2.6 5.3 5.9.9-4.3 4.1 1 5.8L12 16.9l-5.2 2.7 1-5.8L3.5 9.7l5.9-.9z"/></svg>',
  favSi: '<svg viewBox="0 0 24 24" class="l"><path d="M12 3.5l2.6 5.3 5.9.9-4.3 4.1 1 5.8L12 16.9l-5.2 2.7 1-5.8L3.5 9.7l5.9-.9z" fill="currentColor"/></svg>',
  carpetaNueva: '<svg viewBox="0 0 24 24" class="l"><path d="M3 7.5A1.5 1.5 0 0 1 4.5 6H9l2 2h8.5A1.5 1.5 0 0 1 21 9.5v8a1.5 1.5 0 0 1-1.5 1.5h-15A1.5 1.5 0 0 1 3 17.5z"/><path d="M12 11v5M9.5 13.5h5"/></svg>',
  archivoNuevo: '<svg viewBox="0 0 24 24" class="l"><path d="M14 3H7a2 2 0 0 0-2 2v14a2 2 0 0 0 2 2h10a2 2 0 0 0 2-2V8z"/><path d="M14 3v5h5M12 11v6M9 14h6"/></svg>',
  subir: '<svg viewBox="0 0 24 24" class="l"><path d="M12 16V4M7 9l5-5 5 5M4 15v3a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2v-3"/></svg>',
  ordenar: '<svg viewBox="0 0 24 24" class="l"><path d="M4 6h11M4 12h8M4 18h5M18 5v14M15 16l3 3 3-3"/></svg>',
  actualizar: '<svg viewBox="0 0 24 24" class="l"><path d="M20 11a8 8 0 1 0-2.3 5.7M20 4v7h-7"/></svg>',
  todo: '<svg viewBox="0 0 24 24" class="l"><rect x="3" y="3" width="18" height="18" rx="3"/><path d="M7.5 12.5l3 3 6-7"/></svg>',
  servidor: '<svg viewBox="0 0 24 24" class="l"><rect x="3" y="4" width="18" height="7" rx="2"/><rect x="3" y="13" width="18" height="7" rx="2"/><path d="M7 7.5h.01M7 16.5h.01M11 7.5h6M11 16.5h6"/></svg>',
  desconectar: '<svg viewBox="0 0 24 24" class="l"><path d="M8 12h8M5 5l14 14"/><path d="M15 7h2a5 5 0 0 1 3 9M9 17H7a5 5 0 0 1-3-9"/></svg>',
  despertar: '<svg viewBox="0 0 24 24" class="l"><path d="M7.5 6.5a8 8 0 1 0 9 0M12 3v9"/></svg>',
  editar: '<svg viewBox="0 0 24 24" class="l"><path d="M4 20h4L19 9l-4-4L4 16z"/></svg>',
  ojo: '<svg viewBox="0 0 24 24" class="l"><path d="M2 12s3.5-7 10-7 10 7 10 7-3.5 7-10 7S2 12 2 12z"/><circle cx="12" cy="12" r="3"/></svg>',
  ojoNo: '<svg viewBox="0 0 24 24" class="l"><path d="M3 3l18 18M10.6 5.1A10 10 0 0 1 12 5c6.5 0 10 7 10 7a17 17 0 0 1-3.2 4.2M6.6 6.6A17 17 0 0 0 2 12s3.5 7 10 7a9.8 9.8 0 0 0 5.4-1.6M9.9 9.9a3 3 0 0 0 4.2 4.2"/></svg>',
  pegar: '<svg viewBox="0 0 24 24" class="l"><rect x="6" y="4" width="12" height="17" rx="2"/><path d="M9 4V3h6v1M9 11h6M9 15h4"/></svg>',
  red: '<svg viewBox="0 0 24 24" class="l"><circle cx="12" cy="5" r="2.5"/><circle cx="5" cy="19" r="2.5"/><circle cx="19" cy="19" r="2.5"/><path d="M12 7.5V12M5 16.5V12h14v4.5"/></svg>',
  movil: '<svg viewBox="0 0 24 24" class="l"><rect x="6" y="2.5" width="12" height="19" rx="2.5"/><path d="M10.5 18.5h3"/></svg>',
  sincro: '<svg viewBox="0 0 24 24" class="l"><path d="M19.5 9A8 8 0 0 0 5 7.5M4.5 15A8 8 0 0 0 19 16.5"/><path d="M5 3.5v4h4M19 20.5v-4h-4"/></svg>',
  recuperar: '<svg viewBox="0 0 24 24" class="l"><path d="M9 14L4 9l5-5"/><path d="M4 9h10.5a5.5 5.5 0 0 1 0 11H11"/></svg>',
  reloj: '<svg viewBox="0 0 24 24" class="l"><circle cx="12" cy="12" r="9"/><path d="M12 7v5l3 2"/></svg>',
  papelera: '<svg viewBox="0 0 24 24" class="l" style="color:var(--acento)"><path d="M4 7h16M10 11v6M14 11v6M6 7l1 12a2 2 0 0 0 2 2h6a2 2 0 0 0 2-2l1-12M9 7V4h6v3"/></svg>',
  manoAuto: '<svg viewBox="0 0 24 24" class="l"><path d="M3 11l9-7 9 7M6 9.5V20h12V9.5"/></svg>',
  foto: '<svg viewBox="0 0 24 24" class="l"><rect x="3" y="4.5" width="18" height="15" rx="2.5"/><circle cx="15.5" cy="9.5" r="1.6"/><path d="M3.5 17l5-5.5 4 4 2.5-2.5 5.5 5"/></svg>',
};
const DOC = c => `<path d="M12,5 h17 l9,9 v26 a3,3 0 0 1 -3,3 h-23 a3,3 0 0 1 -3,-3 v-32 a3,3 0 0 1 3,-3 z" fill="#FFFFFF" stroke="${G}" stroke-width="2.6" stroke-linejoin="round"/><path d="M29,5 v7 a2,2 0 0 0 2,2 h7" fill="none" stroke="${G}" stroke-width="2.6" stroke-linejoin="round"/>${c || ""}`;
const S48 = c => `<svg viewBox="0 0 48 48" aria-hidden="true">${c}</svg>`;
const ICOT = {
  carpeta: S48(`<path d="M5,13 a3,3 0 0 1 3,-3 h10 l4,4 h18 a3,3 0 0 1 3,3 v21 a3,3 0 0 1 -3,3 h-32 a3,3 0 0 1 -3,-3 z" fill="#FFFFFF" stroke="${G}" stroke-width="2.6" stroke-linejoin="round"/><path d="M5,21 a3,3 0 0 1 3,-3 h32 a3,3 0 0 1 3,3 v17 a3,3 0 0 1 -3,3 h-32 a3,3 0 0 1 -3,-3 z" fill="${CL}" stroke="${G}" stroke-width="2.6" stroke-linejoin="round"/>`),
  imagen: S48(DOC(`<rect x="14" y="20" width="20" height="16" rx="2.5" fill="${CL}"/><path d="M15.5,34.5 l5.5,-6.5 l4,4.5 l3,-3 l4.5,5z" fill="#FFFFFF"/><circle cx="28.5" cy="24.5" r="2.2" fill="#FFFFFF"/>`)),
  video: S48(DOC(`<rect x="14" y="20" width="20" height="16" rx="2.5" fill="#F48FB1"/><path d="M21.5,24 v8 l7,-4z" fill="#FFFFFF"/>`)),
  audio: S48(DOC(`<path d="M21,33 v-11 l9,-2 v11" fill="none" stroke="#81C784" stroke-width="2.6" stroke-linejoin="round"/><circle cx="18.8" cy="33" r="2.8" fill="#81C784"/><circle cx="27.8" cy="31" r="2.8" fill="#81C784"/>`)),
  texto: S48(DOC(`<path d="M16,22 h16 M16,27 h16 M16,32 h10" stroke="${CL}" stroke-width="2.6" stroke-linecap="round"/>`)),
  codigo: S48(DOC(`<path d="M20,23 l-5,5 l5,5 M28,23 l5,5 l-5,5" fill="none" stroke="${AZ}" stroke-width="2.6" stroke-linecap="round" stroke-linejoin="round"/>`)),
  pdf: S48(DOC(`<rect x="14" y="20" width="20" height="7" rx="2" fill="#EF9A9A"/><path d="M16,31 h16 M16,35 h11" stroke="${CL}" stroke-width="2.4" stroke-linecap="round"/>`)),
  zip: S48(DOC(`<path d="M24,5 v4 M24,11 v3 M24,16 v3 M24,21 v3" stroke="#FFB74D" stroke-width="3" stroke-linecap="round"/><rect x="20.5" y="26" width="7" height="9" rx="2" fill="#FFB74D"/>`)),
  comprimido: S48(DOC(`<rect x="15" y="21" width="18" height="14" rx="2.5" fill="#FFB74D"/><path d="M15,26 h18" stroke="#FFFFFF" stroke-width="2"/>`)),
  apk: S48(DOC(`<path d="M16,33 a8,8 0 0 1 16,0z" fill="#81C784"/><circle cx="21" cy="29.5" r="1.3" fill="#FFFFFF"/><circle cx="27" cy="29.5" r="1.3" fill="#FFFFFF"/><path d="M18.5,24 l1.8,2.6 M29.5,24 l-1.8,2.6" stroke="#81C784" stroke-width="2" stroke-linecap="round"/>`)),
  doc: S48(DOC(`<path d="M16,22 h16 M16,27 h16 M16,32 h12" stroke="#64B5F6" stroke-width="2.6" stroke-linecap="round"/>`)),
  hoja: S48(DOC(`<rect x="15" y="20" width="18" height="15" rx="2" fill="none" stroke="#81C784" stroke-width="2.2"/><path d="M15,25 h18 M15,30 h18 M21,20 v15" stroke="#81C784" stroke-width="2"/>`)),
  pres: S48(DOC(`<rect x="15" y="21" width="18" height="12" rx="2" fill="#FFB74D"/><path d="M24,33 v3" stroke="#FFB74D" stroke-width="2.4"/>`)),
  otro: S48(DOC()),
  servidor: S48(`<rect x="6" y="7" width="36" height="15" rx="4" fill="#FFFFFF" stroke="${G}" stroke-width="2.6"/><rect x="6" y="26" width="36" height="15" rx="4" fill="${CL}" stroke="${G}" stroke-width="2.6"/><circle cx="13" cy="14.5" r="2.4" fill="${AZ}"/><circle cx="13" cy="33.5" r="2.4" fill="#FFFFFF"/><path d="M21,14.5 h14 M21,33.5 h14" stroke="${G}" stroke-width="2.6" stroke-linecap="round"/>`),
  movil: S48(`<rect x="12" y="4" width="24" height="40" rx="5" fill="#FFFFFF" stroke="${G}" stroke-width="2.6"/><rect x="16" y="9" width="16" height="26" rx="2" fill="${CL}"/><path d="M21.5,39.5 h5" stroke="${G}" stroke-width="2.6" stroke-linecap="round"/>`),
  sd: S48(`<path d="M15,5 h17 l6,6 v29 a3,3 0 0 1 -3,3 h-20 a3,3 0 0 1 -3,-3 v-32 a3,3 0 0 1 3,-3z" fill="#FFFFFF" stroke="${G}" stroke-width="2.6" stroke-linejoin="round"/><path d="M18,9 v7 M23,9 v7 M28,9 v7" stroke="${AZ}" stroke-width="2.6" stroke-linecap="round"/><rect x="16" y="24" width="16" height="12" rx="2" fill="${CL}"/>`),
  sincro: S48(`<rect x="5" y="5" width="38" height="38" rx="10" fill="#FFFFFF" stroke="${G}" stroke-width="2.6"/><path d="M34,19 a11,11 0 0 0 -19.5,-1.5 M14,29 a11,11 0 0 0 19.5,1.5" fill="none" stroke="${AZ}" stroke-width="3" stroke-linecap="round"/><path d="M14.5,12 v6 h6 M33.5,36 v-6 h-6" fill="none" stroke="${AZ}" stroke-width="3" stroke-linecap="round" stroke-linejoin="round"/>`),
  fav: S48(`<path d="M24,6 l5.4,11 l12.1,1.8 l-8.8,8.5 l2.1,12 l-10.8,-5.7 l-10.8,5.7 l2.1,-12 l-8.8,-8.5 l12.1,-1.8z" fill="${CL}" stroke="${G}" stroke-width="2.6" stroke-linejoin="round"/>`),
};
const ATAJO_ICO = {
  descargas: '<svg viewBox="0 0 24 24" class="l" style="color:var(--acento)"><path d="M12 4v11M7 10l5 5 5-5M4 19h16"/></svg>',
  camara: '<svg viewBox="0 0 24 24" class="l" style="color:var(--acento)"><path d="M4 8a2 2 0 0 1 2-2h2l1.5-2h5L16 6h2a2 2 0 0 1 2 2v9a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2z"/><circle cx="12" cy="12.5" r="3.5"/></svg>',
  capturas: '<svg viewBox="0 0 24 24" class="l" style="color:var(--acento)"><path d="M4 8V5a1 1 0 0 1 1-1h3M16 4h3a1 1 0 0 1 1 1v3M20 16v3a1 1 0 0 1-1 1h-3M8 20H5a1 1 0 0 1-1-1v-3"/></svg>',
  imagenes: '<svg viewBox="0 0 24 24" class="l" style="color:var(--acento)"><rect x="3" y="4" width="18" height="16" rx="2"/><path d="M4 18l5-6 4 4 3-3 4 5"/><circle cx="15.5" cy="8.5" r="1.5"/></svg>',
  documentos: '<svg viewBox="0 0 24 24" class="l" style="color:var(--acento)"><path d="M14 3H7a2 2 0 0 0-2 2v14a2 2 0 0 0 2 2h10a2 2 0 0 0 2-2V8z"/><path d="M14 3v5h5M9 13h6M9 17h4"/></svg>',
  musica: '<svg viewBox="0 0 24 24" class="l" style="color:var(--acento)"><path d="M9 18V6l10-2v12"/><circle cx="6.5" cy="18" r="2.5"/><circle cx="16.5" cy="16" r="2.5"/></svg>',
  peliculas: '<svg viewBox="0 0 24 24" class="l" style="color:var(--acento)"><rect x="3" y="5" width="18" height="14" rx="2"/><path d="M10 9.5v5l4.5-2.5z"/></svg>',
};

// ---------------- avisos y diálogos ----------------
let avisoT = 0;
function aviso(t) {
  const a = $("aviso"); a.textContent = t; a.classList.remove("fuera");
  clearTimeout(avisoT); avisoT = setTimeout(() => a.classList.add("fuera"), 3500);
}
let alCerrarDlg = null;
function abrirDlg(html, alCerrar, clase) {
  $("dlg").className = "dlg" + (clase ? " " + clase : "");
  delete $("dlg").dataset.trab;   // si no, la lista de transferencias pisa cualquier diálogo nuevo al avanzar la copia
  $("dlg").innerHTML = html; $("capa").hidden = false; alCerrarDlg = alCerrar || null;
  $("dlg").scrollTop = 0;
  ponerZoom();
}
function cerrarDlg() {
  if ($("capa").hidden) return;
  $("capa").hidden = true; $("dlg").innerHTML = ""; delete $("dlg").dataset.trab;
  const f = alCerrarDlg; alCerrarDlg = null; if (f) f();
}
$("capa").addEventListener("click", e => { if (e.target === $("capa")) cerrarDlg(); });

/** Hoja de acciones: [{t, ico, f, peligro, este}] ("-" = raya). */
function hoja(titulo, ops) {
  const h = (titulo ? `<h2>${esc(titulo)}</h2>` : "") + ops.map((o, i) => o === "-" ? '<div class="sep"></div>' :
    `<button class="op${o.peligro ? " peligro" : ""}${o.este ? " este" : ""}" data-i="${i}">${o.ico || ""}<span>${esc(o.t)}</span></button>`).join("");
  abrirDlg(h, null, "hoja");
  $("dlg").querySelectorAll(".op").forEach(b => b.onclick = () => { const o = ops[+b.dataset.i]; cerrarDlg(); o.f(); });
}

/** Compartir con una hoja propia (colores de la app) en vez de la del sistema; «Más» abre la del sistema. */
function compartir(rutas) {
  const j = JSON.stringify(rutas);
  abrirDlg(`<h2>${esc(tr("compartir"))}</h2><p>${esc(tr("cargando"))}</p>`, null, "hoja");
  pedir(p => Arc.appsCompartir(p, j), o => {
    if ($("capa").hidden || !$("dlg").classList.contains("hoja")) return;
    if (!o.ok || !o.lista.length) { cerrarDlg(); Arc.compartir(j); return; }
    const apps = o.lista.map((a, i) => `<button class="app" data-i="${i}">${a.i ? `<img src="data:image/png;base64,${a.i}" alt="">` : '<span class="sinico"></span>'}<span>${esc(a.n)}</span></button>`).join("");
    abrirDlg(`<h2>${esc(tr("compartir"))}</h2><div class="apps">${apps}</div><div class="sep"></div><button class="op" id="cmas">${ICO.mas}<span>${esc(tr("comp_mas"))}</span></button>`, null, "hoja");
    $("dlg").querySelectorAll(".app").forEach(b => b.onclick = () => { const a = o.lista[+b.dataset.i]; cerrarDlg(); Arc.compartirCon(j, a.p, a.a); });
    $("cmas").onclick = () => { cerrarDlg(); Arc.compartir(j); };
  });
}

function confirmar(titulo, texto, si, f, peligro) {
  abrirDlg(`<h2>${esc(titulo)}</h2>${texto ? `<p>${esc(texto)}</p>` : ""}<div class="acciones"><button id="cno">${tr("cancelar")}</button><button id="csi" class="${peligro ? "peligro" : "primario"}">${esc(si)}</button></div>`);
  $("cno").onclick = cerrarDlg;
  $("csi").onclick = () => { cerrarDlg(); f(); };
}

/** Pide un nombre (crear, renombrar, comprimir). selFin: hasta dónde se selecciona (sin la extensión). */
function pedirNombre(titulo, valor, boton, f) {
  abrirDlg(`<h2>${esc(titulo)}</h2><input type="text" id="nnom" autocomplete="off" autocapitalize="sentences" value="${esc(valor)}">
    <div class="error" id="nerr" hidden style="margin:10px 0 0;padding:10px"></div>
    <div class="acciones"><button id="nno">${tr("cancelar")}</button><button id="nsi" class="primario">${esc(boton)}</button></div>`);
  const i = $("nnom");
  setTimeout(() => { i.focus(); const p = valor.lastIndexOf("."); i.setSelectionRange(0, p > 0 ? p : valor.length); }, 60);
  const ok = () => {
    const v = i.value.trim();
    if (!v) return;
    if (/[\/\\:*?"<>|]/.test(v) || v === "." || v === "..") { $("nerr").textContent = tr("e_nombre_mal"); $("nerr").hidden = false; return; }
    $("nsi").disabled = true;
    f(v, msg => { $("nsi").disabled = false; $("nerr").textContent = msg; $("nerr").hidden = false; });
  };
  $("nno").onclick = cerrarDlg; $("nsi").onclick = ok;
  i.onkeydown = e => { if (e.key === "Enter") ok(); };
}

const textoError = e => { const t = tr("e_" + e); return t === "e_" + e ? tr("e_error") : t; };

// ---------------- rutas ----------------
function conexionDe(r) { const id = r.slice(6).split("/")[0]; return S.conexiones.find(c => c.id === id); }
function partesSmb(r) { const s = r.slice(6); const id = s.split("/")[0]; const resto = s.slice(id.length + 1).replace(/^\/+|\/+$/g, ""); const t = resto ? resto.split("/") : []; return { id, compartida: t[0] || "", trozos: t.slice(1) }; }
function padre(r) {
  if (r.startsWith("local:")) {
    const v = volumenDe(r);
    if (v && v.r === r) return null;
    const i = r.lastIndexOf("/"); return i > 6 ? r.slice(0, i) : null;
  }
  if (r.startsWith("smb://")) {
    const p = partesSmb(r);
    if (!p.compartida) return null;
    if (!p.trozos.length) return "smb://" + p.id + "/";
    return "smb://" + p.id + "/" + [p.compartida, ...p.trozos.slice(0, -1)].join("/");
  }
  return null;
}
const hijo = (c, n) => c.endsWith("/") ? c + n : c + "/" + n;
function volumenDe(r) {
  const vs = (S.inicio && S.inicio.volumenes) || [];
  let m = null;
  for (const v of vs) if ((r === v.r || r.startsWith(v.r + "/")) && (!m || v.r.length > m.r.length)) m = v;
  return m;
}
const nombreVol = v => v.nombre || tr("interno");
/** [{n, r}] desde la raíz hasta r. */
function migas(r) {
  const l = [];
  if (r.startsWith("local:")) {
    const v = volumenDe(r);
    const base = v ? v.r : "local:";
    l.push({ n: v ? nombreVol(v) : "/", r: v ? v.r : "local:/" });
    let ac = base;
    for (const t of r.slice(base.length).split("/").filter(Boolean)) { ac = ac + "/" + t; l.push({ n: t, r: ac }); }
  } else if (r.startsWith("smb://")) {
    const p = partesSmb(r), c = conexionDe(r);
    l.push({ n: c ? c.nombre : "Samba", r: "smb://" + p.id + "/" });
    if (p.compartida) {
      let ac = "smb://" + p.id + "/" + p.compartida; l.push({ n: p.compartida, r: ac });
      for (const t of p.trozos) { ac += "/" + t; l.push({ n: t, r: ac }); }
    }
  }
  return l;
}
const dondeTexto = r => migas(r).map(m => m.n).join(" › ");
const esRaizServidor = r => r.startsWith("smb://") && !partesSmb(r).compartida;

// ---------------- favoritos ----------------
let favoritos = LS.get("favoritos", []);
const esFav = r => favoritos.some(f => f.r === r);
function cambiarFav(r) {
  if (esFav(r)) { favoritos = favoritos.filter(f => f.r !== r); aviso(tr("fav_quitado")); }
  else { const m = migas(r); favoritos.push({ r, n: m[m.length - 1].n, d: m.length > 1 ? m[0].n : "" }); aviso(tr("fav_puesto")); }
  LS.set("favoritos", favoritos);
  if (S.vista === "inicio") pintar();
}

// ---------------- cargar ----------------
function cargarInicio() {
  try { S.inicio = JSON.parse(Arc.inicio()); } catch (e) { S.inicio = { volumenes: [], atajos: [] }; }
  try { S.conexiones = JSON.parse(Arc.conexiones()); } catch (e) { S.conexiones = []; }
  try { S.sincros = JSON.parse(Arc.sincros()); } catch (e) { S.sincros = []; }
  try { S.discos = JSON.parse(Arc.discos()); } catch (e) { S.discos = {}; }
  S.alcance = S.alcance.filter(a => a === "movil" || S.conexiones.some(c => c.id === a));
  if (!S.alcance.length) S.alcance = ["movil"];
}

function irInicio() {
  guardarScroll();
  S.vista = "inicio"; S.ruta = ""; S.sel.clear(); pararBusqueda();
  cargarInicio(); pintar(); window.scrollTo(0, 0);
}

function guardarScroll() { if (S.vista === "carpeta" && S.ruta) S.scroll[S.ruta] = window.scrollY; }

/** opc: {silencio: recargar sin vaciar la lista, volver: restaurar dónde estaba} */
function abrirCarpeta(r, opc = {}) {
  if (!opc.silencio) guardarScroll();
  const mismo = S.ruta === r && S.vista === "carpeta";
  S.vista = "carpeta"; S.ruta = r;
  if (!(opc.silencio && mismo)) pararBusqueda();   // 22-dic: refrescar por detrás no saca de la búsqueda
  if (!opc.silencio) { S.sel.clear(); S.lista = []; S.vis = []; S.espacio = null; }
  S.error = ""; S.cargando = true;
  const c = r.startsWith("smb://") ? conexionDe(r) : null;
  const durmiendo = () => c && S.despertando && S.despertando.id === c.id;
  if (durmiendo()) { S.lista = []; pintar(); return; }   // al despertar se abre sola
  S.conectando = c && !c.conectado ? c.nombre : "";
  if (!opc.silencio) { pintar(); if (!mismo && !opc.volver) window.scrollTo(0, 0); }
  pedir(p => Arc.listar(p, r), o => {
    if (S.ruta !== r || S.vista !== "carpeta") return;
    if (!o.ok && durmiendo()) { S.conectando = ""; pintar(); return; }   // la respuesta llegó tarde, ya se está despertando
    S.cargando = false; S.conectando = "";
    if (c) c.conectado = o.ok;
    if (!o.ok) { S.error = o.error; S.lista = []; }
    else {
      S.lista = o.lista; S.espacio = o.total ? [o.libre, o.total] : null;
      if (!S.busca) { const hay = new Set(S.lista.map(e => e.r)); for (const x of [...S.sel]) if (!hay.has(x)) S.sel.delete(x); }
    }
    const y = window.scrollY;
    if (S.busca) pintarCuerpo(); else pintar();   // buscando, no se rehace la cabecera: se perdería lo que se está escribiendo
    if (opc.volver && S.scroll[r] != null) window.scrollTo(0, S.scroll[r]);
    else if (opc.silencio) window.scrollTo(0, y);
  });
}
const recargar = () => {
  if (S.busca && S.busca.fin && (S.busca.texto || S.filtro)) buscar(S.busca.texto, true);   // los resultados, también al día
  if (S.vista === "carpeta") abrirCarpeta(S.ruta, { silencio: true });
  else if (S.vista === "papelera") abrirPapelera(true);
  else if (S.vista === "inicio") { cargarInicio(); pintar(); }
  else if (S.busca) pintarCuerpo();
  else pintar();
};

function subirNivel() {
  const p = padre(S.ruta);
  if (p) abrirCarpeta(p, { volver: true }); else irInicio();
}

function abrirServidor(c) { abrirCarpeta(c.compartida ? "smb://" + c.id + "/" + c.compartida : "smb://" + c.id + "/"); }

// ---------------- ordenar ----------------
function ordenar(l) {
  const o = cfg.orden;
  const por = {
    nombre: (a, b) => COL.compare(a.n, b.n),
    fecha: (a, b) => (a.f - b.f) || COL.compare(a.n, b.n),
    tam: (a, b) => (a.s - b.s) || COL.compare(a.n, b.n),
    tipo: (a, b) => COL.compare(ext(a.n), ext(b.n)) || COL.compare(a.n, b.n),
  }[o.por] || ((a, b) => COL.compare(a.n, b.n));
  return l.slice().sort((a, b) => {
    if (cfg.carpetasPrimero && a.d !== b.d) return a.d ? -1 : 1;
    const r = por(a, b);
    return o.inv ? -r : r;
  });
}

// ---------------- pintar ----------------
function pintar() { pintarCab(); pintarCuerpo(); pintarTbar(); pintarAbajo(); pintarFab(); }

function pintarCab() {
  const cab = $("cab");
  cab.classList.toggle("selmodo", S.sel.size > 0);
  if (S.sel.size > 0) {
    const uno = S.sel.size === 1;
    cab.innerHTML = `<button class="icono" id="hsalir" aria-label="${tr("cerrar")}">${ICO.cerrar}</button><h1><span>${S.sel.size}</span></h1>
      <button class="icono" id="hcopiar" aria-label="${tr("copiar")}">${ICO.copiar}</button>
      <button class="icono" id="hmover" aria-label="${tr("mover")}">${ICO.mover}</button>
      ${[...S.sel].some(r => (S.lista.find(e => e.r === r) || (S.busca && S.busca.res.find(e => e.r === r)) || {}).d) ? "" : `<button class="icono" id="hcomp" aria-label="${tr("compartir")}">${ICO.compartir}</button>`}
      <button class="icono" id="hborrar" aria-label="${tr("borrar")}">${ICO.borrar}</button>
      <button class="icono" id="hmas" aria-label="${tr("mas")}">${ICO.mas}</button>`;
    $("hsalir").onclick = () => { S.sel.clear(); pintar(); };
    $("hcopiar").onclick = () => ponerPorta("copiar", [...S.sel]);
    $("hmover").onclick = () => ponerPorta("mover", [...S.sel]);
    if ($("hcomp")) $("hcomp").onclick = () => compartir([...S.sel]);
    $("hborrar").onclick = () => pedirBorrar([...S.sel]);
    $("hmas").onclick = menuSeleccion;
    void uno;
    return;
  }
  if (S.vista === "inicio") {
    cab.innerHTML = `<h1><img src="/logo.svg" alt=""><span>${tr("app_corto")}</span></h1><button class="icono" id="hbuscar" aria-label="${tr("buscar_todo")}">${ICO.buscar}</button><button class="icono" id="hajus" aria-label="${tr("ajustes")}">${ICO.ajustes}</button>`;
    $("hajus").onclick = abrirAjustes;
    $("hbuscar").onclick = abrirBuscarTodo;
    return;
  }
  if (S.vista === "recientes" || S.vista === "papelera") {
    cab.innerHTML = `<button class="icono" id="hatras" aria-label="${tr("volver")}">${ICO.atras}</button><h1><span>${tr(S.vista)}</span></h1>` +
      (S.vista === "recientes" && recientes.length ? `<button class="icono" id="hmas" aria-label="${tr("mas")}">${ICO.mas}</button>` : "") +
      (S.vista === "papelera" ? `<button class="icono" id="hact" aria-label="${tr("actualizar")}">${ICO.actualizar}</button>` : "");
    $("hatras").onclick = irInicio;
    if ($("hmas")) $("hmas").onclick = () => hoja("", [{ t: tr("rec_vaciar"), ico: ICO.borrar, peligro: true, f: () => { recientes = []; LS.set("recientes", recientes); pintar(); } }]);
    if ($("hact")) $("hact").onclick = () => abrirPapelera(true);
    return;
  }
  if (S.busca) {
    const ph = S.busca.global ? tr("buscar_ph") : tr("buscar_en", migas(S.ruta).slice(-1)[0].n);
    cab.innerHTML = `<button class="icono" id="hatras" aria-label="${tr("volver")}">${ICO.atras}</button><input class="busq" id="hbusq" type="search" enterkeyhint="search" autocomplete="off" placeholder="${esc(ph)}" value="${esc(S.busca.texto)}">`;
    $("hatras").onclick = () => { if (S.busca.global) irInicio(); else { pararBusqueda(); pintar(); } };
    const i = $("hbusq");
    let t = 0;
    i.oninput = () => { clearTimeout(t); t = setTimeout(() => buscar(i.value), 450); };
    i.onkeydown = e => { if (e.key === "Enter") { clearTimeout(t); buscar(i.value); i.blur(); } };
    if (!S.busca.texto && !S.filtro) setTimeout(() => i.focus(), 50);
    return;
  }
  const m = migas(S.ruta);
  cab.innerHTML = `<button class="icono" id="hatras" aria-label="${tr("volver")}">${ICO.atras}</button><h1><span>${esc(m[m.length - 1].n)}</span></h1>
    ${esRaizServidor(S.ruta) ? "" : `<button class="icono" id="hbuscar" aria-label="${tr("buscar")}">${ICO.buscar}</button>`}
    <button class="icono" id="hmas" aria-label="${tr("mas")}">${ICO.mas}</button>`;
  $("hatras").onclick = subirNivel;
  if ($("hbuscar")) $("hbuscar").onclick = () => { S.busca = { texto: "", res: [], fin: true, vistas: 0, p: 0 }; S.sel.clear(); pintar(); if (S.filtro) buscar(""); };
  $("hmas").onclick = menuCarpeta;
}

function pintarCuerpo() {
  const c = $("cuerpo");
  document.body.classList.toggle("selm", S.sel.size > 0);
  document.body.classList.toggle("cuad", cfg.vista === "cuadricula" && S.vista === "carpeta");
  if (S.vista === "inicio") { c.innerHTML = htmlInicio(); enlazarInicio(); return; }
  if (S.vista === "recientes") {
    S.vis = recientes;
    c.innerHTML = recientes.length ? '<div id="lista">' + recientes.map((e, i) => htmlItem(e, i, true)).join("") + "</div>" : `<p class="vacio">${tr("rec_vacio")}</p>`;
    enlazarLista(); return;
  }
  if (S.vista === "papelera") { c.innerHTML = htmlPapelera(); enlazarPapelera(); return; }
  let h = "";
  if (S.busca && S.busca.global) h += htmlAlcance();
  else {
    const m = migas(S.ruta);
    h += '<div class="migas" id="migas">' + m.map((x, i) => (i ? "<i>›</i>" : "") + `<button data-r="${esc(x.r)}" class="${i === m.length - 1 ? "ultima" : ""}">${esc(x.n)}</button>`).join("") + "</div>";
  }
  if (!esRaizServidor(S.ruta)) h += htmlFiltros();
  if (S.busca && (S.busca.texto || S.busca.res.length || S.filtro || S.busca.global)) {
    const b = S.busca;
    if (!b.texto && !S.filtro && !b.res.length) {
      S.vis = [];
      h += `<p class="vacio">${tr("busca_elige")}</p>`;
    } else {
      S.vis = b.res.slice(0, MAXRES);
      h += `<div class="res-busca">${b.fin ? tr("busca_fin", b.res.length) : tr("busca_va", b.res.length, b.vistas)}${b.res.length > MAXRES ? " " + tr("busca_muchos", MAXRES) : ""}</div>`;
      h += '<div id="lista">' + S.vis.map((e, i) => htmlItem(e, i, true)).join("") + "</div>";
      if (b.fin && !b.res.length) h += `<p class="vacio">${tr(S.filtro && !b.texto ? "filtro_nada_busca" : "busca_nada")}</p>`;
    }
    c.innerHTML = h; enlazarLista(); desplazarMigas(); enlazarFiltros(); enlazarAlcance(); return;
  }
  if (S.espacio && !S.error) h += `<div class="espacio">${tr("libre_de", tam(S.espacio[0]), tam(S.espacio[1]))}</div>`;
  if (S.cargando && !S.lista.length) {
    h += `<div class="cargando">${S.despertando && S.ruta.startsWith("smb://" + S.despertando.id) ? `<span data-desp>${tr("despertando", quedanDesp())}</span>` : S.conectando ? tr("conectando", esc(S.conectando)) : tr("cargando")}</div>`;
  } else if (S.error) {
    h += htmlError();
  } else {
    const visibles = S.lista.filter(e => cfg.ocultos || !e.h);
    S.vis = ordenar(visibles.filter(pasaFiltro));
    if (!S.vis.length) h += `<p class="vacio">${visibles.length ? tr("filtro_nada") : S.lista.length ? tr("vacia_ocultos", S.lista.length) : esRaizServidor(S.ruta) ? tr("sin_compartidas") : tr("vacia")}</p>`;
    else if (S.filtro && !S.vis.some(e => !e.d)) h += `<p class="res-busca">${tr("filtro_dentro")}</p>`;
    h += '<div id="lista">' + S.vis.map((e, i) => htmlItem(e, i, false)).join("") + "</div>";
  }
  c.innerHTML = h;
  enlazarLista(); enlazarError(); desplazarMigas(); enlazarFiltros();
}

// ---------------- filtros por tipo y dónde buscar ----------------
function htmlFiltros() {
  return '<div class="filtros" id="filtros">' + [["", tr("ft_todo")], ...Object.keys(FILTROS).map(k => [k, tr("ft_" + k)])]
    .map(([k, x]) => `<button data-ft="${k}" class="${S.filtro === k ? "este" : ""}">${esc(x)}</button>`).join("") + "</div>";
}
function enlazarFiltros() {
  const f = $("filtros"); if (!f) return;
  f.scrollLeft = S.filtrosX; f.onscroll = () => { S.filtrosX = f.scrollLeft; };
  f.querySelectorAll("[data-ft]").forEach(b => b.onclick = () => {
    if (S.filtro === b.dataset.ft) return;
    S.filtro = b.dataset.ft;
    if (S.sel.size) { S.sel.clear(); pintar(); }   // lo elegido puede dejar de verse: no se copia ni se borra a ciegas
    if (S.busca) buscar(S.busca.texto); else pintarCuerpo();
  });
}
function htmlAlcance() {
  const ops = [["movil", tr("este_movil")], ...S.conexiones.map(c => [c.id, c.nombre])];
  return '<div class="filtros alc" id="alcance">' + ops.map(([k, x]) => `<button data-al="${esc(k)}" class="${S.alcance.includes(k) ? "este" : ""}">${esc(x)}</button>`).join("") + "</div>";
}
function enlazarAlcance() {
  const a = $("alcance"); if (!a) return;
  a.querySelectorAll("[data-al]").forEach(b => b.onclick = () => {
    const k = b.dataset.al;
    if (S.alcance.includes(k)) { if (S.alcance.length === 1) return; S.alcance = S.alcance.filter(x => x !== k); }
    else S.alcance.push(k);
    buscar(S.busca.texto);
  });
}

function desplazarMigas() { const m = $("migas"); if (m) { m.scrollLeft = m.scrollWidth; m.querySelectorAll("button").forEach(b => b.onclick = () => { if (b.dataset.r !== S.ruta) abrirCarpeta(b.dataset.r); }); } }

function htmlItem(e, i, conDonde, subTxt) {
  const t = tipoDe(e);
  let sub;
  if (subTxt) sub = esc(subTxt);
  else if (conDonde) sub = esc(dondeTexto(padre(e.r) || e.r));
  else if (e.d) sub = esRaizServidor(S.ruta) ? tr("compartida") : (e.f ? fecha(e.f) : tr("carpeta"));
  else if (cfg.vista === "cuadricula") sub = tam(e.s);   // en cuadrícula no cabe la fecha
  else sub = tam(e.s) + (e.f ? " · " + fecha(e.f) : "");
  const mini = conMini(e) ? `<img loading="lazy" decoding="async" alt="" src="/mini?r=${encodeURIComponent(e.r)}&f=${e.f}" onerror="this.remove()">` : "";
  return `<div class="it${S.sel.has(e.r) ? " sel" : ""}${e.h ? " oc" : ""}" data-i="${i}"><span class="marca"></span><div class="ic">${ICOT[t] || ICOT.otro}${mini}</div>` +
    `<div class="tx"><b>${esc(e.n)}</b><small>${sub}</small></div><button class="icono mas" aria-label="${tr("mas")}">${ICO.mas}</button></div>`;
}

function htmlError() {
  const c = S.ruta.startsWith("smb://") ? conexionDe(S.ruta) : null;
  let b = `<button id="ereint">${tr("reintentar")}</button>`;
  if (c && S.error === "no_responde" && c.mac) b += `<button class="primario" id="edesp">${tr("despertar")}</button>`;
  if (c && ["clave_mal", "cuenta_mal", "falta_host", "no_compartida", "version_smb", "sin_cifrado", "host_mal", "sin_lista", "sin_permiso"].includes(S.error)) b += `<button id="ecamb">${tr("cambiar_datos")}</button>`;
  if (!c && S.error === "sin_permiso") b += `<button class="primario" id="eperm">${tr("dar_permiso")}</button>`;
  let txt = textoError(S.error);
  if (c && S.error === "no_responde") txt = tr("e_no_responde_srv", c.nombre) + (c.mac ? " " + tr("e_puede_despertar") : "");
  return `<div class="error"><p>${esc(txt)}</p><div class="botones">${b}</div></div>`;
}
function enlazarError() {
  if ($("ereint")) $("ereint").onclick = () => abrirCarpeta(S.ruta);
  if ($("edesp")) $("edesp").onclick = () => despertar(conexionDe(S.ruta), true);
  if ($("ecamb")) $("ecamb").onclick = () => dlgServidor(conexionDe(S.ruta));
  if ($("eperm")) $("eperm").onclick = () => Arc.pedirPermiso();
}

// La cuenta atrás la lleva la página con su reloj (un segundo cada vez), no el número que manda el móvil en cada
// comprobación: esas vueltas tardan distinto y el número iba a saltos.
const ESPERA_DESPERTAR = 120;
let relojDesp = 0;
function quedanDesp() { return S.despertando ? Math.max(0, Math.ceil((S.despertando.fin - Date.now()) / 1000)) : 0; }
function pintarCuentaDesp() {
  document.querySelectorAll("[data-desp]").forEach(e => { e.textContent = tr("despertando", quedanDesp()); });
}
function despertar(c, abrirAlFinal) {
  if (!c) return;
  const enMarcha = S.despertando && S.despertando.id === c.id;
  if (enMarcha) S.despertando.abrir = S.despertando.abrir || abrirAlFinal;
  else S.despertando = { id: c.id, fin: Date.now() + ESPERA_DESPERTAR * 1000, abrir: abrirAlFinal };
  if (S.vista === "carpeta" && S.ruta.startsWith("smb://" + c.id)) { S.error = ""; S.cargando = true; S.lista = []; pintar(); }
  else if (S.vista === "carpeta") aviso(tr("despertando", quedanDesp()));
  else pintarCuerpo();
  if (enMarcha) return;   // ya hay una espera en marcha: no se lanza otra encima
  clearInterval(relojDesp);
  relojDesp = setInterval(pintarCuentaDesp, 1000);
  pedir(p => Arc.despertar(p, c.id), o => {
    if (o.fase === "espera") return;
    const mio = S.despertando && S.despertando.id === c.id, abrir = mio && S.despertando.abrir;
    if (mio) { S.despertando = null; clearInterval(relojDesp); }
    const aqui = S.vista === "carpeta" && S.ruta.startsWith("smb://" + c.id);
    if (o.ok) { aviso(tr("despierto", c.nombre)); if (aqui) abrirCarpeta(S.ruta, { silencio: true }); else if (abrir) abrirCarpeta("smb://" + c.id + "/"); else if (S.vista === "inicio") pintarCuerpo(); }
    else { aviso(textoError(o.error)); if (aqui) { S.cargando = false; S.error = o.error === "no_despierta" ? "no_despierta" : "no_responde"; pintar(); } else if (S.vista === "inicio") pintarCuerpo(); }
  });
}

// ---------------- inicio ----------------
function htmlInicio() {
  const I = S.inicio || { volumenes: [], atajos: [] };
  let h = "";
  let permiso = true; try { permiso = Arc.permiso(); } catch (e) {}
  if (S.recibir) h += `<p class="res-busca" style="margin-top:4px">${tr("recibir_elige")}</p>`;
  h += `<h2 class="sec">${ICO.movil}<span>${tr("este_movil")}</span></h2>`;
  if (!permiso) h += `<div class="permiso"><p>${tr("permiso_txt")}</p><button class="primario" id="iperm">${tr("dar_permiso")}</button></div>`;
  else {
    for (const v of I.volumenes) {
      const usado = v.total > 0 ? Math.round((1 - v.libre / v.total) * 100) : 0;
      h += `<button class="tarj" data-r="${esc(v.r)}"><span class="tic">${v.quitable ? ICOT.sd : ICOT.movil}</span><span class="ttx"><b>${esc(nombreVol(v))}</b>` +
        `<small>${v.total > 0 ? tr("libre_de", tam(v.libre), tam(v.total)) : ""}</small><span class="barra"><div style="width:${usado}%"></div></span></span></button>`;
    }
    if (I.atajos.length) h += '<div class="atajos">' + I.atajos.map(a => `<button data-r="${esc(a.r)}">${ATAJO_ICO[a.clave] || ""}<span>${tr("at_" + a.clave)}</span></button>`).join("") + "</div>";
  }
  if (recientes.length) {
    h += `<h2 class="sec">${ICO.reloj}<span>${tr("recientes")}</span><button class="secb" id="irec">${tr("rec_todos")}</button></h2>`;
    recientes.slice(0, 3).forEach((e, i) => {
      h += `<div class="tarj" data-ri="${i}" role="button"><span class="tic">${ICOT[tipoDe(e)] || ICOT.otro}</span><span class="ttx"><b>${esc(e.n)}</b><small>${esc(dondeTexto(padre(e.r) || e.r))}</small></span></div>`;
    });
  }
  h += `<h2 class="sec">${ICO.red}<span>${tr("servidores")}</span></h2>`;
  if (!S.conexiones.length) h += `<p class="vacio" style="margin:6px 12px 12px">${tr("sin_servidores")}</p>`;
  for (const c of S.conexiones) {
    const desp = S.despertando && S.despertando.id === c.id;
    h += `<div class="tarj" data-c="${esc(c.id)}" role="button"><span class="tic">${ICOT.servidor}</span><span class="ttx"><b>${esc(c.nombre)}${c.conectado ? `<span class="chip on">${tr("conectado")}</span>` : ""}</b>` +
      `<small${desp ? " data-desp" : ""}>${desp ? tr("despertando", quedanDesp()) : esc(c.host + (c.compartida ? " › " + c.compartida : ""))}</small>${htmlDiscos(c)}</span><button class="icono" data-cm="${esc(c.id)}" aria-label="${tr("mas")}">${ICO.mas}</button></div>`;
  }
  if (S.sincros.length) {
    h += `<h2 class="sec">${ICO.sincro}<span>${tr("sincronizar")}</span></h2>`;
    for (const s of S.sincros) {
      const est = s.error ? tr("sin_error", textoError(s.error)) : s.ultima ? tr("sin_ultima", fecha(s.ultima), s.copiados) : tr("sin_nunca");
      h += `<div class="tarj" data-s="${esc(s.id)}" role="button"><span class="tic">${ICOT.sincro}</span><span class="ttx"><b>${esc(s.origen.split("/").pop())}</b>` +
        `<small>→ ${esc(dondeTexto(s.destino))}</small><small>${esc((s.auto ? tr("sin_auto") : tr("sin_a_mano")) + (s.sinFotos ? " · " + tr("sin_sin_fotos_c") : "") + " · " + est)}</small></span>` +
        `<button class="icono" data-sm="${esc(s.id)}" aria-label="${tr("mas")}">${ICO.mas}</button></div>`;
    }
  }
  if (favoritos.length) {
    h += `<h2 class="sec">${ICO.fav}<span>${tr("favoritos")}</span></h2>`;
    for (const f of favoritos) h += `<div class="tarj" data-f="${esc(f.r)}" role="button"><span class="tic">${ICOT.fav}</span><span class="ttx"><b>${esc(f.n)}</b><small>${esc(f.d || "")}</small></span><button class="icono" data-fm="${esc(f.r)}" aria-label="${tr("mas")}">${ICO.mas}</button></div>`;
  }
  h += `<div class="atajos" style="margin-top:18px"><button id="ipap">${ICO.papelera}<span>${tr("papelera")}</span></button></div>`;
  return h;
}

/** Discos del servidor con lo último visto («visto hace 3 horas»). */
function htmlDiscos(c) {
  const ds = S.discos[c.id] || [];
  if (!ds.length) return "";
  const ultimo = Math.max(...ds.map(d => d.cuando));
  return '<span class="discos">' + ds.map(d => {
    const usado = d.total > 0 ? Math.round((1 - d.libre / d.total) * 100) : 0;
    return `<span class="disco${usado >= 90 ? " llena" : ""}"><span class="dt"><span>${esc(d.n)}</span><span>${tr("libre_de", tam(d.libre), tam(d.total))}</span></span><span class="barra"><div style="width:${usado}%"></div></span></span>`;
  }).join("") + `</span><small class="visto">${esc(tr("visto", hace(ultimo)))}</small>`;
}
function enlazarInicio() {
  const c = $("cuerpo");
  if ($("iperm")) $("iperm").onclick = () => Arc.pedirPermiso();
  c.querySelectorAll("[data-r]").forEach(b => b.onclick = () => abrirCarpeta(b.dataset.r));
  c.querySelectorAll("[data-c]").forEach(b => b.onclick = e => { if (e.target.closest("[data-cm]")) return; const x = S.conexiones.find(k => k.id === b.dataset.c); if (x) abrirServidor(x); });
  c.querySelectorAll("[data-cm]").forEach(b => b.onclick = () => menuServidor(S.conexiones.find(k => k.id === b.dataset.cm)));
  c.querySelectorAll("[data-f]").forEach(b => b.onclick = e => { if (e.target.closest("[data-fm]")) return; abrirCarpeta(b.dataset.f); });
  c.querySelectorAll("[data-ri]").forEach(b => b.onclick = () => { const e = recientes[+b.dataset.ri]; if (e) abrirEntrada(e); });
  c.querySelectorAll("[data-s]").forEach(b => b.onclick = () => menuSincro(S.sincros.find(s => s.id === b.dataset.s)));
  if ($("irec")) $("irec").onclick = () => abrirVista("recientes");
  if ($("ipap")) $("ipap").onclick = () => abrirPapelera();
  c.querySelectorAll("[data-fm]").forEach(b => b.onclick = () => {
    const r = b.dataset.fm, i = favoritos.findIndex(f => f.r === r);
    hoja(favoritos[i].n, [
      { t: tr("abrir"), ico: ICO.abrir, f: () => abrirCarpeta(r) },
      ...(i > 0 ? [{ t: tr("subir_arriba"), ico: ICO.subir, f: () => { favoritos.splice(i - 1, 0, favoritos.splice(i, 1)[0]); LS.set("favoritos", favoritos); pintar(); } }] : []),
      { t: tr("fav_quitar"), ico: ICO.fav, peligro: true, f: () => cambiarFav(r) },
    ]);
  });
}

function menuServidor(c) {
  if (!c) return;
  const ops = [{ t: tr("abrir"), ico: ICO.abrir, f: () => abrirServidor(c) }];
  if (c.compartida) ops.push({ t: tr("ver_compartidas"), ico: ICO.servidor, f: () => abrirCarpeta("smb://" + c.id + "/") });
  ops.push({ t: tr("cambiar"), ico: ICO.editar, f: () => dlgServidor(c) });
  if (c.mac) ops.push({ t: tr("despertar"), ico: ICO.despertar, f: () => despertar(c, false) });
  ops.push({ t: tr("discos_act"), ico: ICO.actualizar, f: () => {
    aviso(tr("conectando", c.nombre));
    pedir(p => Arc.actualizarDiscos(p, c.id), o => { if (!o.ok) aviso(textoError(o.error)); else aviso(tr("discos_hecho")); cargarInicio(); if (S.vista === "inicio") pintar(); });
  } });
  if (c.conectado) {
    ops.push({ t: tr("info_servidor"), ico: ICO.info, f: () => infoServidor(c) });
    ops.push({ t: tr("desconectar"), ico: ICO.desconectar, f: () => { Arc.desconectar(c.id); c.conectado = false; pintar(); } });
  }
  const i = S.conexiones.indexOf(c);
  if (i > 0) ops.push({ t: tr("subir_arriba"), ico: ICO.subir, f: () => { const l = S.conexiones.map(x => x.id); l.splice(i - 1, 0, l.splice(i, 1)[0]); Arc.ordenarConexiones(JSON.stringify(l)); cargarInicio(); pintar(); } });
  ops.push("-", { t: tr("borrar"), ico: ICO.borrar, peligro: true, f: () => confirmar(tr("borrar_srv_q", c.nombre), tr("borrar_srv_txt"), tr("borrar"), () => { borrarServidor(c); pintar(); }, true) });
  hoja(c.nombre, ops);
}

/** Quita el servidor y lo suyo de favoritos y recientes (si no, quedaban apuntando a un servidor que ya no está). */
function borrarServidor(c) {
  Arc.borrarConexion(c.id);
  const suyo = x => x.r.startsWith("smb://" + c.id + "/");
  favoritos = favoritos.filter(f => !suyo(f)); LS.set("favoritos", favoritos);
  recientes = recientes.filter(x => !suyo(x)); LS.set("recientes", recientes);
  cargarInicio();
}

function infoServidor(c) {
  let e = null; try { const t = Arc.estadoSmb(c.id); e = t ? JSON.parse(t) : null; } catch (x) {}
  const fila = (a, b) => `<div><dt>${esc(a)}</dt><dd>${esc(b)}</dd></div>`;
  let h = `<h2>${esc(c.nombre)}</h2>`;
  if (!e) h += `<p>${tr("no_conectado")}</p>`;
  else h += `<dl class="datos">${fila(tr("i_direccion"), e.host)}${fila(tr("i_smb"), "SMB " + e.smb)}${fila(tr("i_cifrado"), e.cifrado ? tr("si") : tr("no"))}` +
    `${fila(tr("i_firma"), e.firma ? tr("si") : tr("no"))}${e.invitado ? fila(tr("i_usuario"), tr("invitado")) : c.usuario ? fila(tr("i_usuario"), c.usuario) : ""}</dl>`;
  h += `<div class="acciones"><button class="primario" id="icerrar">${tr("cerrar")}</button></div>`;
  abrirDlg(h); $("icerrar").onclick = cerrarDlg;
}

// ---------------- lista: tocar, mantener pulsado ----------------
let lp = null;
function enlazarLista() {
  const l = $("lista"); if (!l) return;
  l.onpointerdown = e => {
    const it = e.target.closest(".it"); if (!it || e.target.closest("button")) return;
    if (lp) clearTimeout(lp.t);
    lp = { x: e.clientX, y: e.clientY, hecho: false, t: setTimeout(() => { lp.hecho = true; try { navigator.vibrate(18); } catch (x) {} alLargo(+it.dataset.i); }, 480) };
  };
  l.onpointermove = e => { if (lp && !lp.hecho && Math.hypot(e.clientX - lp.x, e.clientY - lp.y) > 10) { clearTimeout(lp.t); lp = null; } };
  l.onpointerup = l.onpointercancel = () => { if (lp && !lp.hecho) clearTimeout(lp.t); };
  l.oncontextmenu = e => e.preventDefault();
  l.onclick = e => {
    const it = e.target.closest(".it"); if (!it) return;
    if (lp && lp.hecho) { lp = null; return; }
    lp = null;
    const i = +it.dataset.i, en = S.vis[i]; if (!en) return;
    if (S.vista === "papelera") { menuPapelera(en); return; }
    if (e.target.closest("button.mas")) { menuItem(en); return; }
    if (S.sel.size) { alternar(en); return; }
    abrirEntrada(en, i);
  };
}
function alternar(e) { if (S.sel.has(e.r)) S.sel.delete(e.r); else S.sel.add(e.r); pintarCab(); pintarSeleccion(); pintarFab(); }
function pintarSeleccion() {
  document.body.classList.toggle("selm", S.sel.size > 0);
  document.querySelectorAll("#lista .it").forEach(it => { const e = S.vis[+it.dataset.i]; it.classList.toggle("sel", !!e && S.sel.has(e.r)); });
}
function alLargo(i) {
  const e = S.vis[i]; if (!e) return;
  if (S.vista === "papelera") { menuPapelera(e); return; }
  if (esRaizServidor(S.ruta) && !S.busca) { menuItem(e); return; }
  alternar(e);
}

function abrirEntrada(e) {
  if (e.d) { abrirCarpeta(e.r); return; }
  if (S.recibir) { aviso(tr("recibir_elige")); return; }
  apuntarReciente(e);
  if (verEnVisor(e)) { let l = S.vis.filter(verEnVisor); if (!l.some(x => x.r === e.r)) l = [e]; abrirVisor(l, e.r); return; }
  if (verComoTexto(e) && e.s <= 2 * 1024 * 1024) { abrirTexto(e); return; }
  if (ext(e.n) === "zip") {
    hoja(e.n, [
      { t: tr("extraer_aqui"), ico: ICO.extraer, f: () => extraer(e) },
      { t: tr("abrir_con"), ico: ICO.abrirCon, f: () => Arc.abrir(e.r, true) },
    ]);
    return;
  }
  Arc.abrir(e.r, false);
}

function entradaDe(r) { return S.vis.find(e => e.r === r) || S.lista.find(e => e.r === r) || (S.busca && S.busca.res.find(e => e.r === r)) || recientes.find(e => e.r === r); }

function menuItem(e) {
  // una carpeta compartida en la lista del servidor: no se copia, mueve, renombra ni borra desde aquí
  const raizSrv = e.r.startsWith("smb://") && partesSmb(e.r).trozos.length === 0;
  const ops = [];
  if (e.d) ops.push({ t: tr("abrir"), ico: ICO.abrir, f: () => abrirCarpeta(e.r) });
  else {
    ops.push({ t: tr("abrir_con"), ico: ICO.abrirCon, f: () => Arc.abrir(e.r, true) });
    ops.push({ t: tr("compartir"), ico: ICO.compartir, f: () => compartir([e.r]) });
  }
  if (!raizSrv) {
    ops.push({ t: tr("copiar"), ico: ICO.copiar, f: () => ponerPorta("copiar", [e.r]) });
    ops.push({ t: tr("mover"), ico: ICO.mover, f: () => ponerPorta("mover", [e.r]) });
    ops.push({ t: tr("renombrar"), ico: ICO.renombrar, f: () => renombrar(e) });
    ops.push({ t: tr("comprimir"), ico: ICO.comprimir, f: () => comprimir([e.r]) });
    if (ext(e.n) === "zip") ops.push({ t: tr("extraer_aqui"), ico: ICO.extraer, f: () => extraer(e) });
  }
  if (e.d) ops.push({ t: esFav(e.r) ? tr("fav_quitar") : tr("fav_poner"), ico: esFav(e.r) ? ICO.favSi : ICO.fav, f: () => cambiarFav(e.r) });
  if (e.d && e.r.startsWith("local:") && S.conexiones.length) ops.push({ t: tr("sin_con"), ico: ICO.sincro, f: () => empezarSincro(e.r) });
  if ((S.busca || S.vista === "recientes") && !e.d) ops.push({ t: tr("ir_a_carpeta"), ico: ICO.abrir, f: () => abrirCarpeta(padre(e.r)) });
  if (S.vista === "recientes") ops.push({ t: tr("rec_quitar"), ico: ICO.cerrar, f: () => { recientes = recientes.filter(x => x.r !== e.r); LS.set("recientes", recientes); pintar(); } });
  ops.push({ t: tr("informacion"), ico: ICO.info, f: () => info([e.r]) });
  if (!raizSrv) ops.push("-", { t: tr("borrar"), ico: ICO.borrar, peligro: true, f: () => pedirBorrar([e.r]) });
  hoja(e.n, ops);
}

function menuSeleccion() {
  const l = [...S.sel];
  const ops = [{ t: tr("sel_todo"), ico: ICO.todo, f: () => { S.vis.forEach(e => S.sel.add(e.r)); pintar(); } }];
  if (l.length === 1) {
    const e = entradaDe(l[0]);
    if (e) {
      ops.push({ t: tr("renombrar"), ico: ICO.renombrar, f: () => { S.sel.clear(); pintar(); renombrar(e); } });
      if (!e.d) ops.push({ t: tr("abrir_con"), ico: ICO.abrirCon, f: () => Arc.abrir(e.r, true) });
      if (e.d) ops.push({ t: esFav(e.r) ? tr("fav_quitar") : tr("fav_poner"), ico: ICO.fav, f: () => cambiarFav(e.r) });
    }
  }
  ops.push({ t: tr("comprimir"), ico: ICO.comprimir, f: () => comprimir(l) });
  ops.push({ t: tr("informacion"), ico: ICO.info, f: () => info(l) });
  hoja(tr("n_sel", l.length), ops);
}

function menuCarpeta() {
  const r = S.ruta, srv = r.startsWith("smb://") ? conexionDe(r) : null, raiz = esRaizServidor(r);
  const ops = [{ t: tr("ordenar_ver"), ico: ICO.ordenar, f: dlgOrdenar }];
  if (!raiz) {
    ops.push({ t: tr("nueva_carpeta"), ico: ICO.carpetaNueva, f: nuevaCarpeta });
    ops.push({ t: tr("nuevo_archivo"), ico: ICO.archivoNuevo, f: nuevoArchivo });
    ops.push({ t: tr("subir_aqui"), ico: ICO.subir, f: subirAqui });
    if (S.vis.length) ops.push({ t: tr("sel_todo"), ico: ICO.todo, f: () => { S.vis.forEach(e => S.sel.add(e.r)); pintar(); } });
    ops.push({ t: esFav(r) ? tr("fav_quitar") : tr("fav_poner"), ico: esFav(r) ? ICO.favSi : ICO.fav, f: () => cambiarFav(r) });
    if (r.startsWith("local:") && S.conexiones.length) ops.push({ t: tr("sin_con"), ico: ICO.sincro, f: () => empezarSincro(r) });
  }
  ops.push({ t: tr("actualizar"), ico: ICO.actualizar, f: () => abrirCarpeta(r, { silencio: true }) });
  ops.push({ t: tr("papelera"), ico: ICO.borrar, f: () => abrirPapelera() });
  if (srv) {
    ops.push("-");
    if (srv.conectado) ops.push({ t: tr("info_servidor"), ico: ICO.info, f: () => infoServidor(srv) });
    ops.push({ t: tr("cambiar_datos"), ico: ICO.editar, f: () => dlgServidor(srv) });
    if (srv.conectado) ops.push({ t: tr("desconectar"), ico: ICO.desconectar, f: () => { Arc.desconectar(srv.id); srv.conectado = false; irInicio(); } });
  }
  hoja("", ops);
}

function dlgOrdenar() {
  const seg = (k, ops, val) => `<div class="seg" data-k="${k}">` + ops.map(([v, t]) => `<button data-v="${v}" class="${String(val) === String(v) ? "este" : ""}">${t}</button>`).join("") + "</div>";
  abrirDlg(`<h2>${tr("ordenar_ver")}</h2>
    <label>${tr("ord_por")}</label>${seg("por", [["nombre", tr("ord_nombre")], ["fecha", tr("ord_fecha")], ["tam", tr("ord_tam")], ["tipo", tr("ord_tipo")]], cfg.orden.por)}
    ${seg("inv", [["false", tr("ord_asc")], ["true", tr("ord_desc")]], cfg.orden.inv)}
    <label>${tr("vista")}</label>${seg("vista", [["lista", tr("vista_lista")], ["cuadricula", tr("vista_cuad")]], cfg.vista)}
    <label class="sw"><span class="swt">${tr("aj_carpetas")}</span><input type="checkbox" id="ocar"${cfg.carpetasPrimero ? " checked" : ""}></label>
    <label class="sw"><span class="swt">${tr("aj_ocultos")}</span><input type="checkbox" id="ooc"${cfg.ocultos ? " checked" : ""}></label>
    <div class="acciones"><button class="primario" id="ook">${tr("aceptar")}</button></div>`);
  $("dlg").querySelectorAll(".seg button").forEach(b => b.onclick = () => {
    const k = b.parentNode.dataset.k, v = b.dataset.v;
    if (k === "por") cfg.orden.por = v; else if (k === "inv") cfg.orden.inv = v === "true"; else cfg.vista = v;
    b.parentNode.querySelectorAll("button").forEach(x => x.classList.toggle("este", x === b));
    guardarCfg(); pintarCuerpo();
  });
  $("ocar").onchange = e => { cfg.carpetasPrimero = e.target.checked; guardarCfg(); pintarCuerpo(); };
  $("ooc").onchange = e => { cfg.ocultos = e.target.checked; guardarCfg(); pintarCuerpo(); };
  $("ook").onclick = cerrarDlg;
}

// ---------------- crear, renombrar, borrar, comprimir ----------------
function nuevaCarpeta() {
  pedirNombre(tr("nueva_carpeta"), "", tr("crear"), (n, mal) => pedir(p => Arc.crearCarpeta(p, S.ruta, n), o => {
    if (!o.ok) return mal(textoError(o.error));
    cerrarDlg(); abrirCarpeta(o.r);
  }));
}
function nuevoArchivo() {
  pedirNombre(tr("nuevo_archivo"), tr("nuevo_txt"), tr("crear"), (n, mal) => pedir(p => Arc.crearArchivo(p, S.ruta, n), o => {
    if (!o.ok) return mal(textoError(o.error));
    cerrarDlg(); recargar(); abrirTexto({ n, r: o.r, s: 0, d: false }, true);
  }));
}
function renombrar(e) {
  pedirNombre(tr("renombrar"), e.n, tr("renombrar"), (n, mal) => {
    if (n === e.n) { cerrarDlg(); return; }
    pedir(p => Arc.renombrar(p, e.r, n), o => {
      if (!o.ok) return mal(textoError(o.error));
      cerrarDlg();
      const f = favoritos.find(x => x.r === e.r); if (f) { f.r = o.r; f.n = n; LS.set("favoritos", favoritos); }
      S.sel.clear(); recargar();
    });
  });
}
/** Borrar: a la papelera (se recupera durante 30 días) o, con el botón de la izquierda, del todo. despues: tras lanzarlo. */
function pedirBorrar(rutas, despues) {
  const n = rutas.length, e = n === 1 ? entradaDe(rutas[0]) : null;
  const titulo = n === 1 ? tr("borrar_q", e ? e.n : rutas[0].split("/").pop()) : tr("borrar_n_q", n);
  const hacer = tipo => {
    if (!trabajo(tipo, rutas, "")) return;
    const fuera = new Set(rutas);
    recientes = recientes.filter(x => !fuera.has(x.r)); LS.set("recientes", recientes);
    S.sel.clear(); pintar(); if (despues) despues();
  };
  const aPapelera = rutas.every(r => !r.split("/").includes(".papelera") && (r.startsWith("local:") || r.startsWith("smb://") && partesSmb(r).trozos.length > 0));
  if (!aPapelera) { confirmar(titulo, tr("borrar_txt_todo"), tr("borrar"), () => hacer("eliminar"), true); return; }
  abrirDlg(`<h2>${esc(titulo)}</h2><p>${tr("borrar_txt")}</p><div class="acciones"><button class="izq" id="cdel">${tr("pap_del_todo")}</button><button id="cno">${tr("cancelar")}</button><button id="csi" class="peligro">${tr("borrar")}</button></div>`);
  $("cno").onclick = cerrarDlg;
  $("csi").onclick = () => { cerrarDlg(); hacer("borrar"); };
  $("cdel").onclick = () => { cerrarDlg(); confirmar(titulo, tr("borrar_txt_todo"), tr("pap_del_todo"), () => hacer("eliminar"), true); };
}
function comprimir(rutas) {
  const e = entradaDe(rutas[0]);
  const base = rutas.length === 1 && e ? e.n.replace(/\.[^.]*$/, "") || e.n : tr("comprimido");
  pedirNombre(tr("comprimir"), base + ".zip", tr("comprimir"), (n) => {
    const nom = n.toLowerCase().endsWith(".zip") ? n : n + ".zip";
    // en «Recientes» o «Buscar en todo» no hay carpeta abierta: el ZIP va al lado del primero elegido
    const destino = Arc.nombreLibre(S.vista === "carpeta" && S.ruta ? S.ruta : padre(rutas[0]) || "", nom);
    if (!destino) { aviso(tr("e_error")); return; }
    cerrarDlg(); trabajo("comprimir", rutas, destino); S.sel.clear(); pintar();
  });
}
function extraer(e) { trabajo("extraer", [e.r], padre(e.r) || S.ruta); }

function subirAqui() { S.subirA = S.ruta; Arc.elegirParaSubir(); }

// ---------------- información ----------------
function info(rutas) {
  const fila = (a, b, id) => `<div><dt>${esc(a)}</dt><dd${id ? ` id="${id}"` : ""}>${esc(b)}</dd></div>`;
  const uno = rutas.length === 1 ? entradaDe(rutas[0]) : null;
  let h = `<h2>${uno ? esc(uno.n) : tr("n_sel", rutas.length)}</h2><dl class="datos">`;
  const hayCarpetas = rutas.some(r => { const e = entradaDe(r); return !e || e.d; });
  if (uno) {
    h += fila(tr("i_tipo"), uno.d ? tr("carpeta") : (ext(uno.n) ? ext(uno.n).toUpperCase() : tr("archivo")));
    if (!uno.d) h += fila(tr("i_tam"), tam(uno.s) + (uno.s >= 1024 ? ` (${uno.s.toLocaleString(IDIOMA)} B)` : ""));
    if (uno.f) h += fila(tr("i_fecha"), fecha(uno.f, true));
    h += fila(tr("i_donde"), dondeTexto(padre(uno.r) || uno.r));
  }
  if (hayCarpetas) h += fila(tr("i_tam_total"), tr("calculando"), "imed") + fila(tr("i_contiene"), "…", "icont");
  else if (!uno) h += fila(tr("i_tam_total"), tam(rutas.reduce((s, r) => s + Math.max(0, (entradaDe(r) || {}).s || 0), 0)));
  h += `</dl><div class="acciones">${uno ? `<button id="icop">${tr("copiar_nombre")}</button>` : ""}<button class="primario" id="icerrar">${tr("cerrar")}</button></div>`;
  let p = 0;
  abrirDlg(h, () => { if (p) Arc.parar(p); });
  $("icerrar").onclick = cerrarDlg;
  if ($("icop")) $("icop").onclick = () => { Arc.copiar(uno.n); aviso(tr("copiado")); };
  if (hayCarpetas) p = pedir(q => Arc.medir(q, JSON.stringify(rutas)), o => {
    if (!$("imed")) return;
    if (o.ok === false) { $("imed").textContent = textoError(o.error); return; }
    $("imed").textContent = tam(o.bytes) + (o.fase === "fin" ? "" : "…");
    $("icont").textContent = tr("contiene", o.archivos, Math.max(0, o.carpetas - rutas.filter(r => (entradaDe(r) || { d: true }).d).length));
    if (o.fase === "fin") p = 0;
  });
}

// ---------------- copiar / mover: «pegar aquí» ----------------
function ponerPorta(modo, rutas) {
  S.porta = { modo, rutas, nombres: rutas.map(r => (entradaDe(r) || { n: r.split("/").pop() }).n) };
  S.sel.clear(); pintar();
  aviso(tr(modo === "mover" ? "porta_mover_av" : "porta_copiar_av"));
}
function pintarAbajo() {
  const a = $("abajo");
  const enCarpeta = S.vista === "carpeta" && !esRaizServidor(S.ruta) && !S.busca;
  if (S.recibir) {
    a.hidden = false;
    $("abajotxt").textContent = tr("recibir_n", S.recibir.length, S.recibir[0] ? S.recibir[0].n : "");
    $("abajosi").textContent = tr("guardar_aqui"); $("abajosi").disabled = !enCarpeta;
    $("abajono").onclick = () => { S.recibir = null; Arc.terminarRecibir(); pintar(); };
    $("abajosi").onclick = () => {
      if (!trabajo("copiar", S.recibir.map(e => e.r), S.ruta)) return;
      S.recibir = null; pintar(); aviso(tr("guardando"));
      setTimeout(() => Arc.terminarRecibir(), 900);
    };
  } else if (S.porta && S.porta.modo === "sincro") {
    a.hidden = false;
    $("abajotxt").textContent = tr("sin_porta", S.porta.nombres[0]);
    $("abajosi").textContent = tr("sin_aqui"); $("abajosi").disabled = !(enCarpeta && S.ruta.startsWith("smb://"));
    $("abajono").onclick = () => { S.porta = null; pintar(); };
    $("abajosi").onclick = () => {
      const origen = S.porta.rutas[0], carpeta = S.ruta, nombreOrigen = S.porta.nombres[0];
      S.porta = null; pintar();
      // antes de copiar nada: ¿fotos y vídeos también? (por defecto no, que ya los guarda Immich u otra app de fotos)
      // el nombre de la carpeta en el servidor se puede cambiar: la raíz de dos móviles se llama «0» en los dos
      abrirDlg(`<h2>${esc(tr("sin_nueva_q"))}</h2>` +
        `<label for="cnom">${esc(tr("sin_nombre_dest"))}</label><input type="text" id="cnom" autocomplete="off" autocapitalize="sentences" value="${esc(nombreOrigen)}">` +
        `<div class="error" id="cerr" hidden style="margin:10px 0 0;padding:10px"></div>` +
        `<p>${esc(tr("sin_fotos_nota"))}</p>` +
        `<label class="sw"><span class="swt">${esc(tr("sin_sin_fotos"))}</span><input type="checkbox" id="csinf" checked></label>` +
        `<div class="acciones"><button id="cno">${tr("cancelar")}</button><button id="csi" class="primario">${tr("sin_aqui")}</button></div>`);
      $("cno").onclick = cerrarDlg;
      $("csi").onclick = () => {
        const v = $("cnom").value.trim();
        if (!v || /[\/\\:*?"<>|]/.test(v) || v === "." || v === "..") { $("cerr").textContent = tr("e_nombre_mal"); $("cerr").hidden = false; return; }
        const destino = hijo(carpeta, v);
        const sinFotos = $("csinf").checked; cerrarDlg();
        let r = { ok: false }; try { r = JSON.parse(Arc.guardarSincro(JSON.stringify({ origen, destino, auto: true, sinFotos }))); } catch (e) {}
        if (r.ok) { Arc.sincronizar(r.id); aviso(tr("sin_creada")); } else aviso(tr("e_error"));
        pintar();
      };
    };
  } else if (S.porta) {
    a.hidden = false;
    const n = S.porta.rutas.length;
    $("abajotxt").textContent = tr(S.porta.modo === "mover" ? "porta_mover" : "porta_copiar", n, S.porta.nombres[0]);
    $("abajosi").textContent = tr(S.porta.modo === "mover" ? "mover_aqui" : "pegar_aqui"); $("abajosi").disabled = !enCarpeta;
    $("abajono").onclick = () => { S.porta = null; pintar(); };
    $("abajosi").onclick = () => {
      if (!trabajo(S.porta.modo, S.porta.rutas, S.ruta)) return;
      S.porta = null; pintar();
    };
  } else a.hidden = true;
}
function pintarFab() {
  const f = $("fab");
  const abajo = !$("abajo").hidden;
  if (S.sel.size || abajo || S.busca) { f.hidden = true; return; }
  if (S.vista === "inicio") { f.hidden = false; f.innerHTML = `<span aria-hidden="true">＋ </span>${tr("anadir")}`; f.onclick = () => dlgServidor(null); return; }
  if (S.vista !== "carpeta") { f.hidden = true; return; }
  if (esRaizServidor(S.ruta) || S.error) { f.hidden = true; return; }
  f.hidden = false; f.innerHTML = `<span aria-hidden="true">＋ </span>${tr("nuevo")}`;
  f.onclick = () => hoja("", [
    { t: tr("nueva_carpeta"), ico: ICO.carpetaNueva, f: nuevaCarpeta },
    { t: tr("nuevo_archivo"), ico: ICO.archivoNuevo, f: nuevoArchivo },
    { t: tr("subir_aqui"), ico: ICO.subir, f: subirAqui },
  ]);
}

// ---------------- buscar ----------------
/** Busca por nombre y/o por el tipo del filtro, en esta carpeta (y las de dentro) o, en «Buscar en todo», donde se elija. */
/** callado: repite la búsqueda sin vaciar los resultados; se cambian de golpe al terminar. */
function buscar(texto, callado) {
  const b = S.busca;
  if (!b) return;
  if (b.p) { Arc.parar(b.p); delete pend[b.p]; b.p = 0; }
  texto = (texto || "").trim();
  if (!callado) {
    b.texto = texto; b.res = []; b.vistas = 0;
    if (S.sel.size) { S.sel.clear(); pintarCab(); }   // otra búsqueda: lo elegido en la de antes ya no se ve
  }
  b.fin = true;
  const rutas = rutasBusca();
  if ((!texto && !S.filtro) || !rutas.length) { pintarCuerpo(); return; }
  if (!callado) b.fin = false;
  const nuevos = [];
  b.p = pedir(p => Arc.buscar(p, JSON.stringify(rutas), texto, cfg.ocultos, JSON.stringify(extsFiltro(S.filtro))), o => {
    if (S.busca !== b) return;
    const l = callado ? nuevos : b.res;
    l.push(...(o.lista || []));
    if (o.fase === "fin") { b.fin = true; b.p = 0; }
    else if (l.length >= 5000 && b.p) { Arc.parar(b.p); }   // ya es demasiado: que acabe
    if (callado) {
      if (o.fase !== "fin" || o.ok === false) return;
      b.res = nuevos;
      const hay = new Set(nuevos.map(e => e.r)); const antes = S.sel.size; for (const x of [...S.sel]) if (!hay.has(x)) S.sel.delete(x);
      if (S.sel.size !== antes) pintarCab();
      const y = window.scrollY; b.vistas = o.vistas; pintarCuerpo(); window.scrollTo(0, y);
      return;
    }
    b.vistas = o.vistas;
    pintarCuerpo();
  });
  pintarCuerpo();
}
function rutasBusca() {
  if (!S.busca.global) return [S.ruta];
  const r = [];
  if (S.alcance.includes("movil")) for (const v of ((S.inicio && S.inicio.volumenes) || [])) r.push(v.r);
  for (const c of S.conexiones) if (S.alcance.includes(c.id)) r.push("smb://" + c.id + "/" + (c.compartida || ""));
  return r;
}
function abrirBuscarTodo() {
  guardarScroll(); pararBusqueda();
  S.vista = "buscar"; S.ruta = ""; S.sel.clear();
  S.busca = { texto: "", res: [], fin: true, vistas: 0, p: 0, global: true };
  pintar(); window.scrollTo(0, 0);
  if (S.filtro) buscar("");
}

// ---------------- recientes ----------------
let recientes = LS.get("recientes", []);
function apuntarReciente(e) {
  recientes = [{ r: e.r, n: e.n, s: e.s, f: e.f, d: false }, ...recientes.filter(x => x.r !== e.r)].slice(0, 40);
  LS.set("recientes", recientes);
}
function abrirVista(v) { guardarScroll(); pararBusqueda(); S.vista = v; S.ruta = ""; S.sel.clear(); pintar(); window.scrollTo(0, 0); }

// ---------------- papelera ----------------
function abrirPapelera(silencio) {
  if (!silencio) abrirVista("papelera");
  let raices = []; try { raices = JSON.parse(Arc.papeleras()); } catch (e) {}
  const pap = { raices, datos: {} };
  for (const r of raices) pap.datos[r] = (S.pap && S.pap.datos[r] && silencio) ? S.pap.datos[r] : { cargando: true };
  S.pap = pap;
  if (S.vista === "papelera") pintarCuerpo();
  pedir(p => Arc.papelera(p, JSON.stringify(raices)), o => {
    if (S.pap !== pap || o.fase === "fin") return;
    pap.datos[o.raiz] = o.ok ? { lista: o.lista } : { error: o.error };
    if (S.vista === "papelera") { const y = window.scrollY; pintarCuerpo(); window.scrollTo(0, y); }
  });
}
function nombrePapelera(raiz) {
  if (raiz.startsWith("local:")) { const v = volumenDe(raiz); return v ? nombreVol(v) : raiz.slice(6); }
  return dondeTexto(raiz);
}
function htmlPapelera() {
  const P = S.pap || { raices: [], datos: {} };
  let h = `<p class="res-busca">${tr("pap_nota")}</p>`;
  S.vis = [];
  let hay = false, cargando = false;
  for (const r of P.raices) {
    const d = P.datos[r] || {};
    if (d.cargando) { cargando = true; continue; }
    if (d.error) {
      // los servidores apagados no estorban: una línea y ya
      if (r.startsWith("smb://")) h += `<div class="papsec"><b>${esc(nombrePapelera(r))}</b><small>${esc(textoError(d.error))}</small></div>`;
      continue;
    }
    if (!d.lista || !d.lista.length) continue;
    hay = true;
    h += `<div class="papsec"><b>${esc(nombrePapelera(r))}</b><button class="peligro" data-vac="${esc(r)}">${tr("pap_vaciar")}</button></div><div class="lista-pap">`;
    for (const e of d.lista) {
      const i = S.vis.length; S.vis.push(e);
      const q = tr("pap_quedan", e.quedan);
      h += htmlItem(e, i, false, q.charAt(0).toUpperCase() + q.slice(1) + " · " + tr("pap_de", dondeTexto(padre(e.o) || e.o)));
    }
    h += "</div>";
  }
  if (cargando) h += `<div class="cargando">${tr("cargando")}</div>`;
  else if (!hay) h += `<p class="vacio">${tr("pap_vacia")}</p>`;
  return `<div id="lista">${h}</div>`;
}
function enlazarPapelera() {
  enlazarLista();
  document.querySelectorAll("[data-vac]").forEach(b => b.onclick = ev => {
    ev.stopPropagation();
    const r = b.dataset.vac, n = nombrePapelera(r);
    confirmar(tr("pap_vaciar_q", n), tr("pap_vaciar_txt"), tr("pap_vaciar"), () => {
      Arc.trabajoNombrado("vaciar", JSON.stringify([r]), "", n);
      S.pap.datos[r] = { lista: [] }; pintarCuerpo();
    }, true);
  });
}
function menuPapelera(e) {
  const quitar = () => { const d = S.pap && S.pap.datos[e.raiz]; if (d && d.lista) d.lista = d.lista.filter(x => x.id !== e.id); pintarCuerpo(); };
  hoja(e.n, [
    { t: tr("pap_recuperar"), ico: ICO.recuperar, f: () => { Arc.trabajoNombrado("recuperar", JSON.stringify([e.r]), "", e.n); quitar(); } },
    { t: tr("pap_ver_origen"), ico: ICO.abrir, f: () => abrirCarpeta(padre(e.o) || e.raiz) },
    "-",
    { t: tr("pap_del_todo"), ico: ICO.borrar, peligro: true, f: () => confirmar(tr("borrar_q", e.n), tr("borrar_txt_todo"), tr("pap_del_todo"), () => {
      Arc.trabajoNombrado("eliminar", JSON.stringify([e.r]), "", e.n); quitar();
    }, true) },
  ]);
}

// ---------------- sincronizar ----------------
function empezarSincro(r) {
  S.porta = { modo: "sincro", rutas: [r], nombres: [r.split("/").pop()] };
  S.sel.clear(); pintar();
  aviso(tr("sin_porta_av"));
}
function menuSincro(s) {
  if (!s) return;
  const nom = s.origen.split("/").pop();
  hoja(nom, [
    { t: tr("sin_ahora"), ico: ICO.sincro, f: () => { const r = Arc.sincronizar(s.id); aviso(tr(r === -2 ? "sin_ya" : r < 0 ? "e_error" : "sin_empieza", nom)); } },
    s.auto ? { t: tr("sin_pasar_mano"), ico: ICO.manoAuto, f: () => { Arc.guardarSincro(JSON.stringify({ id: s.id, auto: false })); cargarInicio(); pintar(); } }
      : { t: tr("sin_pasar_auto"), ico: ICO.manoAuto, f: () => { Arc.guardarSincro(JSON.stringify({ id: s.id, auto: true })); aviso(tr("sin_auto_nota")); cargarInicio(); pintar(); } },
    s.sinFotos ? { t: tr("sin_con_fotos"), ico: ICO.foto, f: () => { Arc.guardarSincro(JSON.stringify({ id: s.id, sinFotos: false })); cargarInicio(); pintar(); } }
      : { t: tr("sin_sin_fotos"), ico: ICO.foto, f: () => { Arc.guardarSincro(JSON.stringify({ id: s.id, sinFotos: true })); aviso(tr("sin_fotos_nota")); cargarInicio(); pintar(); } },
    { t: tr("sin_abrir_movil"), ico: ICO.movil, f: () => abrirCarpeta(s.origen) },
    { t: tr("sin_abrir_srv"), ico: ICO.servidor, f: () => abrirCarpeta(s.destino) },
    "-",
    { t: tr("sin_quitar"), ico: ICO.borrar, peligro: true, f: () => confirmar(tr("sin_quitar_q", nom), tr("sin_quitar_txt"), tr("sin_quitar"), () => { Arc.borrarSincro(s.id); cargarInicio(); pintar(); }, true) },
  ]);
}
function pararBusqueda() { if (S.busca && S.busca.p) Arc.parar(S.busca.p); S.busca = null; }

// ---------------- transferencias ----------------
const lanzados = new Set();   // trabajos de aquí que aún no han dicho cómo acabaron (pueden terminar antes de mirarlos)
/** Encarga el trabajo y apunta su número: si acaba antes de mirarlo (algo pequeño), también se avisa y se refresca. */
function trabajo(tipo, rutas, destino) {
  const id = Arc.trabajo(tipo, JSON.stringify(rutas), destino);
  if (id < 0) { aviso(tr("e_error")); return false; }
  lanzados.add(id);
  return true;
}
const activo = t => t.estado === "espera" || t.estado === "marcha" || t.estado === "pregunta";
function cargarTrabajos() {
  let l; try { l = JSON.parse(Arc.trabajos()); } catch (e) { l = []; }
  const antes = new Map(S.trab.map(t => [t.id, t]));
  let refrescar = false;
  for (const t of l) {
    const a = antes.get(t.id);
    if ((a && activo(a) || lanzados.has(t.id)) && !activo(t)) { lanzados.delete(t.id); terminado(t); refrescar = true; }
  }
  S.trab = l;
  pintarTbar();
  if (!$("capa").hidden && $("dlg").dataset.trab) pintarDlgTrabajos();
  const q = l.find(t => t.estado === "pregunta");
  if (q && (S.pregId !== q.id || $("preg").hidden)) mostrarPregunta(q);
  if (!q && !$("preg").hidden) { $("preg").hidden = true; S.pregId = 0; }
  if (refrescar) recargar();
}
function terminado(t) {
  if (t.estado === "hecho") {
    if (t.tipo === "extraer") aviso(tr("t_extraido", t.primero));
    else if (t.tipo === "comprimir") aviso(tr("t_comprimido", t.resultado.split("/").pop()));
    else if (t.tipo === "sincro" || t.tipo === "vaciar") aviso(tr("t_hecho_" + t.tipo, t.archivos));
    else aviso(tr("t_hecho_" + t.tipo, t.archivosTotal || t.n) + (t.saltados ? " " + tr("t_saltados", t.saltados) : ""));
  } else if (t.estado === "error") aviso(tr("t_error", textoError(t.error)) + (t.errorNombre ? " (" + t.errorNombre + ")" : ""));
  else if (t.estado === "cancelado") aviso(tr("t_cancelado"));
}
function velocidad(t) { const s = (Date.now() - t.inicio) / 1000; return s > 1.5 && t.hechos > 0 ? tam(t.hechos / s) + "/s" : ""; }
function pct(t) { return t.total > 0 ? Math.min(100, Math.floor(t.hechos * 100 / t.total)) : t.archivosTotal > 0 ? Math.floor(t.archivos * 100 / t.archivosTotal) : -1; }
function tituloTrab(t) { return tr("tt_" + t.tipo, t.n, t.primero); }
function pintarTbar() {
  const b = $("tbar");
  const act = S.trab.filter(activo);
  if (!act.length) { b.innerHTML = ""; return; }
  const t = act.find(x => x.estado !== "espera") || act[0], p = pct(t);
  const pide = t.estado === "pregunta";
  const det = pide ? tr("t_pregunta", t.pregunta) : [t.archivosTotal ? tr("t_de", t.archivos, t.archivosTotal) : "", velocidad(t), t.actual].filter(Boolean).join(" · ");
  b.innerHTML = `<button class="tbar${pide ? " pide" : ""}" id="tbarb"><b><span>${esc(tituloTrab(t))}${act.length > 1 ? " (+" + (act.length - 1) + ")" : ""}</span><span>${p >= 0 ? p + " %" : ""}</span></b>` +
    `<small>${esc(det)}</small><div class="barra${p < 0 ? " indef" : ""}"><div style="width:${Math.max(0, p)}%"></div></div></button>`;
  $("tbarb").onclick = () => { const q = S.trab.find(x => x.estado === "pregunta"); if (q) mostrarPregunta(q); else dlgTrabajos(); };
}
function dlgTrabajos() { abrirDlg("", null); $("dlg").dataset.trab = "1"; pintarDlgTrabajos(); }
function pintarDlgTrabajos() {
  const d = $("dlg");
  let h = `<h2>${tr("transferencias")}</h2>`;
  if (!S.trab.length) h += `<p class="vacio">${tr("sin_trabajos")}</p>`;
  for (const t of S.trab.slice().reverse()) {
    const p = pct(t);
    let est;
    if (t.estado === "hecho") est = `<small class="ok">${tr("t_listo")}${t.saltados ? " · " + tr("t_saltados", t.saltados) : ""}</small>`;
    else if (t.estado === "error") est = `<small class="mal">${esc(textoError(t.error))}${t.errorNombre ? " (" + esc(t.errorNombre) + ")" : ""}</small>`;
    else if (t.estado === "cancelado") est = `<small>${tr("t_cancelado")}</small>`;
    else if (t.estado === "espera") est = `<small>${tr("t_espera")}</small>`;
    else est = `<small>${esc([t.total ? tam(t.hechos) + " / " + tam(t.total) : "", t.archivosTotal ? tr("t_de", t.archivos, t.archivosTotal) : "", velocidad(t)].filter(Boolean).join(" · "))}</small><small>${esc(t.estado === "pregunta" ? tr("t_pregunta", t.pregunta) : t.actual)}</small><div class="barra${p < 0 ? " indef" : ""}"><div style="width:${Math.max(0, p)}%"></div></div>`;
    h += `<div class="trab ${t.estado}"><b>${esc(tituloTrab(t))}</b>${t.destino && t.tipo !== "borrar" ? `<small>${esc(tr("t_a", dondeTexto(t.tipo === "comprimir" ? padre(t.destino) || t.destino : t.destino)))}</small>` : ""}${est}` +
      (activo(t) ? `<div class="acciones">${t.estado === "pregunta" ? `<button data-pq="${t.id}">${tr("elegir")}</button>` : ""}<button class="peligro" data-cn="${t.id}">${tr("cancelar")}</button></div>` :
        t.estado === "hecho" && t.resultado && t.tipo !== "borrar" ? `<div class="acciones"><button data-ir="${esc(t.tipo === "comprimir" ? padre(t.resultado) : t.resultado)}">${tr("ir_a_carpeta")}</button></div>` : "") + "</div>";
  }
  h += `<div class="acciones">${S.trab.some(t => !activo(t)) ? `<button id="tlimpiar" class="izq">${tr("quitar_terminados")}</button>` : ""}<button class="primario" id="tcerrar2">${tr("cerrar")}</button></div>`;
  d.innerHTML = h;
  d.querySelectorAll("[data-cn]").forEach(b => b.onclick = () => Arc.cancelarTrabajo(+b.dataset.cn));
  d.querySelectorAll("[data-pq]").forEach(b => b.onclick = () => mostrarPregunta(S.trab.find(t => t.id === +b.dataset.pq)));
  d.querySelectorAll("[data-ir]").forEach(b => b.onclick = () => { cerrarDlg(); abrirCarpeta(b.dataset.ir); });
  if ($("tlimpiar")) $("tlimpiar").onclick = () => Arc.quitarTerminados();
  $("tcerrar2").onclick = cerrarDlg;
}
function mostrarPregunta(t) {
  if (!t) return;
  S.pregId = t.id;
  $("pregtit").textContent = tr("c_tit");
  $("pregtxt").textContent = tr("c_txt", t.pregunta);
  $("pregtodos").checked = false;
  $("preg").hidden = false; ponerZoom();
  const r = q => { Arc.responder(t.id, q, $("pregtodos").checked); $("preg").hidden = true; };
  $("pregsaltar").onclick = () => r("saltar");
  $("pregambos").onclick = () => r("ambos");
  $("pregreemp").onclick = () => r("reemplazar");
}

// ---------------- servidores: formulario ----------------
function dlgServidor(c) {
  const n = !c; c = c || { nombre: "", host: "", host2: "", puerto: 445, usuario: "", dominio: "", hayClave: false, invitado: false, compartida: "", smb: "auto", cifrar: false, mac: "" };
  const vers = [["auto", tr("smb_auto")], ["3", tr("smb_3")], ["3.1.1", "SMB 3.1.1"], ["3.0.2", "SMB 3.0.2"], ["3.0", "SMB 3.0"], ["2", tr("smb_2")], ["2.1", "SMB 2.1"], ["2.0.2", "SMB 2.0.2"]];
  const masAbierto = !!(c.host2 || c.compartida || c.mac || c.dominio || c.smb !== "auto" || c.cifrar || c.puerto !== 445);
  abrirDlg(`<h2>${n ? tr("nuevo_servidor") : tr("cambiar_servidor")}</h2>
    <label for="fhost">${tr("f_host")}</label><input type="text" id="fhost" autocomplete="off" autocapitalize="off" spellcheck="false" placeholder="192.168.1.10" value="${esc(c.host)}">
    <p class="ayuda">${tr("f_host_ayuda")}</p>
    <button id="fbuscar" style="width:100%;margin-top:8px">${ICO.red.replace('class="l"', 'class="l" style="width:20px;height:20px;vertical-align:-4px;margin-right:6px"')}${tr("buscar_red")}</button>
    <div id="fred"></div>
    <label for="fnombre">${tr("f_nombre")}</label><input type="text" id="fnombre" autocomplete="off" placeholder="${esc(tr("f_nombre_ph"))}" value="${esc(c.nombre)}">
    <label class="sw"><span class="swt">${tr("f_invitado")}<small>${tr("f_invitado_ayuda")}</small></span><input type="checkbox" id="finv"${c.invitado ? " checked" : ""}></label>
    <div id="fcuenta"${c.invitado ? " hidden" : ""}>
      <label for="fusu">${tr("f_usuario")}</label><input type="text" id="fusu" autocomplete="off" autocapitalize="off" spellcheck="false" value="${esc(c.usuario)}">
      <label for="fclave">${tr("f_clave")}</label><div class="clave"><input type="password" id="fclave" autocomplete="off" placeholder="${c.hayClave ? esc(tr("f_clave_guardada")) : ""}"><button type="button" id="fojo" aria-label="${tr("ver_clave")}">${ICO.ojo}</button></div>
      ${c.hayClave ? `<p class="ayuda">${tr("f_clave_ayuda")}</p>` : ""}
    </div>
    <details id="fmas"${masAbierto ? " open" : ""}><summary>${tr("mas_opciones")}</summary>
      <label for="fcomp">${tr("f_compartida")}</label><input type="text" id="fcomp" autocomplete="off" autocapitalize="off" spellcheck="false" placeholder="${esc(tr("f_compartida_ph"))}" value="${esc(c.compartida)}">
      <p class="ayuda">${tr("f_compartida_ayuda")}</p>
      <label for="fhost2">${tr("f_host2")}</label><input type="text" id="fhost2" autocomplete="off" autocapitalize="off" spellcheck="false" placeholder="100.64.0.10" value="${esc(c.host2)}">
      <p class="ayuda">${tr("f_host2_ayuda")}</p>
      <div class="fila2"><div><label for="fsmb">${tr("f_smb")}</label><select id="fsmb">${vers.map(([v, t]) => `<option value="${v}"${c.smb === v ? " selected" : ""}>${esc(t)}</option>`).join("")}</select></div>
        <div class="corto"><label for="fpuerto">${tr("f_puerto")}</label><input type="number" id="fpuerto" inputmode="numeric" value="${c.puerto}"></div></div>
      <label class="sw"><span class="swt">${tr("f_cifrar")}<small>${tr("f_cifrar_ayuda")}</small></span><input type="checkbox" id="fcif"${c.cifrar ? " checked" : ""}></label>
      <label for="fdom">${tr("f_dominio")}</label><input type="text" id="fdom" autocomplete="off" autocapitalize="characters" spellcheck="false" placeholder="WORKGROUP" value="${esc(c.dominio)}">
      <label for="fmac">${tr("f_mac")}</label><input type="text" id="fmac" autocomplete="off" autocapitalize="characters" spellcheck="false" placeholder="AA:BB:CC:DD:EE:FF" value="${esc(c.mac)}">
      <p class="ayuda">${tr("f_mac_ayuda")}</p>
    </details>
    <div id="fres"></div>
    <div class="acciones">${n ? "" : `<button class="peligro izq" id="fborrar">${tr("borrar")}</button>`}<button id="fprobar">${tr("probar")}</button><button id="fno">${tr("cancelar")}</button><button class="primario" id="fsi">${tr("guardar")}</button></div>`);
  let claveTocada = false;
  $("fclave").oninput = () => { claveTocada = true; };
  $("fojo").onclick = () => { const i = $("fclave"); i.type = i.type === "password" ? "text" : "password"; $("fojo").innerHTML = i.type === "password" ? ICO.ojo : ICO.ojoNo; };
  $("finv").onchange = e => { $("fcuenta").hidden = e.target.checked; };
  const datos = () => ({
    id: c.id || "", nombre: $("fnombre").value.trim(), host: $("fhost").value.trim(), host2: $("fhost2").value.trim(),
    puerto: parseInt($("fpuerto").value, 10) || 445, usuario: $("fusu").value.trim(), dominio: $("fdom").value.trim(),
    invitado: $("finv").checked, compartida: $("fcomp").value.trim(), smb: $("fsmb").value, cifrar: $("fcif").checked, mac: $("fmac").value.trim(),
  });
  const res = (cl, t, sub) => { $("fres").innerHTML = `<div class="res ${cl}">${esc(t)}${sub ? `<small>${sub}</small>` : ""}</div>`; };
  $("fprobar").onclick = () => {
    const d = datos();
    if (!d.host) { res("mal", tr("e_falta_host")); return; }
    res("esp", tr("probando"));
    $("fprobar").disabled = true;
    pedir(p => Arc.probarConexion(p, JSON.stringify(d), $("fclave").value, claveTocada || !c.hayClave), o => {
      if (!$("fprobar")) return;
      $("fprobar").disabled = false;
      if (!o.ok) { res("mal", textoError(o.error)); return; }
      const comps = (o.compartidas || []).filter(x => !x.endsWith("$"));
      res("ok", tr("prueba_ok", o.smb, o.host) + (o.cifrado ? " · " + tr("cifrado") : ""),
        comps.length ? esc(tr("prueba_comps")) + " " + comps.map(x => `<button type="button" class="chip on" data-cp="${esc(x)}" style="min-height:28px;border:0;margin:2px 4px 0 0">${esc(x)}</button>`).join("") : "");
      $("fres").querySelectorAll("[data-cp]").forEach(b => b.onclick = () => { $("fcomp").value = b.dataset.cp; $("fmas").open = true; aviso(tr("comp_puesta", b.dataset.cp)); });
      if (!$("fnombre").value.trim() && o.servidor) $("fnombre").value = o.servidor;
    });
  };
  $("fbuscar").onclick = () => {
    $("fbuscar").disabled = true;
    $("fred").innerHTML = `<div class="res esp">${tr("buscando_red")}</div>`;
    pedir(p => Arc.buscarRed(p), o => {
      if (!$("fred")) return;
      if (o.fase === "avance") { $("fred").innerHTML = `<div class="res esp">${tr("buscando_red")} ${Math.round(o.hechas * 100 / o.total)} %</div>`; return; }
      $("fbuscar").disabled = false;
      if (o.ok === false) { $("fred").innerHTML = `<div class="res mal">${esc(textoError(o.error))}</div>`; return; }
      if (!o.lista.length) { $("fred").innerHTML = `<div class="res mal">${tr("red_nada", o.red || "")}</div>`; return; }
      $("fred").innerHTML = o.lista.map(x => `<button class="bfila" data-ip="${esc(x.ip)}" data-n="${esc(x.nombre)}"><b>${esc(x.nombre || x.ip)}</b><small>${esc(x.ip)}</small></button>`).join("");
      $("fred").querySelectorAll("[data-ip]").forEach(b => b.onclick = () => {
        $("fhost").value = b.dataset.ip;
        if (!$("fnombre").value.trim() && b.dataset.n) $("fnombre").value = b.dataset.n.charAt(0) + b.dataset.n.slice(1).toLowerCase();
        $("fred").innerHTML = "";
      });
    });
  };
  $("fno").onclick = cerrarDlg;
  if ($("fborrar")) $("fborrar").onclick = () => confirmar(tr("borrar_srv_q", c.nombre), tr("borrar_srv_txt"), tr("borrar"), () => { borrarServidor(c); irInicio(); }, true);
  $("fsi").onclick = () => {
    const d = datos();
    const r = JSON.parse(Arc.guardarConexion(JSON.stringify(d), $("fclave").value, claveTocada || n));
    if (!r.ok) { res("mal", textoError(r.error)); return; }
    cerrarDlg(); cargarInicio();
    if (S.vista === "carpeta" && S.ruta.startsWith("smb://" + r.id + "/")) abrirCarpeta("smb://" + r.id + "/" + (d.compartida || "")); else pintar();
  };
  if (n) setTimeout(() => $("fhost").focus(), 80);
}

// ---------------- visor de fotos ----------------
const V = { paso: 0, abierto: false, l: [], i: 0, s: 1, tx: 0, ty: 0, w: 0, h: 0, nw: 0, nh: 0 };
const vimg = $("vimg"), vzona = $("vzona");
$("vcerrar").innerHTML = ICO.atras; $("vcomp").innerHTML = ICO.compartir; $("vmas").innerHTML = ICO.mas;
function abrirVisor(lista, r) {
  V.l = lista; V.i = Math.max(0, lista.findIndex(e => e.r === r)); V.abierto = true;
  $("visor").hidden = false; $("visor").classList.remove("limpio"); ponerZoom(); vMostrar();
}
function cerrarVisor() { V.abierto = false; V.paso++; $("visor").hidden = true; vimg.removeAttribute("src"); vimg.style.transition = ""; vimg.style.opacity = ""; }
// entra = 1 (llega desde la derecha), -1 (desde la izquierda) o nada (sin animación)
function vMostrar(entra) {
  const e = V.l[V.i]; if (!e) { cerrarVisor(); return; }
  const paso = ++V.paso;
  $("vnombre").textContent = e.n; $("vcuenta").textContent = (V.i + 1) + " / " + V.l.length + " · " + tam(e.s);
  // «Cargando» solo si tarda: con la foto ya precargada no parpadea
  $("vcarga").textContent = ""; vimg.style.visibility = "hidden"; vimg.style.transition = "";
  const tCarga = setTimeout(() => { if (paso === V.paso) $("vcarga").textContent = tr("cargando"); }, 250);
  vimg.onload = () => {
    if (paso !== V.paso) return;
    clearTimeout(tCarga); $("vcarga").textContent = ""; vAjustar();
    if (entra) {
      // empieza un poco desplazada y transparente y se coloca en su sitio
      vimg.style.opacity = "0"; vPoner(entra * Math.min(120, vzona.clientWidth * .3));
      vimg.style.visibility = ""; void vimg.offsetWidth;
      vimg.style.transition = "transform .2s cubic-bezier(.2,.7,.3,1), opacity .2s ease-out";
      vimg.style.opacity = "1"; vPoner();
    } else { vimg.style.opacity = "1"; vimg.style.visibility = ""; }
  };
  vimg.onerror = () => { if (paso !== V.paso) return; clearTimeout(tCarga); $("vcarga").textContent = tr("e_no_se_ve"); };
  vimg.src = "/ver?r=" + encodeURIComponent(e.r);
  for (const k of [V.i + 1, V.i - 1]) if (V.l[k]) { const im = new Image(); im.src = "/ver?r=" + encodeURIComponent(V.l[k].r); }
}
function vAjustar(mantener) {
  const zw = vzona.clientWidth, zh = vzona.clientHeight;
  V.nw = vimg.naturalWidth || 1; V.nh = vimg.naturalHeight || 1;
  const f = Math.min(zw / V.nw, zh / V.nh);
  V.w = V.nw * f; V.h = V.nh * f;
  vimg.style.width = V.w + "px"; vimg.style.height = V.h + "px"; vimg.style.maxWidth = "none"; vimg.style.maxHeight = "none";
  vimg.style.left = "0"; vimg.style.top = "0";
  if (!mantener) V.s = 1;
  vLimitar(); vPoner();
}
function vLimitar() {
  const zw = vzona.clientWidth, zh = vzona.clientHeight, w = V.w * V.s, h = V.h * V.s;
  V.tx = w <= zw ? (zw - w) / 2 : Math.min(0, Math.max(zw - w, V.tx));
  V.ty = h <= zh ? (zh - h) / 2 : Math.min(0, Math.max(zh - h, V.ty));
}
// la foto actual sale hacia un lado (siguiendo al dedo) y después entra la otra
function vPasar(dir) {
  const paso = ++V.paso;
  vimg.style.transition = "transform .15s ease-in, opacity .15s ease-in";
  vimg.style.opacity = "0"; vPoner(-dir * vzona.clientWidth * .6);
  setTimeout(() => { if (paso !== V.paso) return; V.i += dir; vMostrar(dir); }, 150);
}
function vVolver() { vimg.style.transition = "transform .18s cubic-bezier(.2,.7,.3,1)"; vPoner(); }
function vPoner(dx) { vimg.style.transform = `translate(${V.tx + (dx || 0)}px,${V.ty}px) scale(${V.s})`; }
function vZoomEn(s, cx, cy) {
  const s0 = V.s; s = Math.min(8, Math.max(1, s));
  V.tx = cx - (cx - V.tx) * (s / s0); V.ty = cy - (cy - V.ty) * (s / s0); V.s = s; vLimitar(); vPoner();
}
const ptrs = new Map();
let vg = null, ultimoToque = 0;
vzona.addEventListener("pointerdown", e => {
  vzona.setPointerCapture(e.pointerId);
  vimg.style.transition = "";
  const r = vzona.getBoundingClientRect();
  ptrs.set(e.pointerId, { x: e.clientX - r.left, y: e.clientY - r.top });
  if (ptrs.size === 1) vg = { tipo: "uno", x0: e.clientX - r.left, y0: e.clientY - r.top, tx0: V.tx, ty0: V.ty, t0: Date.now(), movido: false };
  else if (ptrs.size === 2) {
    const [a, b] = [...ptrs.values()];
    vg = { tipo: "dos", d0: Math.hypot(a.x - b.x, a.y - b.y) || 1, s0: V.s, mx: (a.x + b.x) / 2, my: (a.y + b.y) / 2, tx0: V.tx, ty0: V.ty };
  }
});
vzona.addEventListener("pointermove", e => {
  if (!ptrs.has(e.pointerId) || !vg) return;
  const r = vzona.getBoundingClientRect();
  ptrs.set(e.pointerId, { x: e.clientX - r.left, y: e.clientY - r.top });
  if (vg.tipo === "dos" && ptrs.size >= 2) {
    const [a, b] = [...ptrs.values()];
    const d = Math.hypot(a.x - b.x, a.y - b.y), s = Math.min(8, Math.max(1, vg.s0 * d / vg.d0));
    const mx = (a.x + b.x) / 2, my = (a.y + b.y) / 2;
    V.s = s; V.tx = mx - (vg.mx - vg.tx0) * (s / vg.s0); V.ty = my - (vg.my - vg.ty0) * (s / vg.s0);
    vLimitar(); vPoner();
  } else if (vg.tipo === "uno") {
    const p = ptrs.get(e.pointerId), dx = p.x - vg.x0, dy = p.y - vg.y0;
    if (Math.hypot(dx, dy) > 8) vg.movido = true;
    if (V.s > 1.01) { V.tx = vg.tx0 + dx; V.ty = vg.ty0 + dy; vLimitar(); vPoner(); }
    else vPoner(dx);
  }
});
function vFin(e) {
  if (!ptrs.has(e.pointerId)) return;
  const p = ptrs.get(e.pointerId);
  ptrs.delete(e.pointerId);
  if (vg && vg.tipo === "dos") { if (ptrs.size === 0) vg = null; else vg = { tipo: "nada" }; return; }
  if (!vg || vg.tipo !== "uno") { if (!ptrs.size) vg = null; return; }
  const dx = p.x - vg.x0;
  if (V.s <= 1.01 && vg.movido) {
    if (dx < -60 && V.i < V.l.length - 1) vPasar(1);
    else if (dx > 60 && V.i > 0) vPasar(-1);
    else vVolver();
  } else if (!vg.movido && Date.now() - vg.t0 < 300) {
    const ahora = Date.now();
    if (ahora - ultimoToque < 320) { ultimoToque = 0; if (V.s > 1.01) { V.s = 1; vLimitar(); vPoner(); } else vZoomEn(2.5, p.x, p.y); }
    else { ultimoToque = ahora; setTimeout(() => { if (ultimoToque === ahora) $("visor").classList.toggle("limpio"); }, 330); }
  }
  vg = null;
}
vzona.addEventListener("pointerup", vFin);
vzona.addEventListener("pointercancel", vFin);
$("vcerrar").onclick = cerrarVisor;
$("vcomp").onclick = () => { const e = V.l[V.i]; if (e) compartir([e.r]); };
$("vmas").onclick = () => {
  const e = V.l[V.i]; if (!e) return;
  hoja(e.n, [
    { t: tr("abrir_con"), ico: ICO.abrirCon, f: () => Arc.abrir(e.r, true) },
    { t: tr("informacion"), ico: ICO.info, f: () => info([e.r]) },
    "-",
    { t: tr("borrar"), ico: ICO.borrar, peligro: true, f: () => pedirBorrar([e.r], () => {
      V.l.splice(V.i, 1); if (V.i >= V.l.length) V.i = V.l.length - 1; vMostrar();
    }) },
  ]);
};

// ---------------- visor de texto ----------------
const T = { e: null, original: "", editando: false };
$("tcerrar").innerHTML = ICO.atras;
function abrirTexto(e, editar) {
  T.e = e; T.editando = false; T.original = ""; T.crlf = false;
  $("tnombre").textContent = e.n; $("tarea").value = tr("cargando"); $("tarea").readOnly = true;
  $("teditar").hidden = true; $("tguardar").hidden = true; $("tnota").hidden = true;
  $("vtexto").hidden = false; ponerZoom();
  pedir(p => Arc.texto(p, e.r), o => {
    if (T.e !== e) return;
    if (!o.ok) { $("tarea").value = textoError(o.error); return; }
    // 22-dic: los de Windows acaban las líneas en CRLF y la caja de texto las pasa a LF: se comparan sin eso (si no, siempre
    // decía que había cambios) y al guardar se les vuelve a poner
    T.crlf = /\r\n/.test(o.texto) && !/(^|[^\r])\n/.test(o.texto);
    $("tarea").value = o.texto; T.original = $("tarea").value;
    if (o.cortado) { $("tnota").textContent = tr("texto_cortado"); $("tnota").hidden = false; }
    else { $("teditar").hidden = false; if (editar) ponerEdicion(); }
  });
}
function ponerEdicion() { T.editando = true; $("tarea").readOnly = false; $("teditar").hidden = true; $("tguardar").hidden = false; $("tarea").focus(); }
$("teditar").onclick = ponerEdicion;
$("tguardar").onclick = () => {
  const e = T.e, txt = $("tarea").value, crlf = T.crlf;
  $("tguardar").disabled = true;
  pedir(p => Arc.guardarTexto(p, e.r, crlf ? txt.replace(/\n/g, "\r\n") : txt), o => {
    $("tguardar").disabled = false;
    if (!o.ok) { aviso(textoError(o.error)); return; }
    if (T.e === e) T.original = txt;   // si ya se abrió otro archivo, no se toca lo suyo
    aviso(tr("guardado")); recargar();
  });
};
function cerrarTexto(forzar) {
  if (!forzar && T.editando && $("tarea").value !== T.original) {
    confirmar(tr("salir_sin_guardar"), "", tr("salir"), () => cerrarTexto(true), true);
    return;
  }
  $("vtexto").hidden = true; T.e = null; $("tarea").value = "";
}
$("tcerrar").onclick = () => cerrarTexto(false);

// ---------------- ajustes ----------------
function abrirAjustes() {
  $("ajaspecto").innerHTML = Aspecto.html(tr); Aspecto.enlazar($("ajaspecto"));
  $("ajocultos").checked = cfg.ocultos; $("ajcarpetas").checked = cfg.carpetasPrimero; $("ajminisamba").checked = cfg.miniSamba;
  let t = 0; try { t = Arc.tamCache(); } catch (e) {}
  $("ajcachetam").textContent = tam(t);
  $("ajustes").hidden = false; ponerZoom();
}
$("ajocultos").onchange = e => { cfg.ocultos = e.target.checked; guardarCfg(); };
$("ajcarpetas").onchange = e => { cfg.carpetasPrimero = e.target.checked; guardarCfg(); };
$("ajminisamba").onchange = e => { cfg.miniSamba = e.target.checked; guardarCfg(); };
$("ajcache").onclick = () => { Arc.borrarCache(); $("ajcachetam").textContent = tam(0); aviso(tr("cache_borrada")); };
$("acerrar").onclick = () => { $("ajustes").hidden = true; pintar(); };
$("ajustes").addEventListener("click", e => { if (e.target === $("ajustes")) { $("ajustes").hidden = true; pintar(); } });
$("ajacerca").onclick = () => { $("aversion").textContent = tr("version", Arc.version()); $("acercadlg").hidden = false; ponerZoom(); };
$("acercacerrar").onclick = () => { $("acercadlg").hidden = true; };
$("acercadlg").addEventListener("click", e => { if (e.target === $("acercadlg")) $("acercadlg").hidden = true; });
$("acodigo").onclick = () => Arc.codigo();
$("afirma").onclick = $("bfirma").onclick = () => Arc.github();

// ---------------- atrás del móvil ----------------
window.atras = () => {
  if (!$("preg").hidden) return true;   // la copia espera respuesta: hay que elegir
  if (!$("capa").hidden) { cerrarDlg(); return true; }
  if (!$("acercadlg").hidden) { $("acercadlg").hidden = true; return true; }
  if (!$("ajustes").hidden) { $("ajustes").hidden = true; pintar(); return true; }
  if (!$("vtexto").hidden) { cerrarTexto(false); return true; }
  if (V.abierto) { cerrarVisor(); return true; }
  if (S.sel.size) { S.sel.clear(); pintar(); return true; }
  if (S.busca) { if (S.busca.global) irInicio(); else { pararBusqueda(); pintar(); } return true; }
  if (S.vista === "recientes" || S.vista === "papelera") { irInicio(); return true; }
  if (S.vista === "carpeta") { subirNivel(); return true; }
  return false;
};

// ---------------- volver a la app, compartido desde otra ----------------
function alVolver() {
  cargarTrabajos();
  if (S.vista === "inicio") { cargarInicio(); pintar(); }
  else if (S.ruta.startsWith("local:") && !S.cargando && $("capa").hidden && !V.abierto) abrirCarpeta(S.ruta, { silencio: true });
}
function leerRecibidos() {
  let l = []; try { l = JSON.parse(Arc.recibidos()); } catch (e) {}
  if (!l.length) return;
  S.recibir = l; S.porta = null; S.sel.clear();
  if (S.vista !== "inicio") pintar(); else irInicio();
}

// ---------------- arranque ----------------
traducirPagina();
cargarInicio();
pintar();
leerRecibidos();
cargarTrabajos();
