# Getting started

You need a JDK (17 or newer). For a database you also need the `sqlite3` command. Lyn Kotlin brings its own compiler,
Kotlin 2.5.0. How to get the `lynk` command is in the [README](../README.md#try-it).

```sh
lynk new my-app
lynk dev my-app
```

Open http://127.0.0.1:8080. When you save a file, the page shows the change a moment later. A mistake is shown on the
page and in the terminal, with its file, line and column.

## What is in the folder

| | |
| --- | --- |
| `ui/pages/` | A file is a page: `about.lynk` is `/about`, `tasks/[id].lynk` is `/tasks/7`. `layout.lynk` is around them |
| `ui/components/` | Components that pages use |
| `app/` | Ordinary Kotlin. `AppSetup.kt` runs once when the app starts |
| `database/` | The SQLite file, and `migrations/` |
| `public/` | Files that are sent as they are |
| `lyn.json` | [Settings](cli.md#lynjson) |
| `.env` | Secrets of this computer. It isn't put into Git |

`lynk new` also takes `--minimal` (one page), `--api` (endpoints without pages) and `--saas` (accounts and projects).

## A page

A component is a function that returns a `LynNode`. Its name begins with a capital letter.

```kotlin
// ui/pages/index.lynk
@Page("/")
fun Tickets(): LynNode {
    var quantity by state(2)
    var answer by state("")
    val total = quantity * 25

    return (
        <main>
            <button onClick={{ quantity-- }} disabled={quantity == 1}>-</button>
            <b>{quantity}</b>
            <button onClick={{ quantity++ }}>+</button>
            <p>Total: {total}</p>
            <button onClick={{ answer = orderTickets(quantity) }}>Order</button>
            {if (answer != "") <p class="answer">{answer}</p> else null}
        </main>
    )
}

@Rpc
@Public
fun orderTickets(quantity: Int): String {
    if (quantity !in 1..20) fail(422, "One order is for 1 to 20 tickets.")
    return "Ordered: $quantity"
}
```

The server draws the page, so it can be read before any script runs. The browser then gets a small script for what
changes. `state()` makes a value that the page follows, and `total` follows because it is computed from it.
`orderTickets()` runs on the server; the handler waits for its answer.

While you develop, the browser's tools show your `.lynk` file too and can stop at its lines. `lynk compile --js FILE` prints
the JavaScript that a file becomes.

Next: [Components](components.md).
