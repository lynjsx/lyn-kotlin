// The guides. Every Kotlin sample names its file in its first line; a guide's samples together are an app, which is
// compiled and served, and every page of it is opened. After that, what the guide says about them is tried.
// node tests/docs.mjs --write   writes the list in docs/browser-stdlib.md anew
import fs from 'node:fs';
import path from 'node:path';
import { app, serve, open, rpc, ask, run, check, same, done, ROOT } from './lib.mjs';

const read = f => fs.readFileSync(path.join(ROOT, f), 'utf8');
const guides = fs.readdirSync(path.join(ROOT, 'docs')).filter(f => f.endsWith('.md')).map(f => `docs/${f}`);
const only = process.argv[2]?.startsWith('--') ? null : process.argv[2];

// ---- the list of what works in the browser is the compiler's own ----
const KINDS = { S: 'Text', C: 'A character', I: '`Int`', J: '`Long`', D: '`Double`', B: '`Boolean`', L: 'Lists, sets, arrays, ranges', M: 'Maps', E: 'An entry of a map', W: 'An item of `withIndex()`', P: 'A pair', T: 'A triple', X: 'An exception' };
function stdlib() {
  const [, both, handler] = /BOTH = """\n([\s\S]*?)\n"""[\s\S]*?HANDLER = """\n([\s\S]*?)\n"""/.exec(read('src/dev/lyn/kotlin/compiler/Table.kt'));
  const names = text => text.split('\n').map(l => l.split(' = ')[0]).filter(Boolean);
  const list = xs => [...new Set(xs)].map(x => `\`${x}\``).join(', ');
  const out = ['| On | |', '| --- | --- |'];
  for (const [k, title] of Object.entries(KINDS)) out.push(`| ${title} | ${list(names(both).filter(n => n.startsWith(k + '.')).map(n => n.slice(2)).filter(n => !/^component\d/.test(n)))} |`);
  out.push(`| By themselves | ${list(names(both).filter(n => n.startsWith('F.') && !/internal/.test(n)).map(n => n.split('.').pop()))} |`);
  for (const [k, title] of [['LynEvent', 'The event, in handlers'], ['LynElement', '`e.target`, in handlers'], ['Browser', '`Browser`, in handlers']]) out.push(`| ${title} | ${list(names(handler).filter(n => n.includes(`.${k}.`)).map(n => n.split('.').pop()))} |`);
  return out.join('\n');
}
const marked = /(<!-- list -->\n)[\s\S]*?(\n<!-- \/list -->)/;
if (process.argv.includes('--write')) {
  const f = path.join(ROOT, 'docs/browser-stdlib.md');
  fs.writeFileSync(f, read('docs/browser-stdlib.md').replace(marked, (_, a, b) => a + stdlib() + b));
  process.exit(0);
}

