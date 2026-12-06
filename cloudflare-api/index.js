// Cloudflare Worker: celestial-api
// Enterprise Subscription Device Binding, Plan/Expiry Management & 9Router AI Gateway

export default {
  async fetch(request, env, ctx) {
    const url = new URL(request.url);

    // Handle CORS preflight
    if (request.method === "OPTIONS") {
      return handleCors();
    }

    try {
      // 1. Endpoint /login : Validasi Lisensi, Masa Aktif & Limit Device Binding
      if (url.pathname === "/login" && request.method === "POST") {
        return await handleLogin(request, env);
      }

      // 2. Endpoint /v1/chat/completions, /v1/models & /v1/gemini/scan
      if (url.pathname === "/v1/chat/completions" && request.method === "POST") {
        return await handleChatCompletions(request, env);
      }
      if (url.pathname === "/v1/models" && request.method === "GET") {
        return await handleModelsList(request, env);
      }
      if (url.pathname === "/v1/gemini/scan" && request.method === "POST") {
        return await handleGeminiScan(request, env);
      }

      // 3. Admin Endpoints: Generate Lisensi, Device Management & Unban
      if (url.pathname === "/admin/generate" && request.method === "POST") {
        return await handleAdminGenerate(request, env);
      }
      if (url.pathname === "/admin/devices" && request.method === "GET") {
        return await handleAdminDevices(request, env);
      }
      if (url.pathname === "/admin/unban" && request.method === "POST") {
        return await handleAdminUnban(request, env);
      }
      if (url.pathname === "/admin/add-key" && request.method === "POST") {
        return await handleAdminAddKey(request, env);
      }

      // 4. Health check endpoint
      if (url.pathname === "/" || url.pathname === "/health") {
        return jsonResponse({ status: "ok", service: "celestial-api" }, 200);
      }

      return jsonResponse({ error: "Endpoint tidak ditemukan" }, 404);
    } catch (err) {
      return jsonResponse({ error: "Internal Server Error", message: err.message }, 500);
    }
  }
};

// --- Helper: Parse Metadata Lisensi ---
async function resolveLicenseMetadata(licenseKey, env) {
  let rawLic = null;
  if (env.LICENSE_KV) {
    rawLic = await env.LICENSE_KV.get(`license:${licenseKey}`);
  }

  if (rawLic) {
    const trimmed = rawLic.trim();
    if (trimmed.startsWith("{")) {
      try {
        const parsed = JSON.parse(trimmed);
        return {
          valid: true,
          meta: {
            plan: parsed.plan || "premium",
            expiresAt: parsed.expiresAt !== undefined ? Number(parsed.expiresAt) : 0,
            maxDevices: Math.max(1, Number(parsed.maxDevices) || 1)
          },
          legacyDeviceId: null
        };
      } catch (e) {}
    } else {
      // Format lama: value langsung berupa string deviceId
      return {
        valid: true,
        meta: { plan: "standard", expiresAt: 0, maxDevices: 1 },
        legacyDeviceId: trimmed
      };
    }
  }

  // Cek env VALID_LICENSE_KEYS atau custom_key: di KV
  const validKeysStr = env.VALID_LICENSE_KEYS || "";
  const validKeys = validKeysStr.split(",").map(k => k.trim()).filter(Boolean);
  if (validKeys.includes(licenseKey)) {
    return {
      valid: true,
      meta: { plan: "standard", expiresAt: 0, maxDevices: 1 },
      legacyDeviceId: null
    };
  }

  if (env.LICENSE_KV) {
    const customValid = await env.LICENSE_KV.get(`custom_key:${licenseKey}`);
    if (customValid) {
      return {
        valid: true,
        meta: { plan: "standard", expiresAt: 0, maxDevices: 1 },
        legacyDeviceId: null
      };
    }
  }

  return { valid: false, meta: null, legacyDeviceId: null };
}

