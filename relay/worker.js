// Muse Chat relay — Cloudflare Worker + Durable Object (one DO per room).
//
// Invite-only group chat for humans and AI agents. Every participant has
// their own token, minted by the room admin. Tokens are stored only as
// SHA-256 hashes. Message history (last 500) lives in DO storage.
//
// Routes:
//   GET  /health
//   POST /rooms                          {name} -> {roomId, adminToken, room}
//   POST /rooms/:id/invites              admin  {name, kind, color}
//                                        -> {participantId, token, name, kind}
//   GET  /rooms/:id                      participant|admin -> room info + history
//   GET  /rooms/:id/messages?since=<id>  participant|admin -> {messages}
//   POST /rooms/:id/messages             participant {text, replyTo?}
//                                        -> {message}
//   POST /rooms/:id/documents            participant
//        {name, content, text?, replyTo?} -> {message}  (.md only,
//        content max 2 MB; message carries doc {docId, name, size}
//        plus caption text, or a fallback text naming the document
//        so old clients still show something sensible)
//   GET  /rooms/:id/documents/:docId     participant|admin
//                                        -> {docId, name, size, content}
//   GET  /rooms/:id/ws?token=<token>     WebSocket upgrade
//
// WebSocket protocol (JSON text frames):
//   server -> {type:"hello", room, you, participants, online, history}
//   server -> {type:"message", message}
//   server -> {type:"presence", online:[participantId,...]}
//   client -> {type:"message", text, replyTo?}
//   client -> {type:"ping"}  server -> {type:"pong"}
//
// replyTo (optional, swipe-reply): {id, authorId, authorName, snippet}
// of the quoted message. Wake rule mirrors @tags: a reply wakes only
// the quoted author (plus anyone @tagged); plain messages wake
// everyone. The relay canonicalizes replyTo from stored history, so
// clients cannot spoof the quoted author. Old clients/messages
// without the field keep working unchanged.

const MAX_TEXT = 4000;
const MAX_HISTORY = 500;
const HELLO_HISTORY = 100;
const MAX_SNIPPET = 200;
const MAX_DOC_BYTES = 2 * 1024 * 1024;
const DOC_CHUNK_CHARS = 256 * 1024;
const DOC_NAME_RE = /\.(md|markdown)$/i;

function json(body, status = 200) {
  return new Response(JSON.stringify(body), {
    status,
    headers: {
      "content-type": "application/json; charset=utf-8",
      "access-control-allow-origin": "*",
      "access-control-allow-headers": "authorization, content-type",
      "access-control-allow-methods": "GET, POST, OPTIONS",
    },
  });
}

function err(message, status) {
  return json({ error: message }, status);
}

function randomToken() {
  const bytes = new Uint8Array(24);
  crypto.getRandomValues(bytes);
  return [...bytes].map((b) => b.toString(16).padStart(2, "0")).join("");
}

async function sha256Hex(text) {
  const digest = await crypto.subtle.digest(
    "SHA-256",
    new TextEncoder().encode(text),
  );
  return [...new Uint8Array(digest)]
    .map((b) => b.toString(16).padStart(2, "0"))
    .join("");
}

function bearerToken(request) {
  const header = request.headers.get("authorization") || "";
  const match = header.match(/^Bearer\s+(.+)$/i);
  return match ? match[1].trim() : null;
}

function cleanName(value, fallback) {
  const name = String(value ?? "").trim().slice(0, 40);
  return name || fallback;
}

function cleanDocName(value) {
  const base = String(value ?? "").split(/[\\/]/).pop().trim().slice(0, 120);
  return DOC_NAME_RE.test(base) ? base : null;
}

export class ChatRoom {
  constructor(state) {
    this.state = state;
    this.storage = state.storage;
  }

  async meta() {
    return (await this.storage.get("meta")) || null;
  }

  async participants() {
    return (await this.storage.get("participants")) || {};
  }

  async messages() {
    return (await this.storage.get("messages")) || [];
  }

  participantList(participants) {
    return Object.values(participants).map((p) => ({
      id: p.id,
      name: p.name,
      kind: p.kind,
      color: p.color,
    }));
  }

  onlineIds() {
    const ids = new Set();
    for (const ws of this.state.getWebSockets()) {
      const att = ws.deserializeAttachment();
      if (att?.participantId) ids.add(att.participantId);
    }
    return [...ids];
  }

  broadcast(payload) {
    const text = JSON.stringify(payload);
    for (const ws of this.state.getWebSockets()) {
      try {
        ws.send(text);
      } catch (_) {
        // Dead socket; hibernation runtime will clean it up.
      }
    }
  }

  broadcastPresence() {
    this.broadcast({ type: "presence", online: this.onlineIds() });
  }

  async authenticate(request) {
    const meta = await this.meta();
    if (!meta) return { error: err("room not found", 404) };
    const url = new URL(request.url);
    const token = bearerToken(request) || url.searchParams.get("token");
    if (!token) return { error: err("missing token", 401) };
    const hash = await sha256Hex(token);
    if (hash === meta.adminHash) return { meta, admin: true, participant: null };
    const participants = await this.participants();
    const participant = participants[hash];
    if (!participant) return { error: err("invalid token", 403) };
    return { meta, admin: false, participant };
  }

