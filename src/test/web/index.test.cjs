// Run with: node --test src/test/web/index.test.cjs
// Exercise the inline script with a small text-only DOM, without frontend dependencies.
const { test } = require('node:test');
const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const { resolve } = require('node:path');
const vm = require('node:vm');
const { webcrypto } = require('node:crypto');
const html = readFileSync(resolve(__dirname, '../../main/resources/web/index.html'), 'utf8');
const script = html.match(/<script>([\s\S]*?)<\/script>/)[1];

class Element {
  constructor(tag = 'div') { this.tag = tag; this.children = []; this.events = {}; this.attrs = {}; this.value = ''; this.hidden = false; this.disabled = false; this.text = ''; }
  set textContent(value) { this.text = String(value); this.children = []; }
  get textContent() { return this.text + this.children.map(child => child.textContent).join(''); }
  append(...children) { this.children.push(...children); }
  prepend(child) { this.children.unshift(child); }
  replaceChildren(...children) { this.text = ''; this.children = children; }
  setAttribute(name, value) { this.attrs[name] = value; }
  addEventListener(name, listener) { this.events[name] = listener; }
  cloneNode() { const copy = new Element(this.tag); copy.text = this.text; return copy; }
  get firstElementChild() { return this.children[0]; }
  focus() {}
}
function setup(saved = new Map()) {
  const ids = Object.fromEntries(['storage-note', 'new-session', 'ask-form', 'question', 'submit', 'status', 'error', 'history-count', 'history-empty', 'history', 'results'].map(id => [id, new Element()]));
  ids.results.append(new Element());
  const all = root => [root, ...root.children.flatMap(all)];
  const calls = [];
  const context = vm.createContext({
    document: { getElementById: id => ids[id], createElement: tag => new Element(tag), createTextNode: text => { const item = new Element('#text'); item.textContent = text; return item; }, querySelectorAll: selector => Object.values(ids).flatMap(all).filter(item => selector === '.' + item.className) },
    crypto: webcrypto, AbortController, setTimeout, clearTimeout,
    localStorage: { getItem: key => saved.get(key) ?? null, setItem: (key, value) => saved.set(key, value), removeItem: key => saved.delete(key) },
    fetch: async (url, options) => { calls.push({ url, ...JSON.parse(options.body) }); return { ok: true, json: async () => ({}) }; }
  });
  vm.runInContext(script, context);
  return { ids, calls, saved, context, all, run: code => vm.runInContext(code, context) };
}
test('complete followup is submitted immediately; reload keeps session and history; reset clears both', async () => {
  const page = setup();
  page.context.fetch = async (url, options) => {
    page.calls.push(JSON.parse(options.body));
    return { ok: true, json: async () => ({ answer: '<img src=x onerror=alert(1)>[1]', keyPoints: ['要点'], citations: [{ marker: '[1]', question: '来源标题' }], followups: ['  完整的追问文字？  '], rewritten: null }) };
  };
  await page.run("ask('首问')");
  assert.ok(page.ids.results.textContent.includes('<img src=x onerror=alert(1)>'));
  assert.equal(page.all(page.ids.results).filter(item => item.tag === 'img').length, 0);
  assert.equal(page.all(page.ids.results).filter(item => item.tag === 'sup').length, 1);
  const followup = page.all(page.ids.results).find(item => item.className === 'followup');
  page.ids.question.value = '不要覆盖我的草稿';
  await followup.events.click();
  assert.equal(page.calls[1].question, '  完整的追问文字？  ');
  assert.equal(page.calls[1].sessionId, page.calls[0].sessionId);
  assert.equal(page.ids.question.value, '不要覆盖我的草稿');
  const reloaded = setup(page.saved);
  await reloaded.run("ask('刷新后的追问')");
  assert.equal(reloaded.calls[0].sessionId, page.calls[0].sessionId);
  assert.equal(reloaded.ids['history-count'].textContent, '3 / 10');
  reloaded.ids['new-session'].events.click();
  assert.equal(page.saved.has('rag.sessionId'), false);
  assert.equal(reloaded.ids['history-count'].textContent, '0 / 10');
  await reloaded.run("ask('新问题')");
  assert.notEqual(reloaded.calls[1].sessionId, page.calls[0].sessionId);
});
test('missing and null fields are safe; refusal suppresses points and sources; only ten turns retained', async () => {
  const page = setup();
  page.context.fetch = async () => ({ ok: true, json: async () => ({ answer: null, keyPoints: [null, {}], citations: null, followups: null, stats: null, check: null }) });
  await page.run("ask('缺字段')");
  assert.ok(page.ids.results.textContent.includes('暂无答案正文'));
  page.context.fetch = async () => ({ ok: true, json: async () => ({ refused: true, answer: '不应显示', keyPoints: ['不应显示要点'], citations: [{ question: '不应显示来源' }] }) });
  for (let i = 0; i < 12; i++) await page.run(`ask('问题 ${i}')`);
  assert.equal(page.ids['history-count'].textContent, '10 / 10');
  assert.ok(page.ids.results.textContent.includes('资料中没有相关内容'));
  assert.ok(!page.ids.results.textContent.includes('不应显示'));
  const persisted = JSON.parse(page.saved.get('rag.history'));
  assert.equal(persisted.turns.length, 10);
  assert.equal(persisted.turns[0].question, '问题 2');
});
test('loading blocks duplicate requests; network/HTTP/JSON errors recover without raw details', async () => {
  const page = setup();
  let reject;
  page.context.fetch = () => new Promise((_, fail) => { reject = fail; });
  const pending = page.run("ask('网络失败')");
  assert.equal(page.ids.submit.disabled, true);
  await page.run("ask('重复提交')");
  reject(new Error('SECRET stack / raw JSON'));
  await pending;
  assert.equal(page.ids.submit.disabled, false);
  assert.equal(page.ids.error.hidden, false);
  assert.ok(!page.ids.error.textContent.includes('SECRET'));
  for (const response of [{ ok: false }, { ok: true, json: async () => { throw new Error('bad json'); } }]) {
    page.context.fetch = async () => response;
    await page.run("ask('再试')");
    assert.equal(page.ids.error.hidden, false);
    assert.equal(page.ids.submit.disabled, false);
  }
  page.context.fetch = async () => ({ ok: true, json: async () => ({ answer: '恢复成功' }) });
  await page.run("ask('恢复')");
  assert.equal(page.ids.error.hidden, true);
  assert.ok(page.ids.results.textContent.includes('恢复成功'));
});