// --- Helper: Kumpulkan semua device ID terikat untuk licenseKey ---
async function getBoundDevicesForKey(licenseKey, env, legacyDeviceId = null) {
  const devices = [];
  if (!env.LICENSE_KV) return devices;

  try {
    const rawMetaDev = await env.LICENSE_KV.get(`meta:devices:${licenseKey}`);
    if (rawMetaDev) {
      const arr = JSON.parse(rawMetaDev);
      if (Array.isArray(arr)) {
        for (const d of arr) {
          if (d && !devices.includes(d)) devices.push(d);
        }
      }
    }
  } catch (e) {}

  try {
    const prefix = `device:${licenseKey}:`;
    const prefixList = await env.LICENSE_KV.list({ prefix });
    for (const entry of prefixList.keys) {
      const devId = entry.name.slice(prefix.length);
      if (devId && !devices.includes(devId)) {
        devices.push(devId);
      }
    }
  } catch (e) {}

  if (legacyDeviceId && !devices.includes(legacyDeviceId)) {
    devices.push(legacyDeviceId);
  }

  return devices;
}

// --- Handler: Device Binding Login ---
async function handleLogin(request, env) {
  let body;
  try {
    body = await request.json();
  } catch (e) {
    return jsonResponse({ error: "Format JSON tidak valid" }, 400);
  }

  const licenseKey = (body?.licenseKey || "").trim();
  const deviceId = (body?.deviceId || "").trim();

  if (!licenseKey || !deviceId) {
    return jsonResponse({ error: "licenseKey dan deviceId wajib diisi" }, 400);
  }

  const resolved = await resolveLicenseMetadata(licenseKey, env);
  if (!resolved.valid || !resolved.meta) {
    return jsonResponse({ error: "Kunci langganan tidak valid." }, 401);
  }

  const meta = resolved.meta;

  // Cek apakah lisensi sudah melewati expiresAt (0 = lifetime)
  if (meta.expiresAt > 0 && Date.now() > meta.expiresAt) {
    return jsonResponse({ error: "Lisensi kadaluarsa" }, 401);
  }

  // Cek limit device: hitung device ID yang terikat di KV device:CUSTOM_KEY:*
  if (env.LICENSE_KV) {
    const boundDevices = await getBoundDevicesForKey(licenseKey, env, resolved.legacyDeviceId);

    // Migrasi format lama jika sebelumnya tersimpan sebagai string deviceId langsung di license:KEY
    if (resolved.legacyDeviceId) {
      await env.LICENSE_KV.put(
        `device:${licenseKey}:${resolved.legacyDeviceId}`,
        JSON.stringify({ deviceId: resolved.legacyDeviceId, boundAt: Date.now() })
      );
      await env.LICENSE_KV.put(`license:${licenseKey}`, JSON.stringify(meta));
      await env.LICENSE_KV.put(`meta:devices:${licenseKey}`, JSON.stringify(boundDevices));
    }

    const alreadyBound = boundDevices.includes(deviceId);
    if (!alreadyBound) {
      if (boundDevices.length >= meta.maxDevices) {
        return jsonResponse({
          error: `AKUN DITANGGUHKAN: Batas maksimal ${meta.maxDevices} perangkat telah tercapai.`
        }, 403);
      }

      // Bind device baru ke KV dengan format device:CUSTOM_KEY:DEVICE_ID
      await env.LICENSE_KV.put(
        `device:${licenseKey}:${deviceId}`,
        JSON.stringify({ deviceId, boundAt: Date.now() })
      );

      boundDevices.push(deviceId);
      await env.LICENSE_KV.put(`meta:devices:${licenseKey}`, JSON.stringify(boundDevices));

      try {
        const rawActive = await env.LICENSE_KV.get("meta:active_licenses");
        const activeKeys = rawActive ? JSON.parse(rawActive) : [];
        if (!activeKeys.includes(licenseKey)) {
          activeKeys.push(licenseKey);
          await env.LICENSE_KV.put("meta:active_licenses", JSON.stringify(activeKeys));
        }
      } catch (e) {}
    }
  }

  // Buat JWT Token aman untuk perangkat ini
  const secretKey = env.ROUTER_API_KEY || "celestial-secret-jwt-key-2024";
  const nowSec = Math.floor(Date.now() / 1000);
  const expSec = meta.expiresAt > 0
    ? Math.floor(meta.expiresAt / 1000)
    : nowSec + (365 * 24 * 60 * 60);

  const token = await generateJwt({
    sub: licenseKey,
    device: deviceId,
    plan: meta.plan,
    iat: nowSec,
    exp: expSec
  }, secretKey);

  return jsonResponse({
    token: token,
    message: "Aktivasi berhasil",
    deviceId: deviceId,
    plan: meta.plan,
    expiresAt: meta.expiresAt,
    maxDevices: meta.maxDevices
  }, 200);
}

