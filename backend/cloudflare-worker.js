export const SUPPORTED_GEMINI_MODELS = [
  'gemini-3.8-flash',
  'gemini-3.5-flash-lite',
  'gemini-3-flash-preview'
];

const DEFAULT_GENERATION_SCHEMA = {
  type: 'OBJECT',
  required: [
    'replyText',
    'problemTitle',
    'matchedProblemId',
    'confidenceLevel',
    'confirmedEvidence',
    'possibleCauses',
    'diagnosticQuestions',
    'unverifiedAssumptions',
    'recommendedActionIds',
    'hardwareFaultIndicators',
    'escalationInstructions',
    'verificationMethod'
  ],
  properties: {
    replyText: { type: 'STRING' },
    problemTitle: { type: 'STRING' },
    matchedProblemId: { type: 'STRING' },
    confidenceLevel: { type: 'STRING' },
    confirmedEvidence: { type: 'ARRAY', items: { type: 'STRING' } },
    possibleCauses: { type: 'ARRAY', items: { type: 'STRING' } },
    diagnosticQuestions: { type: 'ARRAY', items: { type: 'STRING' } },
    unverifiedAssumptions: { type: 'ARRAY', items: { type: 'STRING' } },
    recommendedActionIds: { type: 'ARRAY', items: { type: 'STRING' } },
    hardwareFaultIndicators: { type: 'ARRAY', items: { type: 'STRING' } },
    escalationInstructions: { type: 'STRING' },
    verificationMethod: { type: 'STRING' }
  }
};

const EXPECTED_APP_ID = 'com.aistudio.smartphonedoctor.oapeir';
const MAX_BODY_BYTES = 2 * 1024 * 1024;
const RATE_LIMIT_WINDOW_MS = 60_000;
const RATE_LIMIT_MAX_REQUESTS = 30;
const ipWindowMap = new Map();

function isRateLimited(ipKey, now = Date.now()) {
  const entry = ipWindowMap.get(ipKey);
  if (!entry || now - entry.windowStart >= RATE_LIMIT_WINDOW_MS) {
    if (ipWindowMap.size > 5000) {
      ipWindowMap.clear();
    }
    ipWindowMap.set(ipKey, { windowStart: now, count: 1 });
    return false;
  }
  entry.count += 1;
  return entry.count > RATE_LIMIT_MAX_REQUESTS;
}

