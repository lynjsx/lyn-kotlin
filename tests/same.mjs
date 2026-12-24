// What the server draws and what the browser draws must be the same HTML. The whole part goes away and comes back:
// after two clicks every expression in it was worked out by the browser.
//   node tests/same.mjs [part of an expression]
import { app, check, done, open, same, serve } from './lib.mjs';

// The names are state: see STATE. Text, numbers, lists and maps as Kotlin has them
const TEXT = [
  'sizes', 'sizes.map { it.lowercase() }', 'prices["M"]', 'half', 'mapOf<String, Int>().ifEmpty { prices }.size', 'prices.ifEmpty { mapOf("X" to 1) }.size',
  'text', 'empty', 'n', 'dec', 'neg', 'big', 'none', 'c', 'mood', 'n + 1', 'n * n', 'n - 100', 'n / 2', '-7 / 2', '-7 % 3', 'n % 4', '-n', 'MAX + 1', 'MAX * 2', 'MAX * MAX', 'MIN - 1', 'n * dec', 'dec / 2', '7.0 / 2', '1.0', '2.50', '0.1 + 0.2', '1e21', '1e7', '12345678.9',
  '0.000001', '1.0 / 0', '0.0 / 0', '-1.0 / 0', '100.0 * 3', 'n.toDouble()', 'dec.toInt()', '(-2.7).toInt()', '1e12.toInt()', 'big + 1', 'big * big', 'huge + 1', 'huge * 2', 'huge / 10', 'huge % 7', '-huge', 'huge.toInt()', 'n.toLong() * 3000000000L', '5L / 2', '-5L / 2', '-5L % 3', 'huge.toString().length',
  'n shl 3', '-n shr 1', '-n ushr 28', 'n and 3', 'n or 8', 'n xor 5', 'n.inv()', 'c + 1', "c - 'a'", 'c.code', 'c.isLetter()', 'c.uppercaseChar()', "'7'.digitToInt() + 1", '97.toChar()', 'n.toString(2)', '255.toString(16)',
  '"$n and $dec"', '"$none"', '"${list}"', '"${map}"', '"${item}"', '"${item.price}"', '"$mood"', '"$c$n"', '"${n + 1}${dec * 2}"', '"${big}"', '"${huge}"', '"" + n + text', 'text + dec', '"${n to text}"', '"${listOf(1.0, 2.5)}"', '"${listOf(null, 1)}"', '"""a"b"""',
  'if (n == 7) "yes" else "no"', 'if (n != 7) 1 else 2', 'if (text == "Tea & <b>cup</b>") "same" else "other"', 'if (n > 3 && dec < 5) 1 else 2', 'if (n == 1 || n == 7) 1 else 2', 'if (!(n == 7)) 1 else 2', 'if ("b" > "a") 1 else 2', 'if ("10" < "9") 1 else 2', 'if (n in 1..7) "in" else "out"', 'if (n in 1 until 7) "in" else "out"', 'if (n !in 1..7) "out" else "in"', "if (c in 'a'..'z') 1 else 2", 'if (dec in 1.0..3.0) 1 else 2', 'if (list == listOf(3, 1, 2)) "eq" else "ne"', 'if (item == Item(1, "<a>", 2.5)) "eq" else "ne"', 'if (item == item.copy(id = 2)) "eq" else "ne"', 'if (map == mapOf("x" to 1)) "eq" else "ne"', 'if (none == null) "null" else "some"', 'if (0.0 == -0.0) 1 else 2', 'if (big == 123456789012345L) 1 else 2', 'if (huge > big) 1 else 2', 'if (mood == Mood.GOOD) 1 else 2', 'if (mood < Mood.BAD) 1 else 2',
  'when (n) { 1, 2 -> "low"; in 3..8 -> "mid"; else -> "high" }', 'when { n > 100 -> "a"; text.isEmpty() -> "b"; else -> "c" }', 'when (mood) { Mood.GOOD -> "g"; Mood.BAD -> "b" }', 'when (val x = n * 2) { 14 -> "x$x"; else -> "?" }',
  'none ?: "none"', 'none?.length ?: -1', 'some?.length ?: -1', 'none?.uppercase()', 'some?.uppercase()?.lowercase()', 'some!!.length', 'none.orEmpty()', 'none.isNullOrEmpty()', 'some.isNullOrBlank()', 'some?.let { it + "!" }', 'none?.let { "x" } ?: "y"', 'some?.takeIf { it.length > 2 } ?: "short"',
  'text.length', 'text.uppercase()', 'text.lowercase()', 'text.substring(2, 5)', 'text.substring(4)', 'text[0]', 'text.first()', 'text.last()', 'text.indexOf("cup")', 'text.indexOf("zz")', 'text.lastIndexOf("b")', 'text.contains("CUP", ignoreCase = true)', '"cup" in text', 'text.startsWith("Tea")', 'text.endsWith("x")', 'text.replace("cup", "mug")', 'text.replace("$", "x")', 'text.split(" ").size', '"a,b,,c".split(",").joinToString("|")', '"a, b;c".split(", ", ";").joinToString("|")', '"a,b,c".split(",", limit = 2).joinToString("|")', 'text.take(3)', 'text.drop(3)', 'text.takeLast(2)', 'text.dropLast(2)', '"  a b ".trim() + "|"', '"  a ".trimStart() + "|"', '"  a ".trimEnd() + "|"', '"7".padStart(3, \'0\')', '"7".padEnd(3) + "|"', '"ab".repeat(3)', 'text.reversed()', 'utf.length', 'utf.uppercase()', 'utf.take(4)', '"\\u00a0x\\t".isBlank()', '"\\u2003 ".isBlank()', '"\\ufeff".isBlank()', '"a-b-c".substringBefore("-")', '"a-b-c".substringAfter("-")', '"a-b-c".substringBeforeLast("-")', '"a-b-c".substringAfterLast("-")', '"abc".substringAfter("x")', '"abc".substringAfter("x", "none")', '"[a]".removeSurrounding("[", "]")', '"pre-x".removePrefix("pre-")', '"x.kt".removeSuffix(".kt")', 'text.replaceFirstChar { it.lowercaseChar() }', '"ab".compareTo("b")', '"a".equals("A", ignoreCase = true)', 'text.count { it == \'b\' }', 'text.filter { it.isLetter() }', 'text.any { it.isDigit() }', '"line1\\nline2".lines().size', '"a b c".split(" ").map { it.uppercase() }.joinToString("")', '"abc".toList().size', '"straße".uppercase()', '"Tea".toCharArray().size', '"abc".getOrNull(9) ?: "-"',
  '"12".toInt() + 1', '"x".toIntOrNull() ?: -1', '"99999999999".toIntOrNull() ?: -1', '" 7".toIntOrNull() ?: -1', '"+7".toIntOrNull() ?: -1', '"9999999999".toLong() + 1', '"2.5".toDouble() * 2', '"".toDoubleOrNull() ?: 1.5', '"1e3".toDouble()', '"abc".toDoubleOrNull() ?: 0.0', '"true".toBoolean()', '"yes".toBoolean()',
  'list.size', 'list[1]', 'list.first()', 'list.last()', 'list.getOrNull(9) ?: "-"', 'list.sum()', 'list.max()', 'list.min()', 'list.average()', 'list.sorted().joinToString()', 'list.sortedDescending().joinToString("-")', 'list.reversed().joinToString(",")', 'list.map { it * 2 }.joinToString()', 'list.filter { it > 1 }.joinToString()', 'list.filterNot { it > 1 }.joinToString()', 'list.any { it > 2 }', 'list.all { it > 2 }', 'list.none { it > 5 }', 'list.count { it > 1 }', 'list.indexOf(2)', '2 in list', 'list.contains(9)', 'list.find { it > 5 } ?: "none"', 'list.firstOrNull { it < 3 }', 'list.lastOrNull { it > 1 }', 'list.indexOfFirst { it == 2 }', '(list + 9).joinToString()', '(list + listOf(8, 9)).joinToString()', '(list - 1).joinToString()', '(list - listOf(1, 2)).joinToString()', 'list.take(2).joinToString()', 'list.drop(1).joinToString()', 'list.takeLast(1).joinToString()', 'list.dropLast(1).joinToString()', 'list.takeWhile { it > 2 }.joinToString()', 'list.dropWhile { it > 2 }.joinToString()', 'list.chunked(2).size', 'text.chunked(3).joinToString("|")', 'list.windowed(2).joinToString()', 'list.zip(rows).size', 'list.zipWithNext { a, b -> a - b }.joinToString()', 'list.fold(10) { a, b -> a + b }', 'list.reduce { a, b -> a * b }', 'list.mapIndexed { i, x -> i * x }.joinToString()', 'list.isEmpty()', 'list.isNotEmpty()', 'list.joinToString(prefix = "[", postfix = "]") { "<$it>" }', 'list.joinToString(limit = 2)', 'list.partition { it > 1 }.first.joinToString()', 'list.distinct().size', 'listOf(1, 1, 2).distinct().joinToString()', 'listOf(1, 1, 2).toSet().size', 'list.slice(0..1).joinToString()', 'list.subList(1, 3).joinToString()', 'list.lastIndex', 'list.indices.joinToString()', 'list.sumOf { it * 1.5 }', 'list.sumOf { it }', 'list.maxOf { it * 2 }', 'list.minByOrNull { -it }', 'list.maxByOrNull { -it } ?: 0', 'list.flatMap { listOf(it, it) }.joinToString()', 'listOf(listOf(1), listOf(2, 3)).flatten().joinToString()', 'listOf(listOf(n, 2)).size', 'mapOf(n to 1).size', 'list.runningFold(0) { a, b -> a + b }.joinToString()', 'list.withIndex().joinToString { (i, x) -> "$i:$x" }', 'list.single { it == 3 }', '(1..5).joinToString()', '(1 until 5).toList().size', '(5 downTo 1).joinToString("")', '(1..10 step 3).joinToString()', '(1..5).map { it * it }.sum()', '(1..3).toList().reversed().joinToString()', 'listOf(2.5, 1.0).sorted().joinToString()', 'listOf(1.0, 2.0).sum()', 'listOfNotNull(1, null, 2).size', 'List(3) { it * 2 }.joinToString()', 'emptyList<Int>().size', 'list.associateWith { it * 2 }[3]', 'list.groupBy { it % 2 }.size', 'list.groupBy { it % 2 }[1]?.joinToString()', 'list.minOrNull()', 'emptyList<Int>().maxOrNull() ?: "-"',
  'words.sorted().joinToString()', 'words.sortedBy { it.length }.joinToString()', 'words.sortedByDescending { it }.joinToString()', 'words.map { it.length }.sum()', 'words.maxByOrNull { it.length }', 'words.joinToString("") { it.take(1) }', 'words.groupBy { it.first() }.keys.joinToString()', 'words.associateBy { it.length }.size', 'words.toSet().contains("fig")', 'words.sortedWith(compareBy({ it.length }, { it })).joinToString()',
  'item.name', 'item.price', 'item.id + 1', 'item.copy(price = 9.0).price', 'item.copy(name = "z").name', 'rows.size', 'rows[1].name', 'rows.map { it.name }.joinToString()', 'rows.sumOf { it.price }', 'rows.sortedBy { it.price }.first().name', 'rows.filter { it.price > 2 }.size', 'rows.maxByOrNull { it.price }?.name', 'rows.find { it.id == 2 }?.name', 'rows.firstOrNull { it.id == 5 }?.name ?: "none"', 'rows.map(Item::name).joinToString()', 'rows.associateBy { it.id }[2]?.name', 'rows.indexOf(item)', 'item in rows', 'rows.minOf { it.price }', '(rows + Item(3, "c", 0.5)).size', 'rows.joinToString { (id, name) -> "$id$name" }',
  'map["x"]', 'map["zz"] ?: 0', 'map.size', 'map.keys.joinToString()', 'map.values.sum()', 'map.entries.joinToString { it.key + it.value }', 'map.map { (k, v) -> k + v }.joinToString()', '"x" in map', 'map.containsKey("q")', 'map.getOrDefault("q", 5)', 'map.getOrElse("q") { 6 }', '(map + ("q" to 2)).size', '(map + ("x" to 2))["x"]', '(map - "x").size', 'map.filterValues { it > 2 }.size', 'map.mapValues { it.value * 2 }.values.sum()', 'map.toList().first().first', 'map.isEmpty()', 'map.any { it.value > 9 }', 'byNumber[2]', 'byNumber.keys.sum()', '(mapOf(2 to "b", 1 to "a")).keys.joinToString()',
  'mood.name', 'mood.ordinal', 'mood.label', 'Mood.entries.size', 'Mood.entries.joinToString { it.label }', '(n to text).first', 'Triple(1, 2, 3).third', 'abs(neg)', 'abs(-n)', 'max(1, n)', 'min(1.5, dec)', 'round(2.5)', 'round(3.5)', 'round(-2.5)', 'floor(-2.5)', 'ceil(2.1)', 'sqrt(16.0)', '2.5.roundToInt()', '(-2.5).roundToInt()', '2.4.roundToLong()', '2.0.pow(10)', 'n.coerceIn(1, 5)', 'n.coerceAtLeast(10)', 'n.coerceAtMost(3)', 'dec.coerceIn(0.0, 1.0)', 'maxOf(1, n, 3)', 'minOf(big, 5L)', '7.compareTo(8)', 'dec.compareTo(1.0)', 'Double.NaN.isNaN()',
  'run { var t = 0; for (x in list) t += x; t }', 'run { var t = 0; for (i in 1..4) { if (i == 3) continue; t += i }; t }', 'run { var i = 0; while (true) { i++; if (i > 5) break }; i }', 'run { val sb = mutableListOf<Int>(); sb.add(n); sb.add(2); sb.size }', 'with(item) { name + id }', 'item.let { (id, name) -> "$name$id" }', 'n.let { if (it > 3) "big" else "small" }', 'item.also { }.name', 'doubled(n)', 'item.total', 'greet("Ada")', 'greet("Ada", 3)', 'server', '"$server $n"', 'server.length + n', 'run { val (a, b) = n to dec; "$a$b" }', 'try { "x".toInt() } catch (e: NumberFormatException) { -1 }', 'try { list[9] } catch (e: Exception) { -2 }', 'try { "${n / (n - 7)}" } catch (e: ArithmeticException) { e.message ?: "" }', 'run { var a = 1; repeat(3) { a *= 2 }; a }', 'run { var i = 3; do { i-- } while (i > 0); i }', 'run { outer@ for (i in 1..3) { for (j in 1..3) { if (j == 2) continue@outer; if (i == 3) break@outer } }; "done" }',
];
const MARKUP = [
  '<p title="n is $n, ${text.uppercase()} and $5 &amp; ${if (n == 7) "seven" else "more"}$">x</p>', '<Tag n={2} label="$server ${n + 1}" />', '<p title="a\n b ${n}\n c">{n}</p>',
  '<p>{n}{" "}{text}</p>', '<p title={text} class={if (n == 7) "on" else "off"}>x</p>', '<p hidden={n == 7}>x</p>', '<p hidden={n == 8}>x</p>', '<input type="text" value={text} disabled={n > 100} required />', '<input type="checkbox" checked={n == 7} />', '<a href={url}>bad</a>', '<img src={url} alt="" />', '<a href={dataurl}>d</a>',
  '<ul>{list.mapIndexed { i, x -> <li class={"n$i"}>{x}{if (i == 0) <b>first</b> else null}</li> }}</ul>', '<table><tbody>{rows.map { r -> <tr key={r.id}><td>{r.id}</td><td>{r.name}</td><td>{r.price}</td></tr> }}</tbody></table>', '<p>{if (n == 7) <b>a</b> else <i>b</i>}</p>', '<p>a{null}b{""}c{false}{true}</p>', '<p>&amp; &lt; &copy; “x” it\'s // fine</p>', '<><b>1</b><i>2</i></>', '<p style={"width:" + n + "px"}>w</p>', '<p style={mapOf("width" to "${n}px", "backgroundColor" to "red")}>w</p>', '<p class={listOf("a", if (n == 7) "b" else null)}>w</p>', '<p class={mapOf("on" to (n == 7), "off" to (n == 8))}>w</p>',
  '<select value={pick}><option value="a">A</option><option value="b">B</option></select>', '<p data-n={n} aria-hidden={n == 7}>d</p>', '<textarea value={text}></textarea>', '<textarea>{text}</textarea>', '<p>{server}</p>', '<Tag n={n} label={text}><i>in</i></Tag>', '<Tag n={3} label="static" />', '<Tag n={n} />', '<p tabindex={0} lang="en">z</p>', '<p>{if (n > 5) <span>{list.map { x -> <b>{x + n}</b> }}</span> else null}</p>', '<svg viewBox="0 0 10 10"><circle cx={n} cy="5" r="2" /></svg>', '<p>{list}</p>', '<p>{listOf(<b>1</b>, <i>2</i>)}</p>', '<br />', '<circle r={dec / 1000000} />', '<p title={"${1e21}"} data-x={0.00001}>t</p>', '<details open={n == 7}><summary>s</summary>t</details>', '<p>{when (n) { 7 -> <b>seven</b>; else -> <i>other</i> }}</p>', '<p>{dec}</p>', '<p data-d={dec} data-w={3.0}>x</p>', '<p>{listOf(1.0, 2.5)}</p>', '<p>{mood}</p>', '<p>{c}</p>', '<p>{none}</p>', '<p>{some?.let { <b>{it}</b> }}</p>', '<p>{map.map { (k, v) -> <b title={k}>{v}</b> }}</p>', '<p>{for_(n)}</p>', '<div html={rawHtml("<b>raw</b>")}></div>', '<p>{rawHtml("<b>raw</b>")}</p>', '<p>{if (n == 7) "text" else <b>node</b>}</p>', '<p>{run { val x = n * 2; <b>{x}</b> }}</p>', '<p>{badge(n)}</p>', '<Outer n={n}><b>{n}</b></Outer>',
];
/** Whole functions: [parameter's type, result's type, the body, what it is called with] */
const BODIES = [
  ['Int', 'Int?', 'if (n < 0 || n > 5) return null; return n * 2', ['-1', '3', '9']],
  ['Int', 'Int?', 'if (n > 2) { if (n > 4) return null; return 1 } else if (n == 0) return null; return n', ['0', '1', '3', '5']],
  ['Int', 'String?', 'return when (n) { 1 -> null; 2 -> "two"; else -> { val x = n * 3; if (x > 20) null else "$x" } }', ['1', '2', '3', '8']],
  ['String', 'Int?', 'return try { n.toInt() } catch (e: NumberFormatException) { null }', ['"4"', '"x"']],
  ['String', 'String', 'val x = try { n.toInt() } catch (e: Exception) { null }; return if (x == null) "none" else "${x + 1}"', ['"4"', '"x"']],
  ['String', 'Int?', 'try { return n.toInt() } catch (e: NumberFormatException) { return null }', ['"4"', '"x"']],
  ['String', 'String', 'var s = ""; try { s += "a"; if (n == "x") throw IllegalStateException("no"); s += "b" } catch (e: IllegalStateException) { s += e.message } finally { s += "f" }; return s', ['"x"', '"y"']],
  ['String?', 'Int?', 'val x = n ?: return null; return x.length', ['null', '"four"']],
  ['String?', 'String', 'val x = n ?: return "none"; return x + x', ['null', '"a"']],
  ['List<String?>', 'List<String>', 'val out = mutableListOf<String>(); for (x in n) { val y = x ?: continue; if (y == "stop") break; out.add(y) }; return out', ['listOf("a", null, "b", "stop", "c")', 'listOf<String?>()']],
  ['List<Int>', 'Int?', 'for (x in n) if (x > 2) return x; return null', ['listOf(1, 2, 3, 4)', 'listOf(1)']],
  ['List<Int>', 'Int', 'var t = 0; n.forEach { if (it == 2) return@forEach; t += it }; return t', ['listOf(1, 2, 3)']],
  ['List<Int>', 'List<Int?>', 'return n.map { if (it == 2) return@map null; val d = it * 2; d }', ['listOf(1, 2, 3)']],
  ['List<Int>', 'List<Int>', 'return n.mapNotNull { x -> if (x % 2 == 0) null else { val y = x + 1; if (y > 5) null else y } }', ['listOf(1, 2, 3, 5, 7)']],
  ['Int', 'String', 'var s = ""; a@ for (i in 1..3) { for (j in 1..3) { if (j == n) continue@a; if (i == 3) break@a; s += "$i$j " } }; return s', ['1', '2', '4']],
  ['Int', 'Int', 'var i = n; var s = 0; do { i--; if (i == 3) continue; s += i } while (i > 0); return s', ['5', '1']],
  ['Int', 'String', 'var x: String? = "a"; if (n > 1) x = null; val y = x?.length; return "$x $y"', ['1', '2']],
  ['Int', 'String', 'val x: String?; if (n > 1) { x = null } else { x = "b" }; return x ?: "null"', ['1', '2']],
  ['Any?', 'String?', 'if (n !is String) return null; return n.uppercase()', ['null', '"abc"', '4']],
  ['Int', 'Int', 'val s = above(n); return s?.let { if (it > 3) null else it } ?: -1', ['1', '5', '0']],
  ['Int', 'String', 'var a = 0; val x = n > 1 && run { a++; a > 0 } || run { a++; a > 5 }; return "$x $a"', ['1', '2']],
  ['Int', 'String', 'val (a, b) = if (n > 1) 1 to null else null to 2; return "$a $b"', ['1', '2']],
  ['Int', 'List<Int?>', 'val x = run { if (n > 1) return@run null; n + 1 }; return listOf(x, n)', ['1', '2']],
  ['Int', 'Int', 'if (n == 0) return 1; return n * BODY(n - 1)', ['0', '5', '13']],
  ['Int', 'List<Int?>?', 'if (n == 1) return null else if (n == 2) { return listOf(2) } else { return listOf<Int?>(null, n) }', ['1', '2', '3']],
  ['Int', 'Int?', 'val r = if (n > 1) { val q = n * n; if (q > 10) null else q } else null; return r', ['1', '2', '4']],
  ['Any?', 'Int?', 'return when (n) { null -> null; is String -> n.length; is Boolean -> 1; else -> -1 }', ['null', '"abc"', 'listOf(1, 2)', 'true']],
  ['Int', 'LynNode?', 'if (n > 1) return null; val x = n + 1; return <b>{x}</b>', ['1', '2']],
  ['Int', 'Unit', 'var x = n; if (n > 1) return; x++', ['1', '2']],
];
const PAGE = (body, extra = '') => `
import kotlin.math.*

data class Item(val id: Int, val name: String, val price: Double) { @Shared val total: Double get() = price * id }
enum class Mood(val label: String) { GOOD("Good & well"), BAD("Bad") }
const val MAX = Int.MAX_VALUE
const val MIN = Int.MIN_VALUE

@Shared val sizes = listOf("S", "M", "L")
@Shared val prices = mapOf("S" to 3, "M" to 4)
@Shared val half: Double get() = 1.0 / 2
@Shared fun doubled(x: Int): Int = x * 2
@Shared fun greet(name: String, times: Int = 2) = List(times) { "Hi $name" }.joinToString()
@Shared fun for_(n: Int): LynNode = <u>{n}</u>
@Shared fun badge(n: Int): LynNode { val big = n > 5; return (<span class={if (big) "big" else "small"}>{n}</span>) }

fun Tag(n: Int, label: String = "none", children: LynNode? = null): LynNode = <p class="tag">{label} {n * 2}{children}</p>
fun Outer(n: Int, children: LynNode): LynNode { var open by state(true); return (<section onClick={{ open = !open }}>{if (open) children else null}{n}</section>) }

${extra}
@Page("/")
fun Same(): LynNode {
  var show by state(true)
  var text by state("Tea & <b>cup</b>"); var utf by state("ñandú café 😀"); var empty by state(""); var n by state(7); var dec by state(2.50); var neg by state(-3.5); var big by state(123456789012345L); var huge by state(9007199254740993L)
  var none by state<String?>(null); var some by state<String?>("some"); var url by state("javascript:alert(1)"); var dataurl by state("data:text/html,<script>1</script>"); var pick by state("b"); var c by state('q'); var mood by state(Mood.GOOD)
  var list by state(listOf(3, 1, 2)); var words by state(listOf("pear", "fig", "apple", "Kiwi")); var item by state(Item(1, "<a>", 2.5)); var rows by state(listOf(Item(1, "<a>", 2.5), Item(2, "b", 4.0)))
  var map by state(mapOf("b" to 1, "x" to 5, "1" to 3)); var byNumber by state(mapOf(10 to "ten", 2 to "two"))
  val server = "from <Kotlin>"
  return (
    <main><button onClick={{ show = !show }}>x</button>
    {if (show) <div id="all">
${body}
    </div> else null}</main>
  )
}
`;
const only = process.argv[2];
const texts = TEXT.filter(e => !only || e.includes(only)), markup = MARKUP.filter(e => !only || e.includes(only));
const bodies = BODIES.flatMap(([, result, body, calls], i) => calls.filter(() => !only || body.includes(only)).map((x, j) => [`b${i}_${j}`, `${body}  with ${x}`, result === "LynNode?" ? `<p>{body${i}(if (show) ${x} else ${x})}</p>` : `<p>{"\${body${i}(if (show) ${x} else ${x})}"}</p>`]));
const extra = '@Shared fun above(n: Int): Int? = if (n > 0) n else null\n' + BODIES.map(([type, result, body], i) => `@Shared fun body${i}(n: ${type}): ${result} { ${body.replaceAll('BODY', `body${i}`)} }`).join('\n');
const all = [...texts.map((e, i) => [`t${i}`, e, `<p>{${e}}</p>`]), ...markup.map((e, i) => [`m${i}`, e, e]), ...bodies];
const s = await serve(app('same', { 'ui/pages/index.lynk': PAGE(all.map(([id, , code]) => `<div id="${id}">${code}</div>`).join('\n'), extra) }));
const p = await open(s, '/');
same(p.status, 200, 'the page is there') || console.log(p.html.slice(0, 3000));
const see = id => { const e = p.find(`#${id}`); return e ? p.bare(e) : null; };
const first = Object.fromEntries(all.map(([id]) => [id, see(id)]));
await p.click('button');
same(p.find('#all'), null, 'it went away');
await p.click('button');
check(p.find('#all'), 'it came back', p.errors.join('\n').slice(0, 1500));
if (p.find('#all')) for (const [id, what] of all) same(see(id), first[id], what);
same(p.errors, [], 'no errors in the browser');
check(all.length < 40 || !Object.values(first).includes(null), 'the server drew them all');
p.close();

