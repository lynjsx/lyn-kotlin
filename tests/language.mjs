// What a page can do, each in jsdom; and what the compiler says about mistakes, at which line and column.
import fs from 'node:fs';
import path from 'node:path';
import { app, ask, check, done, open, rpc, run, same, serve, sleep, TMP } from './lib.mjs';

const s = await serve(app('language', {
  'ui/components/Kit.lynk': `
/** A button that calls what it gets */
fun Press(label: String, onPress: () -> Unit): LynNode = <button class="press" onClick={onPress}>{label}</button>
fun Pick(options: List<String>, onPick: (String) -> Unit = {}): LynNode = <ul class="pick">{options.map { o -> <li key={o} onClick={{ onPick(o) }}>{o}</li> }}</ul>
fun Frame(title: String, children: LynNode, footer: LynNode? = null): LynNode = <section><h2>{title}</h2><div class="in">{children}</div>{footer}</section>
fun Folding(title: String, children: LynNode): LynNode {
  var open by state(false)
  return (<div class="folding"><h3 onClick={{ open = !open }}>{title}</h3>{if (open) <div class="body">{children}</div> else null}</div>)
}
fun Badge(): LynNode {
  val cart by context("cart", listOf<String>())
  return (<span class="badge">{cart.size}</span>)
}`,
  'ui/pages/index.lynk': `
@Page("/")
fun Parts(): LynNode {
  var n by state(1)
  var picked by state("none")
  fun add(by: Int) { n += by }
  val double = n * 2
  Page.title("Parts $n")
  return (
    <main>
      <Press label="one more" onPress={{ n++ }} />
      <button id="ten" onClick={{ add(10) }}>ten</button>
      <Pick options={listOf("a", "b")} onPick={{ picked = it }} />
      <p id="picked">{picked}</p>
      <Frame title="Alive in children" footer={<i id="double">{double}</i>}><b id="n">{n}</b><button id="in" onClick={{ n -= 1 }}>less</button></Frame>
      <Folding title={"Folding $n"}><em>{n}</em></Folding>
      {if (n > 2) <Folding title="second"><u>x</u></Folding> else null}
    </main>
  )
}`,
  'ui/pages/shop.lynk': `
@Page("/shop")
fun Shop(): LynNode {
  var cart by context("cart", listOf<String>())
  return (<main><Badge /><button onClick={{ cart = cart + "x" }}>buy</button><Badge /></main>)
}`,
  'ui/pages/form.lynk': `
data class Order(val name: String, val amount: Int, val notes: List<String> = emptyList(), val gift: Boolean = false)

@Page("/form")
fun OrderForm(): LynNode {
  var answer by state<Order?>(null)
  var problems by state(mapOf<String, String>())
  var busy by state(false)
  return (
    <form onSubmit={{ e ->
      e.preventDefault()
      busy = true
      val f = e.form()
      try {
        problems = emptyMap()
        answer = save(Order(f["name"] ?: "", f["amount"]?.toIntOrNull() ?: 0, notes = listOf("web")))
      } catch (x: ValidationError) {
        problems = fieldErrors(x)
      } finally {
        busy = false
      }
    }}>
      <input name="name" value="" /><input name="amount" value="3" />
      {problems.map { (k, v) -> <p class="problem" key={k}>{k}: {v}</p> }}
      {answer?.let { a -> <p id="answer">{a.name} x {a.amount} {a.notes.joinToString()} {if (a.gift) "gift" else ""}</p> }}
      <button disabled={busy}>Send</button>
    </form>
  )
}

@Rpc @Public
fun save(order: Order): Order {
  validate(mapOf("name" to order.name), mapOf("name" to "required|max:5"))
  return order.copy(amount = order.amount * 2, gift = true)
}

@Rpc @Public
fun totals(prices: Map<String, Double>): Map<String, Double> = prices.mapValues { it.value * 2 }

@Rpc @Public
fun wide(x: Long): Long = x + 1`,
  'ui/pages/more.lynk': `
@Page("/more")
fun More(): LynNode {
  var log by state(listOf<String>())
  var prices by state(mapOf("2" to 1.5, "a" to 2.0))
  var big by state(9007199254740993L)
  var text by state("")
  return (
    <main onMount={{ log = log + "mounted" }}>
      <button id="many" onClick={{
        val out = mutableListOf<String>()
        for (i in 1..3) { if (i == 2) continue; out.add(echo("$i")) }
        listOf("x", "y").forEach { if (it == "y") return@forEach; out += echo(it) }
        log = listOf("a", "b").map { echo(it + it) } + out
      }}>many</button>
      <button id="map" onClick={{ prices = totals(prices) }}>map</button>
      <button id="wide" onClick={{ big = wide(big) }}>wide</button>
      <button id="fails" onClick={{ try { broken() } catch (e: HttpError) { text = "\${e.message}" } }}>fails</button>
      <button id="early" onClick={{ val x = text.ifEmpty { null } ?: return@onClick; text = x + "!" }}>early</button>
      <p id="log">{log.joinToString("|")}</p><p id="prices">{prices.map { (k, v) -> "$k=$v" }.joinToString()}</p><p id="big">{big}</p><p id="text">{text}</p>
    </main>
  )
}
@Rpc @Public fun echo(x: String): String = "<$x>"
@Rpc @Public fun broken(): String = fail(409, "not now")`,
  'ui/pages/wizard.lynk': `
@Page("/wizard")
fun Wizard(): LynNode {
  var step by state(1)
  val start = 5
  if (step == 1) return (<main><h1>One</h1><button onClick={{ step = 2 }}>next</button></main>)
  val rest = start - step
  if (step == 2) return (<main><h1>Two {rest}</h1><button onClick={{ step++ }}>next</button><Folding title="f"><b>x</b></Folding></main>)
  return (<main><h1>Done</h1></main>)
}`,
  'ui/pages/live.lynk': `
val orders = java.util.concurrent.CopyOnWriteArrayList<String>(listOf("first"))
@Rpc @Public fun listOrders(max: Int = 5): List<String> = orders.take(max)
@Rpc @Public fun order(x: String) { orders.add(x); liveNotify("orders") }
@Page("/live")
fun Live(): LynNode {
  val list by live("orders", listOrders(3))
  return (<main><ul>{list.map { <li key={it}>{it}</li> }}</ul><button onClick={{ order("next") }}>order</button></main>)
}`,
  'ui/pages/tasks/[id].lynk': `
fun Task(id: Int, tab: String = "info"): LynNode = <main><b>{id + 1}</b><i>{tab}</i></main>`,
  'ui/pages/old.lkot': `
fun Old(): LynNode { var on by state(false); return (<main><button onClick={{ on = !on }}>{if (on) "on" else "off"}</button></main>) }`,
}));

