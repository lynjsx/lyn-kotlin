// What went wrong in other ports of Lyn before: the numbers are those of their list of lessons.
import fs from 'node:fs';
import path from 'node:path';
import { app, serve, open, rpc, ask, run, check, same, done, sleep, stopAll, ROOT } from './lib.mjs';

/** What `lynk check` says about a page's code */
async function said(name, code, more = {}) {
  const r = await run(['check', app(name, { 'ui/pages/index.lynk': code, ...more })]);
  return { ok: r.code === 0, out: r.out };
}
const refused = async (name, code, words, what) => { const r = await said(name, code); check(!r.ok && words.test(r.out) && /ui\/pages\/index\.lynk:\d+:\d+/.test(r.out), what, r.out.slice(0, 500)); };

async function guards() {
  await refused('route-option', '@Route("/api/x", methd = ["POST"])\n@Public\nfun x() = 1\n', /methd/, '329: a misspelled option of a route');
  await refused('guard-option', '@Route("/api/x")\n@Permission("x", labl = "X")\nfun x() = 1\n', /labl/, '280: a misspelled option of a guard');
  await refused('unknown', '@Atuh\n@Route("/api/x")\n@Public\nfun x() = 1\n', /Atuh/, '222: an annotation that doesn\'t exist');
  await refused('inside', '@Page("/")\nfun Index(): LynNode {\n  @Auth\n  fun x() {}\n  return (<b onClick={{ x() }}>x</b>)\n}\n', /@Auth/, '358: a guard inside a function');
  await refused('handler', '@Page("/")\nfun Index(): LynNode {\n  var n by state(1)\n  return (<b onClick={n++}>x</b>)\n}\n', /onClick/, '218: a handler that is no function');
  await refused('it', '@Page("/")\nfun Index(): LynNode {\n  var t by state("")\n  return (<input value={t} onInput={{ t = it.target.value }} />)\n}\n', /gets a name/, 'an event without a name');
  const note = await said('note', '/** @Auth is for later. @dan: write to me. */\n// @oauth\n@Route("/api/x")\n@Public\nfun x() = 1\n');
  check(note.ok, '284, 358: words with @ in a comment are words', note.out);
  const two = await said('two', '@Page("/a")\nfun One(): LynNode = <b>1</b>\n', { 'ui/pages/two.lynk': '@Page("/a")\nfun Two(): LynNode = <b>2</b>\n' });
  check(!two.ok && two.out.includes('index.lynk') && two.out.includes('two.lynk'), '184: two pages at one address name both files', two.out);
}

const PAGE = `
import dev.lyn.kotlin.*

data class Row1(val id: Long, val name: String)

private val rows = java.util.concurrent.CopyOnWriteArrayList(listOf(Row1(9007199254740992L, "even"), Row1(9007199254740993L, "odd"), Row1(-5, "minus")))

@Rpc
@Public
fun drop(id: Long): List<Row1> { if (!rows.removeIf { it.id == id }) fail(404, "gone"); return rows }

@Rpc
@Public
fun boom(n: Int): Int {
    val parts = listOf(1, 2, 3)
    return parts[n + 7]
}

@Page("/")
fun Index(): LynNode {
    var list by state(rows.toList())
    var n by state(1)
    var text by state("")
    var found by state(listOf("start"))
    val marks = "a\\u00015\\u0002b"
    return (
        <main>
            <ul>{list.map { <li key={it.id}><u onClick={{ list = drop(it.id) }}>{it.id} {it.name}</u></li> }}</ul>
            <p id="note">{n /* the number */}{" "}{text // what was typed
            }</p>
            <p id="mixed">{n} of {list.size} <input value={text} onInput={{ e -> text = e.target.value }} /></p>
            <button onClick={{ n++; found = found + (marks + n) }}>more</button>
            <p id="marks">{found.joinToString("|")}</p>
            <b id="far">{"ab".repeat(n).length}</b>
            <i title={"\\"\\u0301<x>\\" $n"}>q</i>
            <s id="boom" onClick={{ n = boom(n) }}>boom</s>
        </main>
    )
}
`;