const TESTS = {
  README: s => TESTS.tickets(s, 'One more', p => p.text('p'), '3 tickets'),
  'getting-started': s => TESTS.tickets(s, '+', p => p.text('p'), 'Total: 75'),
  async tickets(s, more, what, want) {
    const p = await open(s, '/');
    const button = text => p.all('button').find(b => b.textContent === text);
    await p.click(button(more));
    same(what(p), want, 'the page follows its state');
    await p.click(button('Order'));
    await p.idle(50);
    check(p.document.body.textContent.includes('Ordered: 3'), 'a function of the server answers', p.document.body.textContent);
    p.close();
  },
  async components(s) {
    const p = await open(s, '/');
    check(p.html.includes('Hello, Ada!') && p.html.includes('Welcome back.') && p.html.includes('Hello, World!') && p.html.includes('greeting admin'), 'props, children, a template', p.html.slice(0, 1500));
    const out = () => p.all('.counter output').map(e => e.textContent);
    same(out(), ['1 x 5 = 5', '10 x 1 = 10'], 'state starts with the props');
    await p.click(p.all('.counter button')[0]);
    same(out(), ['2 x 5 = 10', '10 x 1 = 10'], 'each use has its own, and what is computed follows');
    same(p.all('ul li').map(e => [e.className, e.textContent]), [['urgent', 'Water the plants'], ['', 'Read a book']], 'a list');
    const box = p.find('input[type=checkbox]');
    box.checked = true;
    box.dispatchEvent(new p.window.Event('change', { bubbles: true }));
    await p.idle();
    same(p.all('ul li').length, 1, 'filter follows state');
    await p.type('form input', ' <Milk> ');
    await p.submit('form');
    await p.idle(50);
    same([p.text('ol'), p.find('form input').value], ['<Milk>', ''], 'a handler waits for the server');
    await p.submit('form');
    await p.idle(50);
    same(p.text('.problem'), 'A note needs a text.', 'what the server refuses is caught');
    p.close();
    const up = await open(s, '/upload');
    await up.until(() => up.text('#time') === 'UTC', 'call() asks when the page is there');
    await up.click('button');
    await up.until(() => up.text('#time') === 'Asia/Manila', 'and again, with the state of now');
    const send = (name, text, type) => {
      const input = up.find('input[type=file]');
      Object.defineProperty(input, 'files', { configurable: true, value: [new up.window.File([text], name, { type })] });
      input.dispatchEvent(new up.window.Event('change', { bubbles: true }));
    };
    send('note.txt', 'hello', 'text/plain');
    await up.until(() => up.find('#saved'), 'a file is sent');
    check(/^5 bytes are kept as [\w-]+\.txt$/.test(up.text('#saved')) && !up.find('progress') && !up.find('#error'), 'and the answer has its type', up.text('main'));
    send('page.txt', '\x89PNG\r\n\x1a\n' + '\0'.repeat(40), 'image/png');
    await up.until(() => up.find('#error'), 'a refusal is in the page');
    up.close();
    const rate = await open(s, '/rate');
    await rate.click(rate.all('.stars button')[4]);
    same([rate.text('p'), rate.text('.stars')], ['5 of 5', '★★★★★'], 'a handler as a prop');
    rate.close();
    const shop = await open(s, '/shop');
    for (const b of shop.all('.add')) await shop.click(b);
    same(shop.text('.cart'), '2 in the cart', 'context');
    shop.close();
  },
  async 'browser-stdlib'(s) {
    const p = await open(s, '/');
    const before = p.text('#out');
    await p.click('button');
    same([before, p.text('#out')], ['Ada, Grace: 8 letters, longest Grace', 'Ada, Grace, Linus: 13 letters, longest Grace'], 'the same on both sides');
    p.close();
  },
  async pages(s) {
    same(/<title>(.*?)<\/title>/.exec((await ask(s, '/products/mug')).text)?.[1], 'Mug', 'the page\'s title wins');
    const r = await ask(s, '/products/tea');
    same([r.status, r.headers.location], [302, '/products/green-tea'], 'Page.redirect');
    const none = await ask(s, '/products/coffee'), far = await ask(s, '/nowhere');
    same([none.status, far.status, far.text.includes('Nothing here.')], [404, 404, true], 'what doesn\'t exist');
    const found = (await ask(s, '/products?q=MUG')).text;
    check(found.includes('/products/mug') && !found.includes('/products/green-tea'), 'the query');
  },
  async endpoints(s) {
    const add = body => ask(s, '/api/items', { method: 'POST', body: JSON.stringify(body), headers: { 'Content-Type': 'application/json' } });
    same((await ask(s, '/api/items')).json, [{ id: 1, name: 'Tea', price: 4.5 }], 'a list');
    const made = await add({ name: 'Mug', price: 7 });
    same([made.status, made.json], [201, { id: 2, name: 'Mug', price: 7 }], 'POST');
    const bad = await add({ name: 'M', price: -1 });
    same([bad.status, Object.keys(bad.json.errors)], [422, ['name', 'price']], 'validate()');
    same([(await ask(s, '/api/items/9')).status, (await ask(s, '/api/items/x')).status, (await ask(s, '/api/items', { method: 'DELETE' })).status], [404, 400, 405], '404, 400, 405');
    const csv = await ask(s, '/api/items.csv');
    same([csv.headers['content-type'], csv.text], ['text/csv; charset=utf-8', '1,4.5\n2,7.0'], 'another kind');
  },
  async 'auth-and-middleware'(s) {
    const p = await open(s, '/login');
    await p.type('input[type=email]', 'ada@example.com');
    await p.type('input[type=password]', 'wrong');
    await p.submit('form');
    await p.until(() => p.text('.problem') !== '', 'the refusal');
    same(p.text('.problem'), 'Wrong address or password.', 'a wrong password');
    p.close();
    const signIn = async name => (await rpc(s, 'signIn', [`${name.toLowerCase()}@example.com`, `${name}'s password`])).cookie;
    const ada = await signIn('Ada'), bo = await signIn('Bo');
    const page = (cookie, headers) => ask(s, '/account', { cookie, headers });
    same((await page()).headers.location, '/login?next=%2Faccount', 'the page asks for it');
    check((await page(ada)).text.includes('<button') && !(await page(bo)).text.includes('<button'), 'a button for a permission');
    same((await page(ada, { 'X-Closed': '1' })).status, 503, 'middleware');
    same([(await rpc(s, 'deletePost', [1], { cookie: ada })).status, (await rpc(s, 'deletePost', [1], { cookie: bo })).status, (await rpc(s, 'deletePost', [1])).status], [200, 403, 401], '@Permission');
  },
  async database(s) {
    const p = await open(s, '/');
    await p.click('button'); await p.idle(50);
    await p.click('button'); await p.idle(50);
    same(p.all('li').map(e => e.textContent), ['Ada: 5000', 'Ada: 5000'], 'rows are added');
    p.close();
  },
  async 'queue-and-schedule'(s, dir) {
    const job = (await rpc(s, 'startReport', [3])).json.result;
    let status;
    for (let i = 0; i < 100 && !/^(done|completed)/.test(status || ''); i++) { status = (await rpc(s, 'reportStatus', [job])).json.result; await new Promise(r => setTimeout(r, 50)); }
    check(/Row 3|100/.test(status), 'a job runs', status);
    same((await rpc(s, 'reportStatus', ['nothing'])).status, 404, 'no such job');
    const r = await run(['schedule:run', dir]);
    check(r.code === 0 && r.out.includes('still here'), 'the schedule', r.out);
  },
  async live(s) {
    const [one, two] = [await open(s, '/'), await open(s, '/')];
    await one.type('input', 'Hello');
    await one.submit('form');
    await two.until(() => two.all('li').length === 1, 'the other page follows');
    same([two.text('li'), one.find('input').value], ['Hello', ''], 'what one says the other reads');
    one.close(); two.close();
  },
  async 'files-mail-cache'(s) {
    const png = Buffer.concat([Buffer.from('89504e470d0a1a0a0000000d49484452', 'hex'), Buffer.alloc(60)]);
    const send = (name, bytes) => ask(s, '/api/pictures', { method: 'POST', headers: { 'Content-Type': 'multipart/form-data; boundary=b' }, body: Buffer.concat([Buffer.from(`--b\r\nContent-Disposition: form-data; name="picture"; filename="${name}"\r\nContent-Type: image/png\r\n\r\n`), bytes, Buffer.from('\r\n--b--\r\n')]) });
    const ok = await send('../../me.png', png);
    check(ok.status === 201 && /^[\w-]+\.png$/.test(ok.json.name), 'a picture', ok.text);
    const link = new URL(ok.json?.link || '/x', s.base);
    same((await ask(s, link.pathname + link.search)).status, 200, 'its signed link');
    same((await send('me.png', Buffer.from('<html><script>1</script></html>'))).status, 422, 'a page that is called a picture');
    check(await s.logged('A new picture'), 'the mail is in the terminal', s.log);
    const n = async () => (await ask(s, '/api/answer')).json.value;
    const a = await n();
    same(await n(), a, 'the answer is kept');
    await ask(s, '/api/answer', { method: 'DELETE' });
    check(await n() !== a, 'until it is forgotten');
  },
  async 'ui-components'(s) {
    const p = await open(s, '/');
    await p.type('input[type=search], input', 'Tea 100');
    check(p.document.body.textContent.includes('Tea 100') && p.all('nav a').some(e => /page=4/.test(e.getAttribute('href') || '')), 'the kit', p.html.slice(0, 800));
    p.close();
  },
  async 'studio-and-admin'(s) {
    const cookie = (await ask(s, '/enter')).cookie;
    same((await ask(s, '/_lyn/admin/api/schema', { headers: { 'X-Lyn-Admin': '1' } })).status, 401, 'nobody gets in without the ability');
    const call = (id, args) => ask(s, '/_lyn/admin/api/invoke', { method: 'POST', cookie, body: JSON.stringify({ id, args }), headers: { 'Content-Type': 'application/json', 'X-Lyn-Admin': '1' } });
    const schema = await ask(s, '/_lyn/admin/api/schema', { cookie, headers: { 'X-Lyn-Admin': '1' } });
    check(['Stock', 'Teas', 'Restock'].every(t => schema.text.includes(`"${t}"`)), 'the panels', `${schema.status} ${schema.text.slice(0, 400)}`);
    const r = await call('admin_rpc:restock', { tea: 'Assam', pieces: 5 });
    check(r.text.includes('Assam: 15'), 'the form', r.text);
  },
};

