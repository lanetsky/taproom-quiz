import { chromium } from 'playwright-core';

const BASE = 'http://127.0.0.1:8787/';
const CTRL = 'http://127.0.0.1:8788';
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const log = (...a) => console.log(new Date().toISOString().slice(11, 19), ...a);

async function waitServer() {
  const deadline = Date.now() + 90000;
  while (Date.now() < deadline) {
    try {
      const r = await fetch(CTRL + '/state');
      if (r.ok) return;
    } catch (_) { /* not up */ }
    await sleep(400);
  }
  throw new Error('dev server did not start');
}

const browser = await chromium.launch({
  executablePath: process.env.CHROME_PATH,
  headless: true,
  args: ['--no-sandbox', '--disable-dev-shm-usage']
});

try {
  await waitServer();
  const ctx1 = await browser.newContext({ viewport: { width: 390, height: 844 }, isMobile: true, hasTouch: true, locale: 'ru-RU' });
  const p1 = await ctx1.newPage();
  const errors = [];
  p1.on('pageerror', (e) => errors.push(String(e)));

  await p1.goto(BASE, { waitUntil: 'networkidle' });
  await p1.locator('#name-input').fill('Хозяин');
  await p1.locator('#join-btn').click();
  await p1.locator('.btn-start-game').waitFor({ timeout: 8000 });
  await p1.locator('.btn-start-game').click();
  await p1.locator('.host-mode-view').waitFor({ timeout: 4000 });
  await p1.locator('.mode-option-mix').click();
  await p1.locator('.question-view .answer').first().waitFor({ timeout: 8000 });

  // A latecomer scans the QR while the game is already running.
  const ctx2 = await browser.newContext({ viewport: { width: 390, height: 844 }, isMobile: true, hasTouch: true, locale: 'ru-RU' });
  const p2 = await ctx2.newPage();
  p2.on('pageerror', (e) => errors.push(String(e)));
  await p2.goto(BASE, { waitUntil: 'networkidle' });
  await p2.locator('#name-input').fill('Гость');
  await p2.locator('#join-btn').click();
  await p2.locator('#waiting-card').waitFor({ timeout: 6000 });
  if (await p2.locator('#join-form').isVisible()) throw new Error('join form must be hidden while waiting for lobby');
  log('latecomer sees the waiting-for-lobby card, not the join form');

  // The host plays the short game alone (dev server: 2 rounds x 2 questions).
  const started = Date.now();
  let sawFinal = false;
  while (Date.now() - started < 60000) {
    if ((await p1.locator('.final-view').count()) > 0) {
      sawFinal = true;
      break;
    }
    const answers = p1.locator('.question-view .answer');
    if ((await answers.count()) === 4 && (await p1.locator('.answer-status .is-accent').count()) === 0) {
      await answers.nth(1).click();
    }
    const hostBtn = p1.locator('.btn-host-action').first();
    if ((await hostBtn.count()) > 0 && (await hostBtn.isVisible()) && (await p1.locator('.question-view .answer').count()) === 0) {
      await hostBtn.click();
    }
    await sleep(150);
  }
  if (!sawFinal) throw new Error('host did not reach final');
  log('host reached final');

  // "Play again" returns to lobby; the waiting phone joins automatically.
  await p1.locator('.btn-host-action').first().click();
  await p2.locator('.lobby-view').waitFor({ timeout: 12000 });
  const lobbyText = await p2.locator('.lobby-view').innerText();
  if (!lobbyText.includes('Гость')) throw new Error('latecomer not in lobby: ' + lobbyText);
  log('latecomer auto-joined the lobby after play again');

  if (errors.length) throw new Error('page errors: ' + JSON.stringify(errors));
  log('WAITJOIN OK');
} finally {
  await browser.close();
  try { await fetch(CTRL + '/stop'); } catch (_) { /* ignore */ }
}
