import { DurableObject } from "cloudflare:workers";

const MAX_CHUNK_BYTES = 1024 * 1024; // 1 MiB per chunk (under DO SQLite 2 MiB limit)
const MAX_BLOB_BYTES = 50 * 1024 * 1024; // 50 MiB per blob in Free SQLite mode (unlimited with R2)
const BLOB_TTL_MS = 7 * 24 * 60 * 60 * 1000; // 7 days auto-cleanup
const HEX64_RE = /^[0-9a-f]{64}$/i;
const ROOM_CODE_RE = /^[A-Z0-9-]{4,40}$/;

function json(data, status = 200) {
  return new Response(JSON.stringify(data), {
    status,
    headers: {
      "content-type": "application/json; charset=utf-8",
      "access-control-allow-origin": "*",
      "access-control-allow-methods": "GET, POST, PUT, HEAD, DELETE, OPTIONS",
      "access-control-allow-headers": "content-type, x-mep-secret",
    },
  });
}

function timingSafeEqual(a, b) {
  const enc = new TextEncoder();
  const ba = enc.encode(a || "");
  const bb = enc.encode(b || "");
  if (ba.length !== bb.length) return false;
  let diff = 0;
  for (let i = 0; i < ba.length; i++) diff |= ba[i] ^ bb[i];
  return diff === 0;
}

export class MepRoom extends DurableObject {
  constructor(ctx, env) {
    super(ctx, env);
    ctx.blockConcurrencyWhile(async () => {
      this.ctx.storage.sql.exec(`
        CREATE TABLE IF NOT EXISTS room_meta (
          id INTEGER PRIMARY KEY CHECK (id = 1),
          room_code TEXT NOT NULL,
          room_secret TEXT NOT NULL,
          manifest_json TEXT NOT NULL,
          updated_at INTEGER NOT NULL
        );
        CREATE TABLE IF NOT EXISTS commits (
          hash TEXT PRIMARY KEY,
          part_id TEXT NOT NULL,
          commit_json TEXT NOT NULL,
          created_at INTEGER NOT NULL
        );
        CREATE TABLE IF NOT EXISTS blobs (
          sha256 TEXT PRIMARY KEY,
          total_size INTEGER NOT NULL,
          total_chunks INTEGER NOT NULL,
          complete INTEGER NOT NULL DEFAULT 0,
          created_at INTEGER NOT NULL,
          last_access INTEGER NOT NULL
        );
        CREATE TABLE IF NOT EXISTS blob_chunks (
          sha256 TEXT NOT NULL,
          idx INTEGER NOT NULL,
          data BLOB NOT NULL,
          PRIMARY KEY (sha256, idx)
        );
      `);
    });
  }

  _getMeta() {
    const rows = this.ctx.storage.sql
      .exec("SELECT room_code, room_secret, manifest_json, updated_at FROM room_meta WHERE id = 1")
      .toArray();
    return rows.length > 0 ? rows[0] : null;
  }

  _checkSecret(reqSecret) {
    const meta = this._getMeta();
    if (!meta) return { ok: false, status: 404, error: "Room not found" };
    if (!reqSecret || !timingSafeEqual(String(meta.room_secret), String(reqSecret))) {
      return { ok: false, status: 403, error: "Invalid room secret" };
    }
    return { ok: true, meta };
  }

  _broadcast(payloadObj, excludeWs = null) {
    const text = JSON.stringify(payloadObj);
    for (const ws of this.ctx.getWebSockets()) {
      if (ws === excludeWs) continue;
      try {
        ws.send(text);
      } catch (_) {}
    }
  }

  _onlinePeers() {
    const list = [];
    const seen = new Set();
    for (const ws of this.ctx.getWebSockets()) {
      try {
        const att = ws.deserializeAttachment();
        if (att && att.peerId && !seen.has(att.peerId)) {
          seen.add(att.peerId);
          list.push(att);
        }
      } catch (_) {}
    }
    return list;
  }

  async _touchCleanupAlarm() {
    const next = Date.now() + BLOB_TTL_MS;
    const cur = await this.ctx.storage.getAlarm();
    if (!cur || cur < Date.now()) {
      await this.ctx.storage.setAlarm(next);
    }
  }