// Guides whose app needs something more: settings, commands before it starts
const LOGIN = { database: 'database/app.sqlite', login_path: '/login' };
const SETUP = {
  database: { config: { database: 'database/app.sqlite' }, before: dir => run(['migrate', dir]) },
  'auth-and-middleware': { config: LOGIN },
  'studio-and-admin': { files: { 'ui/api/enter.lynk': '@Route("/enter")\n@Public\nfun enter(): String { Auth.signIn(mapOf("id" to 1, "role" to "admin")); return "in" }\n' } },
  'ui-components': { before: dir => run(['ui:add', '--all', dir]) },
};

async function guide(file) {
  const name = path.basename(file, '.md'), files = {};
  for (const [, code] of read(file).matchAll(/```kotlin\n([\s\S]*?)```/g)) {
    const at = /^\/\/ (\S+\.(?:lynk|kt))\n/.exec(code);
    if (!at) { check(false, `${file}: a sample without its file's name`, code.slice(0, 120)); continue; }
    // (a guide that shows a file twice shows two states of the app: then the last one counts)
    files[at[1]] = code;
  }
  if (!Object.keys(files).length) return;
  const setup = SETUP[name] || {};
  const dir = app(name, { ...files, ...setup.files }, setup.config);
  if (setup.before) { const r = await setup.before(dir); check(r.code === 0, `${file}: what comes before`, r.out); }
  const r = await run(['check', dir]);
  if (!check(r.code === 0, `${file} compiles`, r.out.slice(0, 1500))) return;
  const s = await serve(dir, { env: { APP_KEY: 'a-key-that-is-long-enough-for-the-tests' } });
  try {
    for (const [, url] of (await run(['list', dir, '--json'])).out.matchAll(/"path":\s*"(\/[^"{*]*)"/g)) {
      if (url.startsWith('/api') || url.startsWith('/_lyn')) continue;
      const p = await open(s, url);
      check(p.status < 400 && !p.errors.length, `${file}: ${url} opens`, `${p.status} ${p.errors.join('\n')}`);
      p.close();
    }
    await TESTS[name]?.(s, dir);
  } catch (e) { check(false, file, String(e.stack || e)); } finally { await s.stop(); }
}

