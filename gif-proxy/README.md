# OpenDictate 0-Log GIF-Proxy (`gifs.opendictate.app`)

Protokollfreier Cloudflare Worker für die **optionale** GIF-Suche in den mobilen OpenDictate-Tastaturen (Android & iOS).

## Datenschutz-Garantien

1. **Standardmäßig aus:** Die Tastaturen verbinden sich nie von selbst mit `gifs.opendictate.app`. Erst wenn die Person „Online-GIF-Suche (0-Log-Proxy)“ bewusst einschaltet und den GIF-Tab öffnet, werden Anfragen gestellt.
2. **0 Protokolle (`observability.enabled = false`):** Der Worker führt keine Cloudflare Workers Logs und gibt weder Suchbegriffe noch Header per `console.log` aus.
3. **Kein IP-Leck an Dritt-CDNs (`/v1/media`):** Nicht nur die JSON-Suche (`/v1/search`, `/v1/trending`), sondern **auch alle Vorschaubilder und GIF-Dateien** laufen über `gifs.opendictate.app/v1/media?u=...` (strikt beschränkt auf offizielle HTTPS-Medien-Hosts von KLIPY). Das Smartphone verbindet sich dadurch **nie direkt** mit fremden GIF-Servern.

## Einrichtung & Deploy (nur mit Bastis Go)

1. Kostenlosen API-Schlüssel im Partner-Panel auf https://klipy.com anlegen.
2. Schlüssel als verschlüsseltes Cloudflare-Secret hinterlegen (landet nie im Git-Repo):
   ```bash
   cd gif-proxy
   npx wrangler secret put KLIPY_API_KEY
   ```
3. Worker auf `gifs.opendictate.app` ausrollen:
   ```bash
   npx wrangler deploy
   ```
4. Prüfen: `curl -fsS https://gifs.opendictate.app/v1/health` → `{"ok":true,"configured":true}`.
