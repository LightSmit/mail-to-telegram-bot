import { test } from 'node:test'
import assert from 'node:assert/strict'
import { normalizeImapHost, emailDomain } from '../src/mailboxSetup.ts'
import { presentationCapabilities, toggleFullscreen, addShortcut, normalizeHomeStatus, observePresentation, bindFullscreenLayout } from '../src/presentation.ts'

test('IMAP hostname matches server format', () => {
  assert.equal(normalizeImapHost(' IMAP.GMAIL.COM. '), 'imap.gmail.com');
  for (const bad of ['https://imap.example.com', 'imap.example.com:993', '127.0.0.1', 'localhost', '-imap.example.com', 'a.c', 'a..com']) {
    assert.equal(normalizeImapHost(bad), null, bad);
  }
  assert.equal(normalizeImapHost('imap.mail.ru'), 'imap.mail.ru');
});

test('changing only local part does not change domain', () => {
  assert.equal(emailDomain('one@GMAIL.COM'), emailDomain('two@gmail.com '));
  assert.notEqual(emailDomain('one@gmail.com'), emailDomain('one@mail.ru'));
  assert.equal(emailDomain('one'), '');
});

test('missing script, old and partial clients', () => {
  const app = { isVersionAtLeast: () => true, requestFullscreen() {}, exitFullscreen() {} };
  assert.deepEqual(presentationCapabilities(app, false), { fullscreen: false, home: false });
  assert.deepEqual(presentationCapabilities({ ...app, isVersionAtLeast: () => false }, true), { fullscreen: false, home: false });
  assert.deepEqual(presentationCapabilities({}, true), { fullscreen: false, home: false });
  assert.deepEqual(presentationCapabilities(app, true), { fullscreen: true, home: false });
  assert.deepEqual(presentationCapabilities({ ...app, addToHomeScreen() {}, checkHomeScreenStatus() {} }, true), { fullscreen: true, home: true });
});

test('native actions preserve receiver and handle exceptions', () => {
  const app = { isFullscreen: false, requestFullscreen() { this.isFullscreen = true; }, exitFullscreen() { this.isFullscreen = false; }, addToHomeScreen() { this.added = true; } };
  assert.equal(toggleFullscreen(app), true);
  assert.equal(app.isFullscreen, true);
  assert.equal(toggleFullscreen(app), true);
  assert.equal(app.isFullscreen, false);
  assert.equal(addShortcut(app), true);
  assert.equal(app.added, true);
  assert.equal(toggleFullscreen({ requestFullscreen() { throw Error('unsupported'); } }), false);
  assert.equal(addShortcut({}), false);
});

test('home shortcut status does not invent success', () => {
  for (const value of ['added', 'missed', 'unsupported', 'unknown']) assert.equal(normalizeHomeStatus(value), value);
  assert.equal(normalizeHomeStatus('other'), 'unknown');
});

test('fullscreen safe area reacts to actual state and unsubscribes', () => {
  const handlers = new Map();
  const app = { isFullscreen: false, onEvent(event, callback) { handlers.set(event, callback); }, offEvent(event, callback) { if (handlers.get(event) === callback) handlers.delete(event); } };
  const root = { dataset: {} };
  const cleanup = bindFullscreenLayout(app, root);
  assert.equal(root.dataset.mailFullscreen, 'false');
  app.isFullscreen = true;
  handlers.get('fullscreenChanged')();
  assert.equal(root.dataset.mailFullscreen, 'true');
  cleanup();
  assert.equal(handlers.size, 0);
  assert.doesNotThrow(observePresentation({}, 'fullscreenChanged', () => {}));
});