  async alarm() {
    const cutoff = Date.now() - BLOB_TTL_MS;
    const stale = this.ctx.storage.sql
      .exec("SELECT sha256 FROM blobs WHERE last_access < ?", cutoff)
      .toArray();
    for (const row of stale) {
      this.ctx.storage.sql.exec("DELETE FROM blob_chunks WHERE sha256 = ?", row.sha256);
      this.ctx.storage.sql.exec("DELETE FROM blobs WHERE sha256 = ?", row.sha256);
      if (this.env.MEP_BLOBS) {
        try {
          await this.env.MEP_BLOBS.delete(`blobs/${row.sha256}`);
        } catch (_) {}
      }
    }
    const remaining = this.ctx.storage.sql.exec("SELECT COUNT(*) as c FROM blobs").one();
    if (remaining && remaining.c > 0) {
      await this.ctx.storage.setAlarm(Date.now() + 24 * 60 * 60 * 1000);
    }
  }

  async fetch(request) {
    const url = new URL(request.url);
    const segs = url.pathname.replace(/^\/+|\/+$/g, "").split("/");
    // Expected prefix: v1 / rooms / <roomCode> / ...
    if (segs.length < 3 || segs[0] !== "v1" || segs[1] !== "rooms") {
      return json({ ok: false, error: "Not found" }, 404);
    }
    const roomCode = decodeURIComponent(segs[2]).toUpperCase();
    const rest = segs.slice(3);
    const secret = request.headers.get("x-mep-secret") || url.searchParams.get("secret") || "";

    // WebSocket upgrade: GET /v1/rooms/:code/ws
    if (rest.length === 1 && rest[0] === "ws") {
      if ((request.headers.get("Upgrade") || "").toLowerCase() !== "websocket") {
        return json({ ok: false, error: "Expected WebSocket upgrade" }, 426);
      }
      const auth = this._checkSecret(secret);
      if (!auth.ok) return json({ ok: false, error: auth.error }, auth.status);

      const pair = new WebSocketPair();
      const [client, server] = Object.values(pair);
      const attachment = {
        peerId: url.searchParams.get("peerId") || crypto.randomUUID(),
        displayName: (url.searchParams.get("name") || "Editor").slice(0, 64),
        isHost: url.searchParams.get("isHost") === "true",
        activity: url.searchParams.get("partId") ? "Editing" : "Online",
        activePartId: url.searchParams.get("partId") || null,
        ts: Date.now(),
      };
      this.ctx.acceptWebSocket(server);
      server.serializeAttachment(attachment);

      try {
        server.send(JSON.stringify({ type: "peers", peers: this._onlinePeers() }));
      } catch (_) {}
      this._broadcast({ type: "presence", ...attachment }, server);

      return new Response(null, { status: 101, webSocket: client });
    }

    // Create / publish room: POST /v1/rooms/:code
    if (rest.length === 0 && request.method === "POST") {
      const body = await request.json().catch(() => null);
      if (!body || !body.roomSecret || !body.manifest) {
        return json({ ok: false, error: "Missing roomSecret or manifest" }, 400);
      }
      const existing = this._getMeta();
      if (existing && !timingSafeEqual(String(existing.room_secret), String(body.roomSecret))) {
        return json({ ok: false, error: "Room code already in use" }, 409);
      }
      const now = Date.now();
      const manifestStr = typeof body.manifest === "string" ? body.manifest : JSON.stringify(body.manifest);
      this.ctx.storage.sql.exec(
        `INSERT INTO room_meta (id, room_code, room_secret, manifest_json, updated_at)
         VALUES (1, ?, ?, ?, ?)
         ON CONFLICT(id) DO UPDATE SET manifest_json = excluded.manifest_json, updated_at = excluded.updated_at`,
        roomCode,
        String(body.roomSecret),
        manifestStr,
        now
      );
      if (Array.isArray(body.commits)) {
        for (const c of body.commits) {
          if (c && c.hash && c.partId) {
            this.ctx.storage.sql.exec(
              `INSERT OR REPLACE INTO commits (hash, part_id, commit_json, created_at) VALUES (?, ?, ?, ?)`,
              String(c.hash),
              String(c.partId),
              JSON.stringify(c),
              Number(c.createdAt || now)
            );
          }
        }
      }
      await this._touchCleanupAlarm();
      this._broadcast({ type: "manifest_update", manifest: JSON.parse(manifestStr) });
      return json({ ok: true, roomCode, updatedAt: now });
    }

    // Lookup / sync room: GET /v1/rooms/:code
    if (rest.length === 0 && request.method === "GET") {
      const meta = this._getMeta();
      if (!meta) return json({ ok: false, error: "Room not found" }, 404);
      const commits = this.ctx.storage.sql
        .exec("SELECT commit_json FROM commits ORDER BY created_at ASC")
        .toArray()
        .map((r) => JSON.parse(r.commit_json));
      return json({
        ok: true,
        roomCode: meta.room_code,
        roomSecret: meta.room_secret,
        manifest: JSON.parse(meta.manifest_json),
        commits,
        peers: this._onlinePeers(),
        updatedAt: meta.updated_at,
        storageMode: this.env.MEP_BLOBS ? "r2" : "sqlite",
      });
    }

    // Everything below requires valid roomSecret
    const auth = this._checkSecret(secret);
    if (!auth.ok) return json({ ok: false, error: auth.error }, auth.status);

    // Update manifest: PUT /v1/rooms/:code/manifest
    if (rest.length === 1 && rest[0] === "manifest" && (request.method === "PUT" || request.method === "POST")) {
      const body = await request.json().catch(() => null);
      if (!body || !body.manifest) return json({ ok: false, error: "Missing manifest" }, 400);
      const incoming = typeof body.manifest === "string" ? JSON.parse(body.manifest) : body.manifest;
      const cur = JSON.parse(auth.meta.manifest_json);
      // Merge chat & notes so concurrent updates are never lost
      const notesMap = new Map();
      for (const n of [...(cur.notes || []), ...(incoming.notes || [])]) if (n && n.id) notesMap.set(n.id, n);
      const chatMap = new Map();
      for (const m of [...(cur.chat || []), ...(incoming.chat || [])]) if (m && m.id) chatMap.set(m.id, m);
      incoming.notes = Array.from(notesMap.values()).sort((a, b) => (b.createdAt || 0) - (a.createdAt || 0));
      incoming.chat = Array.from(chatMap.values()).sort((a, b) => (a.createdAt || 0) - (b.createdAt || 0)).slice(-200);
      if (!Array.isArray(incoming.requests) && Array.isArray(cur.requests)) {
        incoming.requests = cur.requests;
      }
      const now = Date.now();
      incoming.updatedAt = now;
      this.ctx.storage.sql.exec(
        "UPDATE room_meta SET manifest_json = ?, updated_at = ? WHERE id = 1",
        JSON.stringify(incoming),
        now
      );
      this._broadcast({ type: "manifest_update", manifest: incoming });
      return json({ ok: true, manifest: incoming });
    }

    // Push commit: POST /v1/rooms/:code/commits
    if (rest.length === 1 && rest[0] === "commits" && request.method === "POST") {
      const commit = await request.json().catch(() => null);
      if (!commit || !commit.hash || !commit.partId || !commit.sceneHash) {
        return json({ ok: false, error: "Invalid commit payload" }, 400);
      }
      const now = Date.now();
      this.ctx.storage.sql.exec(
        "INSERT OR REPLACE INTO commits (hash, part_id, commit_json, created_at) VALUES (?, ?, ?, ?)",
        String(commit.hash),
        String(commit.partId),
        JSON.stringify(commit),
        Number(commit.createdAt || now)
      );
      const cur = JSON.parse(auth.meta.manifest_json);
      let updatedPart = false;
      cur.parts = (cur.parts || []).map((p) => {
        if (p.id !== commit.partId) return p;
        updatedPart = true;
        return {
          ...p,
          assigneeId: p.assigneeId || commit.authorId,
          assigneeName: p.assigneeName || commit.authorName,
          status: "Submitted",
          headCommit: commit.hash,
          revisionCount: Math.max((p.revisionCount || 0) + 1, 1),
          updatedAt: now,
        };
      });
      if (updatedPart) {
        cur.updatedAt = now;
        this.ctx.storage.sql.exec(
          "UPDATE room_meta SET manifest_json = ?, updated_at = ? WHERE id = 1",
          JSON.stringify(cur),
          now
        );
      }
      this._broadcast({ type: "commit", commit });
      return json({ ok: true, hash: commit.hash, updatedAt: now });
    }

    // Chat message: POST /v1/rooms/:code/chat
    if (rest.length === 1 && rest[0] === "chat" && request.method === "POST") {
      const msg = await request.json().catch(() => null);
      if (!msg || !msg.id || !msg.text) return json({ ok: false, error: "Invalid chat message" }, 400);
      const cur = JSON.parse(auth.meta.manifest_json);
      const chat = Array.isArray(cur.chat) ? cur.chat : [];
      if (!chat.some((m) => m.id === msg.id)) {
        chat.push(msg);
        chat.sort((a, b) => (a.createdAt || 0) - (b.createdAt || 0));
        cur.chat = chat.slice(-200);
        cur.updatedAt = Date.now();
        this.ctx.storage.sql.exec(
          "UPDATE room_meta SET manifest_json = ?, updated_at = ? WHERE id = 1",
          JSON.stringify(cur),
          cur.updatedAt
        );
      }
      this._broadcast({ type: "chat", message: msg });
      return json({ ok: true, id: msg.id });
    }

    // Part comment: POST /v1/rooms/:code/comments
    if (rest.length === 1 && rest[0] === "comments" && request.method === "POST") {
      const body = await request.json().catch(() => null);
      const action = body?.action || "add";
      const note = body?.note;
      if (!note || !note.id) return json({ ok: false, error: "Invalid comment" }, 400);
      const cur = JSON.parse(auth.meta.manifest_json);
      if (action === "add") {
        const targetPart = (cur.parts || []).find((p) => p.id === note.partId);
        if (targetPart && targetPart.commentPolicy === "HostOnly") {
          const isHost = note.authorId && note.authorId === cur.hostId;
          const isOwner = note.authorId && targetPart.assigneeId && note.authorId === targetPart.assigneeId;
          if (!isHost && !isOwner) {
            return json({ ok: false, error: "Comments on this part are restricted to Host only" }, 403);
          }
        }
      }
      let notes = Array.isArray(cur.notes) ? cur.notes : [];
      if (action === "delete") {
        notes = notes.filter((n) => n.id !== note.id);
      } else if (action === "resolve") {
        notes = notes.map((n) => (n.id === note.id ? { ...n, resolved: !!note.resolved } : n));
      } else if (!notes.some((n) => n.id === note.id)) {
        notes = [note, ...notes];
      }
      cur.notes = notes;
      cur.updatedAt = Date.now();
      this.ctx.storage.sql.exec(
        "UPDATE room_meta SET manifest_json = ?, updated_at = ? WHERE id = 1",
        JSON.stringify(cur),
        cur.updatedAt
      );
      this._broadcast({ type: "comment", action, note });
      return json({ ok: true, id: note.id });
    }

    // Part switch / release / split request: POST /v1/rooms/:code/requests
    if (rest.length === 1 && rest[0] === "requests" && request.method === "POST") {
      const reqObj = await request.json().catch(() => null);
      if (!reqObj || !reqObj.id || !reqObj.type || !reqObj.requesterId) {
        return json({ ok: false, error: "Invalid request payload" }, 400);
      }
      const cur = JSON.parse(auth.meta.manifest_json);
      const reqs = Array.isArray(cur.requests) ? cur.requests : [];
      if (!reqs.some((r) => r.id === reqObj.id)) {
        reqs.unshift(reqObj);
      }
      cur.requests = reqs.slice(0, 100);
      cur.updatedAt = Date.now();
      this.ctx.storage.sql.exec(
        "UPDATE room_meta SET manifest_json = ?, updated_at = ? WHERE id = 1",
        JSON.stringify(cur),
        cur.updatedAt
      );
      this._broadcast({ type: "manifest_update", manifest: cur });
      return json({ ok: true, id: reqObj.id });
    }

    // Part comment policy update: POST /v1/rooms/:code/comment-policy
    if (rest.length === 1 && rest[0] === "comment-policy" && request.method === "POST") {
      const body = await request.json().catch(() => null);
      if (!body || !body.partId || !body.policy) return json({ ok: false, error: "Invalid policy" }, 400);
      const cur = JSON.parse(auth.meta.manifest_json);
      const target = (cur.parts || []).find((p) => p.id === body.partId);
      if (!target) return json({ ok: false, error: "Part not found" }, 404);
      const actor = body.editorId || "";
      if (actor !== cur.hostId && actor !== target.assigneeId) {
        return json({ ok: false, error: "Only the part owner or Host can change comment permissions" }, 403);
      }
      const now = Date.now();
      cur.parts = (cur.parts || []).map((p) =>
        p.id === body.partId ? { ...p, commentPolicy: body.policy, updatedAt: now } : p
      );
      cur.updatedAt = now;
      this.ctx.storage.sql.exec(
        "UPDATE room_meta SET manifest_json = ?, updated_at = ? WHERE id = 1",
        JSON.stringify(cur),
        now
      );
      this._broadcast({ type: "manifest_update", manifest: cur });
      return json({ ok: true, manifest: cur });
    }

    // Part claim (single or multi-part on initial join): POST /v1/rooms/:code/claim
    if (rest.length === 1 && rest[0] === "claim" && request.method === "POST") {
      const body = await request.json().catch(() => null);
      const rawIds = Array.isArray(body?.partIds)
        ? body.partIds.map((x) => String(x || "")).filter(Boolean)
        : body?.partId
          ? [String(body.partId)]
          : [];
      const partIds = Array.from(new Set(rawIds));
      if (!body || partIds.length === 0 || !body.editorId) return json({ ok: false, error: "Invalid claim" }, 400);
      const cur = JSON.parse(auth.meta.manifest_json);
      const isHost = body.editorId === cur.hostId || !!body.forceByHost;
      const isInitialJoin = !!body.isInitialJoin;
      const maxParts = Number.isFinite(Number(cur.maxPartsPerEditor)) ? Number(cur.maxPartsPerEditor) : 2;
      const targets = partIds.map((id) => (cur.parts || []).find((p) => p.id === id)).filter(Boolean);
      if (targets.length !== partIds.length) return json({ ok: false, error: "Part not found" }, 404);
      if (!isHost) {
        for (const t of targets) {
          if (t.assigneeId && t.assigneeId !== body.editorId) {
            return json({ ok: false, error: t.label + " is already claimed by " + (t.assigneeName || "another editor") }, 409);
          }
        }
        const alreadyOwned = (cur.parts || []).filter((p) => p.assigneeId === body.editorId);
        const alreadyIds = new Set(alreadyOwned.map((p) => p.id));
        const newIds = partIds.filter((id) => !alreadyIds.has(id));
        if (!isInitialJoin && alreadyOwned.length > 0 && newIds.length > 0) {
          return json({ ok: false, error: "Already assigned to " + alreadyOwned[0].label + ". Request a switch or extra part from Host." }, 403);
        }
        if (maxParts > 0 && alreadyOwned.length + newIds.length > maxParts) {
          return json({ ok: false, error: "Maksimal " + maxParts + " part per editor di room ini." }, 403);
        }
      }
      const now = Date.now();
      const targetSet = new Set(partIds);
      cur.parts = (cur.parts || []).map((p) => {
        if (!targetSet.has(p.id)) return p;
        return {
          ...p,
          assigneeId: body.editorId,
          assigneeName: body.editorName || "Editor",
          status: p.status === "Open" ? "Claimed" : p.status,
          updatedAt: now,
        };
      });
      cur.updatedAt = now;
      this.ctx.storage.sql.exec(
        "UPDATE room_meta SET manifest_json = ?, updated_at = ? WHERE id = 1",
        JSON.stringify(cur),
        now
      );
      if (partIds.length === 1) {
        this._broadcast({
          type: "part_claim",
          partId: partIds[0],
          editorId: body.editorId,
          editorName: body.editorName || "Editor",
        });
      } else {
        this._broadcast({ type: "manifest_update", manifest: cur });
      }
      return json({ ok: true, manifest: cur });
    }

    // Blobs: /v1/rooms/:code/blobs/:sha256[/chunks/:idx | /complete]
    if (rest.length >= 2 && rest[0] === "blobs") {
      const sha = rest[1].toLowerCase();
      if (!HEX64_RE.test(sha)) return json({ ok: false, error: "Invalid sha256" }, 400);

      // HEAD /blobs/:sha -> deduplication check
      if (rest.length === 2 && request.method === "HEAD") {
        if (this.env.MEP_BLOBS) {
          const obj = await this.env.MEP_BLOBS.head(`blobs/${sha}`);
          if (obj) {
            return new Response(null, {
              status: 200,
              headers: {
                "x-blob-size": String(obj.size),
                "x-blob-chunks": "1",
                "access-control-allow-origin": "*",
              },
            });
          }
        }
        const rows = this.ctx.storage.sql
          .exec("SELECT total_size, total_chunks, complete FROM blobs WHERE sha256 = ?", sha)
          .toArray();
        if (rows.length === 0 || rows[0].complete !== 1) {
          return new Response(null, { status: 404, headers: { "access-control-allow-origin": "*" } });
        }
        this.ctx.storage.sql.exec("UPDATE blobs SET last_access = ? WHERE sha256 = ?", Date.now(), sha);
        return new Response(null, {
          status: 200,
          headers: {
            "x-blob-size": String(rows[0].total_size),
            "x-blob-chunks": String(rows[0].total_chunks),
            "access-control-allow-origin": "*",
          },
        });
      }

      // PUT /blobs/:sha/chunks/:idx?total=N&size=BYTES
      if (rest.length === 4 && rest[2] === "chunks" && request.method === "PUT") {
        const idx = Number.parseInt(rest[3], 10);
        const totalChunks = Number.parseInt(url.searchParams.get("total") || "1", 10);
        const totalSize = Number.parseInt(url.searchParams.get("size") || "0", 10);
        if (!Number.isInteger(idx) || idx < 0 || !Number.isInteger(totalChunks) || totalChunks < 1 || idx >= totalChunks) {
          return json({ ok: false, error: "Invalid chunk index" }, 400);
        }
        if (!this.env.MEP_BLOBS && totalSize > MAX_BLOB_BYTES) {
          return json(
            { ok: false, error: `Blob exceeds Free SQLite 50 MB limit (${Math.round(totalSize / 1048576)} MB). Compress media or enable R2.` },
            413
          );
        }
        const buf = new Uint8Array(await request.arrayBuffer());
        if (buf.byteLength > MAX_CHUNK_BYTES) {
          return json({ ok: false, error: "Chunk exceeds 1 MiB limit" }, 413);
        }
        const now = Date.now();
        this.ctx.storage.sql.exec(
          `INSERT INTO blobs (sha256, total_size, total_chunks, complete, created_at, last_access)
           VALUES (?, ?, ?, 0, ?, ?)
           ON CONFLICT(sha256) DO UPDATE SET total_size = excluded.total_size, total_chunks = excluded.total_chunks, last_access = excluded.last_access`,
          sha,
          totalSize > 0 ? totalSize : buf.byteLength,
          totalChunks,
          now,
          now
        );
        this.ctx.storage.sql.exec(
          "INSERT OR REPLACE INTO blob_chunks (sha256, idx, data) VALUES (?, ?, ?)",
          sha,
          idx,
          buf
        );
        // Mark complete automatically if all chunks present
        const cnt = this.ctx.storage.sql
          .exec("SELECT COUNT(*) as c FROM blob_chunks WHERE sha256 = ?", sha)
          .one();
        let completed = false;
        if (cnt && cnt.c >= totalChunks) {
          this.ctx.storage.sql.exec("UPDATE blobs SET complete = 1, last_access = ? WHERE sha256 = ?", now, sha);
          completed = true;
        }
        await this._touchCleanupAlarm();
        return json({ ok: true, idx, completed });
      }

      // GET /blobs/:sha/chunks/:idx -> download single chunk (for resumable chunked progress)
      if (rest.length === 4 && rest[2] === "chunks" && request.method === "GET") {
        const idx = Number.parseInt(rest[3], 10);
        if (!Number.isInteger(idx) || idx < 0) return json({ ok: false, error: "Invalid chunk index" }, 400);
        const rows = this.ctx.storage.sql
          .exec("SELECT data FROM blob_chunks WHERE sha256 = ? AND idx = ?", sha, idx)
          .toArray();
        if (rows.length === 0) return json({ ok: false, error: "Chunk not found" }, 404);
        const bytes = new Uint8Array(rows[0].data);
        return new Response(bytes, {
          status: 200,
          headers: {
            "content-type": "application/octet-stream",
            "content-length": String(bytes.byteLength),
            "access-control-allow-origin": "*",
          },
        });
      }

      // GET /blobs/:sha -> stream full blob (R2 or concatenated SQLite chunks)
      if (rest.length === 2 && request.method === "GET") {
        if (this.env.MEP_BLOBS) {
          const obj = await this.env.MEP_BLOBS.get(`blobs/${sha}`);
          if (obj) {
            return new Response(obj.body, {
              status: 200,
              headers: {
                "content-type": "application/octet-stream",
                "content-length": String(obj.size),
                "access-control-allow-origin": "*",
              },
            });
          }
        }
        const metaRows = this.ctx.storage.sql
          .exec("SELECT total_size, total_chunks, complete FROM blobs WHERE sha256 = ?", sha)
          .toArray();
        if (metaRows.length === 0 || metaRows[0].complete !== 1) {
          return json({ ok: false, error: "Blob not found" }, 404);
        }
        const totalSize = Number(metaRows[0].total_size);
        const totalChunks = Number(metaRows[0].total_chunks);
        this.ctx.storage.sql.exec("UPDATE blobs SET last_access = ? WHERE sha256 = ?", Date.now(), sha);
        const sql = this.ctx.storage.sql;
        let nextIdx = 0;
        const stream = new ReadableStream({
          pull(controller) {
            if (nextIdx >= totalChunks) {
              controller.close();
              return;
            }
            const r = sql.exec("SELECT data FROM blob_chunks WHERE sha256 = ? AND idx = ?", sha, nextIdx).toArray();
            nextIdx++;
            if (r.length === 0) {
              controller.error(new Error("Missing chunk"));
              return;
            }
            controller.enqueue(new Uint8Array(r[0].data));
          },
        });
        return new Response(stream, {
          status: 200,
          headers: {
            "content-type": "application/octet-stream",
            "content-length": String(totalSize),
            "x-blob-chunks": String(totalChunks),
            "access-control-allow-origin": "*",
          },
        });
      }
    }

    return json({ ok: false, error: "Unsupported route" }, 404);
  }

