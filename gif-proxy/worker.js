/**
 * OpenDictate Zero-Log GIF Privacy Proxy (`gifs.opendictate.app`).
 *
 * Privacy invariants (`PRIVACY.md` / `PROJECT.md`):
 * 1. Never logs requests, search terms, or client IP addresses (`observability.enabled = false`,
 *    no console output of queries or headers).
 * 2. Strips all client IP, User-Agent, Cookie, and device fingerprint headers before calling
 *    KLIPY (`https://api.klipy.com/v2/...`).
 * 3. Rewrites all returned `.gif` / `.webp` media URLs to `/v1/media?u=...` on `gifs.opendictate.app`
 *    (strictly allowlisted to official KLIPY HTTPS media hosts), so the user's phone NEVER connects
 *    directly to third-party GIF CDNs or leaks its IP address when rendering thumbnails!
 */

const UPSTREAM_API_BASE = "https://api.klipy.com/v2";
const ALLOWED_MEDIA_HOST_SUFFIXES = [
  ".klipy.com",
  ".klipy.co",
  ".tenor.com",
];
const MAX_MEDIA_BYTES = 8 * 1024 * 1024;

const SECURITY_HEADERS = {
  "X-Content-Type-Options": "nosniff",
  "Referrer-Policy": "no-referrer",
  "Cache-Control": "no-store",
  "Strict-Transport-Security": "max-age=63072000; includeSubDomains",
};

function jsonResponse(body, status = 200, extraHeaders = {}) {
  return new Response(JSON.stringify(body), {
    status,
    headers: {
      "Content-Type": "application/json; charset=utf-8",
      ...SECURITY_HEADERS,
      ...extraHeaders,
    },
  });
}

function isAllowedMediaUrl(rawUrl) {
  let parsed;
  try {
    parsed = new URL(rawUrl);
  } catch {
    return null;
  }
  if (parsed.protocol !== "https:" || parsed.username || parsed.password || parsed.port) {
    return null;
  }
  const host = parsed.hostname.toLowerCase();
  const ok = ALLOWED_MEDIA_HOST_SUFFIXES.some(
    (suffix) => host === suffix.slice(1) || host.endsWith(suffix),
  );
  return ok ? parsed : null;
}

function proxiedMediaUrl(origin, rawUrl) {
  if (!rawUrl || !isAllowedMediaUrl(rawUrl)) return null;
  return `${origin}/v1/media?u=${encodeURIComponent(rawUrl)}`;
}

function normalizeResults(origin, payload) {
  const rawItems = Array.isArray(payload?.results)
    ? payload.results
    : Array.isArray(payload?.data)
      ? payload.data
      : [];

  const items = [];
  for (const item of rawItems) {
    const formats = item?.media_formats || item?.media?.[0] || {};
    const tiny =
      formats?.tinygif?.url ||
      formats?.nanogif?.url ||
      formats?.preview_gif?.url ||
      formats?.gif?.url;
    const full =
      formats?.mediumgif?.url ||
      formats?.gif?.url ||
      tiny;
    const previewProxy = proxiedMediaUrl(origin, tiny);
    const fullProxy = proxiedMediaUrl(origin, full);
    if (!previewProxy || !fullProxy) continue;

    const dims = formats?.mediumgif?.dims || formats?.gif?.dims || [240, 180];
    items.push({
      id: String(item?.id || items.length),
      title: String(item?.content_description || item?.title || "GIF").slice(0, 80),
      preview_url: previewProxy,
      gif_url: fullProxy,
      width: Number(dims?.[0]) || 240,
      height: Number(dims?.[1]) || 180,
    });
    if (items.length >= 24) break;
  }

  return {
    attribution: "Powered by KLIPY (0-Log Privacy Proxy)",
    items,
  };
}

async function handleSearchOrTrending(url, env, isSearch) {
  const apiKey = env?.KLIPY_API_KEY;
  if (!apiKey) {
    return jsonResponse({ error: "proxy_not_configured" }, 503);
  }

  const limit = Math.min(24, Math.max(1, Number(url.searchParams.get("limit")) || 18));
  const locale = (url.searchParams.get("locale") || "de_DE").replace(/[^a-zA-Z_]/g, "").slice(0, 10) || "de_DE";
  const upstream = new URL(isSearch ? `${UPSTREAM_API_BASE}/search` : `${UPSTREAM_API_BASE}/featured`);
  upstream.searchParams.set("key", apiKey);
  upstream.searchParams.set("client_key", "opendictate_privacy_proxy");
  upstream.searchParams.set("limit", String(limit));
  upstream.searchParams.set("locale", locale);
  upstream.searchParams.set("media_filter", "tinygif,mediumgif,gif");
  upstream.searchParams.set("contentfilter", "low");

  if (isSearch) {
    const q = (url.searchParams.get("q") || "").trim().slice(0, 64);
    if (!q) {
      return jsonResponse({ attribution: "Powered by KLIPY", items: [] }, 200);
    }
    upstream.searchParams.set("q", q);
  }

  const resp = await fetch(upstream.toString(), {
    method: "GET",
    headers: {
      Accept: "application/json",
      "User-Agent": "OpenDictate-PrivacyProxy/1.0",
    },
    cf: { cacheTtl: 180, cacheEverything: false },
  });

  if (!resp.ok) {
    return jsonResponse({ error: "upstream_error", status: resp.status }, 502);
  }

  const data = await resp.json();
  return jsonResponse(normalizeResults(url.origin, data), 200);
}

async function handleMediaProxy(url) {
  const target = isAllowedMediaUrl(url.searchParams.get("u") || "");
  if (!target) {
    return jsonResponse({ error: "invalid_media_host" }, 400);
  }

  const resp = await fetch(target.toString(), {
    method: "GET",
    headers: {
      Accept: "image/gif,image/webp,image/*,*/*;q=0.5",
      "User-Agent": "OpenDictate-PrivacyProxy/1.0",
    },
    cf: { cacheTtl: 3600, cacheEverything: true },
  });

  if (!resp.ok) {
    return new Response(null, { status: 502, headers: SECURITY_HEADERS });
  }

  const contentType = (resp.headers.get("Content-Type") || "").toLowerCase();
  if (!contentType.startsWith("image/")) {
    return new Response(null, { status: 415, headers: SECURITY_HEADERS });
  }

  const contentLen = Number(resp.headers.get("Content-Length") || "0");
  if (contentLen > MAX_MEDIA_BYTES) {
    return new Response(null, { status: 413, headers: SECURITY_HEADERS });
  }

  return new Response(resp.body, {
    status: 200,
    headers: {
      "Content-Type": contentType,
      "X-Content-Type-Options": "nosniff",
      "Referrer-Policy": "no-referrer",
      "Cache-Control": "public, max-age=3600",
      "Strict-Transport-Security": "max-age=63072000; includeSubDomains",
    },
  });
}

export default {
  async fetch(request, env) {
    if (request.method !== "GET" && request.method !== "HEAD") {
      return jsonResponse({ error: "method_not_allowed" }, 405);
    }

    const url = new URL(request.url);
    if (url.pathname === "/v1/health") {
      return jsonResponse({ ok: true, configured: Boolean(env?.KLIPY_API_KEY) }, 200);
    }
    if (url.pathname === "/v1/trending") {
      return handleSearchOrTrending(url, env, false);
    }
    if (url.pathname === "/v1/search") {
      return handleSearchOrTrending(url, env, true);
    }
    if (url.pathname === "/v1/media") {
      return handleMediaProxy(url);
    }
    return jsonResponse({ error: "not_found" }, 404);
  },
};
