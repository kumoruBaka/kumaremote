'use strict';

// Kuma Remote relay. Node.js >= 18, no external dependencies.
// Implements docs/PROTOCOL.md: rooms with one phone and one controller,
// plaintext control frames from the relay itself, everything else forwarded
// verbatim. Frame payloads are never logged.

const http = require('node:http');
const https = require('node:https');
const fs = require('node:fs');
const crypto = require('node:crypto');

const MAX_FRAME_BYTES = 8 * 1024 * 1024;
const ROOM_PATTERN = /^[A-Za-z0-9_-]{6,16}$/;
const WS_GUID = '258EAFA5-E914-47DA-95CA-C5AB0DC85B11';

const OP_CONTINUATION = 0x0;
const OP_TEXT = 0x1;
const OP_BINARY = 0x2;
const OP_CLOSE = 0x8;
const OP_PING = 0x9;
const OP_PONG = 0xa;

function log(event, fields) {
  const parts = [new Date().toISOString(), event];
  for (const [key, value] of Object.entries(fields || {})) {
    parts.push(`${key}=${value}`);
  }
  console.log(parts.join(' '));
}

function encodeFrame(opcode, payload) {
  const length = payload.length;
  let header;
  if (length < 126) {
    header = Buffer.alloc(2);
    header[1] = length;
  } else if (length <= 0xffff) {
    header = Buffer.alloc(4);
    header[1] = 126;
    header.writeUInt16BE(length, 2);
  } else {
    header = Buffer.alloc(10);
    header[1] = 127;
    header.writeBigUInt64BE(BigInt(length), 2);
  }
  header[0] = 0x80 | opcode;
  return Buffer.concat([header, payload]);
}

