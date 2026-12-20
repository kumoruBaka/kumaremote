'use strict';

const { test, before, after } = require('node:test');
const assert = require('node:assert/strict');
const net = require('node:net');
const crypto = require('node:crypto');
const { createRelayServer } = require('../server.js');

let relay;
let port;

before(async () => {
  relay = createRelayServer({ idleTimeoutMs: 60000, pingIntervalMs: 60000 });
  const address = await relay.listen(0, '127.0.0.1');
  port = address.port;
});

after(async () => {
  await relay.close();
});

function encodeClientFrame(opcode, payload, fin = true) {
  if (typeof payload === 'string') payload = Buffer.from(payload);
  const mask = crypto.randomBytes(4);
  let header;
  if (payload.length < 126) {
    header = Buffer.from([(fin ? 0x80 : 0) | opcode, 0x80 | payload.length]);
  } else if (payload.length <= 0xffff) {
    header = Buffer.alloc(4);
    header[0] = (fin ? 0x80 : 0) | opcode;
    header[1] = 0x80 | 126;
    header.writeUInt16BE(payload.length, 2);
  } else {
    header = Buffer.alloc(10);
    header[0] = (fin ? 0x80 : 0) | opcode;
    header[1] = 0x80 | 127;
    header.writeBigUInt64BE(BigInt(payload.length), 2);
  }
  const masked = Buffer.alloc(payload.length);
  for (let i = 0; i < payload.length; i += 1) masked[i] = payload[i] ^ mask[i & 3];
  return Buffer.concat([header, mask, masked]);
}

// Minimal raw WebSocket client for testing the relay itself.
class RawClient {
  constructor(socket) {
    this.socket = socket;
    this.buffer = Buffer.alloc(0);
    this.frames = [];
    this.waiters = [];
    socket.on('data', (chunk) => {
      this.buffer = Buffer.concat([this.buffer, chunk]);
      this.pump();
    });
  }

  static connect(path) {
    return new Promise((resolve, reject) => {
      const socket = net.connect(port, '127.0.0.1', () => {
        const key = crypto.randomBytes(16).toString('base64');
        socket.write(
          `GET ${path} HTTP/1.1\r\nHost: 127.0.0.1\r\nUpgrade: websocket\r\n` +
          `Connection: Upgrade\r\nSec-WebSocket-Key: ${key}\r\n` +
          'Sec-WebSocket-Version: 13\r\n\r\n');
      });
      let handshake = Buffer.alloc(0);
      const onData = (chunk) => {
        handshake = Buffer.concat([handshake, chunk]);
        const split = handshake.indexOf('\r\n\r\n');
        if (split === -1) return;
        socket.removeListener('data', onData);
        const head = handshake.subarray(0, split).toString();
        if (!head.includes('101')) {
          reject(new Error(`handshake failed: ${head.split('\r\n')[0]}`));
          return;
        }
        const client = new RawClient(socket);
        const rest = handshake.subarray(split + 4);
        if (rest.length) {
          client.buffer = rest;
          client.pump();
        }
        resolve(client);
      };
      socket.on('data', onData);
      socket.on('error', reject);
    });
  }

  pump() {
    for (;;) {
      const buf = this.buffer;
      if (buf.length < 2) return;
      const opcode = buf[0] & 0x0f;
      let length = buf[1] & 0x7f;
      let offset = 2;
      if (length === 126) {
        if (buf.length < offset + 2) return;
        length = buf.readUInt16BE(offset);
        offset += 2;
      } else if (length === 127) {
        if (buf.length < offset + 8) return;
        length = Number(buf.readBigUInt64BE(offset));
        offset += 8;
      }
      if (buf.length < offset + length) return;
      const payload = buf.subarray(offset, offset + length);
      this.buffer = buf.subarray(offset + length);
      const frame = { opcode, payload: Buffer.from(payload) };
      const waiter = this.waiters.shift();
      if (waiter) waiter(frame);
      else this.frames.push(frame);
    }
  }

