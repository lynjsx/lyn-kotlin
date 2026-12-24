// The example apps: every page answers, and what people do in them works.
import { example, serve, open, ask, check, same, done } from './lib.mjs';

const only = process.argv.slice(2);
const wanted = name => !only.length || only.includes(name);
const start = async (name, options) => { const s = await serve(example(name), options); s.name = name; return s; };
const pages = async (s, urls) => {
  for (const u of urls) {
    const [url, status] = Array.isArray(u) ? u : [u, 200];
    const p = await open(s, url);
    check(p.status === status && p.errors.length === 0, `${s.name}: ${url}`, `${p.status} ${p.errors.join('\n').slice(0, 600)}`);
    p.close();
  }
};

if (wanted('board')) {
  const s = await start('board');
  await pages(s, ['/']);
  const p = await open(s, '/');
  const titles = () => p.all('.card .title').map(x => x.textContent.trim().slice(2));
  const by = name => p.click(p.all('.toolbar button').find(b => b.textContent === name));
  same(titles(), ['Sign-up form', 'Invoice export', 'Fix the date picker', 'Dark mode'], 'board: the cards');
  await by('Title');
  same(titles(), ['Dark mode', 'Fix the date picker', 'Invoice export', 'Sign-up form'], 'board: by title');
  await by('Points');
  same(titles(), ['Invoice export', 'Dark mode', 'Sign-up form', 'Fix the date picker'], 'board: by points');
  same([p.text('header .pill'), p.text('header .pill.big')], ['3 open', '16 pts left'], 'board: what is left');
  await p.click('.card .row input');
  same([p.text('header .pill'), p.text('header .pill.big')], ['2 open', '8 pts left'], 'board: a card is ticked off');
  await p.click('.toolbar input');
  same(titles(), ['Dark mode', 'Sign-up form'], 'board: done ones are hidden');
  same(p.text('.card .avatar'), 'KJ', 'board: an owner');
  await p.click('.card .avatar-button');
  same(p.text('.card .avatar'), 'AL', 'board: the next one');
  await p.click('.card .title');
  check(/Follow the system setting/.test(p.text('.details')) && /Ada Lovelace/.test(p.text('.owner')), 'board: details', p.text('.card'));
  await p.click('.checklist input');
  same([p.text('.progress'), p.all('.ticked').length], ['1/2', 1], 'board: a step is ticked');
  check(p.find('.add button').disabled, 'board: nothing to add');
  await p.type('.add input', '  Search <b> ');
  await p.submit('.add');
  check(titles().includes('Search <b>') && p.find('.add input').value === '', 'board: a new card', titles());
  while (p.find('.remove')) await p.click('.remove');
  same(p.text('.empty'), 'Everything is done.', 'board: all are gone');
  same(p.errors, [], 'board: no error');
  p.close();
  await s.stop();
}

if (wanted('site')) {
  const s = await start('site');
  await pages(s, ['/', '/about', '/products', '/products?sort=price', '/products/mug', ['/products/nothing', 404], ['/nowhere', 404]]);
  same((await ask(s, '/products/tea')).headers.location, '/products/green-tea', 'site: an address that has moved');
  const names = async u => { const p = await open(s, u); const l = p.all('.products a').map(x => x.textContent); p.close(); return l; };
  same(await names('/products?sort=price'), ['Black tea', 'Green tea', 'Mug', 'Teapot'], 'site: by price');
  same(await names('/products?q=TEA'), ['Black tea', 'Green tea', 'Teapot'], 'site: a search');
  const none = await open(s, '/products?q=%3Cscript%3Ealert(1)%3C/script%3E');
  check(/No products match “<script>/.test(none.text('main')) && !none.all('main script').length, 'site: what was asked for is text');
  none.close();
  const p = await open(s, '/products/teapot');
  const press = t => p.click(p.all('article button').find(b => b.textContent === t));
  await press('+'); await press('+');
  check(/\$34\.00 each, \$102\.00 together/.test(p.text('article')), 'site: the price follows', p.text('article'));
  await press('Add to cart');
  same([p.text('.cart'), p.text('.in-cart')], ['Cart: 3', '3 in your cart'], 'site: the cart in the layout and on the page');
  await p.click(p.all('nav a').find(a => a.textContent === 'Products'));
  await p.until(() => p.find('.products'), 'the list of products');
  await p.click(p.all('nav button')[0]);
  check(p.find('.site.dark') && p.text('.cart') === 'Cart: 3', 'site: the layout keeps its state while pages change');
  same(p.errors, [], 'site: no error');
  p.close();
  await s.stop();
}
done('demos');