async function browser() {
  const s = await serve(app('page', { 'ui/pages/index.lynk': PAGE }));
  const p = await open(s, '/');
  same(p.all('li u').map(e => e.textContent), ['9007199254740992 even', '9007199254740993 odd', '-5 minus'], '353: whole numbers beyond 2^53 are drawn as they are');
  await p.click(p.all('li u')[1]);
  same(p.all('li u').map(e => e.textContent), ['9007199254740992 even', '-5 minus'], '331: the row that was clicked is the one that goes');
  await p.click(p.all('li u')[1]);
  same(p.all('li u').length, 1, '362: a negative id is a row like others');
  p.find('#mixed input').value = 'typed';
  p.find('#mixed input').dispatchEvent(new p.window.Event('input', { bubbles: true }));
  await p.idle();
  const field = p.find('#mixed input');
  await p.click('button');
  same([p.text('#note'), p.text('#far'), p.find('#mixed input') === field, field.value], ['2 typed', '4', true, 'typed'], '337, 125: a comment at the end of { }, a field after mixed text');
  same(p.text('#marks'), 'start|a\u00015\u0002b2', '335: signs that the compiler uses itself');
  const other = await open(s, '/');
  same(other.find('i').getAttribute('title'), '"\u0301<x>" 1', '291: a quote with a mark on it');
  same(p.find('i').getAttribute('title'), '"\u0301<x>" 2', '291: and in the browser');
  other.close();
  p.close();
  const r = await rpc(s, 'boom', [1]);
  check(r.status === 500 && r.text.includes('ui/pages/index.lynk:16'), '157: an error names the line of the file', r.text);
  check(await s.logged('ui/pages/index.lynk:16'), '157: in the log too', s.log);
  await s.stop();
}

/** 157, 203: every statement that throws names its own line, before, in and behind markup of several lines */
async function lines() {
  const body = `@Page("/")
fun Index(): LynNode {
    val at = Page.query("at", "0").toInt()

    // the page
    val a = (if (at == 6) error("stop") else "")
    return (
        <main
            class="x \${(if (at == 9) error("stop") else "")}"
            title={
                (if (at == 11) error("stop") else "")
            }
        >
            {listOf(1).map { x ->
                val y = (if (at == 15) error("stop") else "")
                <b key={x}>
                    text {
                        (if (at == 18) error("stop") else "")}
                    <Part text={(if (at == 19) error("stop") else "")} />
                </b>
            }}
            {if (at > 0)
                <i>{(if (at == 23) error("stop") else "")}</i>
            else null}
        </main>
    )
}

fun Part(text: String): LynNode {
    val p = if (Page.query("at") == "30") error("stop") else text
    return (<u>{p}</u>)
}
`;
  const s = await serve(app('lines', { 'ui/pages/index.lynk': body }));
  same((await ask(s, '/')).status, 200, 'the page');
  for (const n of [6, 9, 11, 15, 18, 19, 23, 30]) {
    const r = await ask(s, `/?at=${n}`);
    // (the server's own words name the innermost place of the file)
    check(r.status === 500 && r.text.includes(`index.lynk:${n}`), `203: line ${n}`, (r.text.match(/index\.lynk:\d+/g) || []).join(' '));
  }
  await s.stop();
}

/** State whose type Kotlin narrows: null in one place, a value in another. Each handler changes it all the same */
/** A handler may have variables of its own with the names of the state: those are changed then, not the state. */
async function ownNames() {
  const s = await serve(app('own-names', { 'ui/pages/index.lynk': `@Page("/")
fun Index(): LynNode {
    var count by state(1)
    var text by state("a")
    return (
        <main>
            <p>{count} {text}</p>
            <button onClick={{ val count = 5; text = "own $count" }}>1</button>
            <button onClick={{ var (count, more) = 7 to 8; count++; text = "pair $count $more" }}>2</button>
            <button onClick={{ count++; if (count > 1) { var count = 40; count++; text = "inner $count" }; count++ }}>3</button>
            <button onClick={{ listOf(3, 4).forEach { count -> text += count }; count = count * 2 }}>4</button>
        </main>
    )
}
` }));
  const p = await open(s, '/');
  const press = async n => { await p.click(p.all('button')[n]); return p.text('p'); };
  same([await press(0), await press(1), await press(2), await press(3)], ['1 own 5', '1 pair 8 8', '3 inner 41', '6 inner 4134'], 'a handler\'s own variables with names of the state');
  same(p.errors, [], 'without errors');
  p.close();
  await s.stop();
}

