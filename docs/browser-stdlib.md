# What works in the browser

Handlers, `@Shared` functions and markup that follows state become JavaScript. There Kotlin itself works: `if`, `when`,
`for`, `while`, `try`, `?.`, `?:`, `!!`, templates, lambdas, data classes with `copy()`, enum classes, `is` for `String`, `Boolean` and
exceptions, `let`, `also`, `apply`, `run`, `with`, `takeIf`, `takeUnless`. And of its library what the list below has, with the
same results as on the server: whole numbers divide to whole numbers and overflow, a `Double` prints as `7.0`, texts compare
the way Kotlin does it. The tests run hundreds of expressions on both sides and compare.

Everything else is a compile error at its line. Compute it on the server then.

```kotlin
// ui/pages/index.lynk
/** @Shared: this function may run in the browser too, so everybody can read it */
@Shared
fun summary(names: List<String>): String {
    val longest = names.maxByOrNull { it.length } ?: return "nobody"
    return "${names.joinToString()}: ${names.sumOf { it.length }} letters, longest $longest"
}

@Shared
val more = listOf("Linus", "Margaret")

@Page("/")
fun Names(): LynNode {
    var names by state(listOf("Ada", "Grace"))
    return (
        <main>
            <button onClick={{ more.firstOrNull { it !in names }?.let { names = names + it } }}>More</button>
            <p id="out">{summary(names)}</p>
        </main>
    )
}
```

A function of your own that a handler or such markup calls needs `@Shared`, or `@Rpc` when it shall run on the server. The
same goes for a `val` outside the component that isn't a plain number or text.

## The list

`tests/docs.mjs --write` takes it from the compiler. Some of these have forms with more parameters that the browser part
doesn't know: the compiler says so.