let p = await open(s, '/');
same(p.errors, [], 'no errors on the first page');
await p.click('.press');
same([p.text('#n'), p.text('#double')], ['2', '4'], 'a handler that a component gets; markup in children is alive');
same(p.document.title, 'Parts 2', 'the title follows state');
await p.click('#ten'); await p.click('#in');
same(p.text('#n'), '11', 'a function of the component, with an argument');
await p.click(p.all('.pick li')[1]);
same(p.text('#picked'), 'b', 'a handler with a value');
await p.click('.folding h3');
same(p.text('.folding em'), '11', 'a component with its own state around markup that follows ours');
await p.click('.press');
same([p.text('.folding em'), p.text('.folding h3')], ['12', 'Folding 12'], '... keeps its state when we change');
same(p.all('.folding').length, 2, 'a component appears with state');
await p.click(p.all('.folding h3')[1]);
same(p.all('.folding u').length, 1, 'and is alive');
same(p.errors, [], 'no errors');
p.close();

p = await open(s, '/shop');
same(p.all('.badge').map(e => e.textContent), ['0', '0'], 'context from the server');
await p.click('button');
same(p.all('.badge').map(e => e.textContent), ['1', '1'], 'context changes everywhere');
p.close();

p = await open(s, '/form');
await p.submit('form');
check(/^name: /.test(p.text('.problem')), 'the problem of a field', p.text('.problem'));
p.find('[name=name]').value = 'Ada';
await p.submit('form');
same(p.text('#answer'), 'Ada x 6 web gift', 'a data class goes to the server and comes back');
same([p.all('.problem').length, p.find('button').disabled], [0, false], 'finally ran');
same(p.errors, [], 'no errors in the form');
p.close();

p = await open(s, '/more');
same(p.text('#log'), 'mounted', 'onMount');
await p.click('#many'); await p.idle(30);
same(p.text('#log'), '<aa>|<bb>|<1>|<3>|<x>', 'server functions in loops, forEach and map');
await p.click('#map');
same(p.text('#prices'), '2=3.0, a=4.0', 'a map keeps its order and its numbers');
await p.click('#wide');
same(p.text('#big'), '9007199254740994', 'a Long that JavaScript would round');
await p.click('#early');
same(p.text('#text'), '', '?: return leaves a handler');
await p.click('#fails'); await p.click('#early');
same(p.text('#text'), 'not now!', 'catch knows what the server said');
same(p.errors, [], 'no errors');
p.close();

