// The language server, as an editor talks to it: errors while typing, completion, hover, definition, outline.
import { spawn } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import { pathToFileURL } from 'node:url';
import { LYNK, app, check, done, same, sleep } from './lib.mjs';

const dir = fs.realpathSync(app('lsp', {
  'app/Prices.kt': 'package app\n\n/** Cents as text. */\nfun euros(cents: Int): String = "$cents ct"\n',
  'ui/lib/shop.lynk': `package shop

data class Tea(val sku: String, val name: String, val price: Int)

fun teas(): List<Tea> = listOf(Tea("a", "Assam", 390))
@Shared fun label(t: Tea): String = t.name.uppercase()

@Rpc
@Public
fun order(sku: String, pieces: Int = 1): String = "$pieces of $sku"
`,
  'ui/components/Card.lynk': 'fun Card(title: String, wide: Boolean = false, children: LynNode): LynNode = <section class={if (wide) "wide" else ""}><h2>{title}</h2>{children}</section>\n',
  'ui/pages/index.lynk': 'fun Index(): LynNode = <p>hello</p>\n',
}));
const child = spawn(LYNK, ['lsp'], { stdio: ['pipe', 'pipe', 'pipe'] });
let log = '';
child.stderr.on('data', d => log += d);
process.on('exit', () => child.kill('SIGKILL'));
let buffer = Buffer.alloc(0);
const got = [];
child.stdout.on('data', d => {
  buffer = Buffer.concat([buffer, d]);
  for (;;) {
    const m = /^Content-Length: (\d+)\r\n\r\n/.exec(buffer.toString('latin1'));
    if (!m || buffer.length < m[0].length + +m[1]) return;
    got.push(JSON.parse(buffer.subarray(m[0].length, m[0].length + +m[1]).toString()));
    buffer = buffer.subarray(m[0].length + +m[1]);
  }
});
const send = m => { const b = Buffer.from(JSON.stringify({ jsonrpc: '2.0', ...m })); child.stdin.write(`Content-Length: ${b.length}\r\n\r\n`); child.stdin.write(b); };
const answer = async (f, ms = 20000) => { for (const t = Date.now(); Date.now() - t < ms; await sleep(5)) { const i = got.findIndex(f); if (i >= 0) return got.splice(i, 1)[0]; } throw new Error(`no answer: ${f}\n${log}`); };
let id = 0;
const ask = async (method, params) => { const n = ++id; send({ id: n, method, params }); const r = await answer(m => m.id === n); if (r.error) throw new Error(JSON.stringify(r.error)); return r.result; };
const uri = f => pathToFileURL(path.join(dir, f)).href;
const PAGE = uri('ui/pages/index.lynk');
let version = 0, text = '';
const type = async (t, u = PAGE) => {
  text = t;
  got.splice(0, got.length, ...got.filter(m => m.method !== 'textDocument/publishDiagnostics'));
  send(version++ ? { method: 'textDocument/didChange', params: { textDocument: { uri: u, version }, contentChanges: [{ text }] } } : { method: 'textDocument/didOpen', params: { textDocument: { uri: u, languageId: 'lynk', version, text } } });
  return (await answer(m => m.method === 'textDocument/publishDiagnostics' && m.params.uri === u)).params.diagnostics;
};
/** The place of | in what is asked for, seen from its line. */
const at = (piece, u = PAGE) => {
  const n = piece.indexOf('|'), i = text.indexOf(piece.replace('|', '')) + n;
  if (i < n) throw new Error(`not in the text: ${piece}`);
  const before = text.slice(0, i).split('\n');
  return { textDocument: { uri: u }, position: { line: before.length - 1, character: before.at(-1).length } };
};
const hover = async piece => (await ask('textDocument/hover', at(piece)))?.contents?.value;
const complete = async piece => (await ask('textDocument/completion', at(piece))).map(i => i.label);
const target = async piece => { const r = await ask('textDocument/definition', at(piece)); return r && [r.uri, r.range.start.line, r.range.start.character]; };

const init = await ask('initialize', { processId: null, rootUri: pathToFileURL(dir).href, capabilities: {} });
check(['hoverProvider', 'definitionProvider', 'documentSymbolProvider', 'completionProvider'].every(k => init.capabilities[k]), 'what it can do', init);
send({ method: 'initialized', params: {} });

const good = `import shop.*
import app.euros

fun Index(): LynNode {
    val all = teas()
    var count by state(1)
    var said by state("")
    fun more() { count++ }
    return (
        <Card title="Teas é">
            <button onClick={{ more(); said = order(all[0].sku, count) }}>{count}</button>
            {all.map { tea -> <p key={tea.sku}>{tea.name} {euros(tea.price)}</p> }}
            <b>{said}</b>
        </Card>
    )
}
`;
same(await type(good), [], 'a page that is right');
same(await type(good.replace('count++', 'cuont++')).then(d => d.slice(0, 1).map(x => [x.range.start, x.range.end, /cuont/.test(x.message)])), [[{ line: 7, character: 17 }, { line: 7, character: 22 }, true]], 'a name that is wrong, at its place');
same((await type(good.replace('</Card>', '</Crad>'))).length, 1, 'markup that does not close');
same((await type(good.replace('title="Teas é"', 'title={5}'))).map(d => d.range.start.line), [9], 'a prop of another type');
same((await type(good.replace('order(all', 'println(all'))).map(d => d.range.start.line), [10], 'what the browser cannot do');
same(await type(good), [], 'and right again');

