import { chromium } from 'playwright-core';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const BASE = 'http://127.0.0.1:8787/';
const CTRL = 'http://127.0.0.1:8788';
const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..', '..');
const OUT = path.join(ROOT, 'build', 'e2e');
fs.mkdirSync(OUT, { recursive: true });

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

async function waitServer() {
  const deadline = Date.now() + 120000;
  while (Date.now() < deadline) {
    try {
      const r = await fetch(CTRL + '/state');
      if (r.ok) return;
    } catch (_) { /* not up yet */ }
    await sleep(400);
  }
  throw new Error('dev server did not start');
}

async function ctrl(path) {
  const r = await fetch(CTRL + path);
  if (!r.ok) throw new Error(`control ${path} failed: ${r.status}`);
  return r.text();
}

const log = (...a) => console.log(new Date().toISOString().slice(11, 19), ...a);

async function newPhone(browser) {
  const ctx = await browser.newContext({
    viewport: { width: 390, height: 844 },
    deviceScaleFactor: 2,
    isMobile: true,
    hasTouch: true,
    locale: 'ru-RU',
    userAgent: 'Mozilla/5.0 (Linux; Android 14; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36'
  });
  const page = await ctx.newPage();
  const errors = [];
  page.on('pageerror', (e) => { errors.push(String(e)); log('PAGEERROR', String(e)); });
  page.on('console', (m) => { if (m.type() === 'error') log('CONSOLE ERROR', m.text()); });
  return { ctx, page, errors };
}

async function join(page, name) {
  await page.locator('#name-input').fill(name);
  await page.locator('#join-btn').click();
  await page.locator('.lobby-view').waitFor({ timeout: 8000 });
}

async function isAnswered(page) {
  return (await page.locator('.answer-status .is-accent').count()) > 0;
}

const browser = await chromium.launch({
  executablePath: process.env.CHROME_PATH,
  headless: true,
  args: ['--no-sandbox', '--disable-dev-shm-usage']
});