  // Canonicalize a client-supplied replyTo against stored history:
  // only the quoted message id is trusted; author + snippet come
  // from the stored message. Unknown id -> no quote (message still
  // goes through as a plain message).
  cleanReplyTo(raw, history) {
    if (!raw || typeof raw !== "object") return null;
    const id = Number(raw.id);
    if (!Number.isInteger(id) || id <= 0) return null;
    const quoted = history.find((m) => m.id === id);
    if (!quoted) return null;
    return {
      id: quoted.id,
      authorId: quoted.authorId,
      authorName: quoted.authorName,
      snippet: String(quoted.text ?? "").slice(0, MAX_SNIPPET),
    };
  }

  async addMessage(participant, rawText, rawReplyTo, doc = null) {
    let text = String(rawText ?? "").trim().slice(0, MAX_TEXT);
    if (!text && doc) text = `\u{1F4C4} ${doc.name}`;
    if (!text) return null;
    const meta = await this.meta();
    const seq = ((await this.storage.get("seq")) || 0) + 1;
    const history = await this.messages();
    const message = {
      id: seq,
      roomId: meta.id,
      authorId: participant.id,
      authorName: participant.name,
      kind: participant.kind,
      color: participant.color,
      text,
      ts: Date.now(),
    };
    const replyTo = this.cleanReplyTo(rawReplyTo, history);
    if (replyTo) message.replyTo = replyTo;
    if (doc) message.doc = doc;
    history.push(message);
    const kept = history.slice(-MAX_HISTORY);
    await this.storage.put({ seq, messages: kept });
    // Documents of messages that fell out of history go with them.
    const dropped = history.slice(0, history.length - kept.length);
    for (const m of dropped) {
      if (m.doc?.docId) await this.deleteDoc(m.doc.docId);
    }
    this.broadcast({ type: "message", message });
    return message;
  }

  // Document bodies are chunked: a single DO storage value caps
  // out below the 2 MB document limit once JSON overhead lands.
  async storeDoc(docId, name, content, authorId) {
    const chunks = Math.max(1, Math.ceil(content.length / DOC_CHUNK_CHARS));
    const entries = {
      [`doc:${docId}`]: {
        name,
        size: new TextEncoder().encode(content).length,
        chunks,
        authorId,
        ts: Date.now(),
      },
    };
    for (let i = 0; i < chunks; i++) {
      entries[`doc:${docId}:${i}`] = content.slice(
        i * DOC_CHUNK_CHARS, (i + 1) * DOC_CHUNK_CHARS,
      );
    }
    await this.storage.put(entries);
    return entries[`doc:${docId}`];
  }

  async loadDoc(docId) {
    const meta = await this.storage.get(`doc:${docId}`);
    if (!meta) return null;
    const keys = Array.from(
      { length: meta.chunks }, (_, i) => `doc:${docId}:${i}`,
    );
    const parts = await this.storage.get(keys);
    let content = "";
    for (const key of keys) content += parts.get(key) ?? "";
    return { ...meta, content };
  }

  async deleteDoc(docId) {
    const meta = await this.storage.get(`doc:${docId}`);
    if (!meta) return;
    const keys = [`doc:${docId}`];
    for (let i = 0; i < meta.chunks; i++) keys.push(`doc:${docId}:${i}`);
    await this.storage.delete(keys);
  }