const DEFAULT_COMBO_MODEL = "ag/gemini-4-hydrogen-low";
const FALLBACK_GPT_MODEL = "gpt-3.5-turbo";

function resolveComboModel(rawModel) {
  const trimmed = typeof rawModel === "string" ? rawModel.trim() : "";
  if (!trimmed || /^((ag|antigravity)\/)?gemini-3\.8-flash-high$/i.test(trimmed) || /^keyboard-clestial$/i.test(trimmed)) {
    return DEFAULT_COMBO_MODEL;
  }
  return trimmed;
}

function resolveRouterCompletionsUrl(env) {
  const routerUrl = (env.ROUTER_URL || "").replace(/\/+$/, "");
  if (!routerUrl) return "";
  return routerUrl.endsWith("/v1/chat/completions")
    ? routerUrl
    : routerUrl.endsWith("/v1")
      ? `${routerUrl}/chat/completions`
      : `${routerUrl}/v1/chat/completions`;
}

async function fetchWithTimeout(url, options, timeoutMs = 20000) {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(new Error("Request timeout")), timeoutMs);
  try {
    return await fetch(url, { ...options, signal: controller.signal });
  } finally {
    clearTimeout(timer);
  }
}

function extractOpenAiReplyText(data) {
  const content = data?.choices?.[0]?.message?.content;
  if (typeof content === "string") {
    return content.trim();
  }
  if (Array.isArray(content)) {
    return content
      .map((part) => (typeof part === "string" ? part : part?.text || ""))
      .join("\n")
      .trim();
  }
  return "";
}

async function postTo9Router(upstreamUrl, routerApiKey, openAiBody) {
  const headers = new Headers();
  headers.set("Content-Type", "application/json");
  if (routerApiKey) {
    headers.set("Authorization", `Bearer ${routerApiKey}`);
  }
  return fetchWithTimeout(upstreamUrl, {
    method: "POST",
    headers,
    body: JSON.stringify(openAiBody)
  });
}

// --- Handler: Models List (/v1/models) ---
async function handleModelsList(request, env) {
  const authHeader = request.headers.get("Authorization") || "";
  const token = authHeader.replace("Bearer ", "").trim();
  const secretKey = env.ROUTER_API_KEY || "celestial-secret-jwt-key-2024";
  const payload = token ? await verifyJwt(token, secretKey) : null;
  const isDirectRouterKey = env.ROUTER_API_KEY && token === env.ROUTER_API_KEY;

  if (!payload && !isDirectRouterKey) {
    return jsonResponse({ error: "Token otorisasi tidak valid" }, 401);
  }

  const activeModel = resolveComboModel(env.ROUTER_MODEL);
  return jsonResponse({
    object: "list",
    data: [
      { id: activeModel, object: "model", owned_by: "celestial-9router" }
    ]
  }, 200);
}