// The same functions inside a component, called by a handler: they may wait for the server and write state
if (bodies.length) {
  const own = BODIES.filter(([, result]) => result !== 'LynNode?');
  const list = own.flatMap(([, , , calls], i) => calls.map(x => [i, x]));
  const t = await serve(app('handlers', { 'ui/pages/index.lynk': `${extra.split('\n')[0]}
${own.map(([type, result, body], i) => `fun server${i}(n: ${type}): ${result} { ${body.replaceAll('BODY', `server${i}`)} }`).join('\n')}
@Rpc @Public fun echo(n: Int): Int = n
@Page("/")
fun Handlers(): LynNode {
  var out by state(listOf<String>())
  var seen by state(0)
  val want = listOf<String>(${list.map(([i, x]) => `"\${server${i}(${x})}"`).join(', ')})
${own.map(([type, result, body], i) => `  fun local${i}(n: ${type}): ${result} { seen = echo(seen + 1); ${body.replaceAll('BODY', `local${i}`)} }`).join('\n')}
  return (<main><ul>{want.map { <li>{it}</li> }}</ul><button onClick={{ out = listOf<String>(${list.map(([i, x]) => `"\${local${i}(${x})}"`).join(', ')}) }}>{seen}</button><ol>{out.map { <li>{it}</li> }}</ol></main>)
}
` }));
  const q = await open(t, '/');
  await q.click('button');
  await q.until(() => q.all('ol li').length || q.errors.length, 'the handler is done');
  const texts = tag => q.all(`${tag} li`).map(e => e.textContent), want = texts('ul'), got = texts('ol');
  list.forEach(([i, x], n) => same(got[n], want[n], `in a handler: ${own[i][2]}  with ${x}`));
  same(q.errors, [], 'no errors in the handler');
  q.close();
  await t.stop();
}
await s.stop();
done(`same (${all.length - bodies.length} expressions, ${bodies.length} calls of whole functions)`);