export function stripMarkdownJsonFences(raw) {
  const trimmed = String(raw || '').trim();
  if (!trimmed.startsWith('```')) return trimmed;
  const firstNewline = trimmed.indexOf('\n');
  const body = firstNewline !== -1 ? trimmed.slice(firstNewline + 1) : trimmed.slice(3);
  return body.replace(/```$/m, '').trim();
}

export function buildLanguageInstruction(language) {
  if (language === 'Hindi') {
    return (
      'Target Response Language: Hindi (100% Pure Devanagari Hindi / शुद्ध देवनागरी हिंदी).\n' +
      '- Write EVERY word of replyText, problemTitle, confirmedEvidence, possibleCauses, diagnosticQuestions, ' +
      'unverifiedAssumptions, hardwareFaultIndicators, escalationInstructions, and verificationMethod in pure Devanagari Hindi.\n' +
      '- Do NOT mix English sentences or Hinglish. Only keep essential short technical nouns (e.g., Wi-Fi, RAM, Bluetooth, GPS, USB) transliterated or cleanly explained in Hindi.'
    );
  }
  if (language === 'Hinglish') {
    return (
      'Target Response Language: Hinglish (100% Natural Conversational Hinglish in Latin script).\n' +
      '- Write ALL JSON string fields consistently in natural Hinglish.\n' +
      '- Do NOT switch mid-response into pure formal English or Devanagari script.'
    );
  }
  return (
    'Target Response Language: English (100% Professional Clear English).\n' +
    '- Write ALL JSON string fields strictly in clear, practical English with zero Hindi/Hinglish mixing.'
  );
}

export function buildDiagnosisPrompt(body) {
  const {
    userProblem = '',
    vitalsSummary = '',
    ragContext = '',
    validActionCatalog = '',
    oemContext = '',
    history = [],
    language = 'English'
  } = body || {};

  const historyBlock = Array.isArray(history) && history.length > 0
    ? 'RECENT CONVERSATION:\n' +
      history.slice(-4).map(h => `${h.role === 'user' ? 'User' : 'Doctor'}: ${h.text || ''}`).join('\n') +
      '\n\n'
    : '';

  return [
    'You are AI Smartphone Doctor, an evidence-based Android hardware & software diagnostic expert.',
    'CORE RULES:',
    '1. Telemetry Honesty: NEVER invent sensor numbers. Place [NOT COLLECTED] or unavailable readings in unverifiedAssumptions, NEVER in confirmedEvidence.',
    '2. Evidence vs Hypothesis: Separate Confirmed Telemetry Evidence from Possible Causes.',
    '3. Clarify When Vague: On broad initial symptoms, ask 2-3 focused diagnosticQuestions first and leave recommendedActionIds empty [].',
    '4. Autonomous Execution First: Populate recommendedActionIds ONLY from APPROVED ACTION CATALOG. Never claim instructions alone fixed a bug.',
    `5. ${buildLanguageInstruction(language)}`,
    oemContext ? `OEM & COMPATIBILITY:\n${oemContext}` : '',
    ragContext ? `RETRIEVED KNOWLEDGE:\n${ragContext}` : '',
    validActionCatalog ? `APPROVED ACTION CATALOG:\n${validActionCatalog}` : '',
    historyBlock + `VERIFIED DEVICE TELEMETRY:\n${vitalsSummary}`,
    `USER PROBLEM:\n${userProblem}`
  ].filter(Boolean).join('\n\n');
}

function getConfiguredModels(env) {
  const primary = String(env?.PRIMARY_GEMINI_MODEL || '').trim();
  if (primary && SUPPORTED_GEMINI_MODELS.includes(primary)) {
    return [primary, ...SUPPORTED_GEMINI_MODELS.filter(m => m !== primary)];
  }
  return SUPPORTED_GEMINI_MODELS;
}

async function callGeminiModels({ apiKey, prompt, screenshotBase64 = null, models = SUPPORTED_GEMINI_MODELS }) {
  if (!apiKey || apiKey === 'YOUR_SERVER_SIDE_GEMINI_API_KEY' || apiKey === 'YOUR_GEMINI_API_KEY') {
    const err = new Error('Server GEMINI_API_KEY is not configured');
    err.statusCode = 503;
    throw err;
  }

  const parts = [{ text: prompt }];
  if (screenshotBase64) {
    parts.push({
      inline_data: {
        mime_type: 'image/jpeg',
        data: screenshotBase64
      }
    });
  }

  const payload = {
    contents: [{ role: 'user', parts }],
    generationConfig: {
      responseMimeType: 'application/json',
      responseSchema: DEFAULT_GENERATION_SCHEMA,
      temperature: 0.3
    }
  };

  let lastStatus = 502;
  let lastError = 'Unable to reach Gemini generateContent endpoint';

  for (const model of models) {
    const endpoint = `https://generativelanguage.googleapis.com/v1beta/models/${encodeURIComponent(model)}:generateContent`;
    let res;
    let rawText = '';
    try {
      res = await fetch(endpoint, {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          'x-goog-api-key': apiKey
        },
        signal: AbortSignal.timeout(25_000),
        body: JSON.stringify(payload)
      });
      rawText = await res.text();
    } catch (fetchErr) {
      lastStatus = 504;
      lastError = `${model}: ${fetchErr?.message || 'Request timeout or network error'}`;
      continue;
    }

    if (res.ok && rawText) {
      const root = JSON.parse(rawText);
      const modelText = root?.candidates?.[0]?.content?.parts?.[0]?.text || '';
      if (modelText.trim()) {
        const clean = stripMarkdownJsonFences(modelText);
        const parsed = JSON.parse(clean);
        return {
          modelUsed: model,
          data: parsed,
          rawJson: clean,
          usageMetadata: root?.usageMetadata || null
        };
      }
      lastStatus = 502;
      lastError = `Empty response from model ${model}`;
      continue;
    }

    let apiMessage = `HTTP ${res.status}`;
    try {
      const parsedErr = JSON.parse(rawText);
      if (parsedErr?.error?.message) {
        apiMessage = parsedErr.error.message;
      }
    } catch {
      if (rawText) apiMessage = `HTTP ${res.status}: ${rawText.slice(0, 200)}`;
    }
    lastStatus = res.status;
    lastError = `${model}: ${apiMessage}`;

    if (res.status === 400 || res.status === 401 || res.status === 403) {
      const authErr = new Error(lastError);
      authErr.statusCode = res.status;
      throw authErr;
    }
  }

  const finalErr = new Error(lastError);
  finalErr.statusCode = lastStatus;
  throw finalErr;
}