  webSocketMessage(ws, message) {
    if (typeof message !== "string") return;
    if (message === "ping") {
      try { ws.send("pong"); } catch (_) {}
      return;
    }
    let data;
    try { data = JSON.parse(message); } catch (_) { return; }
    if (data.type === "presence") {
      const prev = ws.deserializeAttachment() || {};
      const next = {
        peerId: data.peerId || prev.peerId,
        displayName: String(data.displayName || prev.displayName || "Editor").slice(0, 64),
        isHost: Boolean(data.isHost ?? prev.isHost),
        activity: data.activity || (data.activePartId ? "Editing" : "Online"),
        activePartId: data.activePartId || null,
        ts: Date.now(),
      };
      ws.serializeAttachment(next);
      this._broadcast({ type: "presence", ...next }, ws);
    } else if (data.type === "ping") {
      try { ws.send(JSON.stringify({ type: "pong", ts: Date.now() })); } catch (_) {}
    }
  }

  webSocketClose(ws) {
    const att = ws.deserializeAttachment();
    if (att && att.peerId) {
      // Only mark offline if no other socket for same peerId remains
      const stillConnected = this.ctx
        .getWebSockets()
        .some((other) => other !== ws && other.deserializeAttachment()?.peerId === att.peerId);
      if (!stillConnected) {
        this._broadcast({ type: "peer_offline", peerId: att.peerId }, ws);
      }
    }
    try { ws.close(1000, "closed"); } catch (_) {}
  }