try {
  await waitServer();
  log('server is up');

  const p1 = await newPhone(browser);
  const p2 = await newPhone(browser);

  // --- Join screen ---
  await p1.page.goto(BASE, { waitUntil: 'networkidle' });
  await p1.page.screenshot({ path: `${OUT}/01-join.png` });
  const title = await p1.page.locator('.brand-title').innerText();
  if (!/Taproom\s+Quiz/i.test(title)) throw new Error('unexpected brand title: ' + title);
  // empty name validation
  await p1.page.locator('#join-btn').click();
  if (!(await p1.page.locator('#join-status').innerText()).includes('Введите имя')) {
    throw new Error('empty name validation did not appear');
  }

  await join(p1.page, 'Аня');
  await p1.page.screenshot({ path: `${OUT}/02-lobby-one.png` });
  log('p1 joined');

  await p2.page.goto(BASE, { waitUntil: 'networkidle' });
  await join(p2.page, 'Боря');
  await p1.page.locator('.lobby-player').nth(1).waitFor({ timeout: 5000 });
  await p1.page.screenshot({ path: `${OUT}/03-lobby-two.png` });
  log('p2 joined; lobby has 2 players');

  await ctrl('/start');
  await p1.page.locator('.intro-view').waitFor({ timeout: 5000 });
  await p1.page.screenshot({ path: `${OUT}/04-intro.png` });
  log('intro shown');

  let reloadTested = false;
  let pauseTested = false;
  let shotQuestion = false;
  let shotReveal = false;
  let roundResultShots = 0;
  let revealedQuestions = 0;
  const started = Date.now();
  let sawFinal = false;

  while (Date.now() - started < 120000) {
    // Final screen
    if ((await p1.page.locator('.final-view').count()) > 0 && (await p2.page.locator('.final-view').count()) > 0) {
      await p1.page.screenshot({ path: `${OUT}/09-final.png`, fullPage: true });
      log('final reached');
      sawFinal = true;
      break;
    }

    // Round result screen
    if ((await p1.page.locator('.my-result-card').count()) > 0) {
      await sleep(150);
      roundResultShots++;
      await p1.page.screenshot({ path: `${OUT}/08-round-result-${roundResultShots}.png`, fullPage: true });
      log('round result', roundResultShots, 'continue');
      await ctrl('/continue');
      await sleep(300);
      continue;
    }

    // Question screen
    const p1Question = (await p1.page.locator('.question-view .answer').count()) === 4;
    if (p1Question) {
      if (!shotQuestion) {
        await p1.page.screenshot({ path: `${OUT}/05-question.png` });
        shotQuestion = true;
      }

      if (!(await isAnswered(p1.page))) {
        await p2.page.locator('.question-view .answer').first().waitFor({ timeout: 5000 });

        if (!pauseTested) {
          // Pause for everyone: both phones show the pause screen, answers are gone.
          await ctrl('/pause');
          await p1.page.locator('.pause-view .pause-title').waitFor({ timeout: 4000 });
          await p2.page.locator('.pause-view .pause-title').waitFor({ timeout: 4000 });
          if ((await p1.page.locator('.question-view .answer').count()) !== 0) {
            throw new Error('answer buttons are still visible during pause');
          }
          await p1.page.screenshot({ path: `${OUT}/05a-pause.png` });
          await sleep(600);
          if ((await p2.page.locator('.pause-view').count()) === 0) {
            throw new Error('p2 lost the pause screen while paused');
          }
          await ctrl('/pause');
          await p1.page.locator('.question-view .answer').first().waitFor({ timeout: 4000 });
          await p2.page.locator('.question-view .answer').first().waitFor({ timeout: 4000 });
          pauseTested = true;
          log('pause/resume on both phones OK');
        }

        await p1.page.locator('.question-view .answer').nth(0).click();

        if (!reloadTested) {
          // Reload mid-question after answering: token reconnect must restore the same state.
          await p1.page.locator('.answer-status .is-accent').waitFor({ timeout: 3000 });
          await sleep(150);
          await p1.page.reload({ waitUntil: 'domcontentloaded' });
          await p1.page.locator('.question-view .answer').first().waitFor({ timeout: 8000 });
          await p1.page.locator('.answer-status .is-accent').waitFor({ timeout: 8000 });
          if ((await p1.page.locator('.answer.is-picked').count()) !== 1) {
            throw new Error('picked answer was not restored after reload');
          }
          if (!(await p1.page.locator('#player-name').innerText()).includes('Аня')) {
            throw new Error('player name was not restored after reload');
          }
          await p1.page.screenshot({ path: `${OUT}/06-question-reloaded.png` });
          reloadTested = true;
          log('p1 reload/reconnect restored answered question');
        }
      }

      const p2Question = (await p2.page.locator('.question-view .answer').count()) === 4;
      if (p2Question && !(await isAnswered(p2.page))) {
        await p2.page.locator('.question-view .answer').nth(1).click();
        log('both answered question');
      }
      await sleep(120);
      continue;
    }

    // Reveal screen
    if ((await p1.page.locator('.reveal-view').count()) > 0) {
      if (!shotReveal) {
        await p2.page.locator('.reveal-view').waitFor({ timeout: 3000 });
        await p1.page.locator('.reveal-item.is-correct').waitFor({ timeout: 3000 });
        await p1.page.screenshot({ path: `${OUT}/07-reveal.png`, fullPage: true });
        shotReveal = true;
        revealedQuestions++;
        log('reveal shown');
      }
      await sleep(100);
      continue;
    }

    await sleep(80);
  }

  if (!sawFinal) throw new Error('final screen was not reached in time');
  if (!reloadTested) throw new Error('mid-question reload scenario did not run');
  if (!pauseTested) throw new Error('pause scenario did not run');

  // Check contents of final screen on both phones
  const finalText1 = await p1.page.locator('.final-view').innerText();
  const finalText2 = await p2.page.locator('.final-view').innerText();
  if (!/место/.test(finalText1) || !/Верных ответов/.test(finalText1)) throw new Error('final screen text incomplete: ' + finalText1);
  if (!/место/.test(finalText2)) throw new Error('final screen text incomplete for p2: ' + finalText2);

  // TV "Play again" -> lobby with the same players, scores reset.
  await ctrl('/continue');
  await p1.page.locator('.lobby-view').waitFor({ timeout: 5000 });
  await p2.page.locator('.lobby-view').waitFor({ timeout: 5000 });
  const lobbyText = await p1.page.locator('.lobby-view').innerText();
  if (!lobbyText.includes('Аня') || !lobbyText.includes('Боря')) throw new Error('lobby did not keep players: ' + lobbyText);
  const scoreAfter = await p1.page.locator('#player-score').innerText();
  if (!scoreAfter.startsWith('0')) throw new Error('score was not reset after play again: ' + scoreAfter);
  await p1.page.screenshot({ path: `${OUT}/10-lobby-again.png` });
  log('play-again returned to lobby with both players, score reset:', scoreAfter);

  if (p1.errors.length || p2.errors.length) {
    throw new Error('page errors: ' + JSON.stringify([...p1.errors, ...p2.errors]));
  }
  log('SMOKE OK');
} finally {
  await browser.close();
  try { await ctrl('/stop'); } catch (_) { /* ignore */ }
}