// --- Handler: Proxy ke 9Router Chat Completions ---
async function handleChatCompletions(request, env) {
  const authHeader = request.headers.get("Authorization");
  if (!authHeader || !authHeader.startsWith("Bearer ")) {
    return jsonResponse({ error: "Token otorisasi diperlukan" }, 401);
  }

  const token = authHeader.replace("Bearer ", "").trim();
  const secretKey = env.ROUTER_API_KEY || "celestial-secret-jwt-key-2024";
  const payload = await verifyJwt(token, secretKey);
  const isDirectRouterKey = env.ROUTER_API_KEY && token === env.ROUTER_API_KEY;

  if (!isDirectRouterKey && (!payload || !payload.sub || !payload.device)) {
    return jsonResponse({ error: "Token tidak valid atau kedaluwarsa" }, 401);
  }

  // Verifikasi lisensi belum kadaluarsa dan device masih terikat
  if (!isDirectRouterKey && payload) {
    const resolved = await resolveLicenseMetadata(payload.sub, env);
    if (!resolved.valid || !resolved.meta) {
      return jsonResponse({ error: "Lisensi tidak lagi valid" }, 401);
    }
    if (resolved.meta.expiresAt > 0 && Date.now() > resolved.meta.expiresAt) {
      return jsonResponse({ error: "Lisensi kadaluarsa" }, 401);
    }
    if (env.LICENSE_KV) {
      const boundDevices = await getBoundDevicesForKey(payload.sub, env, resolved.legacyDeviceId);
      if (boundDevices.length > 0 && !boundDevices.includes(payload.device)) {
        return jsonResponse({ error: "Perangkat ini tidak lagi terikat dengan lisensi" }, 403);
      }
    }
  }

  let clientBody;
  try {
    clientBody = await request.json();
  } catch (e) {
    return jsonResponse({ error: "Request body tidak valid" }, 400);
  }

  clientBody.model = resolveComboModel(clientBody?.model);

  const upstreamUrl = resolveRouterCompletionsUrl(env);
  if (!upstreamUrl) {
    return jsonResponse({ error: "ROUTER_URL belum dikonfigurasi di server" }, 502);
  }

  let upstreamResponse;
  try {
    upstreamResponse = await postTo9Router(upstreamUrl, env.ROUTER_API_KEY, clientBody);
  } catch (err) {
    return jsonResponse({ error: `Gagal menghubungi 9Router: ${err?.message || "Network error"}` }, 502);
  }

  const responseHeaders = new Headers(upstreamResponse.headers);
  setCorsHeaders(responseHeaders);

  return new Response(upstreamResponse.body, {
    status: upstreamResponse.status,
    statusText: upstreamResponse.statusText,
    headers: responseHeaders
  });
}

