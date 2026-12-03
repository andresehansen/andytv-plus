const test = require("node:test");
const assert = require("node:assert");
const fs = require("fs");
const path = require("path");

const root = path.join(__dirname, "..");
const gistUtils = require(path.join(root, "gist-utils.js"));

test("canales_extra.template.json: estructura y esquema válidos para Secret Gist BYOL v2", () => {
  const file = path.join(root, "canales_extra.template.json");
  assert.strictEqual(fs.existsSync(file), true, "El archivo template debe existir");
  const data = JSON.parse(fs.readFileSync(file, "utf8"));
  assert.strictEqual(typeof data.version, "number");
  assert.strictEqual(Array.isArray(data.iptv_org_whitelist), true);
  assert.strictEqual(Array.isArray(data.m3u_sources), true);
  assert.strictEqual(Array.isArray(data.adblock_extra_domains), true);
  assert.strictEqual(Array.isArray(data.portales), true);
  assert.strictEqual(data.portales.length >= 1, true);
  assert.strictEqual(Array.isArray(data.canales), true);
  assert.strictEqual(data.canales.length >= 1, true);

  data.canales.forEach(ch => {
    assert.ok(ch.id, "Cada canal debe tener id");
    assert.ok(ch.nombre, "Cada canal debe tener nombre");
    assert.ok(ch.categoria, "Cada canal debe tener categoria");
    assert.ok(Array.isArray(ch.fuentes) && ch.fuentes.length > 0, "Cada canal debe tener fuentes");
    ch.fuentes.forEach(f => {
      assert.ok(f.etiqueta, "Fuente debe tener etiqueta");
      assert.ok(f.tipo, "Fuente debe tener tipo");
      assert.ok(f.url, "Fuente debe tener url");
    });
  });

  data.portales.forEach(p => {
    assert.ok(p.id, "Cada portal debe tener id");
    assert.ok(p.nombre, "Cada portal debe tener nombre");
    assert.ok(p.url && /^https?:\/\//i.test(p.url), "Cada portal debe tener url http(s)");
  });
});

test("gist-utils: buildSourceHeaders y normalizeGistSource propagan referer, userAgent y headers sin romper retrocompatibilidad", () => {
  const full = gistUtils.normalizeGistSource({
    etiqueta: "HLS Con Headers",
    tipo: "hls",
    url: "https://ejemplo.invalid/live/ch1.m3u8",
    referer: "https://ejemplo.invalid/",
    userAgent: "CustomTV/1.0",
    headers: {
      Origin: "https://ejemplo.invalid",
      "X-Token": "abc"
    }
  }, 0);

  assert.strictEqual(full.tipo, "hls");
  assert.strictEqual(full.headers.Referer, "https://ejemplo.invalid/");
  assert.strictEqual(full.headers["User-Agent"], "CustomTV/1.0");
  assert.strictEqual(full.headers.Origin, "https://ejemplo.invalid");
  assert.strictEqual(full.headers["X-Token"], "abc");

  // Retrocompatibilidad: fuente legacy sin headers ni userAgent
  const legacy = gistUtils.normalizeGistSource({
    etiqueta: "Legacy",
    tipo: "hls",
    url: "https://ejemplo.invalid/live/ch2.m3u8"
  }, 1);
  assert.strictEqual(legacy.tipo, "hls");
  assert.deepStrictEqual(legacy.headers, {});
  assert.strictEqual(legacy.referer, "");

  // Tipo web_portal se conserva intacto
  const portalSrc = gistUtils.normalizeGistSource({
    etiqueta: "Abrir Portal",
    tipo: "web_portal",
    url: "https://ejemplo.invalid/tv"
  }, 0);
  assert.strictEqual(portalSrc.tipo, "web_portal");
});

test("gist-utils: parseM3uPlaylist y mergeM3uEntries filtran por whitelist, extraen EXTVLCOPT y deduplican", () => {
  const sampleM3u = [
    "#EXTM3U",
    '#EXTINF:-1 tvg-name="TN" group-title="Noticias",TN (1080p)',
    "#EXTVLCOPT:http-referrer=https://ejemplo.invalid/ref/",
    "https://ejemplo.invalid/tn_m3u.m3u8",
    '#EXTINF:-1 tvg-name="TNT Sports" group-title="Deportes",TNT Sports HD',
    "https://ejemplo.invalid/tnt.m3u8",
    '#EXTINF:-1 tvg-name="Canal Nuevo" group-title="Aire",Canal Nuevo (720p)',
    "https://ejemplo.invalid/nuevo.m3u8",
    '#EXTINF:-1 tvg-name="No HLS",Canal MP4',
    "https://ejemplo.invalid/video.mp4"
  ].join("\n");

  const parsed = gistUtils.parseM3uPlaylist(sampleM3u);
  assert.strictEqual(parsed.length, 3, "Solo debe incluir URLs .m3u8");
  assert.strictEqual(parsed[0].headers.Referer, "https://ejemplo.invalid/ref/");

  const merged = [
    {
      id: "tn",
      number: 1,
      category: "noticias",
      name: "TN",
      subtitle: "Todo Noticias",
      sources: [{ label: "Oficial", type: "hls", url: "https://ejemplo.invalid/tn_oficial.m3u8" }]
    }
  ];

  const stats = gistUtils.mergeM3uEntries(merged, parsed, {
    whitelist: ["TN", "Canal Nuevo"],
    categoria: "aire",
    labelPrefix: "Lista M3U"
  });

  // TN debe agregarse como fuente secundaria sin duplicar canal, y TNT NO debe pasar la whitelist de "TN"
  assert.strictEqual(merged.length, 2, "Debe haber 2 canales (TN existente + Canal Nuevo)");
  assert.strictEqual(merged[0].sources.length, 2, "TN debe recibir la fuente M3U secundaria");
  assert.strictEqual(merged[0].sources[1].tipo, "hls");
  assert.strictEqual(merged[0].sources[1].headers.Referer, "https://ejemplo.invalid/ref/");
  assert.strictEqual(merged[1].name, "Canal Nuevo");
  assert.strictEqual(stats.addedChannels, 1);
  assert.strictEqual(stats.addedSources, 2);

  // collectM3uConfigs no debe auto-inyectar iptv_org_ar_url (evita duplicar canales regionales en la grilla)
  const cfgs = gistUtils.collectM3uConfigs({
    iptv_org_ar_url: "https://ejemplo.invalid/ar.m3u",
    iptv_org_whitelist: ["Telefe", "TV Pública"],
    m3u_sources: [{ nombre: "Explícita", url: "https://ejemplo.invalid/extra.m3u" }]
  });
  assert.strictEqual(cfgs.length, 1);
  assert.strictEqual(cfgs[0].nombre, "Explícita");
});

test("gist-utils: normalizePortals y normalizeAdBlockDomains sanitizan entradas del JSON (portales y mas_contenido)", () => {
  const portals = gistUtils.normalizePortals({
    mas_contenido: [
      { id: "mc1", nombre: "Cine Ejemplo", url: "https://ejemplo.invalid/inicio.php" }
    ],
    portales: [
      { id: "p1", nombre: "Portal Uno", url: "https://ejemplo.invalid/tv" },
      { id: "p_dup", nombre: "Duplicado", url: "https://ejemplo.invalid/inicio.php" },
      { id: "p_bad", nombre: "Inválido", url: "javascript:alert(1)" }
    ]
  });
  assert.strictEqual(portals.length, 2);
  assert.strictEqual(portals[0].id, "mc1");
  assert.strictEqual(portals[0].categoria, "Más Contenido");
  assert.strictEqual(portals[1].id, "p1");
  assert.strictEqual(portals[1].adblock, true);

  const domains = gistUtils.normalizeAdBlockDomains({
    adblock_extra_domains: ["https://ADS.Ejemplo.Invalid/", "ads.ejemplo.invalid", "  ", "pop.ejemplo.invalid"]
  });
  assert.deepStrictEqual(domains, ["ads.ejemplo.invalid", "pop.ejemplo.invalid"]);
});

test("assets/www: index.html, gist-utils.js y sw.js están sincronizados con la raíz", () => {
  ["index.html", "gist-utils.js", "sw.js"].forEach((rel) => {
    const rootContent = fs.readFileSync(path.join(root, rel), "utf8");
    const assetContent = fs.readFileSync(path.join(root, "app", "src", "main", "assets", "www", rel), "utf8");
    assert.strictEqual(rootContent, assetContent, `${rel} debe estar sincronizado con app/src/main/assets/www/${rel}`);
  });
});

test("Android TV: appId/appName separados (AndyTV Plus 3), aislamiento OTA, AdBlock 100% JSON y módulo MÁS CONTENIDO", () => {
  const gradle = fs.readFileSync(path.join(root, "app", "build.gradle"), "utf8");
  assert.match(gradle, /applicationId\s+"com\.mitele\.tv\.plus\.v3"/, "Debe usar applicationId nuevo para no pisar v2");
  assert.match(gradle, /appName:\s*"AndyTV Plus 3"/, "Debe usar nombre de app separado");
  assert.match(gradle, /REMOTE_APP_URL",\s*'"file:\/\/\/android_asset\/www\/index\.html"'/, "v3 debe usar UI empaquetada aislada para proteger OTA de v2");

  const indexHtml = fs.readFileSync(path.join(root, "index.html"), "utf8");
  assert.match(indexHtml, /Más Contenido/, "La UI debe incluir la pestaña Más Contenido");

  const mainJava = fs.readFileSync(path.join(root, "app", "src", "main", "java", "com", "mitele", "tv", "MainActivity.java"), "utf8");
  const adBlockJava = fs.readFileSync(path.join(root, "app", "src", "main", "java", "com", "mitele", "tv", "AdBlockFilter.java"), "utf8");
  const bridgeJava = fs.readFileSync(path.join(root, "app", "src", "main", "java", "com", "mitele", "tv", "WebAppInterface.java"), "utf8");
  const portalJava = fs.readFileSync(path.join(root, "app", "src", "main", "java", "com", "mitele", "tv", "PortalBrowserOverlay.java"), "utf8");

  // Verificar que no haya dominios de anuncios ni sitios externos hardcodeados en el repo (BYOL estricto)
  ["doubleclick.net", "googlesyndication.com", "popads.net", "propellerads.com", "pelisjuanita"].forEach((d) => {
    assert.strictEqual(mainJava.includes(d), false, `MainActivity.java no debe hardcodear ${d}`);
    assert.strictEqual(adBlockJava.includes(d), false, `AdBlockFilter.java no debe hardcodear ${d}`);
    assert.strictEqual(indexHtml.includes(d), false, `index.html no debe hardcodear ${d}`);
  });

  // Verificar puente JS y módulo PortalBrowserOverlay (control remoto + 0-9 + inicio + fullscreen + sniffer)
  assert.match(bridgeJava, /void\s+openWebPortal\s*\(/);
  assert.match(bridgeJava, /void\s+setAdBlockExtraDomains\s*\(/);
  assert.match(bridgeJava, /void\s+seekNativeRelativeMs\s*\(/);
  assert.match(bridgeJava, /void\s+toggleNativePlayPause\s*\(/);
  assert.match(bridgeJava, /void\s+seekNativeToLive\s*\(/);
  assert.match(mainJava, /setBackBuffer\s*\(/);
  assert.match(mainJava, /KEYCODE_MEDIA_PLAY_PAUSE/);
  assert.match(mainJava, /KEYCODE_MEDIA_RECORD/);
  assert.match(mainJava, /ERROR_CODE_BEHIND_LIVE_WINDOW/);
  assert.match(indexHtml, /id="dvr-controls-bar"/);
  assert.match(indexHtml, /dvrAcceleratedSeek/);
  assert.match(indexHtml, /enablejsapi=1/);
  assert.match(indexHtml, /backBufferLength:\s*180/);
  assert.match(portalJava, /onShowCustomView/);
  assert.match(portalJava, /onHideCustomView/);
  assert.match(portalJava, /KEYCODE_CHANNEL_UP/);
  assert.match(portalJava, /injectDigitToFocusedInput/);
  assert.match(portalJava, /injectBackspaceToFocusedInput/);
  assert.match(portalJava, /btnHome/);
  assert.match(portalJava, /\.m3u8/);
  assert.match(portalJava, /\.mpd/);
});

test("manifest.json: PWA manifest válido", () => {
  const manifestFile = path.join(root, "manifest.json");
  assert.strictEqual(fs.existsSync(manifestFile), true);
  const manifest = JSON.parse(fs.readFileSync(manifestFile, "utf8"));
  assert.strictEqual(manifest.name, "AndyTV Plus");
  assert.strictEqual(manifest.display, "fullscreen");
});