async function narrowed() {
  const s = await serve(app('narrowed', { 'ui/pages/index.lynk': `data class Box(val id: Int, val text: String)

fun Closer(box: Box, onClose: (String) -> Unit): LynNode = (<i class="closer" onClick={{ onClose("closed " + box.id) }}>{box.text}</i>)

@Page("/")
fun Index(): LynNode {
    var open by state<Box?>(null)
    var note by state("")
    return (
        <main>
            <b id="open" onClick={{ open = Box(1, "one") }}>open</b>
            {open?.let { o -> <Closer box={o} onClose={{ said -> open = null; note = said }} /> }}
            {if (open != null) <u onClick={{ open = open.copy(text = open.text + "!"); note = "changed" }}>{open.text}</u> else null}
            {if (open != null) <s onClick={{ open = null }}>x</s> else null}
            <button onClick={{ open?.let { o -> open = if (o.id < 3) o.copy(id = o.id + 1) else null } }}>next</button>
            <p>{note}{open?.id ?: "-"}</p>
        </main>
    )
}
` }));
  const p = await open(s, '/');
  await p.click('#open');
  await p.click('u');
  same([p.text('u'), p.text('.closer'), p.text('p')], ['one!', 'one!', 'changed1'], 'narrowed: a value is changed');
  await p.click('.closer');
  same([p.find('.closer'), p.find('u'), p.text('p')], [null, null, 'closed 1-'], 'narrowed: a component inside let { } closes itself');
  await p.click('#open');
  await p.click('s');
  same(p.find('u'), null, 'narrowed: null inside if (x != null)');
  await p.click('#open');
  for (let i = 0; i < 3; i++) await p.click('button');
  same(p.text('p'), 'closed 1-', 'narrowed: let { } in a handler');
  same(p.errors, [], 'narrowed: no errors');
  p.close();
  await s.stop();
}