p = await open(s, '/wizard');
await p.click('button');
same(p.text('h1'), 'Two 3', 'a return that depends on state');
await p.click('.folding h3');
same(p.all('.folding b').length, 1, 'a component in there is alive');
await p.click('button');
same(p.text('main'), 'Done', 'the last return');
same(p.errors, [], 'no errors');
p.close();

p = await open(s, '/live');
same(p.all('li').map(e => e.textContent), ['first'], 'live from the server');
check(p.html.includes('"rpc":"listOrders"') && p.html.includes('"args":[3]'), 'the page knows what to ask again');
p.close();

same((await ask(s, '/tasks/41?tab=notes')).text.match(/<main>.*<\/main>/)?.[0], '<main><b>42</b><i>info</i></main>', 'a page with a number in its address');
same((await ask(s, '/tasks/x')).status, 400, 'a number that is none');
p = await open(s, '/old'); await p.click('button'); same(p.text('button'), 'on', '.lkot is the same'); p.close();
same((await rpc(s, 'save', [{ name: 'Ada' }])).json?.error, "'order.amount' is missing", 'a data class that is not whole');
same((await rpc(s, 'save', [{ name: 'Ada', amount: 'x' }])).status, 400, 'a number that is none is refused');
await s.stop();

// ----- what only a browser can do
{
  const s = await serve(app('browser', {
    'ui/pages/index.lynk': `@Page("/")
fun P(): LynNode {
    var said by state("")
    return (
        <main>
            <button id="save" onClick={{ Browser.save("k", "v" + said.length); said = Browser.load("k") ?: "none" }}>a</button>
            <button id="forget" onClick={{ Browser.forget("k"); said = Browser.load("k") ?: "none" }}>b</button>
            <button id="ask" onClick={{ if (Browser.confirm("Sure?")) said = "sure" else said = "not sure" }}>c</button>
            <button id="focus" onClick={{ Browser.focus("field") }}>d</button>
            <button id="later" onClick={{ Browser.after(20) { said = "later" } }}>e</button>
            <button id="go" onClick={{ Browser.navigate("/two") }}>f</button>
            <button id="away" onClick={{ Browser.navigate("https://example.com/") }}>g</button>
            <input id="field" /><b>{said}</b>
        </main>
    )
}`, 'ui/pages/two.lynk': 'fun Two(): LynNode = <h1>Two</h1>', 'ui/pages/layout.lynk': 'fun Layout(children: LynNode): LynNode = <div>{children}</div>' }));
  const p = await open(s, '/');
  await p.click('#save'); same(p.text('b'), 'v0', 'Browser.save and load');
  await p.click('#forget'); same(p.text('b'), 'none', 'Browser.forget');
  p.window.confirm = q => q === 'Sure?';
  await p.click('#ask'); same(p.text('b'), 'sure', 'Browser.confirm');
  await p.click('#focus'); await p.idle(); same(p.document.activeElement.id, 'field', 'Browser.focus');
  await p.click('#later'); await p.until(() => p.text('b') === 'later', 'Browser.after');
  await p.click('#away'); check(p.errors.length === 1 && /stays on this site/.test(p.errors.pop()) && p.find('b'), 'Browser.navigate goes to no other site');
  await p.click('#go'); await p.until(() => p.find('h1')?.textContent === 'Two', 'Browser.navigate');
  same(p.errors, [], 'and no errors');
  p.close(); await s.stop();
}