const todo = ['README.md', ...guides.filter(f => f !== 'docs/README.md')].filter(f => !only || path.basename(f, '.md') === only);
await Promise.all([0, 1].map(async () => { for (let f; (f = todo.shift());) await guide(f); }));

if (!only) {
  same(marked.exec(read('docs/browser-stdlib.md'))[0], `<!-- list -->\n${stdlib()}\n<!-- /list -->`, 'docs/browser-stdlib.md has the compiler\'s list (node tests/docs.mjs --write)');

  // The samples on Lyn Admin's Docs tab, all in one app
  const plain = h => h.replace(/<[^>]+>/g, '').replace(/&lt;/g, '<').replace(/&gt;/g, '>').replace(/&quot;/g, '"').replace(/&#39;/g, "'").replace(/&amp;/g, '&');
  const samples = JSON.parse(read('server/resources/dev/lyn/studio/admin-docs.json')).sections.flatMap(x => [...x.html.matchAll(/<pre>([\s\S]*?)<\/pre>/g)].map(m => plain(m[1])));
  const files = { 'ui/lib/tasks.lynk': '@Rpc\n@Public\nfun deleteTask(id: Int) {}\n' };
  const started = (code, n) => {
    const imports = code.match(/^import .*$/gm) || [];
    files[`app/Sample${n}.kt`] = `package app\n\nimport dev.lyn.http.LynApp\nimport dev.lyn.kotlin.*\n${imports.join('\n')}${/AdminPanel/.test(code) && !imports.some(i => /AdminPanel/.test(i)) ? '\nimport dev.lyn.admin.AdminPanel' : ''}\n\nfun sample${n}(app: LynApp) {\n${code.replace(/^import .*$/gm, '')}\n}\n`;
  };
  samples.forEach((code, n) => {
    if (code.startsWith('package app')) { files['app/AppSetup.kt'] = code; return; }
    const [ui, setup] = code.split(/^(?=\/\/ 2\. In app)/m);
    if (setup) started(setup, n);
    if (/^(app\.|AdminGroups\.|AdminRegistry\.)/m.test(ui)) started(ui, n);
    else if (ui.startsWith('return ')) files[`ui/api/sample${n}.lynk`] = `fun sample${n}(): Any {\n${ui}\n}\n`;
    else if (/^(\/\/.*\n)?</.test(ui)) files[`ui/components/sample${n}.lynk`] = `import ui.lib.*\n\nfun Sample${n}(id: Int, projectId: Int): LynNode = (<main>${ui.replace(/^\/\/.*$/gm, '')}</main>)\n`;
    else files[`ui/api/sample${n}.lynk`] = ui;
  });
  const r = await run(['check', app('admin-docs', files)]);
  check(samples.length >= 15 && r.code === 0, 'the samples of the Admin docs compile', r.out.slice(0, 1500));

  // Links between the guides
  const slug = h => h.toLowerCase().replace(/[`*]/g, '').replace(/[^\w\s-]/g, '').trim().replace(/\s/g, '-');
  for (const f of ['README.md', 'SECURITY.md', 'llms.txt', ...guides]) for (const [, to] of read(f).matchAll(/\]\((?!https?:)([^)\s]+)\)/g)) {
    const [file, hash] = to.split('#');
    const at = file ? path.join(path.dirname(f), file) : f;
    if (!check(fs.existsSync(path.join(ROOT, at)), `${f}: the link to ${to}`)) continue;
    if (hash) check([...read(at).matchAll(/^#+ (.*)$/gm)].some(m => slug(m[1]) === hash), `${f}: the heading of ${to}`);
  }
  for (const f of guides) check(read('docs/README.md').includes(`(${path.basename(f)})`) || f === 'docs/README.md', `docs/README.md lists ${f}`);

  // Commands and settings that the guides and llms.txt name exist
  const known = new Set([...(await run(['help'])).out.matchAll(/(?:^  |, )([a-z]+(?::[a-z]+)?)(?=[ ,]|$)/gm)].map(m => m[1]));
  for (const f of ['README.md', 'llms.txt', ...guides]) for (const [, c] of read(f).matchAll(/`lynk ([a-z]+(?::[a-z]+)?)/g)) check(known.has(c) || /^make:/.test(c), `${f}: the command ${c}`);
  const settings = read('server/java/dev/lyn/LynConfig.java');
  for (const [, k] of read('docs/cli.md').matchAll(/^\| `([a-z_]+)` \|/gm)) check(settings.includes(`"${k}"`), `docs/cli.md: the setting ${k}`);
}
done('docs');