/** call(): what is sent and read has its Kotlin types; the last request counts */
async function calls() {
  const s = await serve(app('calls', { 'ui/pages/index.lynk': `enum class Size { SMALL, LARGE }
data class Tea(val name: String, val price: Double, val size: Size, val tags: List<String>, val stock: Map<String, Int>, val note: String?)
data class Wrong(val name: Int)

@Route("/api/tea")
@Public
fun tea(): Tea = Tea("Assam", 7.0, Size.LARGE, listOf("black"), mapOf("b" to 2, "a" to 1), null)

@Route("/api/order", methods = ["POST"])
@Public
fun order(req: LynRequest): Map<String, Any?> {
    val d = validate(req.jsonMap(), mapOf("name" to "required|string|min:3", "stock" to "required"))
    return mapOf("said" to d.toString())
}

@Route("/api/slow")
@Public
fun slow(n: Int): Int { Thread.sleep(if (n == 1) 400L else 10L); return n }

@Page("/")
fun Index(): LynNode {
    var n by state(1)
    val tea by call<Tea>("/api/tea")
    val wrong by call<Wrong>("/api/tea")
    val order by call<Map<String, String>>("/api/order", method = "POST")
    val slow by call<Int>("/api/slow?n=$n", lazy = true)
    val sum = tea.data?.stock?.values?.sum() ?: 0
    return (
        <main>
            <p id="tea">{tea.data?.let { "\${it.name} \${it.price} \${it.size == Size.LARGE} \${it.tags.size} \${it.stock.entries.joinToString { x -> x.key + x.value }} \${it.note ?: "none"}" }}</p>
            <p id="sum">{sum} {tea.status} {tea.code}</p>
            <p id="wrong">{if (wrong.data == null) "nothing" else "something"} {wrong.status}</p>
            <b id="map" onClick={{ order.run(mapOf("name" to "Ada", "stock" to mapOf("x" to n))) }}>map</b>
            <b id="class" onClick={{ tea.data?.let { order.run(it) } }}>class</b>
            <b id="bad" onClick={{ order.run(mapOf("name" to "A")) }}>bad</b>
            <p id="order">{order.data?.get("said")}{order.code}</p>
            <p id="problems">{order.problems.keys.joinToString()}</p>
            <b id="slow" onClick={{ slow.run(); }}>slow</b>
            <b id="next" onClick={{ n++; slow.run() }}>next</b>
            <p id="n">{slow.data ?: "-"}{if (slow.loading) "..." else ""}</p>
        </main>
    )
}
` }));
  const html = (await ask(s, '/')).text;
  check(/id="sum">(<!--.*?-->)?0/.test(html) && html.includes('idle'), 'call: nothing yet on the server', html.slice(0, 900));
  const p = await open(s, '/');
  await p.until(() => p.text('#sum') === '3 success 200' && p.text('#wrong').endsWith('success'), 'call: the answers');
  same([p.text('#tea'), p.text('#wrong')], ['Assam 7.0 true 1 b2, a1 none', 'nothing success'], 'call: they have their types, or are none');
  check(p.errors.length > 0 && p.errors.every(e => /name is a string|name is string/.test(e)), 'call: the console says what didn\'t fit', p.errors);
  await p.click('#map');
  await p.until(() => p.text('#order').endsWith('200'), 'a map is sent');
  same(p.text('#order'), '{name=Ada, stock={x=1}}200', 'call: a map as JSON');
  await p.click('#class');
  await p.until(() => p.text('#order').includes('Assam'), 'a data class is sent');
  await p.click('#bad');
  await p.until(() => p.text('#problems') !== '', 'the problems by field');
  same([p.text('#problems'), p.text('#order').slice(-3)], ['name, stock', '422'], 'call: problems');
  p.find('#slow').click();
  p.find('#next').click();
  await p.until(() => p.text('#n') === '2', 'the newer request');
  await sleep(500);
  same(p.text('#n'), '2', 'call: an older answer that comes later is forgotten');
  p.close();
  await s.stop();
  await refused('call-prop', 'fun Show(c: LynCall<Int>): LynNode = <b>{c.data}</b>\n@Page("/")\nfun Index(): LynNode {\n  val a by call<Int>("/x")\n  return (<Show c={a} />)\n}\n', /Hand those on|can be asked only/, 'call: it can\'t be handed on whole');
  await refused('call-run', '@Page("/")\nfun Index(): LynNode {\n  val a by call<Int>("/x")\n  a.run()\n  return (<b>{a.data}</b>)\n}\n', /handlers/, 'call: run() while the page is drawn');
}

/** 346: without a locale files and settings are UTF-8 all the same */
async function plain() {
  const env = { LC_ALL: 'C', LANG: 'C' };
  const files = { 'ui/pages/index.lynk': '@Page("/")\nfun Index(): LynNode {\n  var n by state(1)\n  return (<p>Grüße ☆ {n}{Env.get("WORD")}<b onClick={{ n++ }}>ä</b></p>)\n}\n', '.env': 'WORD=café\n', 'public/grüße.txt': 'hallo' };
  const s = await serve(app('plain', files), { env });
  const r = await ask(s, '/');
  check(r.text.includes('Grüße ☆') && r.text.includes('café'), '346: text without a locale', r.text.slice(0, 600));
  same((await ask(s, encodeURI('/grüße.txt'))).status, 200, '346: a file\'s name');
  await s.stop();
  const bad = await run(['check', app('plain-bad', { 'ui/pages/index.lynk': '@Page("/")\nfun Index(): LynNode {\n  val größe: Int = "ä"\n  return (<p>{größe}</p>)\n}\n' })], { env });
  check(bad.code === 1 && bad.out.includes('index.lynk:3'), '346: an error', bad.out);
}