<!-- list -->
| On | |
| --- | --- |
| Text | `length`, `isEmpty`, `isNotEmpty`, `isBlank`, `isNotBlank`, `isNullOrEmpty`, `isNullOrBlank`, `orEmpty`, `uppercase`, `lowercase`, `trim`, `trimStart`, `trimEnd`, `startsWith`, `endsWith`, `contains`, `indexOf`, `lastIndexOf`, `substring`, `subSequence`, `substringBefore`, `substringAfter`, `substringBeforeLast`, `substringAfterLast`, `replace`, `split`, `lines`, `take`, `drop`, `takeLast`, `dropLast`, `padStart`, `padEnd`, `repeat`, `reversed`, `get`, `getOrNull`, `first`, `last`, `firstOrNull`, `lastOrNull`, `toList`, `toCharArray`, `map`, `filter`, `any`, `all`, `none`, `count`, `forEach`, `chunked`, `lastIndex`, `indices`, `removePrefix`, `removeSuffix`, `removeSurrounding`, `replaceFirstChar`, `ifEmpty`, `ifBlank`, `compareTo`, `equals`, `plus`, `toInt`, `toIntOrNull`, `toLong`, `toLongOrNull`, `toDouble`, `toDoubleOrNull`, `toBoolean`, `toBooleanStrictOrNull`, `toString`, `format`, `trimIndent` |
| A character | `code`, `isDigit`, `isLetter`, `isLetterOrDigit`, `isWhitespace`, `isUpperCase`, `isLowerCase`, `uppercaseChar`, `lowercaseChar`, `uppercase`, `lowercase`, `digitToInt`, `toString`, `compareTo`, `inc`, `dec` |
| `Int` | `toInt`, `toLong`, `toDouble`, `toShort`, `toByte`, `toString`, `toChar`, `unaryMinus`, `unaryPlus`, `inc`, `dec`, `inv`, `and`, `or`, `xor`, `shl`, `shr`, `ushr`, `compareTo`, `digitToChar`, `absoluteValue`, `sign` |
| `Long` | `toInt`, `toLong`, `toDouble`, `toString`, `unaryMinus`, `unaryPlus`, `inc`, `dec`, `compareTo`, `absoluteValue` |
| `Double` | `toInt`, `toLong`, `toDouble`, `toString`, `unaryMinus`, `unaryPlus`, `inc`, `dec`, `isNaN`, `isFinite`, `isInfinite`, `compareTo`, `roundToInt`, `roundToLong`, `absoluteValue`, `pow` |
| `Boolean` | `not`, `and`, `or`, `xor`, `toString`, `compareTo` |
| Lists, sets, arrays, ranges | `size`, `length`, `isEmpty`, `isNotEmpty`, `isNullOrEmpty`, `orEmpty`, `get`, `getOrNull`, `getOrElse`, `elementAt`, `elementAtOrNull`, `first`, `firstOrNull`, `last`, `lastOrNull`, `single`, `singleOrNull`, `find`, `findLast`, `map`, `mapIndexed`, `mapNotNull`, `flatMap`, `flatten`, `filter`, `filterIndexed`, `filterNot`, `filterNotNull`, `forEach`, `forEachIndexed`, `onEach`, `any`, `all`, `none`, `count`, `sumOf`, `sum`, `average`, `sorted`, `sortedDescending`, `sortedBy`, `sortedByDescending`, `sortedWith`, `reversed`, `asReversed`, `take`, `drop`, `takeLast`, `dropLast`, `takeWhile`, `dropWhile`, `distinct`, `distinctBy`, `groupBy`, `associate`, `associateBy`, `associateWith`, `toMap`, `partition`, `zip`, `unzip`, `zipWithNext`, `chunked`, `windowed`, `indexOf`, `lastIndexOf`, `indexOfFirst`, `indexOfLast`, `contains`, `containsAll`, `plusElement`, `minusElement`, `toList`, `toMutableList`, `toTypedArray`, `asSequence`, `asIterable`, `asList`, `iterator`, `toSet`, `toMutableSet`, `union`, `intersect`, `subtract`, `joinToString`, `minOrNull`, `maxOrNull`, `min`, `max`, `minByOrNull`, `maxByOrNull`, `minBy`, `maxBy`, `minOf`, `maxOf`, `minOfOrNull`, `maxOfOrNull`, `fold`, `reduce`, `runningFold`, `withIndex`, `indices`, `lastIndex`, `subList`, `slice`, `first_`, `step`, `equals`, `ifEmpty` |
| Maps | `size`, `isEmpty`, `isNotEmpty`, `isNullOrEmpty`, `orEmpty`, `get`, `getValue`, `getOrDefault`, `getOrElse`, `ifEmpty`, `containsKey`, `contains`, `containsValue`, `keys`, `values`, `entries`, `toList`, `map`, `mapNotNull`, `flatMap`, `filter`, `filterNot`, `filterKeys`, `filterValues`, `mapValues`, `mapKeys`, `forEach`, `any`, `all`, `none`, `count`, `toMap`, `toMutableMap`, `maxByOrNull`, `minByOrNull`, `equals` |
| An entry of a map | `key`, `value`, `toPair` |
| An item of `withIndex()` | `index`, `value` |
| A pair | `first`, `second`, `toList` |
| A triple | `first`, `second`, `third` |
| An exception | `message`, `localizedMessage` |
| By themselves | `listOf`, `listOfNotNull`, `mutableListOf`, `arrayListOf`, `arrayOf`, `intArrayOf`, `emptyList`, `setOf`, `mutableSetOf`, `emptySet`, `mapOf`, `mutableMapOf`, `linkedMapOf`, `emptyMap`, `to`, `List`, `MutableList`, `abs`, `round`, `floor`, `ceil`, `truncate`, `sqrt`, `min`, `max`, `minOf`, `maxOf`, `coerceIn`, `coerceAtLeast`, `coerceAtMost`, `until`, `downTo`, `String`, `error`, `fail`, `urlEncode`, `fieldErrors` |
| The event, in handlers | `target`, `currentTarget`, `type`, `key`, `code`, `ctrlKey`, `shiftKey`, `altKey`, `metaKey`, `clientX`, `clientY`, `preventDefault`, `stopPropagation`, `form`, `setDragData`, `dragData` |
| `e.target`, in handlers | `value`, `checked`, `name`, `id`, `scrollTop`, `file`, `files`, `data`, `focus`, `reset` |
| `Browser`, in handlers | `confirm`, `alert`, `navigate`, `reload`, `log`, `focus`, `copy`, `load`, `save`, `forget`, `after` |
<!-- /list -->
