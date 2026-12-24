/*
 * Lyn runtime module: kotlin. What Kotlin's library does and JavaScript's doesn't, with Kotlin's results: whole
 * numbers of 32 and 64 bits, text of a Double, == by content, order, maps whose keys keep their type. Compiled
 * browser code calls it as __kt (see src/dev/lyn/kotlin/compiler/Table.kt).
 *
 * How values are here: a list, set, array or range is an array; a map an array of [key, value]; a Pair an object with
 * first and second; an object of a data class one with its properties; an enum's constant its name; a Char a text of one;
 * a Long a number, or its digits as text where a number would round it.
 */
__lyn.extend('kotlin', ({ global, lyn, php, modules, raw }) => {
  const has = (o, k) => Object.prototype.hasOwnProperty.call(o, k);

  class KotlinError extends Error {
    constructor(name, message) { super(message === null || message === undefined ? '' : message); this.name = name; }
  }
  const error = (name, message) => new KotlinError(name, message);
  const raise = (err) => { throw err; };
  const none = (what) => raise(error('NoSuchElementException', what));
  const nat = (n) => (n >= 0 ? n : raise(error('IllegalArgumentException', 'Requested element count ' + n + ' is less than zero.')));

  // --- whole numbers
  const idiv = (a, b) => (b === 0 ? raise(error('ArithmeticException', '/ by zero')) : (a / b) | 0);
  const irem = (a, b) => (b === 0 ? raise(error('ArithmeticException', '/ by zero')) : (a % b) | 0);
  const big = (v) => BigInt(v);
  const small = (b) => { const w = BigInt.asIntN(64, b); const n = Number(w); return Number.isSafeInteger(n) ? n : w.toString(); };
  function ln(op, a, b) {
    if (typeof a === 'number' && typeof b === 'number') {
      if (op === '+' || op === '-' || op === '*') {
        const n = op === '+' ? a + b : op === '-' ? a - b : a * b;
        if (Number.isSafeInteger(n)) return n === 0 ? 0 : n;
      } else if (b !== 0) {
        const n = op === '/' ? Math.trunc(a / b) : a % b;
        return n === 0 ? 0 : n;
      }
    }
    const x = big(a);
    const y = big(b);
    if (op === '+') return small(x + y);
    if (op === '-') return small(x - y);
    if (op === '*') return small(x * y);
    if (y === 0n) raise(error('ArithmeticException', '/ by zero'));
    return small(op === '/' ? x / y : x % y);
  }
  const lcmp = (a, b) => {
    if (typeof a === 'number' && typeof b === 'number') return a < b ? -1 : a > b ? 1 : 0;
    const x = big(a);
    const y = big(b);
    return x < y ? -1 : x > y ? 1 : 0;
  };
  const labs = (a) => (lcmp(a, 0) < 0 ? ln('-', 0, a) : a);
  const l2i = (a) => Number(BigInt.asIntN(32, big(a)));
  const d2i = (d) => (Number.isNaN(d) ? 0 : d >= 2147483647 ? 2147483647 : d <= -2147483648 ? -2147483648 : Math.trunc(d) | 0);
  const d2l = (d) => (Number.isNaN(d) ? 0 : d >= 9223372036854775807 ? '9223372036854775807' : d <= -9223372036854775808 ? '-9223372036854775808' : small(BigInt(Math.trunc(d))));
  const round = (d) => (Number.isNaN(d) ? raise(error('IllegalArgumentException', 'Cannot round NaN value.')) : d2i(Math.floor(d + 0.5)));
  const roundL = (d) => (Number.isNaN(d) ? raise(error('IllegalArgumentException', 'Cannot round NaN value.')) : d2l(Math.floor(d + 0.5)));
  const rint = (d) => { const f = Math.floor(d); const r = d - f; return r < 0.5 ? f : r > 0.5 ? f + 1 : f % 2 === 0 ? f : f + 1; };
  const radix = (n, r) => (r === undefined ? String(n) : n.toString(r));

  /** A Double as Kotlin writes it: 3.0, 0.1, 1.0E10. */
  function d(v) {
    if (v === null || v === undefined) return 'null';
    if (typeof v === 'string') return v; // NaN and Infinity, which JSON has as text
    if (Number.isNaN(v)) return 'NaN';
    if (v === Infinity) return 'Infinity';
    if (v === -Infinity) return '-Infinity';
    if (v === 0) return Object.is(v, -0) ? '-0.0' : '0.0';
    const a = Math.abs(v);
    if (a >= 1e-3 && a < 1e7) { const s = String(v); return s.includes('.') ? s : s + '.0'; }
    const [m, e] = v.toExponential().split('e');
    return (m.includes('.') ? m : m + '.0') + 'E' + Number(e);
  }
  const show = (v) => (v === null || v === undefined ? null : d(v));

  // --- text
  const SPACE = /[\s\u001c-\u001f\u0085]/;
  const isSpace = (c) => c !== '\ufeff' && SPACE.test(c);
  const blank = (s) => { if (s === null || s === undefined) return true; for (const c of s) if (!isSpace(c)) return false; return true; };
  const trimStart = (s) => { let i = 0; while (i < s.length && isSpace(s[i])) i++; return s.slice(i); };
  const trimEnd = (s) => { let i = s.length; while (i > 0 && isSpace(s[i - 1])) i--; return s.slice(0, i); };
  const fold = (s, no) => (no ? s.toUpperCase().toLowerCase() : s);
  const starts = (s, x, no) => fold(s, no).startsWith(fold(x, no));
  const ends = (s, x, no) => fold(s, no).endsWith(fold(x, no));
  const hasText = (s, x, no) => fold(s, no).includes(fold(x, no));
  const indexOf = (s, x, from, no) => fold(s, no).indexOf(fold(x, no), from || 0);
  const outside = (s, i) => raise(error('StringIndexOutOfBoundsException', 'index ' + i + ', length ' + s.length));
  const charAt = (s, i) => (i >= 0 && i < s.length ? s[i] : outside(s, i));
  const sub = (s, a, b) => {
    if (Array.isArray(a)) return a.length === 0 ? '' : s.slice(a[0], a[a.length - 1] + 1);
    const to = b === undefined ? s.length : b;
    if (a < 0 || to > s.length || a > to) raise(error('StringIndexOutOfBoundsException', 'begin ' + a + ', end ' + to + ', length ' + s.length));
    return s.slice(a, to);
  };
  const cut = (last, after) => (s, x, or) => {
    const i = last ? s.lastIndexOf(x) : s.indexOf(x);
    if (i < 0) return or === undefined ? s : or;
    return after ? s.slice(i + x.length) : s.slice(0, i);
  };
  const quote = (x) => x.replace(/[\\^$.*+?()[\]{}|]/g, '\\$&');
  const replace = (s, a, b, no) => (no ? s.replace(new RegExp(quote(a), 'gi'), () => b) : s.split(a).join(b));
  function split(s, by, no, limit) {
    const list = Array.isArray(by) ? by : [by];
    if (typeof no === 'number') { limit = no; no = false; }
    const out = [];
    let from = 0;
    const text = fold(s, no);
    for (let i = 0; i <= s.length && !(limit > 0 && out.length === limit - 1);) {
      const x = list.find((y) => (y === '' ? i > from : true) && text.startsWith(fold(y, no), i));
      if (x === undefined || (i >= s.length && x !== '')) { i++; continue; }
      if (x === '') { if (out.length === 0) out.push(''); out.push(s.slice(from, i)); from = i; i++; continue; }
      out.push(s.slice(from, i));
      i += x.length;
      from = i;
    }
    out.push(s.slice(from));
    return out;
  }
  const padStart = (s, n, c) => { let r = s; const p = c || ' '; while (r.length < n) r = p + r; return r; };
  const padEnd = (s, n, c) => { let r = s; const p = c || ' '; while (r.length < n) r += p; return r; };
  const noPrefix = (s, x) => (s.startsWith(x) ? s.slice(x.length) : s);
  const noSuffix = (s, x) => (s.endsWith(x) ? s.slice(0, s.length - x.length) : s);
  const noSurround = (s, x) => (s.length >= 2 * x.length && s.startsWith(x) && s.endsWith(x) ? s.slice(x.length, s.length - x.length) : s);
  const firstChar = (s, f) => (s === '' ? s : f(s[0]) + s.slice(1));
  const scmp = (a, b, no) => { const x = fold(a, no); const y = fold(b, no); return x < y ? -1 : x > y ? 1 : 0; };
  const seq = (a, b, no) => (a === null || b === null || a === undefined || b === undefined ? (a ?? null) === (b ?? null) : fold(a, no) === fold(b, no));
  const INT = /^[+-]?\d+$/;
  const toLongOrNull = (s) => {
    if (s === null || s === undefined || !INT.test(s)) return null;
    const b = BigInt(s[0] === '+' ? s.slice(1) : s);
    return b === BigInt.asIntN(64, b) ? small(b) : null;
  };
  const toIntOrNull = (s) => { const n = toLongOrNull(s); return typeof n === 'number' && n === (n | 0) ? n | 0 : null; };
  const bad = (s) => raise(error('NumberFormatException', 'For input string: "' + s + '"'));
  const toInt = (s) => { const n = toIntOrNull(s); return n === null ? bad(s) : n; };
  const toLong = (s) => { const n = toLongOrNull(s); return n === null ? bad(s) : n; };
  const toDoubleOrNull = (s) => {
    if (s === null || s === undefined) return null;
    const t = trimStart(trimEnd(s));
    if (/^[+-]?(\d+\.?\d*|\.\d+)([eE][+-]?\d+)?[dDfF]?$/.test(t)) return Number(t.replace(/[dDfF]$/, ''));
    return t === 'NaN' ? NaN : /^[+-]?Infinity$/.test(t) ? Number(t) : null;
  };
  const toDouble = (s) => { const n = toDoubleOrNull(s); return n === null ? bad(s) : n; };
  const strictBoolean = (s) => (s === 'true' ? true : s === 'false' ? false : null);
  const digit = (c) => (/^[0-9]$/.test(c) ? Number(c) : raise(error('IllegalArgumentException', 'Char ' + c + ' is not a decimal digit')));
  const one = (c, up) => (up.length === 1 ? up : c);
  function trimIndent(s) {
    const lines = s.split(/\r\n|\n|\r/);
    let min = Infinity;
    for (const l of lines) if (!blank(l)) min = Math.min(min, l.length - trimStart(l).length);
    if (min === Infinity) min = 0;
    if (lines.length > 0 && blank(lines[0])) lines.shift();
    if (lines.length > 0 && blank(lines[lines.length - 1])) lines.pop();
    return lines.map((l) => l.slice(min)).join('\n');
  }

  // --- by content
  function eq(a, b) {
    if (a === b) return true;
    if (a === null || a === undefined || b === null || b === undefined) return (a ?? null) === (b ?? null);
    if (typeof a !== 'object' || typeof b !== 'object') return typeof a === 'number' && Number.isNaN(a) && Number.isNaN(b);
    if (Array.isArray(a) !== Array.isArray(b)) return false;
    if (Array.isArray(a)) return a.length === b.length && a.every((x, i) => eq(x, b[i]));
    const k = Object.keys(a);
    return k.length === Object.keys(b).length && k.every((x) => has(b, x) && eq(a[x], b[x]));
  }
  const seteq = (a, b) => (a === null || b === null ? a === b : a.length === b.length && a.every((x) => index(b, x) >= 0));
  const meq = (a, b) => (a === null || b === null ? a === b : a.length === b.length && a.every((x) => { const i = mindex(b, x[0]); return i >= 0 && eq(b[i][1], x[1]); }));
  const plain = (x) => x === null || (typeof x !== 'object' && typeof x !== 'undefined');
  function index(list, x) {
    if (plain(x)) return Number.isNaN(x) ? list.findIndex(Number.isNaN) : list.indexOf(x);
    return list.findIndex((y) => eq(x, y));
  }
  function lastIndex(list, x) { for (let i = list.length - 1; i >= 0; i--) if (eq(list[i], x)) return i; return -1; }
  function distinct(list, by) {
    const seen = new Set();
    const others = [];
    const out = [];
    for (const x of list) {
      const k = by ? by(x) : x;
      if (plain(k)) { if (seen.has(k)) continue; seen.add(k); } else { if (index(others, k) >= 0) continue; others.push(k); }
      out.push(x);
    }
    return out;
  }

  // --- order
  const order = (a, b) => (a === b ? 0 : a === null || a === undefined ? -1 : b === null || b === undefined ? 1 : a < b ? -1 : 1);
  const dcmp = (a, b) => (a === null || b === null ? order(a, b) : a < b ? -1 : a > b ? 1 : Object.is(a, b) ? 0 : Number.isNaN(a) ? (Number.isNaN(b) ? 0 : 1) : Number.isNaN(b) ? -1 : Object.is(a, -0) ? -1 : Object.is(b, -0) ? 1 : 0);
  const by = (names) => (a, b) => names.indexOf(a) - names.indexOf(b);
  /** compareBy and its like: the first of them that sees a difference decides. */
  const byAll = (...all) => (a, b) => { for (const f of all) { const c = f(a, b); if (c !== 0) return c; } return 0; };
  const key = (f, cmp, down) => (a, b) => (down ? cmp(f(b), f(a)) : cmp(f(a), f(b)));
  const sorted = (list, cmp, down) => list.slice().sort(down ? (a, b) => cmp(b, a) : cmp);
  const sortedBy = (list, f, cmp, down) => list.map((x) => [f(x), x]).sort(down ? (a, b) => cmp(b[0], a[0]) : (a, b) => cmp(a[0], b[0])).map((x) => x[1]);
  function best(list, f, cmp, sign) {
    if (list.length === 0) return null;
    let b = list[0];
    let kb = f ? f(b) : b;
    for (let i = 1; i < list.length; i++) {
      const k = f ? f(list[i]) : list[i];
      if (cmp(k, kb) * sign > 0) { b = list[i]; kb = k; }
    }
    return b;
  }
  const sure = (x) => (x === null || x === undefined ? raise(error('NullPointerException', '')) : x);
  const maxOf = (list, k) => { const l = list.filter((x) => x !== undefined); return k === 'J' ? best(l, null, lcmp, 1) : Math.max(...l); };
  const minOf = (list, k) => { const l = list.filter((x) => x !== undefined); return k === 'J' ? best(l, null, lcmp, -1) : Math.min(...l); };
  const clamp = (x, a, b) => { if (Array.isArray(a)) { b = a[a.length - 1]; a = a[0]; } return lcmpAny(x, a) < 0 ? a : lcmpAny(x, b) > 0 ? b : x; };
  const lcmpAny = (a, b) => (typeof a === 'string' && INT.test(a) ? lcmp(a, b) : order(a, b));
  const abs = (x, k) => (k === 'J' ? labs(x) : k === 'I' ? Math.abs(x) | 0 : Math.abs(x));

  // --- lists
  const at = (list, i) => (i >= 0 && i < list.length ? list[i] : raise(error('IndexOutOfBoundsException', 'Index ' + i + ' out of bounds for length ' + list.length)));
  const range = (a, b) => { const out = []; for (let i = a; i <= b; i++) out.push(i); return out; };
  const down = (a, b) => { const out = []; for (let i = a; i >= b; i--) out.push(i); return out; };
  const step = (list, n) => (n > 0 ? list.filter((_, i) => i % n === 0) : raise(error('IllegalArgumentException', 'Step must be positive, was: ' + n + '.')));
  const chars = (a, b) => range(a.charCodeAt(0), b.charCodeAt(0)).map((c) => String.fromCharCode(c));
  const within = (x, a, b, open) => x >= a && (open ? x < b : x <= b);
  const first = (list, f) => { for (const x of list) if (!f || f(x)) return x; return none(f ? 'Collection contains no element matching the predicate.' : 'List is empty.'); };
  const firstOrNull = (list, f) => { for (const x of list) if (!f || f(x)) return x; return null; };
  const lastOrNull = (list, f) => { for (let i = list.length - 1; i >= 0; i--) if (!f || f(list[i])) return list[i]; return null; };
  const last = (list, f) => { for (let i = list.length - 1; i >= 0; i--) if (!f || f(list[i])) return list[i]; return none(f ? 'List contains no element matching the predicate.' : 'List is empty.'); };
  const singleOrNull = (list, f) => { const l = f ? list.filter((x) => f(x)) : list; return l.length === 1 ? l[0] : null; };
  const single = (list, f) => { const l = f ? list.filter((x) => f(x)) : list; return l.length === 1 ? l[0] : l.length ? raise(error('IllegalArgumentException', 'List has more than one element.')) : none('List is empty.'); };
  const any = (list, f) => (f ? list.some((x) => f(x)) : list.length > 0);
  const count = (list, f) => (f ? list.filter((x) => f(x)).length : list.length);
  function sumOf(list, f, kind) {
    let n = 0;
    for (const x of list) n = kind === 'J' ? ln('+', n, f(x)) : kind === 'I' ? (n + f(x)) | 0 : n + Number(f(x));
    return n;
  }
  const average = (list) => { let n = 0; for (const x of list) n += Number(x); return list.length ? n / list.length : NaN; };
  const takeWhile = (list, f) => { const i = list.findIndex((x) => !f(x)); return i < 0 ? list.slice() : list.slice(0, i); };
  const dropWhile = (list, f) => { const i = list.findIndex((x) => !f(x)); return i < 0 ? [] : list.slice(i); };
  const zip = (a, b, f) => { const out = []; for (let i = 0; i < a.length && i < b.length; i++) out.push(f ? f(a[i], b[i]) : { first: a[i], second: b[i] }); return out; };
  const chunked = (list, n) => { if (n < 1) throw error('size ' + n + ' must be greater than zero.', 'IllegalArgumentException'); const out = []; for (let i = 0; i < list.length; i += n) out.push(list.slice(i, i + n)); return out; };
  const windowed = (list, n, by_, partial) => { const out = []; const s = by_ || 1; for (let i = 0; i < list.length && (partial || i + n <= list.length); i += s) out.push(list.slice(i, i + n)); return out; };
  const minus = (list, x) => { const i = index(list, x); return i < 0 ? list.slice() : list.slice(0, i).concat(list.slice(i + 1)); };
  function join(list, sep, before, after, limit, more, f) {
    const l = limit >= 0 && limit < list.length ? list.slice(0, limit).map(f).concat([more === undefined ? '...' : more]) : list.map((x) => f(x));
    return (before || '') + l.join(sep === undefined ? ', ' : sep) + (after || '');
  }
  const foldl = (list, start, f) => { let a = start; for (const x of list) a = f(a, x); return a; };
  const runningFold = (list, start, f) => { const out = [start]; for (const x of list) out.push(f(out[out.length - 1], x)); return out; };
  const reduce = (list, f) => (list.length ? foldl(list.slice(1), list[0], f) : raise(error('UnsupportedOperationException', "Empty collection can't be reduced.")));
  const subList = (list, a, b) => (a >= 0 && b <= list.length && a <= b ? list.slice(a, b) : raise(error('IndexOutOfBoundsException', 'fromIndex: ' + a + ', toIndex: ' + b + ', size: ' + list.length)));
  // One argument of listOf(...) is an array of them all; without one there is none
  const list = (x) => (x === undefined ? [] : Array.isArray(x) ? x : [x]);

  // --- maps: arrays of [key, value]
  const mindex = (m, k) => (plain(k) ? m.findIndex((x) => x[0] === k) : m.findIndex((x) => eq(x[0], k)));
  const mget = (m, k) => { const i = mindex(m, k); return i < 0 ? null : m[i][1]; };
  const mgetOr = (m, k, f) => { const i = mindex(m, k); return i < 0 || m[i][1] === null ? f() : m[i][1]; };
  const mgetSure = (m, k) => { const i = mindex(m, k); return i < 0 ? none('Key ' + k + ' is missing in the map.') : m[i][1]; };
  function mplus(m, more) {
    const out = m.map((x) => [x[0], x[1]]);
    for (const [k, v] of more) { const i = mindex(out, k); if (i < 0) out.push([k, v]); else out[i] = [k, v]; }
    return out;
  }
  const map = (pairs) => mplus([], list(pairs).map((x) => [x.first, x.second]));
  const associate = (l, f) => mplus([], l.map((x) => { const p = f(x); return [p.first, p.second]; }));
  const associateBy = (l, f, g) => mplus([], l.map((x) => [f(x), g ? g(x) : x]));
  const associateWith = (l, f) => mplus([], l.map((x) => [x, f(x)]));
  function groupBy(l, f, g) {
    const out = [];
    for (const x of l) { const k = f(x); const i = mindex(out, k); const v = g ? g(x) : x; if (i < 0) out.push([k, [v]]); else out[i][1].push(v); }
    return out;
  }

  // --- changing them (in handlers)
  const add = (l, a, b) => { if (b === undefined) l.push(a); else l.splice(a, 0, b); return true; };
  const sadd = (l, more) => { const n = l.length; for (const x of more) if (index(l, x) < 0) l.push(x); return l.length > n; };
  const remove = (l, x) => { const i = index(l, x); if (i < 0) return false; l.splice(i, 1); return true; };
  const removeAt = (l, i) => { const x = at(l, i); l.splice(i, 1); return x; };
  const into = (l, next) => { l.splice(0, l.length, ...next); };
  const removeIf = (l, f) => { const next = l.filter((x) => !(typeof f === 'function' ? f(x) : index(f, x) >= 0)); const some = next.length < l.length; if (some) into(l, next); return some; };
  const set = (l, i, x) => { const old = at(l, i); l[i] = x; return old; };
  const mset = (m, k, v) => { const i = mindex(m, k); if (i < 0) { m.push([k, v]); return null; } const old = m[i][1]; m[i] = [k, v]; return old; };
  const mremove = (m, k) => { const i = mindex(m, k); if (i < 0) return null; const old = m[i][1]; m.splice(i, 1); return old; };

  // --- objects
  const copy = (x, changes) => Object.assign({}, x, changes);
  const put = (x, f) => f(x);
  const orNull = (x, f) => (x === null || x === undefined ? 'null' : f(x));
  const also = (x, f) => { f(x); return x; };
  const takeIf = (x, f, yes) => (f(x) === yes ? x : null);
  /** A map as the object that style={...} and class={...} read. */
  const object = (m) => (Array.isArray(m) ? Object.fromEntries(m.map((x) => [String(x[0]), typeof x[1] === 'number' ? x[1] : x[1]])) : m);

  // --- with server functions in between
  const wait = {
    map: async (l, f) => { const out = []; for (const x of l) out.push(await f(x)); return out; },
    filter: async (l, f) => { const out = []; for (const x of l) if (await f(x)) out.push(x); return out; },
    any: async (l, f) => { for (const x of l) if (await f(x)) return true; return false; },
    all: async (l, f) => { for (const x of l) if (!await f(x)) return false; return true; },
    none: async (l, f) => !(await wait.any(l, f)),
    find: async (l, f) => { for (const x of l) if (await f(x)) return x; return null; }
  };
  const aalso = async (x, f) => { await f(x); return x; };
  const atakeIf = async (x, f, yes) => ((await f(x)) === yes ? x : null);

  // --- HTML that the server made or that is trusted: { $h: '<b>...</b>' }
  const nodes = new WeakMap();
  function node(v) {
    if (v === null || v === undefined || typeof v !== 'object') return v;
    if (Array.isArray(v)) return v.map(node);
    if (!has(v, '$h')) return v;
    const key = raw(v);
    let made = nodes.get(key);
    if (!made) {
      const t = document.createElement('template');
      t.innerHTML = v.$h;
      made = Array.from(t.content.childNodes);
      nodes.set(key, made);
      if (v.$h.includes('data-pe-id')) queueMicrotask(() => lyn.hydrateAll());
    }
    return made;
  }
  const html = (v) => (v === null || v === undefined ? '' : v.$h);

  // --- errors
  /** The problems by field in what the server answered. */
  const problems = (e) => { const d = e.data; return (d && (d.errors || (d.data && d.data.errors))) || null; };
  const KINDS = { HttpError: (e) => typeof e.status === 'number', ValidationError: (e) => problems(e) !== null };
  const isA = (e, name) => (KINDS[name] ? KINDS[name](e) : e instanceof KotlinError ? e.name === name || (name === 'NoSuchElementException' && e.name === name) : false);
  const fail = (message, status) => { const e = new KotlinError('HttpError', message); if (status !== undefined) e.status = status; raise(e); };
  const fieldErrors = (e) => {
    const f = problems(e) || {};
    return Object.keys(f).map((k) => [k, String(Array.isArray(f[k]) ? f[k][0] : f[k])]);
  };

  // --- call(): JSON as Kotlin's values and back. A type is "s" text, "i" Int, "n" number, "b" Boolean, "*" anything
  // simple, ["?", type] or null, ["l", items], ["m", values], ["e", constants] or { property: type }
  const convert = (v, t, back, at) => {
    const no = () => { throw new TypeError((back ? 'run() can\'t send this: ' : 'The answer of call() isn\'t what was expected: ') + (at || 'the value') + ' is ' + (v === undefined ? 'missing' : v === null ? 'null' : Array.isArray(v) ? 'a list' : typeof v)); };
    if (t[0] === '?') return v === null || v === undefined ? null : convert(v, t[1], back, at);
    if (t === 's') return typeof v === 'string' ? v : no();
    if (t === 'i') return Number.isInteger(v) ? v : no();
    if (t === 'n') return typeof v === 'number' || (typeof v === 'string' && /^-?\d+$/.test(v)) ? v : no();
    if (t === 'b') return typeof v === 'boolean' ? v : no();
    if (t === '*') return v === null || typeof v !== 'object' ? (v === undefined ? no() : v) : no();
    if (t[0] === 'e') return t[1].includes(v) ? v : no();
    if (v === null || typeof v !== 'object') return no();
    if (t[0] === 'l') return Array.isArray(v) ? v.map((x, i) => convert(x, t[1], back, (at || '') + '[' + i + ']')) : no();
    if (t[0] === 'm') {
      if (back) return Object.fromEntries(v.map((x) => [x[0], convert(x[1], t[1], back, x[0])]));
      return Array.isArray(v) ? (v.length ? no() : []) : Object.keys(v).map((k) => [k, convert(v[k], t[1], back, k)]);
    }
    if (t[0] === 'o') return Object.fromEntries(v.map((x) => [x[0], convert(x[1], t[1][x[0]], back, x[0])])); // a map with known keys
    if (Array.isArray(v)) return no();
    const out = {};
    for (const k of Object.keys(t)) out[k] = convert(v[k], t[k], back, (at ? at + '.' : '') + k);
    return out;
  };
  const answers = new WeakMap();
  /** An answer as the Kotlin type; null, and a line in the console, when it is something else. */
  const typed = (v, t) => {
    if (v === null || v === undefined) return null;
    const key = typeof v === 'object' ? raw(v) : v;
    if (typeof key === 'object' && answers.has(key)) return answers.get(key);
    let out = null;
    try { out = convert(key, t, false, ''); } catch (e) { console.error('[Lyn] ' + e.message); }
    if (typeof key === 'object') answers.set(key, out);
    return out;
  };
  const outgoing = (v, t) => convert(v && typeof v === 'object' ? raw(v) : v, t, true, '');

  // --- the page
  const mounted = (el) => ({ type: 'mount', target: el, currentTarget: el, preventDefault() {}, stopPropagation() {} });
  const form = (e) => {
    const f = e.target && e.target.closest ? e.target.closest('form') : null;
    if (!f) return [];
    const out = [];
    for (const [k, v] of new FormData(f)) if (typeof v === 'string') { const i = mindex(out, k); if (i < 0) out.push([k, v]); else out[i][1] = v; }
    return out;
  };
  const drag = (e, text) => { if (e.dataTransfer) { e.dataTransfer.setData('text/plain', text); e.dataTransfer.effectAllowed = 'move'; } };
  const dragged = (e) => (e.dataTransfer ? e.dataTransfer.getData('text/plain') : '');
  const go = (path, reload) => {
    const to = new URL(path, window.location.href);
    if (to.origin !== window.location.origin) { console.error('[Lyn] Browser.navigate() stays on this site, and doesn\'t go to ' + to.origin); return; }
    if (lyn.navigate && !reload) lyn.navigate(path); else window.location.assign(to.href);
  };
  const focus = (id) => { queueMicrotask(() => { const x = document.getElementById(id); if (x) x.focus(); }); };
  const copyText = (t) => { if (navigator.clipboard) navigator.clipboard.writeText(t).catch(() => {}); };
  const kept = (f) => { try { return f(window.localStorage); } catch (_) { return null; } };

  const kt = {
    error, raise, nat, idiv, irem, ln, lcmp, labs, l2i, d2i, d2l, round, roundL, rint, radix, d, show, blank, trimStart, trimEnd, trim: (s) => trimStart(trimEnd(s)),
    starts, ends, has: hasText, indexOf, charAt, sub, before: cut(false, false), after: cut(false, true), beforeLast: cut(true, false), afterLast: cut(true, true),
    replace, split, padStart, padEnd, noPrefix, noSuffix, noSurround, firstChar, scmp, seq, toLongOrNull, toIntOrNull, toInt, toLong, toDoubleOrNull, toDouble, strictBoolean, digit,
    upChar: (c) => one(c, c.toUpperCase()), lowChar: (c) => one(c, c.toLowerCase()), trimIndent, eq, seteq, meq, index, lastIndex, distinct, order, cmp: order, dcmp, by, byAll, key, sorted, sortedBy, best, sure,
    maxOf, minOf, max2: (a, b, k) => maxOf([a, b], k), min2: (a, b, k) => minOf([a, b], k), clamp, abs, at, range, down, step, chars, within, first, firstOrNull, last, lastOrNull, single, singleOrNull,
    any, count, sumOf, average, takeWhile, dropWhile, zip, zipNext: (l, f) => zip(l, l.slice(1), f), chunked, windowed, minus, join, fold: foldl, runningFold, reduce, subList, list,
    mapIndexed: (l, f) => l.map((x, i) => f(i, x)), filterIndexed: (l, f) => l.filter((x, i) => f(i, x)), filterNot: (l, f) => l.filter((x) => !f(x)), onEach: (l, f) => { l.forEach((x) => f(x)); return l; },
    indexOfLast: (l, f) => { for (let i = l.length - 1; i >= 0; i--) if (f(l[i])) return i; return -1; }, partition: (l, f) => ({ first: l.filter((x) => f(x)), second: l.filter((x) => !f(x)) }),
    map: (l, f) => Array.isArray(l) && f ? l.map((x) => f(x)) : map(l), mindex, mget, mgetOr, mgetSure, mplus, associate, associateBy, associateWith, groupBy,
    add, sadd, addAll: (l, more) => { l.push(...more); return more.length > 0; }, remove, removeAt, removeIf, into, set, mset, mremove,
    copy, put, orNull, also, takeIf, object, wait, aalso, atakeIf, node, html, isA, fail, fieldErrors, typed, outgoing,
    el: (x) => x, mounted, form, drag, dragged, go, focus, copyText,
    load: (k) => kept((s) => s.getItem(k)), save: (k, v) => { kept((s) => s.setItem(k, v)); }, forget: (k) => { kept((s) => s.removeItem(k)); }
  };
  global.__kt = kt;
  return kt;
});