/** 336: a long file takes time by its length, not by its square */
async function long() {
  const huge = `@Page("/")\nfun Index(): LynNode {\n    var n by state(1)\n    return (\n        <main>\n${'            <p class="c" title="a">{n + 1} <i>text</i></p>\n'.repeat(3000)}        </main>\n    )\n}\n`;
  await refused('huge', huge, /Index is too large: Java takes at most 64 KB/, 'a component beyond the JVM\'s limit');
  const part = i => `fun part${i}(x: Int): Int {\n    val y = x + ${i}\n    // a line\n    return y * 2\n}\n`;
  const text = `@Page("/")\nfun Index(): LynNode {\n    var n by state(1)\n    return (\n        <main>\n${Array.from({ length: 300 }, (_, i) => `            <p class="c${i}">{n + ${i}} <i>text</i></p>`).join('\n')}\n            <b onClick={{ n++ }}>more</b>\n        </main>\n    )\n}\n${Array.from({ length: 2000 }, (_, i) => part(i)).join('')}`;
  const since = Date.now();
  const r = await said('long', text);
  const ms = Date.now() - since;
  check(r.ok && ms < 60000, `336: ${text.split('\n').length} lines in ${ms} ms`, r.out.slice(0, 500));
}

/** Source maps: a position in the browser's code names the line of the file; nothing of the server is in them */
async function maps() {
  const text = `val key = "server-only-text"

@Rpc
@Public
fun save(n: Int): Int { val note = "server-only-text"; return n + note.length }

@Shared
fun twice(n: Int): Int {
    val m = n + n
    return m
}

@Page("/")
fun Index(): LynNode {
    var n by state(1)

    fun add() {
        val before = n
        n = before + twice(1)
    }
    return (<main><b onClick={{ add() }}>{n}</b><i onClick={{
        n = save(n)
    }}>s</i></main>)
}
`;
  const files = { 'ui/pages/index.lynk': text };
  const s = await serve(app('maps', files));
  const html = (await ask(s, '/')).text;
  const script = [...html.matchAll(/<script data-lyn-components[^>]*>([\s\S]*?)<\/script>/g)].map(m => m[1]).find(c => c.includes('sourceMappingURL')) || '';
  const map = JSON.parse(Buffer.from(/base64,(\S+)/.exec(script)?.[1] || 'e30=', 'base64').toString());
  check(map.sources?.[0]?.startsWith('file:///') && map.sources[0].endsWith('/ui/pages/index.lynk'), 'the map names the file', JSON.stringify(map).slice(0, 300));
  same([map.sourcesContent?.[0]?.split('\n').length, map.sourcesContent?.[0]?.split('\n')[17], html.includes('server-only') || JSON.stringify(map).includes('server-only')], [text.split('\n').length, '        val before = n', false], '365: only what runs in the browser, at its lines');
  // The place of a piece of code, read as a browser does
  const D = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/';
  const line = needle => {
    const code = script.trimStart(), at = code.indexOf(needle), row = code.slice(0, at).split('\n').length - 1, col = at - code.lastIndexOf('\n', at) - 1;
    let src = 0, found = -1;
    (map.mappings || '').split(';').forEach((group, r) => { let c = 0; for (const seg of group.split(',').filter(Boolean)) { const v = []; let n = 0, sh = 0; for (const ch of seg) { const d = D.indexOf(ch); n |= (d & 31) << sh; sh += 5; if (!(d & 32)) { v.push(n & 1 ? -(n >> 1) : n >> 1); n = 0; sh = 0; } } c += v[0]; src += v[2]; if (r === row && c <= col) found = src; } });
    return at < 0 ? needle + ' is not there' : found + 1;
  };
  same([line('const before'), line('const m ='), line('"save"')], [18, 9, 22], 'statements at their lines');
  const far = await ask(s, '/', { headers: { 'X-Forwarded-For': '203.0.113.9' } });
  check(!far.text.includes('sourceMappingURL'), 'nobody else gets them', far.text.slice(0, 200));
  await s.stop();
  const prod = await serve(app('maps-prod', files), { args: ['--prod'], env: { APP_KEY: 'a-key-that-is-long-enough-for-the-tests' } });
  check(!(await ask(prod, '/')).text.includes('sourceMappingURL'), 'and none in production');
  await prod.stop();
}

const all = [guards, browser, lines, ownNames, narrowed, calls, plain, maps, long];
await Promise.all([0, 1].map(async () => { for (let f; (f = all.shift());) try { await f(); } catch (e) { check(false, f.name, String(e.stack || e)); } }));
stopAll();
done('lessons');
