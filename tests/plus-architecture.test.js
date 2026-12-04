const test = require("node:test");
const assert = require("node:assert");
const fs = require("fs");
const path = require("path");

const root = path.join(__dirname, "..");

test("canales_extra.template.json: estructura y esquema válidos para Secret Gist", () => {
  const file = path.join(root, "canales_extra.template.json");
  assert.strictEqual(fs.existsSync(file), true, "El archivo template debe existir");
  const data = JSON.parse(fs.readFileSync(file, "utf8"));
  assert.strictEqual(typeof data.version, "number");
  assert.strictEqual(Array.isArray(data.iptv_org_whitelist), true);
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
});

test("manifest.json: PWA manifest válido", () => {
  const manifestFile = path.join(root, "manifest.json");
  assert.strictEqual(fs.existsSync(manifestFile), true);
  const manifest = JSON.parse(fs.readFileSync(manifestFile, "utf8"));
  assert.strictEqual(manifest.name, "AndyTV Plus");
  assert.strictEqual(manifest.display, "fullscreen");
});

test("assets/www: index.html está sincronizado con la raíz", () => {
  const rootHtml = fs.readFileSync(path.join(root, "index.html"), "utf8");
  const assetHtml = fs.readFileSync(path.join(root, "app", "src", "main", "assets", "www", "index.html"), "utf8");
  assert.strictEqual(rootHtml, assetHtml, "index.html debe coincidir 100% con app/src/main/assets/www/index.html");
});

test("Android TV DVR/Timeshift: WebViewAssetLoader HTTPS, HlsTimeshiftProxy, controles DVR y aislamiento OTA", () => {
  const gradle = fs.readFileSync(path.join(root, "app", "build.gradle"), "utf8");
  assert.match(gradle, /applicationId\s+"com\.mitele\.tv\.plus\.v3"/);
  assert.match(gradle, /https:\/\/appassets\.androidplatform\.net\/assets\/www\/index\.html/);

  const mainJava = fs.readFileSync(path.join(root, "app", "src", "main", "java", "com", "mitele", "tv", "MainActivity.java"), "utf8");
  const bridgeJava = fs.readFileSync(path.join(root, "app", "src", "main", "java", "com", "mitele", "tv", "WebAppInterface.java"), "utf8");
  const proxyJava = fs.readFileSync(path.join(root, "app", "src", "main", "java", "com", "mitele", "tv", "HlsTimeshiftProxy.java"), "utf8");
  const indexHtml = fs.readFileSync(path.join(root, "index.html"), "utf8");

  assert.match(mainJava, /WebViewAssetLoader/);
  assert.match(mainJava, /HlsTimeshiftProxy/);
  assert.match(mainJava, /setBackBuffer\s*\(/);
  assert.match(mainJava, /ERROR_CODE_BEHIND_LIVE_WINDOW/);
  assert.match(mainJava, /KEYCODE_MEDIA_RECORD/);
  assert.match(mainJava, /KEYCODE_MEDIA_PLAY_PAUSE/);
  assert.match(bridgeJava, /void\s+seekNativeRelativeMs\s*\(/);
  assert.match(bridgeJava, /void\s+toggleNativePlayPause\s*\(/);
  assert.match(bridgeJava, /void\s+seekNativeToLive\s*\(/);
  assert.match(proxyJava, /#EXT-X-MEDIA-SEQUENCE:/);
  assert.match(indexHtml, /id="dvr-controls-bar"/);
  assert.match(indexHtml, /dvrAcceleratedSeek/);
  assert.match(indexHtml, /ensureYoutubeJsApiUrl/);
});
