#!/usr/bin/env python3
"""
Descarga la guía EPG real de Argentina (iptv-epg.org XMLTV) y genera epg-live.json
con los programas de hoy y mañana para los canales de AndyTV Plus.
"""
import gzip
import json
import os
import sys
import urllib.request
import xml.etree.ElementTree as ET
from datetime import datetime, timedelta, timezone

EPG_URL = "https://iptv-epg.org/files/epg-ar.xml.gz"

# Mapeo: ID en XMLTV -> ID interno en AndyTV Plus (puede incluir canales extra por nombre/id)
XMLTV_TO_CHANNEL_ID = {
    "TN.ar": "tn",
    "Telefe.ar": "telefe",
    "C5N.ar": "c5n",
    "ELTrece.ar": "eltrece",
    "ELNueve.ar": "elnueve",
    "AmericaTV.ar": "americatv",
    "A24.ar": "a24",
    "TVPublica.ar": "tvpublica",
    "TelevisionPublica.ar": "tvpublica",
    "LN+.ar": "lnmas",
    "CronicaTV.ar": "cronica",
    "CanalRural.ar": "canalrural",
    "Canal26.ar": "canal26",
    "Quiero.ar": "quieromusica",
    # Canales deportivos (por si el usuario carga su propia lista extra BYOL)
    "ESPN.ar": "espn",
    "ESPN2.ar": "espn2",
    "ESPN3.ar": "espn3",
    "ESPN4.ar": "espn4",
    "ESPNPremium.ar": "espnpremium",
    "FOXSportsConoSur.ar": "foxsports",
    "FOXSports2.ar": "foxsports2",
    "FOXSports3.ar": "foxsports3",
    "TyCSports.ar": "tycsports",
    "TNTSports.ar": "tntsports",
}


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
    req = urllib.request.Request(EPG_URL, headers={"User-Agent": "AndyTV-EPG-Sync/1.0"})
    try:
        with urllib.request.urlopen(req, timeout=25) as resp:
            raw_bytes = resp.read()
        xml_bytes = gzip.decompress(raw_bytes)
    except Exception as exc:
        print(f"Error descargando EPG: {exc}", file=sys.stderr)
        return 1

    xml_root = ET.fromstring(xml_bytes)
    now_utc = datetime.now(timezone.utc)
    min_ms = int((now_utc - timedelta(hours=3)).timestamp() * 1000)
    max_ms = int((now_utc + timedelta(hours=48)).timestamp() * 1000)

    channels_data: dict[str, list[dict]] = {}
    for prog in xml_root.findall("programme"):
        xml_ch = prog.attrib.get("channel", "")
        local_id = XMLTV_TO_CHANNEL_ID.get(xml_ch)
        if not local_id:
            continue
        start_ms = parse_xmltv_time(prog.attrib.get("start", ""))
        stop_ms = parse_xmltv_time(prog.attrib.get("stop", ""))
        if not start_ms or not stop_ms or stop_ms < min_ms or start_ms > max_ms:
            continue
        title_el = prog.find("title")
        title = (title_el.text or "").strip() if title_el is not None else ""
        if not title:
            continue
        channels_data.setdefault(local_id, []).append({
            "s": start_ms,
            "e": stop_ms,
            "t": title,
        })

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
        "source": "iptv-epg.org (AR)",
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
    print(f"EPG actualizado: {len(channels_data)} canales, {total_progs} programas ({len(serialized)} bytes)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
