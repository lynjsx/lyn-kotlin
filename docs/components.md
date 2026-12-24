# Components

## Markup

Markup is an expression. `{ }` in it holds Kotlin: a value, a condition, a list. Text is escaped, always.

```kotlin
// ui/components/Greeting.lynk
data class Person(val name: String, val admin: Boolean = false)

fun Greeting(person: Person?, children: LynNode = LynNode("")): LynNode = (
    <section class="greeting ${if (person?.admin == true) "admin" else "guest"}">
        <h2>Hello, {person?.name ?: "World"}!</h2>
        {if (person != null) <p>Welcome back.</p> else null}
        {children}
    </section>
)
```

- An attribute is a text in quotes, which may have `$name` and `${...}` as in Kotlin, or an expression in braces:
  `<a href={address}>`. An attribute that is `false` or `null` is left out.
- `null` draws nothing. `<>...</>` puts several elements where one value is asked for.
- `{" "}` is a space between two elements on different lines.
- A `style` is written as CSS: `style="color:$color"`.

A component's parameters are its props, with defaults and types as in any function. What stands between its tags is the
parameter `children`.

## State and handlers

```kotlin
// ui/pages/index.lynk
import ui.components.Person

data class Note(val id: Int, val text: String, val urgent: Boolean)

val notes = listOf(Note(1, "Water the plants", true), Note(2, "Read a book", false))

@Rpc
@Public
fun checkNote(text: String): String {
    if (text.isBlank()) fail(422, "A note needs a text.")
    return text.trim()
}

fun Counter(start: Int, step: Int = 1): LynNode {
    var count by state(start)
    val times = count * step
    return (
        <p class="counter"><button onClick={{ count++ }}>+</button> <output>{count} x {step} = {times}</output></p>
    )
}

@Page("/")
fun Index(): LynNode {
    var onlyUrgent by state(false)
    var draft by state("")
    var added by state(emptyList<String>())
    var problem by state("")
    val shown = notes.filter { !onlyUrgent || it.urgent }

    fun add() {
        try {
            added = added + checkNote(draft)
            draft = ""
            problem = ""
        } catch (e: Exception) {
            problem = e.message ?: "That didn't work."
        }
    }

    return (
        <main>
            <Greeting person={Person("Ada", admin = true)}><em>This is a sample.</em></Greeting>
            <Greeting person={null} />
            <Counter start={1} step={5} />
            <Counter start={10} />

            <label><input type="checkbox" checked={onlyUrgent} onChange={{ e -> onlyUrgent = e.target.checked }} /> Only urgent ones</label>
            <ul>{shown.map { <li key={it.id} class={if (it.urgent) "urgent" else null}>{it.text}</li> }}</ul>

            <form onSubmit={{ add() }}>
                <input value={draft} onInput={{ e -> draft = e.target.value }} aria-label="Note" />
                <button>Add</button>
            </form>
            {if (problem != "") <p class="problem">{problem}</p> else null}
            <ol>{added.map { <li>{it}</li> }}</ol>
        </main>
    )
}
```

- Only `state()`, `context()` and `live()` make something that the page follows. A `val` computed from them follows too.
- State changes in handlers only: in `onClick={{ ... }}` or in a `fun` of the component that a handler calls. Anything
  else is a compile error.
- `onClick={{ ... }}` has two pairs of braces: one for the attribute, one for the lambda. A handler that wants the event
  names it: `{{ e -> name = e.target.value }}`. Without a name `it` is still the one of a list around the element:
  `{items.map { <button onClick={{ remove(it.id) }}>x</button> }}`.
- A list is replaced, not changed: `added = added + text`.
- A list's elements need a `key` when they can move, be added or be removed: a field keeps its text and its focus then.
- A form is not sent by the browser when it has an `onSubmit`.
- A `return` before the markup is fine, also one that depends on state: `if (closed) return null` (the function returns
  `LynNode?` then).

A handler can call a function with `@Rpc` as if it were local. What the function refuses arrives as an exception:
`e.message` is what `fail()` said, and `fieldErrors(e)` has the problems of `validate()` by field.

## Handlers as props

```kotlin
// ui/components/Stars.lynk
fun Stars(value: Int, onRate: (Int) -> Unit): LynNode = (
    <span class="stars">{(1..5).map { n -> <button key={n} onClick={{ onRate(n) }}>{if (n <= value) "★" else "☆"}</button> }}</span>
)
```

```kotlin
// ui/pages/rate.lynk
@Page("/rate")
fun Rate(): LynNode {
    var stars by state(3)
    return (<main><Stars value={stars} onRate={{ stars = it }} /><p>{stars} of 5</p></main>)
}
```

The name of such a prop begins with `on`.

## Asking an address

`@Rpc` functions are the simple way to the server. For an address that is there anyway, and for an upload whose progress
the page shows, there is `call()`.

```kotlin
// ui/api/files.lynk
data class Saved(val name: String, val bytes: Int)

@Route("/api/time")
@Public
fun time(zone: String = "UTC"): Map<String, String> = mapOf("zone" to zone, "now" to java.time.Instant.now().toString())

@Route("/api/files", methods = ["POST"])
@Public
@RateLimit(20)
fun saveFile(file: UploadedFile?): Saved {
    if (file == null) fail(422, "Choose a file.")
    file.validate(1_000_000, "text/plain")
    return Saved(file.safeName(), file.bytes.size)
}
```

```kotlin
// ui/pages/upload.lynk
import ui.api.Saved

@Page("/upload")
fun Upload(): LynNode {
    var zone by state("UTC")
    val time by call<Map<String, String>>("/api/time?zone=${urlEncode(zone)}")
    val upload by call<Saved>("/api/files", method = "POST")
    return (
        <main>
            <p id="time">{time.data?.get("zone") ?: "..."}</p>
            <button onClick={{ zone = "Asia/Manila"; time.run() }}>Manila</button>
            <input type="file" onChange={{ e -> e.target.file?.let { upload.run(it) } }} aria-label="File" />
            {if (upload.loading) <progress value={upload.progress} max="100"></progress> else null}
            {upload.data?.let { <p id="saved">{it.bytes} bytes are kept as {it.name}</p> }}
            {upload.error?.let { <p id="error">{it}</p> }}
        </main>
    )
}
```

A GET is asked as soon as the page is there, everything else when a handler calls `run()`. `run()` sends a map, a data class, a
list or a file; a file arrives as the parameter `file`. The page follows `data`, `loading`, `status`, `progress`, `error`,
`code` and `problems`, which has the messages of `validate()` by field. An answer that doesn't fit the type is no `data`,
and the browser's console says why.

## State that components share

`context()` is state with a name. Every component that asks for the name has the same value, also one in the layout and
one on the page.

```kotlin
// ui/components/Cart.lynk
fun CartCount(): LynNode {
    val cart by context("cart", emptyList<String>())
    return (<span class="cart">{cart.size} in the cart</span>)
}

fun AddToCart(name: String): LynNode {
    var cart by context("cart", emptyList<String>())
    return (<button class="add" onClick={{ cart = cart + name }}>Add {name}</button>)
}
```

```kotlin
// ui/pages/shop.lynk
@Page("/shop")
fun Shop(): LynNode = (<main><CartCount /><AddToCart name="Tea" /><AddToCart name="Mug" /></main>)
```