function jsonResponse(status, body) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json; charset=utf-8' }
  });
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    const models = getConfiguredModels(env);

    if (request.method === 'GET' && url.pathname === '/health') {
      const key = String(env?.GEMINI_API_KEY || '').trim();
      const hasKey = Boolean(key) && key !== 'YOUR_SERVER_SIDE_GEMINI_API_KEY';
      return jsonResponse(200, {
        status: 'ok',
        runtime: 'cloudflare-worker',
        geminiConfigured: hasKey,
        models
      });
    }

    if (request.method === 'POST' && url.pathname === '/v1/diagnose') {
      const expectedToken = String(env?.AI_PROXY_CLIENT_TOKEN || '').trim();
      if (expectedToken && request.headers.get('x-app-client-token') !== expectedToken) {
        return jsonResponse(401, { error: { message: 'Unauthorized client token' } });
      }

      const appIdHeader = String(request.headers.get('x-app-id') || '').trim();
      if (appIdHeader && appIdHeader !== EXPECTED_APP_ID) {
        return jsonResponse(403, { error: { message: 'Unsupported application ID' } });
      }

      const clientIp = request.headers.get('cf-connecting-ip') || 'unknown';
      if (isRateLimited(clientIp)) {
        return jsonResponse(429, { error: { message: 'Too many requests, please wait a moment.' } });
      }

      const rawBody = await request.text();
      if (rawBody.length > MAX_BODY_BYTES) {
        return jsonResponse(413, { error: { message: 'Request payload too large' } });
      }

      let parsedBody;
      try {
        parsedBody = rawBody ? JSON.parse(rawBody) : {};
      } catch {
        return jsonResponse(400, { error: { message: 'Invalid JSON request body' } });
      }

      if (!parsedBody.userProblem || !String(parsedBody.userProblem).trim()) {
        return jsonResponse(400, { error: { message: 'userProblem is required' } });
      }

      try {
        const prompt = parsedBody.rawPrompt && String(parsedBody.rawPrompt).trim()
          ? String(parsedBody.rawPrompt)
          : buildDiagnosisPrompt(parsedBody);

        const result = await callGeminiModels({
          apiKey: String(env?.GEMINI_API_KEY || '').trim(),
          prompt,
          screenshotBase64: parsedBody.screenshotBase64 || null,
          models
        });

        return jsonResponse(200, {
          status: 'ONLINE_GEMINI',
          modelUsed: result.modelUsed,
          data: result.data,
          rawJson: result.rawJson,
          usageMetadata: result.usageMetadata
        });
      } catch (err) {
        const code = err?.statusCode && Number.isInteger(err.statusCode) ? err.statusCode : 500;
        return jsonResponse(code, {
          error: {
            code,
            message: err?.message || 'Internal proxy error'
          }
        });
      }
    }

    return jsonResponse(404, { error: { message: 'Route not found' } });
  }
};