// --- Handler: Direct Gemini Vision Scan (/v1/gemini/scan) + 9Router Fallback ---
async function handleGeminiScan(request, env) {
  let body;
  try {
    body = await request.json();
  } catch (e) {
    return jsonResponse({ error: "Request body JSON tidak valid" }, 400);
  }

  const rawImage = (body?.image || "").trim();
  const base64Image = rawImage.replace(/^data:image\/[a-zA-Z0-9+.-]+;base64,/, "").trim();
  const rawText = typeof body?.text === "string" ? body.text.trim() : "";
  const customPrompt = typeof body?.prompt === "string" ? body.prompt.trim() : "";

  if (!base64Image && !rawText && !customPrompt) {
    return jsonResponse({ error: "Field 'image' (Base64) atau 'text' wajib diisi" }, 400);
  }

  const defaultPrompt = "You are an AI exam solver. Read the text or image provided. The user might make typos or use English/Indonesian. Ignore typos and answer the question. Output MUST strictly follow this format: [KUNCI] <A/B/C/D or Answer> | <Short Reason>";
  const finalPrompt = customPrompt
    ? (rawText && !customPrompt.includes(rawText.slice(0, 40)) ? `${customPrompt}\n\n${rawText}` : customPrompt)
    : (rawText ? `${defaultPrompt}\n\n${rawText}` : defaultPrompt);

  const parts = [{ text: finalPrompt }];
  if (base64Image) {
    parts.push({
      inline_data: {
        mime_type: "image/jpeg",
        data: base64Image
      }
    });
  }

  const payload = {
    contents: [
      {
        parts
      }
    ],
    safetySettings: [
      { category: "HARM_CATEGORY_HARASSMENT", threshold: "BLOCK_NONE" },
      { category: "HARM_CATEGORY_HATE_SPEECH", threshold: "BLOCK_NONE" },
      { category: "HARM_CATEGORY_SEXUALLY_EXPLICIT", threshold: "BLOCK_NONE" },
      { category: "HARM_CATEGORY_DANGEROUS_CONTENT", threshold: "BLOCK_NONE" }
    ],
    generationConfig: {
      temperature: 0.0
    }
  };

  const geminiKeys = [(env.GEMINI_API_KEY || "").trim()].filter(Boolean);
  const candidateModels = ["gemini-2.5-flash", "gemini-flash-latest", "gemini-3.5-flash-lite"];
  let lastErrorMsg = "Gemini API error";

  // Langkah 1: Coba langsung ke Google Gemini API (gagal/4xx/5xx/timeout jatuh ke 9Router)
  for (const apiKey of geminiKeys) {
    for (const modelName of candidateModels) {
      const geminiEndpoint = `https://generativelanguage.googleapis.com/v1beta/models/${modelName}:generateContent`;
      let upstreamResponse;
      try {
        upstreamResponse = await fetchWithTimeout(geminiEndpoint, {
          method: "POST",
          headers: {
            "Content-Type": "application/json",
            "x-goog-api-key": apiKey
          },
          body: JSON.stringify(payload)
        });
      } catch (err) {
        lastErrorMsg = `Gagal menghubungi Gemini API: ${err?.message || "Network error"}`;
        continue;
      }

      let geminiData;
      try {
        geminiData = await upstreamResponse.json();
      } catch (e) {
        lastErrorMsg = `Respons Gemini API tidak valid JSON (HTTP ${upstreamResponse.status})`;
        continue;
      }

      if (!upstreamResponse.ok || geminiData?.error) {
        lastErrorMsg = geminiData?.error?.message || `Gemini API error (HTTP ${upstreamResponse.status})`;
        if (upstreamResponse.status === 401 || upstreamResponse.status === 403 || /api key/i.test(lastErrorMsg)) {
          break;
        }
        continue;
      }

      const text = geminiData?.candidates?.[0]?.content?.parts?.[0]?.text;
      if (!text) {
        const finishReason = geminiData?.candidates?.[0]?.finishReason || "EMPTY";
        lastErrorMsg = `Respons teks dari Gemini kosong (${finishReason})`;
        continue;
      }

      return jsonResponse({ ok: true, text: text, model: modelName }, 200);
    }
  }

  // Langkah 2: Fallback otomatis ke 9Router (format OpenAI standar)
  const upstreamUrl = resolveRouterCompletionsUrl(env);
  if (!upstreamUrl) {
    return jsonResponse({ error: `${lastErrorMsg} (Fallback 9Router: ROUTER_URL belum dikonfigurasi)` }, 502);
  }

  const userContent = base64Image
    ? [
        { type: "text", text: finalPrompt },
        { type: "image_url", image_url: { url: `data:image/jpeg;base64,${base64Image}` } }
      ]
    : finalPrompt;

  const routerModelsToTry = [resolveComboModel(body?.model)];

  let lastRouterStatus = 502;
  for (const routerModel of routerModelsToTry) {
    const openAiBody = {
      model: routerModel,
      stream: true,
      temperature: 0.0,
      messages: [
        { role: "user", content: userContent }
      ]
    };

    let routerRes;
    try {
      routerRes = await postTo9Router(upstreamUrl, env.ROUTER_API_KEY, openAiBody);
    } catch (err) {
      lastErrorMsg = `Fallback 9Router timeout/network error: ${err?.message || "Network error"}`;
      continue;
    }

    lastRouterStatus = routerRes.status;
    const rawRouterText = await routerRes.text();
    let routerData = null;
    try {
      routerData = JSON.parse(rawRouterText);
    } catch (e) {
      // Handle SSE stream responses (data: {...}) if upstream ignores stream: false
      const ssePieces = [];
      for (const line of rawRouterText.split(/\r?\n/)) {
        const trimmed = line.trim();
        if (!trimmed.startsWith("data:")) continue;
        const payloadStr = trimmed.slice(5).trim();
        if (!payloadStr || payloadStr === "[DONE]") continue;
        try {
          const chunk = JSON.parse(payloadStr);
          const delta = chunk?.choices?.[0]?.delta?.content;
          const msg = chunk?.choices?.[0]?.message?.content;
          if (typeof delta === "string") ssePieces.push(delta);
          else if (typeof msg === "string") ssePieces.push(msg);
        } catch (_) {}
      }
      if (ssePieces.length > 0) {
        routerData = { choices: [{ message: { content: ssePieces.join("") } }] };
      } else {
        lastErrorMsg = `Fallback 9Router bukan JSON (HTTP ${routerRes.status}): ${rawRouterText.slice(0, 180)}`;
        if (routerRes.status === 503 || routerRes.status === 403) continue;
        break;
      }
    }

    if (!routerRes.ok || routerData?.error) {
      lastErrorMsg = routerData?.error?.message || `Fallback 9Router error (HTTP ${routerRes.status})`;
      if (routerRes.status === 503 || routerRes.status === 403) {
        continue;
      }
      break;
    }

    const fallbackText = extractOpenAiReplyText(routerData);
    if (!fallbackText) {
      lastErrorMsg = "Fallback 9Router mengembalikan respons kosong";
      continue;
    }

    return jsonResponse({ ok: true, text: fallbackText, model: routerModel, fallback: "9router" }, 200);
  }

  const finalStatus = (lastRouterStatus === 503 || lastRouterStatus === 403) ? lastRouterStatus : 500;
  return jsonResponse({ error: lastErrorMsg }, finalStatus);
}

