import http.server
import json
import os
import re
import socketserver
import urllib.parse
import urllib.request

PORT = 8080
BASE_DIR = os.path.dirname(os.path.abspath(__file__))
CHROME_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"


def resolve_dynamic_m3u8(raw_url, referer=""):
    """Extrae el flujo HLS (.m3u8) desde el reproductor web sin páginas intermedias."""
    ref = referer.strip() if referer else raw_url
    req1 = urllib.request.Request(raw_url, headers={"User-Agent": CHROME_UA, "Referer": ref})
    html1 = urllib.request.urlopen(req1, timeout=6).read().decode("utf-8", errors="ignore")

    # Si es puente con /embed2/, seguir hacia el embed directo
    if "/embed2/" not in raw_url:
        m_embed = re.search(r"https?://[^\s\"'<>]*/embed2/[^\s\"'<>]+", html1, re.I)
        if m_embed:
            raw_url = m_embed.group(0).replace("&amp;", "&")
            req1 = urllib.request.Request(raw_url, headers={"User-Agent": CHROME_UA, "Referer": ref})
            html1 = urllib.request.urlopen(req1, timeout=6).read().decode("utf-8", errors="ignore")

    m_stream = re.search(r"https?://[^\s\"'<>]+/stream\.php\?[^\s\"'<>]+", html1, re.I)
    if not m_stream:
        return None, None
    stream_url = m_stream.group(0).replace("&amp;", "&")

    req2 = urllib.request.Request(stream_url, headers={"User-Agent": CHROME_UA, "Referer": raw_url})
    html2 = urllib.request.urlopen(req2, timeout=6).read().decode("utf-8", errors="ignore")

    parsed_stream = urllib.parse.urlparse(stream_url)
    origin = f"{parsed_stream.scheme}://{parsed_stream.netloc}"
    stream_headers = {"Referer": origin + "/", "Origin": origin}

    m_m3u8 = re.search(r"https?://[^\s\"'<>]+\.m3u8\?token=[^\s\"'<>]+", html2, re.I)
    if not m_m3u8:
        m_m3u8 = re.search(r"[\"'](https?://[^\s\"']+\.m3u8[^\s\"']*)[\"']", html2, re.I)
        return (m_m3u8.group(1), stream_headers) if m_m3u8 else (None, None)
    return m_m3u8.group(0), stream_headers


def rewrite_m3u8(playlist_text, base_url, headers_json_str):
    """Reescribe URLs relativas y absolutas de un .m3u8 para pasarlas por /api/proxy con los mismos headers."""
    encoded_headers = urllib.parse.quote(headers_json_str or "{}", safe="")

    def wrap(target):
        abs_url = urllib.parse.urljoin(base_url, target.strip())
        return f"/api/proxy?url={urllib.parse.quote(abs_url, safe='')}&headers={encoded_headers}"

    out_lines = []
    for raw_line in playlist_text.splitlines():
        line = raw_line.strip()
        if not line:
            out_lines.append(raw_line)
            continue
        if line.startswith("#"):
            # Reescribir atributos URI="..." dentro de #EXT-X-KEY, #EXT-X-MAP, #EXT-X-MEDIA
            if 'URI="' in line:
                line = re.sub(r'URI="([^"]+)"', lambda m: f'URI="{wrap(m.group(1))}"', line)
            out_lines.append(line)
        else:
            out_lines.append(wrap(line))
    return "\n".join(out_lines) + "\n"


class AndyTVHandler(http.server.SimpleHTTPRequestHandler):
    def __init__(self, *args, **kwargs):
        super().__init__(*args, directory=BASE_DIR, **kwargs)

    def do_GET(self):
        parsed = urllib.parse.urlparse(self.path)
        if parsed.path == "/api/resolve":
            params = urllib.parse.parse_qs(parsed.query)
            target_url = params.get("url", [""])[0]
            referer = params.get("referer", [""])[0]
            try:
                m3u8, headers = resolve_dynamic_m3u8(target_url, referer) if target_url else (None, None)
                body = json.dumps({"ok": bool(m3u8), "m3u8": m3u8, "headers": headers or {}}).encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Cache-Control", "no-store")
                self.end_headers()
                self.wfile.write(body)
            except Exception as exc:
                body = json.dumps({"ok": False, "error": str(exc)}).encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.end_headers()
                self.wfile.write(body)
            return

        if parsed.path == "/api/proxy":
            params = urllib.parse.parse_qs(parsed.query)
            target_url = params.get("url", [""])[0]
            headers_raw = params.get("headers", ["{}"])[0]
            if not target_url or not re.match(r"^https?://", target_url, re.I):
                self.send_error(400, "Invalid url")
                return

            req_headers = {"User-Agent": CHROME_UA, "Accept": "*/*"}
            try:
                parsed_headers = json.loads(headers_raw)
                if isinstance(parsed_headers, dict):
                    for k, v in parsed_headers.items():
                        if k and v:
                            req_headers[str(k)] = str(v)
            except Exception:
                pass

            try:
                req = urllib.request.Request(target_url, headers=req_headers)
                with urllib.request.urlopen(req, timeout=10) as resp:
                    final_url = resp.geturl()
                    content_type = resp.headers.get("Content-Type", "application/octet-stream")
                    data = resp.read()

                is_m3u8 = (
                    ".m3u8" in urllib.parse.urlparse(final_url).path.lower()
                    or "mpegurl" in content_type.lower()
                    or data[:7] == b"#EXTM3U"
                )
                if is_m3u8:
                    text = data.decode("utf-8", errors="ignore")
                    rewritten = rewrite_m3u8(text, final_url, headers_raw).encode("utf-8")
                    self.send_response(200)
                    self.send_header("Content-Type", "application/vnd.apple.mpegurl")
                    self.send_header("Access-Control-Allow-Origin", "*")
                    self.send_header("Cache-Control", "no-store")
                    self.send_header("Content-Length", str(len(rewritten)))
                    self.end_headers()
                    self.wfile.write(rewritten)
                else:
                    self.send_response(200)
                    self.send_header("Content-Type", content_type)
                    self.send_header("Access-Control-Allow-Origin", "*")
                    self.send_header("Cache-Control", "no-store")
                    self.send_header("Content-Length", str(len(data)))
                    self.end_headers()
                    self.wfile.write(data)
            except Exception as exc:
                msg = f"Proxy error: {exc}".encode("utf-8")
                self.send_response(502)
                self.send_header("Content-Type", "text/plain; charset=utf-8")
                self.send_header("Access-Control-Allow-Origin", "*")
                self.end_headers()
                self.wfile.write(msg)
            return

        super().do_GET()


if __name__ == "__main__":
    with http.server.ThreadingHTTPServer(("", PORT), AndyTVHandler) as httpd:
        print(f"AndyTV Plus local server running on http://localhost:{PORT}/")
        httpd.serve_forever()
