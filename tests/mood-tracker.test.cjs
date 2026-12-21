const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');
const vm = require('node:vm');

const root = path.resolve(__dirname, '..');
const scriptPath = path.join(root, 'skills/built-in/mood-tracker/scripts/index.html');
const androidPath = path.join(root, 'Android/src/app/src/main/assets/skills/mood-tracker/scripts/index.html');
const html = fs.readFileSync(scriptPath, 'utf8');
const script = html.match(/<script>([\s\S]*?)<\/script>/)[1];

function tracker(seed = {}) {
  const data = new Map([['mood_tracker_data', JSON.stringify(seed)]]);
  class FixedDate extends Date {
    constructor(...args) { super(...(args.length ? args : [2024, 2, 20, 12])); }
  }
  const context = {
    Date: FixedDate,
    window: {},
    console: { error() {} },
    localStorage: {
      getItem: key => data.get(key) ?? null,
      setItem: (key, value) => data.set(key, value),
      removeItem: key => data.delete(key),
    },
  };
  vm.runInNewContext(script, context);
  return {
    call: async input => JSON.parse(await context.window.ai_edge_gallery_get_result(JSON.stringify(input))),
    stored: () => JSON.parse(data.get('mood_tracker_data') || '{}'),
  };
}

test('Android script stays byte-identical to the built-in skill script', () => {
  assert.equal(fs.readFileSync(androidPath, 'utf8'), html);
});

test('date defaults resolve to today and yesterday', async () => {
  const app = tracker();
  assert.match((await app.call({ action: 'get_mood' })).result, /2024-03-20/);
  assert.match((await app.call({ action: 'get_mood', date: 'yesterday' })).result, /2024-03-19/);
});

test('month and day uses the current year, while valid leap day is accepted', async () => {
  const app = tracker();
  await app.call({ action: 'log_mood', date: 'March 18', score: 6 });
  await app.call({ action: 'log_mood', date: '2024-02-29', score: 7 });
  assert.ok(app.stored()['2024-03-18']);
  assert.ok(app.stored()['2024-02-29']);
});

test('impossible calendar dates are rejected', async () => {
  const app = tracker();
  const result = await app.call({ action: 'log_mood', date: '2024-02-30', score: 5 });
  assert.match(result.error, /date/i);
  assert.deepEqual(app.stored(), {});
});

test('unknown natural date cannot delete today or silently fall back', async () => {
  const app = tracker({ '2024-03-20': { score: 8 } });
  const result = await app.call({ action: 'delete_mood', date: 'last Friday' });
  assert.match(result.error, /date/i);
  assert.equal(app.stored()['2024-03-20'].score, 8);
});

test('delete requires a date and preserves stored entries when it is missing', async () => {
  const app = tracker({ '2024-03-20': { score: 8 } });
  const result = await app.call({ action: 'delete_mood' });
  assert.match(result.error, /date/i);
  assert.deepEqual(app.stored(), { '2024-03-20': { score: 8 } });
});

test('valid date with no entry keeps the normal no-entry message', async () => {
  const result = await tracker().call({ action: 'delete_mood', date: '2024-03-19' });
  assert.match(result.result, /No mood entry found to delete for 2024-03-19/);
});

test('seven-day history includes day six and excludes day seven, older, and future entries', async () => {
  const app = tracker({
    '2024-03-10': { score: 1 }, '2024-03-13': { score: 2 },
    '2024-03-14': { score: 3 }, '2024-03-17': { score: 4 },
    '2024-03-20': { score: 5 }, '2024-03-21': { score: 6 },
  });
  const result = (await app.call({ action: 'get_history', days: 7 })).result;
  assert.deepEqual([...result.matchAll(/^- ([0-9-]+):/gm)].map(match => match[1]),
    ['2024-03-14', '2024-03-17', '2024-03-20']);
});

test('history rejects nonpositive and fractional day counts', async () => {
  for (const days of [-3, 0, 1.5]) {
    const result = await tracker().call({ action: 'get_history', days });
    assert.ok(result.error, `expected ${days} days to fail`);
  }
});

test('deleting yesterday removes only that entry', async () => {
  const app = tracker({ '2024-03-19': { score: 3 }, '2024-03-20': { score: 8 } });
  const result = await app.call({ action: 'delete_mood', date: 'yesterday' });
  assert.match(result.result, /Deleted mood entry for 2024-03-19/);
  assert.deepEqual(app.stored(), { '2024-03-20': { score: 8 } });
});

test('invalid input cannot overwrite today, while logging without a date still works', async () => {
  const app = tracker();
  await app.call({ action: 'log_mood', score: 8 });
  for (const date of ['last Friday', 'February 31', '2024-13-01', '', null]) {
    const result = await app.call({ action: 'log_mood', score: 1, date });
    assert.match(result.error, /date/i);
  }
  assert.equal(app.stored()['2024-03-20'].score, 8);
});

test('history defaults to seven days and accepts a whole number supplied as text', async () => {
  const app = tracker({ '2024-03-19': { score: 3 }, '2024-03-20': { score: 8 } });
  assert.match((await app.call({ action: 'get_history' })).result, /2024-03-19: 3/);
  const oneDay = await app.call({ action: 'get_history', days: '1' });
  assert.match(oneDay.result, /2024-03-20: 8/);
  assert.doesNotMatch(oneDay.result, /2024-03-19/);
});
