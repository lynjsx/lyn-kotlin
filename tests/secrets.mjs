// What the server ruled out stays on the server: a condition that reads no state is decided there, and what only the
// other side needs is nowhere in the page. Each case is drawn for a guest and for an admin, and the whole answer is
// searched. In jsdom each case then goes through the states and must show what the server shows for them.
//   node tests/secrets.mjs [case ...]
import { app, ask, check, done, open, same, serve } from './lib.mjs';

const NEXT = '<button onClick={{ n = if (n == 2) 0 else n + 1 }}>next</button>';
const OUT = `<div>{n}<b>{v}</b>${NEXT}</div>`, NO = `<p>no${NEXT}</p>`, YES = `<p>{secret}${NEXT}</p>`;
const M = 'var m by state("")';
/** [statements, markup]. Each must show the secret to an admin for some n */
const CASES = {
  return: [`if (!admin) return <p>denied</p>`, `<div>{if (n > 0) ${YES} else ${NO}}</div>`],
  returnState: [`if (n > 0 && admin) return ${YES}`, `<div>no${NEXT}</div>`],
  returnBoth: [`if (n == 0) return ${NO}\n  if (!admin) return ${NO}`, `<div>{secret}${NEXT}</div>`],
  returnValue: [`if (n == 0) return ${NO}\n  val v = if (admin) secret else "no"`, OUT],
  value: [`val v = if (admin) secret else "no"`, OUT],
  valueNot: [`val v = if (!(!admin)) secret else "no"`, OUT],
  valueState: [`val v = if (admin && n > 0) secret else "no"`, OUT],
  valueStateBack: [`val v = if (n > 0 && admin) secret else "no"`, OUT],
  valueElse: [`val v = if (!admin || n == 0) "no" else secret`, OUT],
  and: ['', `<div>{if (admin && n > 0) ${YES} else ${NO}}</div>`],
  andBack: ['', `<div>{if (n > 0 && admin) ${YES} else ${NO}}</div>`],
  brackets: ['', `<div>{if ((n > 0) && ((admin))) ${YES} else ${NO}}</div>`],
  or: ['', `<div>{if (!admin || n == 0) ${NO} else ${YES}}</div>`],
  orBack: ['', `<div>{if (n == 0 || !admin) ${NO} else ${YES}}</div>`],
  not: ['', `<div>{if (!(!admin || n == 0)) ${YES} else ${NO}}</div>`],
  nested: ['', `<div>{if (admin) { if (n > 0) <b>{secret}</b> else null } else null}${NEXT}</div>`],
  nestedBack: ['', `<div>{if (n > 0) { if (admin) <b>{secret}</b> else null } else null}${NEXT}</div>`],
  when: ['', `<div>{when { !admin -> "no"; n > 0 -> secret; else -> "no" }}${NEXT}</div>`],
  whenBack: ['', `<div>{when { n == 0 -> "no"; admin -> secret; else -> "no" }}${NEXT}</div>`],
  whenSubject: ['', `<div>{when (role) { "admin" -> if (n > 0) secret else "no"; else -> "no" }}${NEXT}</div>`],
  whenSubjectBack: ['', `<div>{if (n > 0) { when (role) { "admin" -> secret; else -> "no" } } else "no"}${NEXT}</div>`],
  inText: ['', `<div>{"$n " + (if (admin && n > 0) secret else "no")}${NEXT}</div>`],
  template: ['', `<div>{"$n \${if (admin && n > 0) secret else "no"}"}${NEXT}</div>`],
  takeIf: ['', `<div>{if (n > 0) secretFor(admin) ?: "no" else "no"}${NEXT}</div>`],
  attribute: ['', `<div><b title={if (admin && n > 0) secret else "no"}>x</b>${NEXT}</div>`],
  attributeBack: ['', `<div>{if (n > 0 && admin) <b title={secret}>x</b> else null}${NEXT}</div>`],
  always: ['', `<div>{if (admin) <b>{secret}{n}</b> else null}${NEXT}</div>`],
  handler: [M, `<div>{n}{m}{if (admin) <u onClick={{ m = secret }}>s</u> else null}${NEXT}</div>`],
  handlerIf: [M, `<div>{n}{m}<u onClick={{ if (admin) m = secret }}>s</u>${NEXT}</div>`],
  handlerReturn: [M, `<div>{n}{m}<u onClick={{ if (!admin) return@onClick; m = secret }}>s</u>${NEXT}</div>`],
  handlerElse: [M, `<div>{n}{m}<u onClick={{ if (!admin || n == 0) m = "no" else m = secret }}>s</u>${NEXT}</div>`],
  handlerWhen: [M, `<div>{n}{m}<u onClick={{ when (role) { "admin" -> m = secret; else -> m = "no" } }}>s</u>${NEXT}</div>`],
  handlerRow: [M, `<div>{n}{m}{if (n >= 0 && admin) <p>{listOf(1, 2).map { x -> <u key={x} onClick={{ m = secret + x }}>t</u> }}</p> else null}${NEXT}</div>`],
  handlerFun: [`${M}\n  fun show() { if (admin) m = secret }`, `<div>{n}{m}<u onClick={{ show() }}>s</u>${NEXT}</div>`],
  local: [`val show = admin && n > 0`, `<div>{if (show) ${YES} else ${NO}}</div>`],
  localNot: [`val hide = !admin || n == 0`, `<div>{if (!hide) ${YES} else ${NO}}</div>`],
  localOfLocal: [`val a = admin && n > 0; val b = !a; val c = !b; val v = if (c) secret else "no"`, OUT],
  chosen: ['', `<div>{if (if (admin) n > 0 else false) ${YES} else ${NO}}</div>`],
  isTrue: [`val show = admin && n > 0; val v = if (show == true) secret else "no"`, OUT],
  role: ['', `<div>{if (role == "admin" && n > 0) secret else "no"}${NEXT}</div>`],
  user: ['', `<div>{user?.let { u -> "$n \${u.name}" } ?: "$n no"}${NEXT}</div>`],
  userIf: ['', `<div>{if (user != null) <p>{n}{user.name}</p> else <p>{n}no</p>}${NEXT}</div>`],
  object: ['', `<div>{n}{if (n > 0) <b>{person.name}</b> else null}{if (admin) secret else "no"}${NEXT}</div>`],
  list: ['', `<div>{if (n > 0) people.map { <b>{it.name}</b> } else null}{if (admin) secret else "no"}${NEXT}</div>`],
  child: ['', `<div>{if (n > 0) <Show text={if (admin) secret else "no"} /> else null}${NEXT}</div>`],
  childIf: ['', `<div>{if (n > 0 && admin) <Show text={secret} /> else null}${NEXT}</div>`],
  childState: ['', `<div>{n}{if (admin) <Show text={secret} n={n} /> else null}${NEXT}</div>`],
  permission: ['', `<div><b permission="see">{secret}{n}</b>${NEXT}</div>`],
  permissionIf: ['', `<div>{if (n > 0) <b permission="none|see">{secret}</b> else null}${NEXT}</div>`],
  permissionChild: ['', `<div><Show permission="see" text={secret} n={n} />${NEXT}</div>`],
  permissionChildIf: ['', `<div>{if (n > 0) <Show permission="see" text={secret} /> else null}${NEXT}</div>`],
  permissionVal: [`val see = isAllowed("see")`, `<div>{if (see && n > 0) ${YES} else ${NO}}</div>`],
  childServer: ['', `<div>{if (n > 0) <Mine admin={admin} /> else null}${NEXT}</div>`],
};
const SHOWS_ALWAYS = new Set(['object', 'list']);
const PAGE = (name, [vars, markup]) => `
@Page("/${name}")
fun Case_${name}(): LynNode {
  val role = Page.query("role"); val admin = role == "admin"; val secret = "hush-" + "joined"
  val user = if (admin) Person("hush-joined", "x") else null; val person = Person("ok", "hush-never"); val people = listOf(person)
  var n by state(Page.query("n", "0").toInt())
  ${vars}
  return (${markup})
}
`;
const only = process.argv.slice(2);
const names = Object.keys(CASES).filter(n => !only.length || only.includes(n));
const s = await serve(app('secrets', {
  'app/AppSetup.kt': 'package app\n\nimport dev.lyn.Permissions\nimport dev.lyn.http.LynApp\nimport dev.lyn.kotlin.Page\n\nfun configure(app: LynApp) { Permissions.resolveUsing { if (Page.query("role") == "admin") listOf("see") else emptyList() } }\n',
  'ui/pages/cases.lynk': `
data class Person(val name: String, val note: String)
fun secretFor(admin: Boolean): String? = if (admin) "hush-joined" else null
fun Show(text: String, n: Int = 0): LynNode = <i>{text}{n}</i>
fun Mine(admin: Boolean): LynNode { val s = secretFor(admin); return (<i>{s ?: "no"}</i>) }
${names.map(n => PAGE(n, CASES[n])).join('')}`,
}));
const shown = p => p.bare(p.find('[data-pe-id]'));
await Promise.all(names.map(async name => {
  const guest = [];
  for (const n of [0, 1, 2]) {
    const g = await ask(s, `/${name}?n=${n}`);
    check(g.status === 200 && !g.text.includes('hush'), `${name}: nothing for a guest (n = ${n})`, g.status + ' ' + (g.text.match(/.{0,120}hush.{0,60}/s)?.[0] || g.text.slice(0, 200)));
    guest.push(g);
  }
  for (const role of ['', 'admin']) {
    const p = await open(s, `/${name}?role=${role}&n=0`);
    let seen = false;
    for (const n of [0, 1, 2, 0]) {
      const want = await open(s, `/${name}?role=${role}&n=${n}`);
      const u = p.find('u'); // (what its handler did before is still there)
      if (!u) same(shown(p), shown(want), `${name}: ${role || 'guest'}, n = ${n}`);
      if (u) { await p.click(u); if (/hush-joined/.test(p.find('body > *').textContent)) seen = true; if (want.find('u')) await want.click('u'); same(shown(p), shown(want), `${name}: ${role || 'guest'}, handler, n = ${n}`); }
      if (/hush-joined/.test(shown(p))) seen = true;
      want.close();
      if (p.find('button')) await p.click('button');
    }
    same(p.errors, [], `${name}: no errors for ${role || 'a guest'}`);
    check(!p.html.includes('hush-never'), `${name}: a property that nothing shows isn't in the page`);
    check(seen === (role === 'admin'), `${name}: ${role ? 'an admin sees it' : 'a guest never sees it'}`);
    p.close();
  }
}));
await s.stop();
done(`secrets (${names.length} cases)`);