  webSocketError(ws) {
    this.webSocketClose(ws);
  }
}

export default {
  async fetch(request, env) {
    if (request.method === "OPTIONS") {
      return new Response(null, {
        status: 204,
        headers: {
          "access-control-allow-origin": "*",
          "access-control-allow-methods": "GET, POST, PUT, HEAD, DELETE, OPTIONS",
          "access-control-allow-headers": "content-type, x-mep-secret",
          "access-control-max-age": "86400",
        },
      });
    }
    const url = new URL(request.url);
    if (url.pathname === "/" || url.pathname === "/health") {
      return json({
        ok: true,
        service: "absentmotion-mep",
        version: 3,
        storageMode: env.MEP_BLOBS ? "r2" : "sqlite",
      });
    }
    const segs = url.pathname.replace(/^\/+|\/+$/g, "").split("/");
    if (segs.length >= 3 && segs[0] === "v1" && segs[1] === "rooms") {
      const roomCode = decodeURIComponent(segs[2]).toUpperCase();
      if (!ROOM_CODE_RE.test(roomCode)) {
        return json({ ok: false, error: "Invalid room code format" }, 400);
      }
      const stub = env.MEP_ROOM.getByName(roomCode);
      return stub.fetch(request);
    }
    return json({ ok: false, error: "Not found" }, 404);
  },
};