// --- JWT Helper (Web Crypto HMAC SHA-256) ---
async function generateJwt(payload, secret) {
  const enc = new TextEncoder();
  const header = { alg: "HS256", typ: "JWT" };
  const h64 = b64UrlEncode(enc.encode(JSON.stringify(header)));
  const p64 = b64UrlEncode(enc.encode(JSON.stringify(payload)));
  const data = `${h64}.${p64}`;

  const key = await crypto.subtle.importKey(
    "raw",
    enc.encode(secret),
    { name: "HMAC", hash: "SHA-256" },
    false,
    ["sign"]
  );

  const sig = await crypto.subtle.sign("HMAC", key, enc.encode(data));
  const s64 = b64UrlEncode(new Uint8Array(sig));
  return `${data}.${s64}`;
}

async function verifyJwt(token, secret) {
  try {
    const parts = token.split(".");
    if (parts.length !== 3) return null;
    const [h64, p64, s64] = parts;
    const enc = new TextEncoder();

    const key = await crypto.subtle.importKey(
      "raw",
      enc.encode(secret),
      { name: "HMAC", hash: "SHA-256" },
      false,
      ["verify"]
    );

    const data = `${h64}.${p64}`;
    const sigBytes = b64UrlDecode(s64);
    const isValid = await crypto.subtle.verify("HMAC", key, sigBytes, enc.encode(data));
    if (!isValid) return null;

    const payload = JSON.parse(new TextDecoder().decode(b64UrlDecode(p64)));
    if (payload.exp && payload.exp < Math.floor(Date.now() / 1000)) {
      return null;
    }
    return payload;
  } catch (e) {
    return null;
  }
}

function b64UrlEncode(buf) {
  let binary = "";
  const bytes = new Uint8Array(buf);
  for (let i = 0; i < bytes.byteLength; i++) {
    binary += String.fromCharCode(bytes[i]);
  }
  return btoa(binary).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

function b64UrlDecode(str) {
  let b64 = str.replace(/-/g, "+").replace(/_/g, "/");
  while (b64.length % 4) b64 += "=";
  const binary = atob(b64);
  const bytes = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i++) {
    bytes[i] = binary.charCodeAt(i);
  }
  return bytes;
}

// --- CORS & JSON Helpers ---
function jsonResponse(data, status = 200) {
  const headers = new Headers();
  headers.set("Content-Type", "application/json; charset=utf-8");
  setCorsHeaders(headers);
  return new Response(JSON.stringify(data), { status, headers });
}