function createRelayServer(options = {}) {
  const maxConnections = options.maxConnections ?? 200;
  const idleTimeoutMs = options.idleTimeoutMs ?? 90000;
  const pingIntervalMs = options.pingIntervalMs ?? 30000;
  const logFrames = options.logFrames ?? false;

  const rooms = new Map(); // room code -> { phone: conn|null, controller: conn|null }
  const connections = new Set();

  function sendControl(conn, obj) {
    if (!conn.socket.destroyed) {
      conn.socket.write(encodeFrame(OP_TEXT, Buffer.from(JSON.stringify(obj), 'utf8')));
    }
  }

  function peerOf(conn) {
    const room = rooms.get(conn.room);
    if (!room) return null;
    return conn.role === 'phone' ? room.controller : room.phone;
  }

  function cleanup(conn) {
    if (conn.cleanedUp) return;
    conn.cleanedUp = true;
    connections.delete(conn);
    const room = rooms.get(conn.room);
    if (room && room[conn.role] === conn) {
      room[conn.role] = null;
      const peer = conn.role === 'phone' ? room.controller : room.phone;
      if (peer) sendControl(peer, { type: 'peer-left', role: conn.role });
      if (!room.phone && !room.controller) rooms.delete(conn.room);
    }
    log('leave', { room: conn.room, role: conn.role, connections: connections.size });
  }

  function closeConnection(conn, code, reason) {
    if (conn.closeSent) {
      conn.socket.destroy();
      return;
    }
    conn.closeSent = true;
    const payload = Buffer.alloc(2 + Buffer.byteLength(reason || ''));
    payload.writeUInt16BE(code, 0);
    if (reason) payload.write(reason, 2, 'utf8');
    if (!conn.socket.destroyed) {
      conn.socket.write(encodeFrame(OP_CLOSE, payload), () => conn.socket.end());
      // Do not wait forever for the peer to finish the close handshake.
      setTimeout(() => conn.socket.destroy(), 1000).unref();
    }
    cleanup(conn);
  }

  function rejectConnection(socket, message) {
    const payload = Buffer.from(JSON.stringify({ type: 'error', error: message }), 'utf8');
    const closePayload = Buffer.alloc(2);
    closePayload.writeUInt16BE(1008, 0);
    socket.write(Buffer.concat([encodeFrame(OP_TEXT, payload), encodeFrame(OP_CLOSE, closePayload)]),
      () => socket.end());
    setTimeout(() => socket.destroy(), 1000).unref();
    log('reject', { reason: message.replace(/\s+/g, '_') });
  }

  function handleMessage(conn, opcode, payload) {
    const peer = peerOf(conn);
    if (!peer) {
      sendControl(conn, { type: 'error', error: 'peer not connected' });
      return;
    }
    if (peer.socket.writableLength > 16 * 1024 * 1024) {
      closeConnection(peer, 1013, 'slow peer');
      sendControl(conn, { type: 'error', error: 'peer not connected' });
      return;
    }
    if (logFrames) {
      log('forward', { room: conn.room, from: conn.role, bytes: payload.length });
    }
    peer.socket.write(encodeFrame(opcode, payload));
  }

  function handleFrame(conn, fin, opcode, payload) {
    conn.lastSeen = Date.now();
    if (opcode === OP_PING) {
      if (!conn.socket.destroyed) conn.socket.write(encodeFrame(OP_PONG, payload));
      return;
    }
    if (opcode === OP_PONG) return;
    if (opcode === OP_CLOSE) {
      if (!conn.closeSent && !conn.socket.destroyed) {
        conn.closeSent = true;
        conn.socket.write(encodeFrame(OP_CLOSE, payload), () => conn.socket.end());
      } else {
        conn.socket.end();
      }
      cleanup(conn);
      return;
    }
    if (opcode === OP_TEXT || opcode === OP_BINARY) {
      if (conn.fragmentOpcode !== null) {
        closeConnection(conn, 1002, 'new message during fragmented message');
        return;
      }
      if (fin) {
        handleMessage(conn, opcode, payload);
      } else {
        conn.fragmentOpcode = opcode;
        conn.fragments = [payload];
        conn.fragmentBytes = payload.length;
      }
      return;
    }
    if (opcode === OP_CONTINUATION) {
      if (conn.fragmentOpcode === null) {
        closeConnection(conn, 1002, 'unexpected continuation frame');
        return;
      }
      conn.fragments.push(payload);
      conn.fragmentBytes += payload.length;
      if (conn.fragmentBytes > MAX_FRAME_BYTES) {
        closeConnection(conn, 1009, 'message too large');
        return;
      }
      if (fin) {
        const full = Buffer.concat(conn.fragments, conn.fragmentBytes);
        const messageOpcode = conn.fragmentOpcode;
        conn.fragmentOpcode = null;
        conn.fragments = [];
        conn.fragmentBytes = 0;
        handleMessage(conn, messageOpcode, full);
      }
      return;
    }
    closeConnection(conn, 1002, 'unknown opcode');
  }

  // Incremental RFC 6455 frame parser. Returns false when the connection
  // has been closed because of a protocol error.
  function parseBuffer(conn) {
    for (;;) {
      const buf = conn.buffer;
      if (buf.length < 2) return true;
      const fin = (buf[0] & 0x80) !== 0;
      const rsv = buf[0] & 0x70;
      const opcode = buf[0] & 0x0f;
      const masked = (buf[1] & 0x80) !== 0;
      let length = buf[1] & 0x7f;
      let offset = 2;
      if (rsv !== 0) {
        closeConnection(conn, 1002, 'reserved bits set');
        return false;
      }
      if (!masked) {
        // RFC 6455: a server must close a connection that sends unmasked frames.
        closeConnection(conn, 1002, 'client frames must be masked');
        return false;
      }
      if (length === 126) {
        if (buf.length < offset + 2) return true;
        length = buf.readUInt16BE(offset);
        offset += 2;
      } else if (length === 127) {
        if (buf.length < offset + 8) return true;
        const bigLength = buf.readBigUInt64BE(offset);
        offset += 8;
        if (bigLength > BigInt(MAX_FRAME_BYTES)) {
          closeConnection(conn, 1009, 'frame too large');
          return false;
        }
        length = Number(bigLength);
      }
      if (length > MAX_FRAME_BYTES) {
        closeConnection(conn, 1009, 'frame too large');
        return false;
      }
      if (opcode >= 0x8 && (!fin || length > 125)) {
        closeConnection(conn, 1002, 'invalid control frame');
        return false;
      }
      if (buf.length < offset + 4 + length) return true;
      const mask = buf.subarray(offset, offset + 4);
      offset += 4;
      const payload = Buffer.alloc(length);
      for (let i = 0; i < length; i += 1) {
        payload[i] = buf[offset + i] ^ mask[i & 3];
      }
      conn.buffer = buf.subarray(offset + length);
      handleFrame(conn, fin, opcode, payload);
      if (conn.cleanedUp) return false;
    }
  }

  function onUpgrade(req, socket, head) {
    socket.on('error', () => socket.destroy());
    let url;
    try {
      url = new URL(req.url, 'http://relay.invalid');
    } catch {
      socket.write('HTTP/1.1 400 Bad Request\r\nConnection: close\r\n\r\n');
      socket.destroy();
      return;
    }
    const key = req.headers['sec-websocket-key'];
    if (url.pathname !== '/ws' || !key) {
      socket.write('HTTP/1.1 400 Bad Request\r\nConnection: close\r\n\r\n');
      socket.destroy();
      return;
    }
    const accept = crypto.createHash('sha1').update(key + WS_GUID).digest('base64');
    socket.write(
      'HTTP/1.1 101 Switching Protocols\r\n' +
      'Upgrade: websocket\r\n' +
      'Connection: Upgrade\r\n' +
      `Sec-WebSocket-Accept: ${accept}\r\n\r\n`);
    socket.setNoDelay(true);

    const role = url.searchParams.get('role');
    const roomCode = url.searchParams.get('room') || '';
    if (role !== 'phone' && role !== 'controller') {
      rejectConnection(socket, 'role must be phone or controller');
      return;
    }
    if (!ROOM_PATTERN.test(roomCode)) {
      rejectConnection(socket, 'invalid room code');
      return;
    }
    if (connections.size >= maxConnections) {
      rejectConnection(socket, 'relay is full');
      return;
    }
    let room = rooms.get(roomCode);
    if (!room) {
      room = { phone: null, controller: null };
      rooms.set(roomCode, room);
    }
    if (room[role]) {
      rejectConnection(socket, `room already has a ${role}`);
      return;
    }

    const conn = {
      socket,
      role,
      room: roomCode,
      buffer: Buffer.alloc(0),
      fragmentOpcode: null,
      fragments: [],
      fragmentBytes: 0,
      lastSeen: Date.now(),
      closeSent: false,
      cleanedUp: false,
    };
    room[role] = conn;
    connections.add(conn);
    log('join', { room: roomCode, role, connections: connections.size });

    const peer = peerOf(conn);
    if (peer) {
      sendControl(peer, { type: 'peer-joined', role });
      // Also tell the newcomer who is already here, so it knows when it
      // may start the hello exchange (see docs/PROTOCOL.md).
      sendControl(conn, { type: 'peer-joined', role: peer.role });
    }

    socket.on('data', (chunk) => {
      conn.buffer = conn.buffer.length ? Buffer.concat([conn.buffer, chunk]) : chunk;
      if (conn.buffer.length > MAX_FRAME_BYTES + 1024 * 1024) {
        closeConnection(conn, 1009, 'frame too large');
        return;
      }
      parseBuffer(conn);
    });
    socket.on('close', () => cleanup(conn));
    socket.on('end', () => cleanup(conn));
    if (head && head.length) {
      conn.buffer = head;
      parseBuffer(conn);
    }
  }

  const requestHandler = (req, res) => {
    res.writeHead(426, { 'Content-Type': 'text/plain' });
    res.end('kuma-remote relay: websocket only, connect to /ws?role=phone|controller&room=CODE\n');
  };

  let server;
  if (options.tlsCert && options.tlsKey) {
    server = https.createServer(
      { cert: fs.readFileSync(options.tlsCert), key: fs.readFileSync(options.tlsKey) },
      requestHandler);
  } else {
    server = http.createServer(requestHandler);
  }
  server.on('upgrade', onUpgrade);

  const timer = setInterval(() => {
    const now = Date.now();
    for (const conn of [...connections]) {
      if (now - conn.lastSeen > idleTimeoutMs) {
        closeConnection(conn, 1001, 'idle timeout');
      } else if (!conn.socket.destroyed) {
        conn.socket.write(encodeFrame(OP_PING, Buffer.alloc(0)));
      }
    }
  }, pingIntervalMs);
  timer.unref();

  return {
    server,
    rooms,
    connections,
    listen(port, host) {
      return new Promise((resolve) => {
        server.listen(port, host, () => resolve(server.address()));
      });
    },
    close() {
      clearInterval(timer);
      for (const conn of [...connections]) conn.socket.destroy();
      if (server.closeAllConnections) server.closeAllConnections();
      return new Promise((resolve) => server.close(() => resolve()));
    },
  };
}

