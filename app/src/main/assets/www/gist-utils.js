/* ==========================================================================
   ANDYTV PLUS - UTILIDADES BYOL (GIST, HEADERS, M3U, PORTALES Y ADBLOCK JSON)
   100% libre de URLs o dominios de terceros hardcodeados.
   ========================================================================== */
(function (root, factory) {
  if (typeof module === "object" && module.exports) {
    module.exports = factory();
  } else {
    root.AndyGistUtils = factory();
  }
}(typeof self !== "undefined" ? self : this, function () {
  "use strict";

  function normalizeText(str) {
    return String(str || "")
      .normalize("NFD")
      .replace(/[\u0300-\u036f]/g, "")
      .toLowerCase()
      .replace(/[^a-z0-9+\s]/g, " ")
      .replace(/\s+/g, " ")
      .trim();
  }

  function cleanChannelBaseName(name) {
    return String(name || "")
      .replace(/\s*\([^)]*\)/g, " ")
      .replace(/\s*\[[^\]]*\]/g, " ")
      .replace(/\s+/g, " ")
      .trim();
  }

  function slugifyId(str) {
    const base = normalizeText(str).replace(/[^a-z0-9]+/g, "_").replace(/^_+|_+$/g, "");
    return base || "canal_extra";
  }

  function escapeRegExp(str) {
    return str.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
  }

  function isHttpUrl(url) {
    return typeof url === "string" && /^https?:\/\//i.test(url.trim());
  }

  function isHlsStreamUrl(url) {
    if (!isHttpUrl(url)) return false;
    const trimmed = url.trim();
    try {
      const parsed = new URL(trimmed);
      const pathLower = (parsed.pathname || "").toLowerCase();
      if (pathLower.endsWith(".m3u8")) return true;
      return /\.m3u8(\?|$|&|#)/i.test(trimmed);
    } catch (e) {
      return /\.m3u8(\?|$|&|#)/i.test(trimmed);
    }
  }

  /**
   * Construye el objeto de headers HTTP para una fuente del Gist,
   * combinando `headers`, `referer` y `userAgent` sin duplicados por mayúsculas.
   */
  function buildSourceHeaders(rawSource) {
    const result = {};
    if (!rawSource || typeof rawSource !== "object") return result;

    const seenLower = new Set();

    if (rawSource.headers && typeof rawSource.headers === "object" && !Array.isArray(rawSource.headers)) {
      Object.keys(rawSource.headers).forEach((key) => {
        const cleanKey = String(key || "").trim();
        const rawVal = rawSource.headers[key];
        if (!cleanKey || rawVal === undefined || rawVal === null) return;
        const cleanVal = String(rawVal).trim();
        if (!cleanVal) return;
        result[cleanKey] = cleanVal;
        seenLower.add(cleanKey.toLowerCase());
      });
    }

    if (typeof rawSource.referer === "string" && rawSource.referer.trim() && !seenLower.has("referer")) {
      result.Referer = rawSource.referer.trim();
      seenLower.add("referer");
    }

    if (typeof rawSource.userAgent === "string" && rawSource.userAgent.trim() && !seenLower.has("user-agent")) {
      result["User-Agent"] = rawSource.userAgent.trim();
      seenLower.add("user-agent");
    }

    return result;
  }

  function findHeaderCaseInsensitive(headers, targetKeyLower) {
    if (!headers || typeof headers !== "object") return "";
    const foundKey = Object.keys(headers).find((k) => k.toLowerCase() === targetKeyLower);
    return foundKey ? String(headers[foundKey] || "") : "";
  }

  /**
   * Normaliza una fuente individual proveniente del Gist manteniendo
   * compatibilidad total hacia atrás con esquemas anteriores.
   */
  function normalizeGistSource(rawSource, index) {
    if (!rawSource || typeof rawSource !== "object") return null;
    const cleanUrl = typeof rawSource.url === "string" ? rawSource.url.trim() : "";
    if (!cleanUrl) return null;

    const rawTipo = typeof rawSource.tipo === "string"
      ? rawSource.tipo.trim().toLowerCase()
      : (typeof rawSource.type === "string" ? rawSource.type.trim().toLowerCase() : "");

    let resolvedTipo;
    if (rawTipo === "web_portal") {
      resolvedTipo = "web_portal";
    } else if (rawTipo === "hls" || rawTipo === "web_hls" || rawTipo === "web_bridge" || rawTipo === "embed" || rawTipo === "youtube-live" || rawTipo === "telefe-token") {
      resolvedTipo = (cleanUrl.includes("/embed2/") && rawTipo !== "web_portal") ? "web_hls" : rawTipo;
    } else if (cleanUrl.includes("/embed2/")) {
      resolvedTipo = "web_hls";
    } else if (isHlsStreamUrl(cleanUrl)) {
      resolvedTipo = "hls";
    } else {
      resolvedTipo = "web_hls";
    }

    const headers = buildSourceHeaders(rawSource);
    const referer = (typeof rawSource.referer === "string" && rawSource.referer.trim())
      ? rawSource.referer.trim()
      : findHeaderCaseInsensitive(headers, "referer");
    const userAgent = (typeof rawSource.userAgent === "string" && rawSource.userAgent.trim())
      ? rawSource.userAgent.trim()
      : findHeaderCaseInsensitive(headers, "user-agent");

    const normalized = {
      label: rawSource.etiqueta || rawSource.label || `Opción ${(index || 0) + 1}`,
      tipo: resolvedTipo,
      type: resolvedTipo,
      url: cleanUrl,
      referer: referer,
      userAgent: userAgent,
      headers: headers
    };

    if (typeof rawSource.useProxy === "boolean") {
      normalized.useProxy = rawSource.useProxy;
    }
    if (typeof rawSource.preferNativeAndroid === "boolean") {
      normalized.preferNativeAndroid = rawSource.preferNativeAndroid;
    }
    if (rawSource.ytVideoId) {
      normalized.ytVideoId = rawSource.ytVideoId;
    }
    if (rawSource.adblock !== undefined) {
      normalized.adblock = Boolean(rawSource.adblock);
    }

    return normalized;
  }

  /**
   * Parser liviano de listas M3U / M3U8.
   * Extrae #EXTINF, #EXTVLCOPT (referrer / user-agent) y filtra streams .m3u8.
   */
  function parseM3uPlaylist(m3uText) {
    if (typeof m3uText !== "string" || !m3uText.trim()) return [];
    const lines = m3uText.split(/\r?\n/);
    const entries = [];
    let pendingMeta = null;
    let pendingHeaders = {};

    for (let i = 0; i < lines.length; i++) {
      const line = lines[i].trim();
      if (!line) continue;

      if (line.startsWith("#EXTINF:")) {
        const commaIdx = line.lastIndexOf(",");
        const displayName = commaIdx >= 0 ? line.slice(commaIdx + 1).trim() : "";
        const attrPart = commaIdx >= 0 ? line.slice(8, commaIdx) : line.slice(8);

        const getAttr = (attrName) => {
          const re = new RegExp(attrName + '="([^"]*)"', "i");
          const m = attrPart.match(re);
          return m ? m[1].trim() : "";
        };

        pendingMeta = {
          name: displayName || getAttr("tvg-name") || "Canal M3U",
          tvgName: getAttr("tvg-name"),
          tvgId: getAttr("tvg-id"),
          tvgLogo: getAttr("tvg-logo"),
          groupTitle: getAttr("group-title")
        };
        pendingHeaders = {};
        const attrRef = getAttr("http-referrer");
        const attrUa = getAttr("http-user-agent");
        if (attrRef) pendingHeaders.Referer = attrRef;
        if (attrUa) pendingHeaders["User-Agent"] = attrUa;
      } else if (line.startsWith("#EXTVLCOPT:")) {
        const opt = line.slice("#EXTVLCOPT:".length).trim();
        const eqIdx = opt.indexOf("=");
        if (eqIdx > 0) {
          const k = opt.slice(0, eqIdx).trim().toLowerCase();
          const v = opt.slice(eqIdx + 1).trim();
          if (k === "http-referrer" && v) pendingHeaders.Referer = v;
          if (k === "http-user-agent" && v) pendingHeaders["User-Agent"] = v;
        }
      } else if (!line.startsWith("#")) {
        if (pendingMeta && isHlsStreamUrl(line)) {
          entries.push({
            name: pendingMeta.name,
            tvgName: pendingMeta.tvgName,
            tvgId: pendingMeta.tvgId,
            tvgLogo: pendingMeta.tvgLogo,
            groupTitle: pendingMeta.groupTitle,
            url: line,
            headers: Object.assign({}, pendingHeaders)
          });
        }
        pendingMeta = null;
        pendingHeaders = {};
      }
    }

    return entries;
  }

  /**
   * Extrae las configuraciones de listas .m3u declaradas en el Gist del usuario.
   * Soporta `m3u_sources[]` y el esquema retrocompatible `iptv_org_ar_url` + `iptv_org_whitelist`.
   */
  function collectM3uConfigs(gistData) {
    if (!gistData || typeof gistData !== "object") return [];
    const configs = [];
    const seenUrls = new Set();

    if (Array.isArray(gistData.m3u_sources)) {
      gistData.m3u_sources.forEach((item, idx) => {
        if (!item || typeof item !== "object" || !isHttpUrl(item.url)) return;
        const url = item.url.trim();
        if (seenUrls.has(url)) return;
        seenUrls.add(url);
        configs.push({
          nombre: item.nombre || item.label || `M3U ${idx + 1}`,
          url: url,
          categoria: item.categoria || "aire",
          whitelist: Array.isArray(item.whitelist) ? item.whitelist : [],
          maxNewChannels: typeof item.max_channels === "number" ? item.max_channels : 80
        });
      });
    }

    if (isHttpUrl(gistData.iptv_org_ar_url)) {
      const url = gistData.iptv_org_ar_url.trim();
      if (!seenUrls.has(url)) {
        seenUrls.add(url);
        configs.push({
          nombre: "M3U Whitelist",
          url: url,
          categoria: "aire",
          whitelist: Array.isArray(gistData.iptv_org_whitelist) ? gistData.iptv_org_whitelist : [],
          maxNewChannels: 60
        });
      }
    }

    return configs;
  }

  function matchesWhitelist(entry, whitelist) {
    if (!Array.isArray(whitelist) || whitelist.length === 0) return true;
    const candidates = [
      normalizeText(cleanChannelBaseName(entry.name)),
      normalizeText(entry.tvgName)
    ].filter(Boolean);

    return whitelist.some((term) => {
      const normTerm = normalizeText(term);
      if (!normTerm) return false;
      return candidates.some((cand) => cand === normTerm || cand.startsWith(normTerm + " "));
    });
  }

  /**
   * Fusiona entradas .m3u filtradas por whitelist y deduplicadas contra los canales existentes.
   */
  function mergeM3uEntries(mergedChannels, m3uEntries, options) {
    const opts = options || {};
    const whitelist = Array.isArray(opts.whitelist) ? opts.whitelist : [];
    const category = String(opts.categoria || "aire").toLowerCase();
    const labelPrefix = opts.labelPrefix || "M3U";
    const maxNewChannels = typeof opts.maxNewChannels === "number" ? opts.maxNewChannels : 80;

    let addedChannels = 0;
    let addedSources = 0;

    (m3uEntries || []).forEach((entry) => {
      if (!entry || !isHlsStreamUrl(entry.url)) return;
      if (!matchesWhitelist(entry, whitelist)) return;

      const baseName = cleanChannelBaseName(entry.name) || entry.name;
      const normBase = normalizeText(baseName);
      const normTvg = normalizeText(entry.tvgName);
      const slug = slugifyId(baseName);

      const existing = mergedChannels.find((ch) => {
        const chName = normalizeText(ch.name);
        const chSub = normalizeText(ch.subtitle);
        return ch.id === slug ||
          chName === normBase ||
          (normTvg && chName === normTvg) ||
          (chSub && chSub === normBase);
      });

      const headers = buildSourceHeaders({ headers: entry.headers || {} });
      const newSource = {
        label: `${labelPrefix}: ${entry.name}`,
        tipo: "hls",
        type: "hls",
        url: entry.url,
        referer: findHeaderCaseInsensitive(headers, "referer"),
        userAgent: findHeaderCaseInsensitive(headers, "user-agent"),
        headers: headers
      };

      if (existing) {
        if (!Array.isArray(existing.sources)) existing.sources = [];
        const dup = existing.sources.some((s) => s && s.url === newSource.url);
        if (!dup) {
          existing.sources.push(newSource);
          addedSources++;
        }
      } else if (addedChannels < maxNewChannels) {
        const shortLabel = baseName.slice(0, 8);
        mergedChannels.push({
          id: slug,
          number: mergedChannels.length + 1,
          category: category,
          name: baseName,
          subtitle: entry.groupTitle || labelPrefix,
          themeClass: `card-${slug.replace(/[^a-z0-9]/g, "")}`,
          type: "hls",
          currentSourceIndex: 0,
          sources: [newSource],
          logoSvg: `<svg viewBox="0 0 100 100"><rect width="100" height="100" rx="20" fill="#0f172a"/><text x="50" y="55" font-family="sans-serif" font-weight="900" font-size="18" fill="#38bdf8" text-anchor="middle">${shortLabel}</text><text x="50" y="78" font-family="sans-serif" font-weight="800" font-size="11" fill="#94a3b8" text-anchor="middle">M3U HLS</text></svg>`
        });
        addedChannels++;
        addedSources++;
      }
    });

    return { addedChannels: addedChannels, addedSources: addedSources };
  }

  /**
   * Normaliza la sección `portales[]` del Gist BYOL.
   */
  function normalizePortals(gistData) {
    if (!gistData || !Array.isArray(gistData.portales)) return [];
    const seen = new Set();
    const portals = [];

    gistData.portales.forEach((p, idx) => {
      if (!p || typeof p !== "object" || !isHttpUrl(p.url)) return;
      const cleanUrl = p.url.trim();
      if (seen.has(cleanUrl)) return;
      seen.add(cleanUrl);

      const nombre = String(p.nombre || p.name || `Portal ${idx + 1}`).trim();
      const id = String(p.id || slugifyId("portal_" + nombre)).trim();

      portals.push({
        id: id,
        nombre: nombre,
        categoria: String(p.categoria || "Portales").trim(),
        descripcion: String(p.descripcion || p.subtitle || "Portal Web interactivo").trim(),
        url: cleanUrl,
        userAgent: typeof p.userAgent === "string" ? p.userAgent.trim() : "",
        referer: typeof p.referer === "string" ? p.referer.trim() : "",
        adblock: p.adblock !== false
      });
    });

    return portals;
  }

  /**
   * Normaliza los dominios de bloqueo de anuncios provenientes exclusivamente del Gist JSON.
   * Soporta `adblock_extra_domains` y `adblock_domains`.
   */
  function normalizeAdBlockDomains(gistData) {
    if (!gistData || typeof gistData !== "object") return [];
    const rawList = []
      .concat(Array.isArray(gistData.adblock_domains) ? gistData.adblock_domains : [])
      .concat(Array.isArray(gistData.adblock_extra_domains) ? gistData.adblock_extra_domains : []);

    const seen = new Set();
    const cleaned = [];

    rawList.forEach((item) => {
      if (typeof item !== "string") return;
      let val = item.trim().toLowerCase();
      if (!val) return;
      val = val.replace(/^https?:\/\//, "").replace(/^\/\//, "").replace(/\/+$/, "");
      if (!val || val.includes(" ") || seen.has(val)) return;
      seen.add(val);
      cleaned.push(val);
    });

    return cleaned;
  }

  return {
    normalizeText: normalizeText,
    cleanChannelBaseName: cleanChannelBaseName,
    slugifyId: slugifyId,
    isHttpUrl: isHttpUrl,
    isHlsStreamUrl: isHlsStreamUrl,
    buildSourceHeaders: buildSourceHeaders,
    normalizeGistSource: normalizeGistSource,
    parseM3uPlaylist: parseM3uPlaylist,
    collectM3uConfigs: collectM3uConfigs,
    matchesWhitelist: matchesWhitelist,
    mergeM3uEntries: mergeM3uEntries,
    normalizePortals: normalizePortals,
    normalizeAdBlockDomains: normalizeAdBlockDomains
  };
}));
