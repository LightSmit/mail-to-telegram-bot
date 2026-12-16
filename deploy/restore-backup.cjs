'use strict';

// Offline decryption. Never points at the live database or overwrites an existing file.
const fs = require('node:fs');
const path = require('node:path');
const os = require('node:os');
const crypto = require('node:crypto');
const zlib = require('node:zlib');
const { pipeline } = require('node:stream/promises');
const assert = require('node:assert/strict');
const MAGIC = Buffer.from('MTGBK001', 'ascii');
const SQLITE = Buffer.from('SQLite format 3\0', 'ascii');
const HEADER = 20;
const TAG = 16;

function decodeKey(encoded) {
  const key = Buffer.from(encoded || '', 'base64');
  if (key.length !== 32 || key.toString('base64') !== encoded) {
    key.fill(0);
    throw new Error('BACKUP_ENCRYPTION_KEY must be a Base64-encoded 32-byte key');
  }
  return key;
}
function readExact(fd, size, offset) {
  const buf = Buffer.alloc(size);
  let done = 0;
  while (done < size) {
    const n = fs.readSync(fd, buf, done, size - done, offset + done);
    if (!n) throw new Error('Archive is truncated');
    done += n;
  }
  return buf;
}
async function restore(input, output, encodedKey) {
  const key = decodeKey(encodedKey);
  let work, fd;
  try {
    input = path.resolve(input);
    output = path.resolve(output);
    if (input === output || fs.existsSync(output)) throw new Error('Output already exists; choose a NEW file');
    // Same filesystem as output, private temporary directory on POSIX.
    work = fs.mkdtempSync(path.join(path.dirname(output), '.mailbot-restore-'));
    if (process.platform !== 'win32') fs.chmodSync(work, 0o700);
    const gzip = path.join(work, 'authenticated.gz');
    const database = path.join(work, 'restored.db');
    fd = fs.openSync(input, 'r');
    const stat = fs.fstatSync(fd);
    if (!stat.isFile() || stat.size <= HEADER + TAG) throw new Error('Invalid archive size');
    const header = readExact(fd, HEADER, 0);
    if (!header.subarray(0, 8).equals(MAGIC)) throw new Error('Unsupported backup format');
    const tag = readExact(fd, TAG, stat.size - TAG);
    const decipher = crypto.createDecipheriv('aes-256-gcm', key, header.subarray(8), {authTagLength: TAG});
    decipher.setAAD(header);
    decipher.setAuthTag(tag);
    // GCM may emit plaintext before checking the tag. Write only to private staging,
    // and do not decompress/publish it until pipeline has authenticated the entire file.
    await pipeline(fs.createReadStream(input, {fd, autoClose: false, start: HEADER, end: stat.size - TAG - 1}),
      decipher, fs.createWriteStream(gzip, {flags: 'wx', mode: 0o600}));
    await pipeline(fs.createReadStream(gzip), zlib.createGunzip(), fs.createWriteStream(database, {flags: 'wx', mode: 0o600}));
    const db = fs.openSync(database, 'r');
    try {
      if (!readExact(db, SQLITE.length, 0).equals(SQLITE)) throw new Error('Authenticated payload is not a SQLite database');
    } finally { fs.closeSync(db); }
    // Atomic no-overwrite publication; hard link requires a filesystem that supports it (e.g. NTFS, ext4).
    fs.linkSync(database, output);
    return fs.statSync(output).size;
  } finally {
    key.fill(0);
    if (fd !== undefined) { try { fs.closeSync(fd); } catch (e) { if (e.code !== 'EBADF') console.warn('Input close failed: ' + e.code); } }
    if (work) { try { fs.rmSync(work, {recursive: true, force: true}); } catch (_) { console.error('WARNING: remove private staging directory manually: ' + work); } }
  }
}
async function selfTest() {
  const work = fs.mkdtempSync(path.join(os.tmpdir(), 'mailbot-restore-test-'));
  const key = crypto.randomBytes(32);
  try {
    const payload = Buffer.concat([SQLITE, crypto.randomBytes(1024)]);
    const nonce = crypto.randomBytes(12);
    const header = Buffer.concat([MAGIC, nonce]);
    const cipher = crypto.createCipheriv('aes-256-gcm', key, nonce, {authTagLength: TAG});
    cipher.setAAD(header);
    const bytes = Buffer.concat([header, cipher.update(zlib.gzipSync(payload)), cipher.final(), cipher.getAuthTag()]);
    const input = path.join(work, 'backup.enc');
    const output = path.join(work, 'restored.db');
    const absent = path.join(work, 'absent.db');
    const bad = path.join(work, 'bad.enc');
    fs.writeFileSync(input, bytes);
    await restore(input, output, key.toString('base64'));
    assert.deepEqual(fs.readFileSync(output), payload);
    await assert.rejects(restore(input, output, key.toString('base64')));
    assert.deepEqual(fs.readFileSync(output), payload);
    await assert.rejects(restore(input, absent, crypto.randomBytes(32).toString('base64')));
    assert.equal(fs.existsSync(absent), false);
    const modified = Buffer.from(bytes); modified[HEADER] ^= 1;
    fs.writeFileSync(bad, modified);
    await assert.rejects(restore(bad, absent, key.toString('base64')));
    assert.equal(fs.existsSync(absent), false);
    fs.writeFileSync(bad, bytes.subarray(0, bytes.length - 1));
    await assert.rejects(restore(bad, absent, key.toString('base64')));
    assert.equal(fs.existsSync(absent), false);
    await assert.rejects(restore(input, absent, ''));
    assert.equal(fs.existsSync(absent), false);
    assert.equal(fs.readdirSync(work).some(name => name.startsWith('.mailbot-restore-')), false);
    console.log('Restore self-test passed (round trip, wrong key, tampering, truncation, no overwrite, cleanup).');
  } finally { key.fill(0); fs.rmSync(work, {recursive: true, force: true}); }
}
async function main() {
  const args = process.argv.slice(2);
  if (args.length === 1 && args[0] === '--self-test') return selfTest();
  if (args.length !== 2) throw new Error('Usage: node deploy/restore-backup.cjs <archive.db.gz.enc> <NEW-output.db> (key from BACKUP_ENCRYPTION_KEY environment variable)');
  const bytes = await restore(args[0], args[1], process.env.BACKUP_ENCRYPTION_KEY);
  console.log('Authenticated SQLite file created (' + bytes + ' bytes): ' + path.resolve(args[1]));
  console.log('Check PRAGMA integrity_check on the restored copy before using it. The live database was not changed.');
}
main().catch(e => { console.error('Restore failed: ' + e.message); process.exitCode = 1; });