check(/val all: List<Tea>/.test(await hover('val a|ll')), 'hover: a value', await hover('val a|ll'));
check(/count: Int/.test(await hover('{cou|nt}')), 'hover: state', await hover('{cou|nt}'));
check(/@Rpc fun order\(sku: String, pieces: Int = \.\.\.\): String/.test(await hover('ord|er(all')), 'hover: a server function', await hover('ord|er(all'));
check(/tea: Tea/.test(await hover('{te|a.name}')), 'hover: a parameter of a lambda', await hover('{te|a.name}'));
check(/val price: Int/.test(await hover('tea.pr|ice')), 'hover: a property', await hover('tea.pr|ice'));
check(/title: String, wide: Boolean/.test(await hover('<Ca|rd')), 'hover: a component', await hover('<Ca|rd'));
check(/follows/.test(await hover('by st|ate(1)')), 'hover: a word of Lyn', await hover('by st|ate(1)'));
same(await target('ord|er(all'), [uri('ui/lib/shop.lynk'), 9, 4], 'definition: in another file');
same(await target('<Ca|rd'), [uri('ui/components/Card.lynk'), 0, 4], 'definition: a component');
same(await target('mo|re();'), [PAGE, 7, 8], 'definition: in this file');
same(await target('{eu|ros('), [uri('app/Prices.kt'), 3, 4], 'definition: in app/');
same(await target('tea.na|me'), [uri('ui/lib/shop.lynk'), 2, 36], 'definition: a property');

// Completion while the line isn't finished: what is known comes from the last state that compiled
await type(good.replace('{tea.name}', '{tea.}'));
let words = await complete('{tea.|}');
check(['sku', 'name', 'price', 'copy'].every(w => words.includes(w)), 'completion: what a value has', words);
await type(good.replace('{tea.name}', '{tea.name.up}'));
words = await complete('tea.name.up|');
check(words.includes('uppercase') && words.includes('length'), 'completion: of a text, with what the browser knows', words);
await type(good.replace('var said', 'Page.\n    var said'));
check((await complete('Page.|')).includes('title'), 'completion: Page', await complete('Page.|'));
await type(good.replace('<b>', '<Ca'));
words = await complete('<Ca|');
check(words.includes('Card') && words.includes('section') && !words.includes('teas'), 'completion: tags', words);
await type(good.replace('<Card title="Teas é">', '<Card title="Teas é" >'));
same((await complete('é" |')).slice(0, 3), ['title', 'wide', 'children'], "completion: a component's props");
await type(good.replace('<b>', '<b class="x" >'));
check((await complete('class="x" |')).includes('onClick'), 'completion: attributes');
await type(good.replace('return (', 'co\n    return ('));
words = await complete('    co|');
check(['count', 'all', 'more', 'teas', 'order', 'Card', 'context'].every(w => words.includes(w)), 'completion: names', words);
await type('@\n' + good);
check((await complete('@|')).includes('Page'), 'completion: annotations');

await type(good);
same((await ask('textDocument/documentSymbol', { textDocument: { uri: PAGE } })).map(s => [s.name, s.range.start.line]), [['Index', 3]], 'the outline');
// An error in a file that isn't open is told too, and is taken back
fs.writeFileSync(path.join(dir, 'ui/components/Card.lynk'), 'fun Card(title: Strin, children: LynNode): LynNode = <b>{title}{children}</b>\n');
send({ method: 'textDocument/didSave', params: { textDocument: { uri: uri('ui/components/Card.lynk') } } });
check((await answer(m => m.method === 'textDocument/publishDiagnostics' && m.params.uri.endsWith('Card.lynk'))).params.diagnostics.length > 0, 'an error in another file');
fs.writeFileSync(path.join(dir, 'ui/components/Card.lynk'), 'fun Card(title: String, children: LynNode): LynNode = <b>{title}{children}</b>\n');
send({ method: 'textDocument/didSave', params: { textDocument: { uri: uri('ui/components/Card.lynk') } } });
same((await answer(m => m.method === 'textDocument/publishDiagnostics' && m.params.uri.endsWith('Card.lynk') && !m.params.diagnostics.length)).params.diagnostics, [], 'and it is taken back');

// What makes no sense is answered or left out, and the server goes on
send({ id: 'far', method: 'workspace/unheardOf', params: {} });
same((await answer(m => m.id === 'far')).error?.code, -32601, 'a question that it does not know');
send([1, 2]);
send({ id: 'odd', method: 'textDocument/hover', params: 7 });
check(await answer(m => m.id === 'odd'), 'a question without a place');
child.stdin.write('Content-Length: 3\r\n\r\n{{{');
same(await ask('textDocument/hover', { textDocument: { uri: 'untitled:1' }, position: { line: 0, character: 0 } }), null, 'a file without a place');
await ask('shutdown');
const over = new Promise(r => child.on('close', r));
send({ method: 'exit' });
same(await Promise.race([over, sleep(5000).then(() => 'still there')]), 0, 'exit');
done('lsp');
