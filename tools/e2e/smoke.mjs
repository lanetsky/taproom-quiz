import { chromium } from 'playwright-core';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const BASE = 'http://127.0.0.1:8787/';
const CTRL = 'http://127.0.0.1:8788';
const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..', '..');
const OUT = process.env.E2E_OUT ? path.resolve(process.env.E2E_OUT) : path.join(ROOT, 'build', 'e2e');
fs.mkdirSync(OUT, { recursive: true });

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const log = (...a) => console.log(new Date().toISOString().slice(11, 19), ...a);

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

async function clickHostAction(page) {
  const action = page.locator('.btn-host-action').first();
  await action.waitFor({ timeout: 4000 });
  log('host action:', (await action.innerText()).trim());
  await action.click();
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

  // --- Join: first player becomes host, second one does not ---
  await p1.page.goto(BASE, { waitUntil: 'networkidle' });
  await p1.page.screenshot({ path: `${OUT}/01-join.png` });
  const title = await p1.page.locator('.brand-title').innerText();
  if (!/Taproom\s+Quiz/i.test(title)) throw new Error('unexpected brand title: ' + title);
  await p1.page.locator('#join-btn').click();
  if (!(await p1.page.locator('#join-status').innerText()).includes('Введите имя')) {
    throw new Error('empty name validation did not appear');
  }
  await join(p1.page, 'Аня');
  await p1.page.locator('.btn-start-game').waitFor({ timeout: 4000 });
  await p1.page.locator('#player-host-badge').waitFor({ state: 'visible', timeout: 2000 });
  log('p1 joined as host');

  await p2.page.goto(BASE, { waitUntil: 'networkidle' });
  await join(p2.page, 'Боря');
  await p1.page.locator('.lobby-player').nth(1).waitFor({ timeout: 5000 });
  if ((await p2.page.locator('.btn-start-game').count()) !== 0) {
    throw new Error('non-host must not see the start button');
  }
  if (await p2.page.locator('.host-badge').isVisible()) {
    throw new Error('non-host must not see the host badge');
  }
  const p2Lobby = await p2.page.locator('.lobby-view').innerText();
  if (!p2Lobby.includes('Аня')) throw new Error('non-host does not see the host name: ' + p2Lobby);
  await p1.page.screenshot({ path: `${OUT}/02-lobby-host.png`, fullPage: true });
  await p2.page.screenshot({ path: `${OUT}/03-lobby-player.png`, fullPage: true });
  log('p2 joined as regular player; host controls visible only on p1');

  // --- Host starts the game from the phone and picks a mode ---
  await p1.page.locator('.btn-start-game').click();
  await p1.page.locator('.host-mode-view').waitFor({ timeout: 3000 });
  const modeCount = await p1.page.locator('.mode-option').count();
  if (modeCount !== 8) throw new Error('expected 8 mode options, got ' + modeCount);
  await p1.page.screenshot({ path: `${OUT}/03a-host-mode.png`, fullPage: true });
  await p1.page.locator('.mode-option-mix').click();
  await p1.page.locator('.intro-view').waitFor({ timeout: 5000 });
  await p2.page.locator('.intro-view').waitFor({ timeout: 5000 });
  await p1.page.screenshot({ path: `${OUT}/04-intro.png` });
  log('host started the game from the phone; intro shown on both');

  let reloadTested = false;
  let pauseTested = false;
  let shotQuestion = false;
  let shotReveal = false;
  let roundResultShots = 0;
  const started = Date.now();
  let sawFinal = false;

  while (Date.now() - started < 120000) {
    // Final screen
    if ((await p1.page.locator('.final-view').count()) > 0 && (await p2.page.locator('.final-view').count()) > 0) {
      if ((await p2.page.locator('.btn-host-action').count()) !== 0) {
        throw new Error('non-host must not see the play-again button');
      }
      await p1.page.locator('.btn-host-action').waitFor({ timeout: 3000 });
      await p1.page.screenshot({ path: `${OUT}/09-final-host.png`, fullPage: true });
      await p2.page.screenshot({ path: `${OUT}/09-final-player.png`, fullPage: true });

      // Tapping a player's name opens the answer breakdown: every question with
      // all options, the player's choice and the correct option.
      const finalName = p2.page.locator('.table-final .name-link').first();
      await finalName.waitFor({ timeout: 3000 });
      await finalName.click();
      await p2.page.locator('.sheet .review').first().waitFor({ timeout: 3000 });
      const reviewCount = await p2.page.locator('.sheet .review').count();
      if (reviewCount !== 4) throw new Error('expected 4 reviewed questions, got ' + reviewCount);
      const firstReview = p2.page.locator('.sheet .review').first();
      if ((await firstReview.locator('.review-option').count()) !== 4) {
        throw new Error('review card must list all 4 options');
      }
      if ((await firstReview.locator('.review-option.is-correct').count()) !== 1) {
        throw new Error('review card must highlight exactly one correct option');
      }
      if ((await p2.page.locator('.sheet .review .review-status').count()) !== 4) {
        throw new Error('every reviewed question needs a status');
      }
      await p2.page.screenshot({ path: `${OUT}/09a-final-breakdown.png`, fullPage: false });
      await p2.page.locator('.sheet-close').click();
      await p2.page.locator('.sheet').waitFor({ state: 'detached', timeout: 3000 });
      log('final answer breakdown sheet opens on name tap and closes');
      log('final reached; host can play again');
      await clickHostAction(p1.page);
      await p1.page.locator('.lobby-view').waitFor({ timeout: 5000 });
      await p2.page.locator('.lobby-view').waitFor({ timeout: 5000 });
      const lobbyText = await p1.page.locator('.lobby-view').innerText();
      if (!lobbyText.includes('Аня') || !lobbyText.includes('Боря')) {
        throw new Error('lobby did not keep players: ' + lobbyText);
      }
      const scoreAfter = await p1.page.locator('#player-score').innerText();
      if (!scoreAfter.startsWith('0')) throw new Error('score was not reset after play again: ' + scoreAfter);
      await p1.page.locator('.btn-start-game').waitFor({ timeout: 3000 });
      await p1.page.screenshot({ path: `${OUT}/10-lobby-again.png`, fullPage: true });
      log('host returned everyone to lobby from the phone; score reset:', scoreAfter);
      sawFinal = true;
      break;
    }

    // Round result screen
    if ((await p1.page.locator('.my-result-card').count()) > 0) {
      await sleep(150);
      roundResultShots++;
      if ((await p2.page.locator('.btn-host-action').count()) !== 0) {
        throw new Error('non-host must not see the continue button');
      }
      await p1.page.locator('.btn-host-action').waitFor({ timeout: 3000 });
      await p1.page.screenshot({ path: `${OUT}/08-round-result-${roundResultShots}.png`, fullPage: true });
      if (roundResultShots === 1) {
        await p1.page.locator('.table-round .name-link').first().click();
        await p1.page.locator('.sheet .review').first().waitFor({ timeout: 3000 });
        const roundReviews = await p1.page.locator('.sheet .review').count();
        if (roundReviews !== 2) throw new Error('expected 2 reviewed questions in the round, got ' + roundReviews);
        await p1.page.screenshot({ path: `${OUT}/08a-round-breakdown.png`, fullPage: false });
        await p1.page.locator('.sheet-close').click();
        await p1.page.locator('.sheet').waitFor({ state: 'detached', timeout: 3000 });
        log('round result breakdown sheet OK');
      }
      log('round result', roundResultShots, '- host continues from phone');
      await clickHostAction(p1.page);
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
          // Any player (here non-host p2) can pause from the phone. Host and the
          // player who paused both see the Resume button.
          await p2.page.locator('.btn-pause').click();
          await p1.page.locator('.pause-view .pause-title').waitFor({ timeout: 4000 });
          await p2.page.locator('.pause-view .pause-title').waitFor({ timeout: 4000 });
          await p1.page.locator('.btn-resume').waitFor({ timeout: 2000 });
          await p2.page.locator('.btn-resume').waitFor({ timeout: 2000 });
          await p2.page.screenshot({ path: `${OUT}/05a-pause.png`, fullPage: true });
          await sleep(400);
          if ((await p1.page.locator('.question-view .answer').count()) !== 0) {
            throw new Error('answer buttons are still visible during pause');
          }
          await p2.page.locator('.btn-resume').click();
          await p1.page.locator('.question-view .answer').first().waitFor({ timeout: 4000 });
          await p2.page.locator('.question-view .answer').first().waitFor({ timeout: 4000 });
          pauseTested = true;
          log('phone pause by non-host + resume by the pauser OK');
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
          await p1.page.locator('#player-host-badge').waitFor({ state: 'visible', timeout: 3000 });
          await p1.page.screenshot({ path: `${OUT}/06-question-reloaded.png` });
          reloadTested = true;
          log('p1 reload/reconnect restored answered question and host role');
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
        log('reveal shown');
      }
      await sleep(100);
      continue;
    }

    await sleep(80);
  }

  if (!sawFinal) throw new Error('final screen was not reached in time');
  if (!reloadTested) throw new Error('mid-question reload scenario did not run');
  if (!pauseTested) throw new Error('phone pause scenario did not run');

  if (p1.errors.length || p2.errors.length) {
    throw new Error('page errors: ' + JSON.stringify([...p1.errors, ...p2.errors]));
  }
  log('SMOKE OK');
} finally {
  await browser.close();
  try {
    const r = await fetch(CTRL + '/stop');
    if (!r.ok) log('control stop failed');
  } catch (_) { /* ignore */ }
}