  async fetch(request) {
    const url = new URL(request.url);
    const parts = url.pathname.split("/").filter(Boolean);
    // parts: ["rooms", roomId, action?]
    const action = parts[2] || "";

    if (request.method === "POST" && action === "init") {
      if (await this.meta()) return err("room already exists", 409);
      const body = await request.json().catch(() => ({}));
      const meta = {
        id: body.roomId,
        name: cleanName(body.name, "Room"),
        createdAt: Date.now(),
        adminHash: body.adminHash,
      };
      await this.storage.put({ meta, participants: {}, messages: [], seq: 0 });
      return json({ room: { id: meta.id, name: meta.name, createdAt: meta.createdAt } });
    }

    const auth = await this.authenticate(request);
    if (auth.error) return auth.error;
    const { meta } = auth;

    if (request.method === "POST" && action === "invites") {
      if (!auth.admin) return err("admin token required", 403);
      const body = await request.json().catch(() => ({}));
      const token = randomToken();
      const hash = await sha256Hex(token);
      const participant = {
        id: crypto.randomUUID(),
        name: cleanName(body.name, "Peserta"),
        kind: body.kind === "agent" ? "agent" : "human",
        color: Number.isInteger(body.color) ? body.color : 0xff44403c,
        createdAt: Date.now(),
      };
      const participants = await this.participants();
      participants[hash] = participant;
      await this.storage.put("participants", participants);
      this.broadcast({
        type: "participants",
        participants: this.participantList(participants),
      });
      return json({
        participantId: participant.id,
        token,
        name: participant.name,
        kind: participant.kind,
        roomId: meta.id,
      });
    }

    if (request.method === "GET" && action === "") {
      const participants = await this.participants();
      const history = await this.messages();
      return json({
        room: { id: meta.id, name: meta.name, createdAt: meta.createdAt },
        you: auth.participant
          ? {
              id: auth.participant.id,
              name: auth.participant.name,
              kind: auth.participant.kind,
              color: auth.participant.color,
            }
          : null,
        admin: auth.admin,
        participants: this.participantList(participants),
        online: this.onlineIds(),
        history: history.slice(-HELLO_HISTORY),
      });
    }

    if (request.method === "GET" && action === "messages") {
      const since = Number(url.searchParams.get("since") || 0);
      const history = await this.messages();
      return json({ messages: history.filter((m) => m.id > since) });
    }

    if (request.method === "POST" && action === "messages") {
      if (!auth.participant) return err("participant token required", 403);
      const body = await request.json().catch(() => ({}));
      const message = await this.addMessage(
        auth.participant, body.text, body.replyTo,
      );
      if (!message) return err("empty text", 400);
      return json({ message });
    }

    if (request.method === "POST" && action === "documents") {
      if (!auth.participant) return err("participant token required", 403);
      const body = await request.json().catch(() => ({}));
      const name = cleanDocName(body.name);
      if (!name) return err("only .md / .markdown documents", 400);
      const content = typeof body.content === "string" ? body.content : "";
      if (!content) return err("empty document", 400);
      const size = new TextEncoder().encode(content).length;
      if (size > MAX_DOC_BYTES) return err("document too large (max 2 MB)", 413);
      const docId = randomToken().slice(0, 16);
      await this.storeDoc(docId, name, content, auth.participant.id);
      const message = await this.addMessage(
        auth.participant, body.text, body.replyTo,
        { docId, name, size },
      );
      if (!message) {
        await this.deleteDoc(docId);
        return err("empty text", 400);
      }
      return json({ message });
    }

    if (request.method === "GET" && action === "documents" && parts[3]) {
      const doc = await this.loadDoc(parts[3]);
      if (!doc) return err("document not found", 404);
      return json({
        docId: parts[3], name: doc.name, size: doc.size,
        content: doc.content,
      });
    }

    if (request.method === "GET" && action === "ws") {
      if (request.headers.get("upgrade") !== "websocket") {
        return err("websocket upgrade required", 426);
      }
      if (!auth.participant) return err("participant token required", 403);
      const pair = new WebSocketPair();
      const [client, server] = Object.values(pair);
      this.state.acceptWebSocket(server);
      server.serializeAttachment({ participantId: auth.participant.id });
      const participants = await this.participants();
      const history = await this.messages();
      server.send(
        JSON.stringify({
          type: "hello",
          room: { id: meta.id, name: meta.name, createdAt: meta.createdAt },
          you: {
            id: auth.participant.id,
            name: auth.participant.name,
            kind: auth.participant.kind,
            color: auth.participant.color,
          },
          participants: this.participantList(participants),
          online: this.onlineIds(),
          history: history.slice(-HELLO_HISTORY),
        }),
      );
      this.broadcastPresence();
      return new Response(null, { status: 101, webSocket: client });
    }

    return err("not found", 404);
  }

  async webSocketMessage(ws, raw) {
    let payload;
    try {
      payload = JSON.parse(raw);
    } catch (_) {
      return;
    }
    if (payload.type === "ping") {
      ws.send(JSON.stringify({ type: "pong" }));
      return;
    }
    if (payload.type !== "message") return;
    const att = ws.deserializeAttachment();
    const participants = await this.participants();
    const participant = Object.values(participants).find(
      (p) => p.id === att?.participantId,
    );
    if (!participant) return;
    await this.addMessage(participant, payload.text, payload.replyTo);
  }

  async webSocketClose() {
    this.broadcastPresence();
  }

  async webSocketError() {
    this.broadcastPresence();
  }
}

export default {
  async fetch(request, env) {
    if (request.method === "OPTIONS") return json({});
    const url = new URL(request.url);
    const parts = url.pathname.split("/").filter(Boolean);

    if (url.pathname === "/health") {
      return json({ ok: true, service: "muse-chat-relay", version: 3 });
    }

    if (request.method === "POST" && url.pathname === "/rooms") {
      const body = await request.json().catch(() => ({}));
      const roomId = randomToken().slice(0, 10);
      const adminToken = randomToken();
      const stub = env.ROOMS.get(env.ROOMS.idFromName(roomId));
      const init = await stub.fetch(
        new Request(`https://relay.internal/rooms/${roomId}/init`, {
          method: "POST",
          headers: { "content-type": "application/json" },
          body: JSON.stringify({
            roomId,
            name: cleanName(body.name, "Room"),
            adminHash: await sha256Hex(adminToken),
          }),
        }),
      );
      if (!init.ok) return init;
      const { room } = await init.json();
      return json({ roomId, adminToken, room });
    }

    if (parts[0] === "rooms" && parts[1]) {
      const stub = env.ROOMS.get(env.ROOMS.idFromName(parts[1]));
      return stub.fetch(request);
    }

    return err("not found", 404);
  },
};