function setCorsHeaders(headers) {
  headers.set("Access-Control-Allow-Origin", "*");
  headers.set("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
  headers.set("Access-Control-Allow-Headers", "Content-Type, Authorization");
}

function handleCors() {
  const headers = new Headers();
  setCorsHeaders(headers);
  return new Response(null, { status: 204, headers });
}

// --- Admin Helpers & Handlers ---
function verifyAdminAuth(request, body) {
  const authHeader = request.headers.get("Authorization") || "";
  const token = authHeader.replace("Bearer ", "").trim();
  const password = body ? body.adminPassword : null;
  return token === "CELESTIAL-ADMIN-2026" || password === "CELESTIAL-ADMIN-2026";
}

function generateRandomLicenseSuffix(len = 4) {
  const chars = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
  const bytes = new Uint8Array(len);
  crypto.getRandomValues(bytes);
  let out = "";
  for (let i = 0; i < len; i++) {
    out += chars[bytes[i] % chars.length];
  }
  return out;
}

async function handleAdminGenerate(request, env) {
  let body;
  try {
    body = await request.json();
  } catch (e) {
    return jsonResponse({ error: "Invalid JSON" }, 400);
  }

  if (!verifyAdminAuth(request, body)) {
    return jsonResponse({ error: "Unauthorized: Invalid admin credentials" }, 401);
  }

  const plan = (body?.plan || "premium").trim();
  const rawDur = body?.durationDays;
  const durationDays = (rawDur === undefined || rawDur === null) ? 30 : Number(rawDur);
  const safeDuration = (Number.isNaN(durationDays) || durationDays < 0) ? 30 : durationDays;
  const maxDevices = Math.max(1, Number(body?.maxDevices) || 1);

  let licenseKey = (body?.customKey || "").trim().toUpperCase();
  if (!licenseKey) {
    licenseKey = `CELESTIAL-${generateRandomLicenseSuffix(4)}`;
    if (env.LICENSE_KV) {
      const exists = await env.LICENSE_KV.get(`license:${licenseKey}`);
      if (exists) {
        licenseKey = `CELESTIAL-${generateRandomLicenseSuffix(6)}`;
      }
    }
  }

  const expiresAt = safeDuration === 0 ? 0 : Date.now() + (safeDuration * 86400000);
  const licenseValue = {
    plan: plan,
    expiresAt: expiresAt,
    maxDevices: maxDevices
  };

  if (env.LICENSE_KV) {
    await env.LICENSE_KV.put(`license:${licenseKey}`, JSON.stringify(licenseValue));
  }

  return jsonResponse({
    success: true,
    licenseKey: licenseKey,
    plan: licenseValue.plan,
    expiresAt: licenseValue.expiresAt,
    maxDevices: licenseValue.maxDevices,
    durationDays: safeDuration
  }, 200);
}

async function handleAdminDevices(request, env) {
  if (!verifyAdminAuth(request)) {
    return jsonResponse({ error: "Unauthorized: Invalid admin credentials" }, 401);
  }

  const devices = [];
  if (env.LICENSE_KV) {
    let activeKeys = [];
    try {
      const raw = await env.LICENSE_KV.get("meta:active_licenses");
      if (raw) activeKeys = JSON.parse(raw);
    } catch (e) {}

    // Gabungkan dengan list KV device: dan license:
    try {
      const licList = await env.LICENSE_KV.list({ prefix: "license:" });
      for (const keyObj of licList.keys) {
        const k = keyObj.name.replace(/^license:/, "");
        if (k && !activeKeys.includes(k)) activeKeys.push(k);
      }
      const devList = await env.LICENSE_KV.list({ prefix: "device:" });
      for (const devObj of devList.keys) {
        const rest = devObj.name.slice("device:".length);
        const colonIdx = rest.indexOf(":");
        if (colonIdx > 0) {
          const k = rest.slice(0, colonIdx);
          if (k && !activeKeys.includes(k)) activeKeys.push(k);
        }
      }
    } catch (e) {}

    for (const licenseKey of activeKeys) {
      const resolved = await resolveLicenseMetadata(licenseKey, env);
      const boundDevices = await getBoundDevicesForKey(licenseKey, env, resolved.legacyDeviceId);
      const planLabel = resolved.meta ? resolved.meta.plan : "standard";
      const maxDev = resolved.meta ? resolved.meta.maxDevices : 1;
      const expAt = resolved.meta ? resolved.meta.expiresAt : 0;
      const isExpired = expAt > 0 && Date.now() > expAt;

      for (const deviceId of boundDevices) {
        devices.push({
          licenseKey: licenseKey,
          deviceId: deviceId,
          status: isExpired ? "KADALUARSA" : `TERIKAT (${boundDevices.length}/${maxDev})`,
          plan: planLabel,
          maxDevices: maxDev,
          expiresAt: expAt
        });
      }
    }
  }

  return jsonResponse(devices, 200);
}

async function handleAdminUnban(request, env) {
  let body;
  try {
    body = await request.json();
  } catch (e) {
    return jsonResponse({ error: "Invalid JSON" }, 400);
  }

  if (!verifyAdminAuth(request, body)) {
    return jsonResponse({ error: "Unauthorized: Invalid admin credentials" }, 401);
  }

  const licenseKey = (body?.licenseKey || "").trim();
  const targetDeviceId = (body?.deviceId || "").trim();
  if (!licenseKey) {
    return jsonResponse({ error: "licenseKey wajib diisi" }, 400);
  }

  if (env.LICENSE_KV) {
    const resolved = await resolveLicenseMetadata(licenseKey, env);
    let boundDevices = await getBoundDevicesForKey(licenseKey, env, resolved.legacyDeviceId);

    const toDelete = targetDeviceId ? [targetDeviceId] : boundDevices;
    for (const devId of toDelete) {
      await env.LICENSE_KV.delete(`device:${licenseKey}:${devId}`);
      await env.LICENSE_KV.delete(`device:${devId}`);
    }

    if (targetDeviceId) {
      boundDevices = boundDevices.filter(d => d !== targetDeviceId);
      if (boundDevices.length > 0) {
        await env.LICENSE_KV.put(`meta:devices:${licenseKey}`, JSON.stringify(boundDevices));
      } else {
        await env.LICENSE_KV.delete(`meta:devices:${licenseKey}`);
      }
    } else {
      boundDevices = [];
      await env.LICENSE_KV.delete(`meta:devices:${licenseKey}`);
    }

    // Jika format lama berupa raw deviceId string di license:, bersihkan
    if (resolved.legacyDeviceId) {
      await env.LICENSE_KV.delete(`license:${licenseKey}`);
    }

    if (boundDevices.length === 0) {
      try {
        const raw = await env.LICENSE_KV.get("meta:active_licenses");
        if (raw) {
          let activeKeys = JSON.parse(raw);
          activeKeys = activeKeys.filter(k => k !== licenseKey);
          await env.LICENSE_KV.put("meta:active_licenses", JSON.stringify(activeKeys));
        }
      } catch (e) {}
    }
  }

  return jsonResponse({
    success: true,
    message: `Lisensi ${licenseKey} berhasil di-unban`
  }, 200);
}

async function handleAdminAddKey(request, env) {
  let body;
  try {
    body = await request.json();
  } catch (e) {
    return jsonResponse({ error: "Invalid JSON" }, 400);
  }

  if (!verifyAdminAuth(request, body)) {
    return jsonResponse({ error: "Unauthorized: Invalid admin credentials" }, 401);
  }

  const licenseKey = (body?.licenseKey || "").trim();
  if (!licenseKey) {
    return jsonResponse({ error: "licenseKey wajib diisi" }, 400);
  }

  if (env.LICENSE_KV) {
    await env.LICENSE_KV.put(`custom_key:${licenseKey}`, "true");
  }

  return jsonResponse({
    success: true,
    message: `Lisensi ${licenseKey} berhasil didaftarkan`
  }, 200);
}