// ----- mistakes: where they are, and in words that help
const bad = {
  'state in the page': ['fun P(): LynNode {\n  var n by state(0)\n  n = 5\n  return (<p>{n}</p>)\n}', '3:3', /State changes in handlers only.*`n`/],
  'an unknown name': ['fun P(): LynNode {\n  return (\n    <p>\n      {missing}\n    </p>\n  )\n}', '4:8', /unresolved reference 'missing'/i],
  'a wrong type in a handler': ['fun P(): LynNode {\n  var n by state(0)\n  return (<p onClick={{ n = "x" }}>{n}</p>)\n}', '3:27', /String/],
  'the wrong type of an attribute of a component': ['fun Q(n: Int): LynNode = <b>{n}</b>\nfun P(): LynNode = <Q n="x" />', '2:26', /Int/],
  'a parameter that is missing': ['fun Q(n: Int): LynNode = <b>{n}</b>\nfun P(): LynNode = <Q />', '2:21', /'n'.*<Q>/],
  'a parameter that is not there': ['fun Q(n: Int): LynNode = <b>{n}</b>\nfun P(): LynNode = <Q n={1} m={2} />', '2:29', /'m'/],
  'a function of the server in a handler': ['fun price() = 5\nfun P(): LynNode {\n  var n by state(0)\n  return (<p onClick={{ n = price() }}>{n}</p>)\n}', '4:29', /price\(\) is a function of the server.*@Rpc.*@Shared/],
  'a library function that the browser lacks': ['fun P(): LynNode {\n  var n by state("a")\n  return (<p>{n.hashCode()}</p>)\n}', '3:17', /hashCode/],
  'a class of Java in a handler': ['fun P(): LynNode {\n  var n by state("a")\n  return (<p onClick={{ n = java.io.File("x").name }}>{n}</p>)\n}', '3:37', /server|File/],
  'braces in quotes': ['fun P(tone: String): LynNode = <p class="pill {tone}">x</p>', '1:47', /Write \$tone/],
  'the browser while drawing': ['fun P(): LynNode {\n  var n by state("")\n  return (<p onClick={{ n = "x" }}>{n + Browser.load("k")}</p>)\n}', '3:49', /handler/],
  'an rpc in markup that follows state': ['@Rpc @Public fun now(x: Int) = "1"\nfun P(): LynNode {\n  var n by state(0)\n  return (<p>{now(n)}</p>)\n}', '4:15', /now\(\) asks the server.*handler/],
  'a sum that follows state': ['fun P(): LynNode {\n  var l by state(listOf(1))\n  var t = 0\n  for (x in l) t += x\n  return (<p onClick={{ l = l + 1 }}>{t}</p>)\n}', '4:16', /`t` is changed while the page is drawn/],
  'a tag that is not closed': ['fun P(): LynNode = (\n  <div>\n    <b>x</div>\n)', '3:9', /<\/div> closes nothing here.*<\/b>/],
  'markup without an end': ['fun P(): LynNode = (\n  <div>\n)', '2:3', /<div> is never closed/],
  'an unknown component': ['fun P(): LynNode = <Buton />', '1:21', /Buton/],
  '@Rpc without who': ['@Rpc\nfun f() = 1\nfun P(): LynNode = <p>x</p>', '1:1', /@Public.*@Auth/],
  '@Page on a plain function': ['@Page("/x")\nfun f() = 1', '1:1', /@Page is for components/],
  'a handler in quotes': ['fun P(): LynNode = <p onclick="x()">x</p>', '1:23', /onClick=\{\{/],
  'state with =': ['fun P(): LynNode {\n  var n = state(0)\n  return (<p>{n}</p>)\n}', '2:9', /`by`/],
  'state in a block': ['fun P(): LynNode {\n  if (true) {\n    var n by state(0)\n  }\n  return (<p>x</p>)\n}', '3:5', /top of the component/],
  'state that never changes': ['fun P(): LynNode {\n  val n by state(0)\n  return (<p>{n}</p>)\n}', '2:3', /ordinary value/],
  'a Float in a handler': ['fun P(): LynNode {\n  var n by state(1f)\n  return (<p onClick={{ n = n * 2 }}>{n}</p>)\n}', '3:29', /Double/],
  'a map in the text': ['fun P(): LynNode {\n  var n by state(java.io.File("x"))\n  return (<p>{n}</p>)\n}', '3:15', /File/],
  'a component with server code in the browser': ['fun load() = 1\nfun Q(n: Int): LynNode { val x = load(); return (<b>{x}{n}</b>) }\nfun P(): LynNode {\n  var n by state(0)\n  return (<div onClick={{ n++ }}><Q n={n} /></div>)\n}', '5:35', /<Q> here.*line 2.*load/],
};
for (const [what, [code, at, say]] of Object.entries(bad)) {
  const file = path.join(TMP, 'bad.lynk');
  fs.writeFileSync(file, code + '\n');
  const { code: exit, out } = await run(['compile', file]);
  check(exit === 1 && out.includes(`bad.lynk:${at}: `) && say.test(out), `${what}: at ${at}`, out.split('\n').slice(0, 4).join('\n').replaceAll(TMP + '/', ''));
}
done('language');
