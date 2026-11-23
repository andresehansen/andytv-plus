#!/usr/bin/env python3
"""
Descarga la guía EPG real de Argentina (open-epg.com XMLTV) y genera epg-live.json
con los programas reales de hoy y mañana para los canales de AndyTV Plus.
"""
import gzip
import json
import os
import sys
import urllib.request
import xml.etree.ElementTree as ET
from datetime import datetime, timedelta, timezone

EPG_URLS = [
    "https://www.open-epg.com/files/argentina1.xml.gz",
    "https://www.open-epg.com/files/argentina2.xml.gz",
]

# Mapeo case-insensitive: ID en XMLTV (lowercase) -> ID interno en AndyTV Plus
XMLTV_TO_CHANNEL_ID = {
    "tn.ar": "tn",
    "telefe.ar": "telefe",
    "c5n.ar": "c5n",
    "el trece.ar": "eltrece",
    "eltrece.ar": "eltrece",
    "el nueve.ar": "elnueve",
    "elnueve.ar": "elnueve",
    "america tv.ar": "americatv",
    "america 2.ar": "americatv",
    "americatv.ar": "americatv",
    "a24.ar": "a24",
    "america 24.ar": "a24",
    "tv publica.ar": "tvpublica",
    "television publica.ar": "tvpublica",
    "la nacion+.ar": "lnmas",
    "ln+.ar": "lnmas",
    "cronica tv.ar": "cronica",
    "cronica.ar": "cronica",
    "canal rural.ar": "canalrural",
    "canal 26.ar": "canal26",
    "canal26.ar": "canal26",
    "quiero.ar": "quieromusica",
    # Canales deportivos (por si el usuario carga su propia lista extra BYOL)
    "espn.ar": "espn",
    "espn 2.ar": "espn2",
    "espn 3.ar": "espn3",
    "espn 4.ar": "espn4",
    "espn premium.ar": "espnpremium",
    "fox sports argentina.ar": "foxsports",
    "fox sports cono sur.ar": "foxsports",
    "fox sports 2.ar": "foxsports2",
    "fox sports 3.ar": "foxsports3",
    "tyc sports.ar": "tycsports",
    "tnt sports premium.ar": "tntsports",
    "tnt sports.ar": "tntsports",
}

INVALID_TITLES = {"", "no data", "no information", "sin datos", "sin información", "sin informacion", "n/a"}


def parse_xmltv_time(raw: str) -> int | None:
    """Convierte '20261121193000 +0000' o '20261121163000 -0300' a epoch ms UTC."""
    if not raw:
        return None
    parts = raw.strip().split()
    dt_str = parts[0][:14]
    tz_str = parts[1] if len(parts) > 1 else "+0000"
    try:
        dt = datetime.strptime(dt_str, "%Y%m%d%H%M%S")
        sign = 1 if tz_str.startswith("+") else -1
        tz_h = int(tz_str[1:3])
        tz_m = int(tz_str[3:5])
        tz = timezone(timedelta(hours=sign * tz_h, minutes=sign * tz_m))
        dt = dt.replace(tzinfo=tz)
        return int(dt.timestamp() * 1000)
    except Exception:
        return None


def main() -> int:
    root_dir = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    now_utc = datetime.now(timezone.utc)
    min_ms = int((now_utc - timedelta(hours=3)).timestamp() * 1000)
    max_ms = int((now_utc + timedelta(hours=48)).timestamp() * 1000)

    channels_data: dict[str, list[dict]] = {}
    used_source = ""

    for epg_url in EPG_URLS:
        try:
            req = urllib.request.Request(epg_url, headers={"User-Agent": "Mozilla/5.0"})
            with urllib.request.urlopen(req, timeout=25) as resp:
                raw_bytes = resp.read()
            xml_bytes = gzip.decompress(raw_bytes)
            xml_root = ET.fromstring(xml_bytes)
        except Exception as exc:
            print(f"Aviso: fallo descargando {epg_url}: {exc}", file=sys.stderr)
            continue

        for prog in xml_root.findall("programme"):
            xml_ch = prog.attrib.get("channel", "").strip().lower()
            local_id = XMLTV_TO_CHANNEL_ID.get(xml_ch)
            if not local_id:
                continue
            start_ms = parse_xmltv_time(prog.attrib.get("start", ""))
            stop_ms = parse_xmltv_time(prog.attrib.get("stop", ""))
            if not start_ms or not stop_ms or stop_ms < min_ms or start_ms > max_ms:
                continue
            title_el = prog.find("title")
            title = (title_el.text or "").strip() if title_el is not None else ""
            if title.lower() in INVALID_TITLES:
                continue
            channels_data.setdefault(local_id, []).append({
                "s": start_ms,
                "e": stop_ms,
                "t": title,
            })

        if channels_data:
            used_source = epg_url
            break

    if not channels_data:
        print("Error: no se obtuvieron programas reales de ninguna fuente EPG.", file=sys.stderr)
        return 1

    # Ordenar y deduplicar por hora de inicio
    for cid, items in channels_data.items():
        items.sort(key=lambda x: x["s"])
        dedup = []
        seen = set()
        for item in items:
            if item["s"] not in seen:
                seen.add(item["s"])
                dedup.append(item)
        channels_data[cid] = dedup

    payload = {
        "updatedAt": now_utc.isoformat(),
        "source": "open-epg.com (AR)",
        "channels": channels_data,
    }

    out_paths = [
        os.path.join(root_dir, "epg-live.json"),
        os.path.join(root_dir, "app", "src", "main", "assets", "www", "epg-live.json"),
    ]
    serialized = json.dumps(payload, ensure_ascii=False, separators=(",", ":"))
    for p in out_paths:
        os.makedirs(os.path.dirname(p), exist_ok=True)
        with open(p, "w", encoding="utf-8") as f:
            f.write(serialized)

    total_progs = sum(len(v) for v in channels_data.values())
    print(f"EPG actualizado ({used_source}): {len(channels_data)} canales, {total_progs} programas ({len(serialized)} bytes)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
