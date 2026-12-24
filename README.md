# Lyn Kotlin

Web apps in Kotlin: components with markup, state in the browser and functions on the server, in one `.lynk` file.
There is no JavaScript to write and no Node.js to install.

**0.1.0, incubating: early, not security-reviewed, may change.** Don't put it on the internet with data that matters. It
is a port of [Lyn](https://lynjsx.com), it needs a JDK 17 or newer, and it brings Kotlin 2.5.0. Its server part is the one
of [Lyn Java](https://github.com/lynjsx/lyn-java) 0.8.0.

```kotlin
// ui/pages/index.lynk
data class Item(val id: Int, val name: String)

val items = listOf(Item(1, "Balcony"), Item(2, "Front row"))

@Page("/")
fun Tickets(): LynNode {
    var quantity by state(2)
    var answer by state("")
    val label = if (quantity > 1) "tickets" else "ticket"

    return (
        <main>
            <p>{quantity} {label}</p>
            <button onClick={{ quantity++ }}>One more</button>
            <button onClick={{ answer = orderTickets(quantity) }}>Order</button>
            {if (answer != "") <p>{answer}</p> else null}
            <ul>{items.map { <li key={it.id}>{it.name}</li> }}</ul>
        </main>
    )
}

@Rpc
@Public
fun orderTickets(quantity: Int): String {
    if (quantity > 20) fail(422, "Too many")
    return "Ordered: $quantity"
}
```

The server draws the page. The browser gets a small script for what changes: here `quantity`, `answer` and what is
computed from them. `orderTickets()` runs on the server; the handler calls it as if it were local. The files are checked
by Kotlin's own compiler, so a wrong type or name is an error at its line, in markup too.

## Try it

You need a JDK (17 or newer), `make`, `curl` and `unzip`, on Linux or macOS. For a database you need the `sqlite3`
command. `make` downloads the Kotlin compiler 2.5.0 (JetBrains' release, about 100 MB) into `build/` and checks its sum.

```sh
git clone https://github.com/lynjsx/lyn-kotlin
cd lyn-kotlin
make
bin/lynk new ../my-app
bin/lynk dev ../my-app
```

Then open http://127.0.0.1:8080. A change in a file is on the page a moment later. To see an example instead:
`bin/lynk dev examples/kanban`, or `board`, `site`, `roster`, `forum` or `coop` in its place.

`bin/lynk help` lists the commands. Among them:

| Command | What it does |
| --- | --- |
| `lynk new my-app` | makes an app; also `--minimal`, `--api` (no pages) and `--saas` (accounts and projects) |
| `lynk check` | compiles everything and says what is wrong |
| `lynk list` | lists pages, endpoints and server functions, and who may use each |
| `lynk build` | makes a folder that runs with `java -jar dist/app.jar`, without the compiler and without your sources |
| `lynk make:page about` | writes a file to start from; also component, endpoint, migration, job, middleware |

Files may end in `.lkot` instead of `.lynk`; it is the same language.

## How it works

- Only `state()` makes something reactive. A `val` that is computed from state follows it. State changes in handlers only.
- Handlers and markup that follows state run in the browser. Much of Kotlin's library for text, numbers, lists and maps
  works there with the same result as on the server; the tests run hundreds of expressions on both sides and compare.
  What the browser part doesn't have is a compile error, not a surprise.
- A function runs in the browser only when it says `@Shared`. A function that the browser may ask the server for says
  `@Rpc`, with `@Public`, `@Auth` or `@Permission` for who may.
- Only what the browser code reads goes into the page. What the server ruled out, as in `if (admin && open)`, stays there.

## What works and what is missing

Works and is tested: state, handlers, reactive markup, lists with keys, forms, context, live pages, server functions, uploads, file
routes and layouts, sign-in, migrations, the queue, the schedule, hot reloading, Studio, Lyn Admin, ready-made components,
the language server, and the commands above.

Missing: a VS Code extension, Windows. [Limits](docs/limits.md) has the whole list.

The [guides](docs/README.md) explain the rest, and [llms.txt](llms.txt) is a short version for coding assistants.

## Working on it

The tests open the pages in jsdom, so they need Node.js 22 or newer:

```sh
npm ci
make test        # all of them
make test-core   # one suite: core, same, secrets, language, studio, lsp, docs, lessons, cli or demos
```

The compiler is in `src/`, the server part in `server/` ([what it is](server/README.md)), and what pages load in `runtime/`.

## License

MIT, see [LICENSE](LICENSE).
