// The page from the README, end to end in jsdom: the server draws it, the browser part takes over, handlers change
// state, a server function is asked, markup comes and goes, and what the server ruled out isn't in the page.
import { app, ask, check, done, open, same, serve } from './lib.mjs';

const PAGE = `
data class Item(val id: Int, val name: String, val secret: String = "hush")

val items = listOf(Item(1, "One"), Item(2, "Two"))

@Page("/")
fun Tickets(): LynNode {
    var quantity by state(2)
    var answer by state("")
    val label = if (quantity > 1) "tickets" else "ticket"
    val admin = items.size > 5

    return (
        <main>
            <b>{quantity}</b> {label}
            <button id="more" onClick={{ quantity++ }}>more</button>
            <button id="less" onClick={{ quantity -= 1 }}>less</button>
            <input value={answer} onInput={{ e -> answer = e.target.value }} />
            <button id="order" onClick={{ answer = orderTickets(quantity) }}>Order</button>
            {if (answer != "") <p>{answer}</p> else null}
            <ul>{items.map { <li key={it.id}>{it.name}</li> }}</ul>
            {if (quantity > 3) <ol>{items.map { i -> <li key={i.id} onClick={{ answer = i.name }}>{i.name} x {quantity}</li> }}</ol> else null}
            {if (admin && quantity > 3) <p>{items[1].secret}</p> else null}
        </main>
    )
}

@Rpc
@Public
fun orderTickets(quantity: Int): String {
    if (quantity > 20) fail(422, "Too many")
    return "Ordered: $quantity"
}
`;
const s = await serve(app('tickets', { 'ui/pages/index.lynk': PAGE }));
const p = await open(s, '/');
same(p.status, 200, 'the page is there');
check(p.html.includes('<b><!--pe:t:'), 'the server marks where state is shown', p.html);
same(p.find('main b').textContent, '2', 'state from the server');
check(/2 tickets/.test(p.find('main').textContent), 'what follows from state', p.find('main').textContent);
await p.click('#more');
same(p.text('main b'), '3', 'a handler changes state');
await p.click('#less'); await p.click('#less');
check(/1 ticket(?!s)/.test(p.find('main').textContent), 'a value computed from it follows');
await p.click('#order');
same(p.text('main p'), 'Ordered: 1', "a server function's answer");
same(p.find('input').value, 'Ordered: 1', 'an attribute follows state');
await p.type('input', 'typed');
same(p.text('main p'), 'typed', 'typing changes state');
same(p.all('ul li').map(e => e.textContent), ['One', 'Two'], 'a list of the server');
for (let i = 0; i < 3; i++) await p.click('#more');
same(p.all('ol li').map(e => e.textContent), ['One x 4', 'Two x 4'], 'a list that the browser draws');
await p.click(p.all('ol li')[1]);
same(p.text('main p'), 'Two', 'a handler in a list knows its item');
check(!p.html.includes('hush'), 'what the server ruled out is not in the page');
same(p.errors, [], 'no errors in the browser');
const no = await ask(s, '/_lyn/rpc', { method: 'POST', body: '{"fn":"orderTickets","args":[21]}', headers: { 'Content-Type': 'application/json', 'X-Lyn-Rpc': '1' } });
same([no.status, no.json?.error], [422, 'Too many'], 'fail() answers with its status');
p.close();
await s.stop();
done('core');