async function main() {
  const port = Number(process.env.PORT || 8787);
  const host = process.env.HOST || '0.0.0.0';
  const tlsCert = process.env.RELAY_TLS_CERT || '';
  const tlsKey = process.env.RELAY_TLS_KEY || '';
  if (Boolean(tlsCert) !== Boolean(tlsKey)) {
    console.error('RELAY_TLS_CERT and RELAY_TLS_KEY must be set together');
    process.exit(1);
  }
  const relay = createRelayServer({
    tlsCert: tlsCert || undefined,
    tlsKey: tlsKey || undefined,
    maxConnections: Number(process.env.RELAY_MAX_CONNECTIONS || 200),
    idleTimeoutMs: Number(process.env.RELAY_IDLE_TIMEOUT_MS || 90000),
    pingIntervalMs: Number(process.env.RELAY_PING_INTERVAL_MS || 30000),
    logFrames: process.env.RELAY_LOG_FRAMES === '1',
  });
  const address = await relay.listen(port, host);
  log('listening', {
    host: address.address,
    port: address.port,
    tls: tlsCert ? 'on' : 'off',
  });
  for (const signal of ['SIGINT', 'SIGTERM']) {
    process.on(signal, async () => {
      setTimeout(() => process.exit(0), 3000).unref();
      await relay.close();
      process.exit(0);
    });
  }
}

if (require.main === module) {
  main().catch((err) => {
    console.error(`relay failed to start: ${err.message}`);
    process.exit(1);
  });
}

module.exports = { createRelayServer, MAX_FRAME_BYTES };