  nextFrame(timeoutMs = 3000) {
    if (this.frames.length) return Promise.resolve(this.frames.shift());
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => reject(new Error('timed out waiting for frame')), timeoutMs);
      this.waiters.push((frame) => {
        clearTimeout(timer);
        resolve(frame);
      });
    });
  }

  async nextJson() {
    const frame = await this.nextFrame();
    assert.equal(frame.opcode, 0x1);
    return JSON.parse(frame.payload.toString());
  }

  send(opcode, payload, fin = true) {
    this.socket.write(encodeClientFrame(opcode, payload, fin));
  }

  close() {
    this.socket.destroy();
  }
}

test('forwards text and binary frames verbatim, including fragmented ones', async () => {
  const phone = await RawClient.connect('/ws?role=phone&room=TESTROOM1');
  const controller = await RawClient.connect('/ws?role=controller&room=TESTROOM1');
  assert.deepEqual(await phone.nextJson(), { type: 'peer-joined', role: 'controller' });
  assert.deepEqual(await controller.nextJson(), { type: 'peer-joined', role: 'phone' });

  controller.send(0x1, '{"type":"hello"}');
  const hello = await phone.nextFrame();
  assert.equal(hello.payload.toString(), '{"type":"hello"}');

  const binary = crypto.randomBytes(70000);
  phone.send(0x2, binary.subarray(0, 40000), false);
  phone.send(0x0, binary.subarray(40000), true);
  const received = await controller.nextFrame();
  assert.equal(received.opcode, 0x2);
  assert.deepEqual(received.payload, binary);

  phone.close();
  controller.close();
});

test('answers ping with pong', async () => {
  const phone = await RawClient.connect('/ws?role=phone&room=PINGROOM1');
  phone.send(0x9, 'abc');
  const pong = await phone.nextFrame();
  assert.equal(pong.opcode, 0xa);
  assert.equal(pong.payload.toString(), 'abc');
  phone.close();
});

test('rejects a second join with the same role', async () => {
  const first = await RawClient.connect('/ws?role=phone&room=DUPEROOM1');
  const second = await RawClient.connect('/ws?role=phone&room=DUPEROOM1');
  const error = await second.nextJson();
  assert.equal(error.type, 'error');
  assert.match(error.error, /already has a phone/);
  const close = await second.nextFrame();
  assert.equal(close.opcode, 0x8);
  first.close();
  second.close();
});

test('rejects invalid room codes and roles', async () => {
  const badRoom = await RawClient.connect('/ws?role=phone&room=bad%20room!');
  assert.equal((await badRoom.nextJson()).type, 'error');
  badRoom.close();
  const shortRoom = await RawClient.connect('/ws?role=phone&room=abc');
  assert.equal((await shortRoom.nextJson()).type, 'error');
  shortRoom.close();
  const badRole = await RawClient.connect('/ws?role=admin&room=VALIDROOM');
  assert.equal((await badRole.nextJson()).type, 'error');
  badRole.close();
});

test('sends peer-left when the other side disconnects', async () => {
  const phone = await RawClient.connect('/ws?role=phone&room=LEFTROOM1');
  const controller = await RawClient.connect('/ws?role=controller&room=LEFTROOM1');
  await phone.nextJson();
  await controller.nextJson();
  controller.close();
  assert.deepEqual(await phone.nextJson(), { type: 'peer-left', role: 'controller' });
  phone.close();
});

test('rejects frames larger than 8 MB', async () => {
  const phone = await RawClient.connect('/ws?role=phone&room=BIGROOM01');
  // Header only: masked binary frame claiming 8 MB + 1 byte.
  const header = Buffer.alloc(10);
  header[0] = 0x82;
  header[1] = 0xff;
  header.writeBigUInt64BE(BigInt(8 * 1024 * 1024 + 1), 2);
  phone.socket.write(Buffer.concat([header, crypto.randomBytes(4)]));
  const close = await phone.nextFrame();
  assert.equal(close.opcode, 0x8);
  assert.equal(close.payload.readUInt16BE(0), 1009);
  phone.close();
});

test('closes unmasked client frames', async () => {
  const phone = await RawClient.connect('/ws?role=phone&room=MASKROOM1');
  phone.socket.write(Buffer.from([0x81, 0x02, 0x68, 0x69])); // unmasked "hi"
  const close = await phone.nextFrame();
  assert.equal(close.opcode, 0x8);
  assert.equal(close.payload.readUInt16BE(0), 1002);
  phone.close();
});
